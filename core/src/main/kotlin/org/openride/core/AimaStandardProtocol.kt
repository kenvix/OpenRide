package org.openride.core

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

data class StandardReply(val command: Int, val data: ByteArray)

/** Shared 7800/7801/7802 envelope used by the Dart vehicle protocol. */
class AimaStandardCodec {
    fun crc16(data: ByteArray): Int {
        var crc = 0
        data.forEach { value ->
            crc = crc xor ((value.toInt() and 255) shl 8)
            repeat(8) { crc = if(crc and 0x8000 != 0) ((crc shl 1) and 0xFFFF) xor 0xA8B3 else (crc shl 1) and 0xFFFF }
        }
        return crc
    }
    private fun aes(data: ByteArray, key: ByteArray, encrypt: Boolean): ByteArray {
        require(key.size == 16)
        return Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(if(encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"))
            doFinal(data)
        }
    }
    fun encode(command: Int, data: ByteArray = byteArrayOf(), key: ByteArray? = null): ByteArray {
        require(command in 0..255 && data.size <= 222)
        val plain = byteArrayOf((data.size+2).toByte(),command.toByte(),0) + data
        plain[2] = crc16(plain).toByte()
        val body = plain.copyOfRange(1,plain.size)
        val encoded = if(key == null) body else aes(body,key,true)
        val padding = if(key == null) 0 else encoded.size-body.size
        return byteArrayOf(((padding and 0x8F) or if(key == null) 0 else 0x80).toByte(),encoded.size.toByte()) + encoded
    }
    fun decode(packet: ByteArray, key: ByteArray? = null, requireEncryption: Boolean = key != null): StandardReply {
        require(packet.size >= 4 && packet.u8(1)+2 == packet.size) { "Invalid standard reply length" }
        val encrypted = packet.u8(0) and 0x80 != 0
        require(encrypted || !requireEncryption) { "Vehicle reply is not encrypted" }
        require(packet.u8(0) and 0x70 == 0) { "Invalid standard reply flags" }
        val body = if(encrypted) aes(packet.copyOfRange(2,packet.size),checkNotNull(key),false) else packet.copyOfRange(2,packet.size)
        require(body.size >= 2)
        val padding = packet.u8(0) and 0x7F
        val expectedPadding = packet.size-2-body.size
        require(if(encrypted) padding == expectedPadding || (padding == 0 && expectedPadding == 16) else padding == 0) { "Invalid standard padding" }
        val check = byteArrayOf(body.size.toByte()) + body
        check[2] = 0
        require(crc16(check) and 255 == body.u8(1)) { "Invalid standard reply checksum" }
        return StandardReply(body.u8(0),body.copyOfRange(2,body.size))
    }
}

internal class StandardFrames {
    private var pending = byteArrayOf()
    fun append(fragment: ByteArray): List<ByteArray> {
        require(fragment.isNotEmpty() && pending.size+fragment.size <= 2048)
        pending += fragment
        val result = mutableListOf<ByteArray>()
        while(pending.size >= 2) {
            val size = pending.u8(1)+2
            require(size in 4..258)
            if(pending.size < size) break
            result += pending.copyOf(size)
            pending = pending.copyOfRange(size,pending.size)
        }
        return result
    }
}

/** K1 resumes an owner session; K0 establishes a new K1 through the vehicle's binding exchange. */
class AimaStandardVehicleDriver(private val credentials: VehicleCredentials, private val transport: VehicleTransport,
    private val allowEnrollment: Boolean = false, private val onKeyEstablished: (VehicleCredentials) -> Unit = {},
    private val timeoutMs: Long = 8000) : ConfigurableVehicleDriver {
    init { require(credentials.protocol in listOf(VehicleProtocol.STANDARD,VehicleProtocol.STANDARD_2_1)) }
    private val codec = AimaStandardCodec()
    private var sessionKey: ByteArray? = null
    private var ownerKey: ByteArray? = credentials.k1?.let(AimaCrypto::fromHex)
    override val supportsUnlock = true
    override var isAuthorized = false; private set
    override var isLocked: Boolean? = null; private set
    override var isPowered: Boolean? = null; private set

    @Synchronized override fun authenticate() {
        isAuthorized = false; isLocked = null; isPowered = null; sessionKey = null
        try {
            transport.connect()
            val enrolling = ownerKey == null
            if(enrolling) {
                check(allowEnrollment) { "Connect manually to establish the owner key" }
                enroll()
            } else {
                val random = AimaCrypto.random(16)
                transport.selectChannel(0)
                transport.discardResponses()
                transport.write(codec.encode(5,AimaCrypto.sha256(random+checkNotNull(ownerKey))+random))
                Thread.sleep(200)
                val reply = exchange(0,3,byteArrayOf(0),ownerKey)
                require(reply.data.size >= 16) { "Invalid authentication challenge" }
                sessionKey = AimaCrypto.sha256(checkNotNull(ownerKey) + reply.data.copyOf(8)).copyOf(16)
            }
            queryState()
            isAuthorized = true
        } catch(error: Exception) { close(); throw error }
    }

    private fun enroll() {
        val factory = AimaCrypto.fromHex(checkNotNull(credentials.k0))
        val phoneRandom = AimaCrypto.random(16)
        val response = exchange(0,1,AimaCrypto.sha256(factory+phoneRandom)+phoneRandom,null)
        require(response.data.size >= 24) { "Vehicle rejected binding" }
        val bikeRandom = response.data.copyOf(8)
        val proof = response.data.copyOfRange(8,24)
        require(MessageDigest.isEqual(AimaCrypto.sha256(bikeRandom+factory).copyOf(16),proof)) { "Vehicle rejected the factory key" }
        val establishedKey = AimaCrypto.sha256(phoneRandom+bikeRandom+factory).copyOf(16)
        val confirmed = exchange(0,2,byteArrayOf(0),establishedKey)
        require(confirmed.data.size >= 16) { "Vehicle did not confirm binding" }
        ownerKey = establishedKey
        sessionKey = AimaCrypto.sha256(checkNotNull(ownerKey)+confirmed.data.copyOf(8)).copyOf(16)
        onKeyEstablished(VehicleCredentials(credentials.protocol,k0=credentials.k0,k1=AimaCrypto.hex(checkNotNull(ownerKey))))
    }

    @Synchronized override fun queryState() {
        val key = checkNotNull(sessionKey) { "Vehicle authentication is required" }
        val guard = exchange(2,8,byteArrayOf(),key).data
        require(guard.isNotEmpty() && guard.u8(0) in 0..3) { "Unknown vehicle guard state" }
        val power = exchange(2,2,byteArrayOf(),key).data
        require(power.isNotEmpty() && power.u8(0) in 0..1) { "Unknown vehicle power state" }
        isLocked = guard.u8(0) != 0
        isPowered = power.u8(0) == 1
    }

    @Synchronized override fun unlock() = control(1,0)
    @Synchronized override fun lock() = control(1,1)
    @Synchronized override fun power(enabled: Boolean) = control(2,if(enabled) 1 else 0)
    @Synchronized override fun find() = control(4,1)

    @Synchronized override fun setFeature(feature: VehicleFeature, value: Int): FeatureValue {
        val payload = feature.standardPayload(value)
        check(isAuthorized) { "Vehicle authentication is required" }
        val reply = exchange(1,feature.standardCommand,payload,checkNotNull(sessionKey)).data
        require(reply.isNotEmpty()) { "Empty vehicle setting reply" }
        if(reply.u8(0) != 0) throw VehicleCommandRejected(reply.u8(0))
        return FeatureValue(value,readBack=false)
    }

    @Synchronized override fun readFeature(feature: VehicleFeature): FeatureValue {
        check(isAuthorized) { "Vehicle authentication is required" }
        val command = requireNotNull(feature.queryCommand) { "This feature has no individual query" }
        val data = exchange(2,command,byteArrayOf(),checkNotNull(sessionKey)).data
        require(data.isNotEmpty()) { "Empty vehicle setting reply" }
        val value = if(feature == VehicleFeature.AUTO_POWER_OFF) {
            require(data.size >= 2) { "Incomplete vehicle timer reply" }
            data.u8(0) or (data.u8(1) shl 8)
        } else data.u8(0)
        require(value in feature.values) { "Unknown vehicle setting value" }
        return FeatureValue(value,readBack=true)
    }

    private fun control(command: Int, value: Int): VehicleDriver.Result {
        if(!isAuthorized) return VehicleDriver.Result.NOT_AUTHORIZED
        return try {
            val payload = if(command == 4) byteArrayOf(1,3) else byteArrayOf(value.toByte())
            val result = exchange(1,command,payload,checkNotNull(sessionKey)).data
            require(result.isNotEmpty() && result.u8(0) == 0) { "Vehicle rejected command" }
            queryState()
            val confirmed = when(command) { 1 -> isLocked == (value != 0); 2 -> isPowered == (value != 0); else -> true }
            if(confirmed) VehicleDriver.Result.CONFIRMED else VehicleDriver.Result.FAILED
        } catch(_: Exception) { close(); VehicleDriver.Result.FAILED }
    }

    /** Common control and query commands retain the opcodes defined by their characteristic. */
    @Synchronized fun execute(channel: Int, command: Int, data: ByteArray): StandardReply {
        check(isAuthorized)
        require(channel in 1..2 && command in 1..127)
        return exchange(channel,command,data,checkNotNull(sessionKey))
    }

    private fun exchange(channel: Int, command: Int, data: ByteArray, key: ByteArray?): StandardReply {
        transport.selectChannel(channel)
        transport.discardResponses()
        val frames = StandardFrames()
        transport.write(codec.encode(command,data,key))
        val deadline = System.nanoTime()+timeoutMs*1_000_000
        while(true) {
            val remaining = (deadline-System.nanoTime())/1_000_000
            check(remaining > 0) { "Vehicle reply timed out" }
            for(frame in frames.append(transport.read(remaining))) {
                val response = codec.decode(frame,key)
                if(response.command == (command or 0x80)) return response
            }
        }
    }
    @Synchronized override fun close() {
        isAuthorized = false; isLocked = null; isPowered = null
        sessionKey?.fill(0); sessionKey = null
        transport.close()
    }
}

fun vehicleDriver(credentials: VehicleCredentials, transport: VehicleTransport, allowEnrollment: Boolean = false,
    onKeyEstablished: (VehicleCredentials) -> Unit = {}): AuthenticatedVehicleDriver = when(credentials.protocol) {
    AimaProtocol.STANDARD, AimaProtocol.STANDARD_2_1 -> AimaStandardVehicleDriver(credentials,transport,allowEnrollment,onKeyEstablished)
    VehicleProtocol.YADEA_TTP -> YadeaTtpVehicleDriver(credentials,transport)
    else -> AimaVehicleDriver(credentials,transport)
}
