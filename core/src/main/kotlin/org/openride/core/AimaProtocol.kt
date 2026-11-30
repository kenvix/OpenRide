package org.openride.core

import java.nio.charset.StandardCharsets.US_ASCII
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.LocalDateTime
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

typealias AimaProtocol = VehicleProtocol

class VehicleCredentials(val protocol: VehicleProtocol, val userId: String = "", val bluetoothKey: String = "",
    val k0: String? = null, val k1: String? = null, val bindingType: Int = 1) {
    init {
        if(protocol in listOf(VehicleProtocol.YADEA_CLASSIC,VehicleProtocol.YADEA_SCOOTER)) {
            require(userId.isEmpty() && bluetoothKey.isEmpty() && k0 == null && k1 == null) { "This protocol uses the associated vehicle address" }
        } else if(protocol in listOf(VehicleProtocol.YADEA_TTP,VehicleProtocol.YADEA_SCOOTER_TTP)) {
            require(AimaCrypto.fromHex(bluetoothKey).size == 16) { "A Yadea owner token must contain 16 bytes" }
            require(bindingType in 0..7) { "Invalid Yadea binding type" }
        } else if(protocol == AimaProtocol.STANDARD || protocol == AimaProtocol.STANDARD_2_1) {
            require(k0 != null || k1 != null) { "An owner vehicle key is required" }
            listOfNotNull(k0,k1).forEach { require(AimaCrypto.fromHex(it).size == 16) { "Vehicle keys must contain 16 bytes" } }
        } else {
            require(userId.toByteArray().size == 32) { "User UUID must contain 32 UTF-8 bytes" }
            require(bluetoothKey.toByteArray().size in 16..128) { "Bluetooth key must contain 16–128 UTF-8 bytes" }
        }
    }
    override fun toString() = "VehicleCredentials(protocol=$protocol)"
}

interface VehicleTransport : AutoCloseable {
    fun connect()
    fun write(packet: ByteArray)
    fun read(timeoutMs: Long): ByteArray
    fun readValue(): ByteArray = throw UnsupportedOperationException("Characteristic reading is unavailable")
    fun selectChannel(channel: Int) { require(channel == 0) }
    fun discardResponses() { }
}

interface AuthenticatedVehicleDriver : VehicleDriver, AutoCloseable {
    val isPowered: Boolean?
    fun authenticate()
    fun queryState()
    fun lock(): VehicleDriver.Result
    fun power(enabled: Boolean): VehicleDriver.Result
    fun find(): VehicleDriver.Result
}

internal object AimaCrypto {
    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)
    fun hmac(data: ByteArray, key: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256")); doFinal(data)
    }
    fun aes(data: ByteArray, key: ByteArray, iv: ByteArray, encrypt: Boolean): ByteArray =
        Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }
    fun prf(secret: ByteArray, label: String, seed: ByteArray, size: Int): ByteArray {
        val input = label.toByteArray(US_ASCII) + seed
        var a = input
        var result = byteArrayOf()
        while (result.size < size) {
            a = hmac(a, secret)
            result += hmac(a + input, secret)
        }
        return result.copyOf(size)
    }
    fun hex(data: ByteArray) = data.joinToString("") { "%02X".format(it.toInt() and 255) }
    fun fromHex(value: String): ByteArray {
        require(value.length % 2 == 0)
        return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    fun random(size: Int) = ByteArray(size).also { SecureRandom().nextBytes(it) }
}

internal fun be16(value: Int): ByteArray {
    require(value in 0..65535)
    return byteArrayOf((value ushr 8).toByte(), value.toByte())
}
internal fun ByteArray.u8(offset: Int): Int = this[offset].toInt() and 255
internal fun ByteArray.u16(offset: Int): Int = (u8(offset) shl 8) or u8(offset + 1)
internal fun timestamp(value: LocalDateTime): ByteArray = byteArrayOf(
    (value.year - 2000).toByte(), value.monthValue.toByte(), value.dayOfMonth.toByte(),
    value.hour.toByte(), value.minute.toByte(), value.second.toByte(),
)
internal fun xorByte(data: ByteArray): Byte = data.fold(0) { value, byte -> value xor (byte.toInt() and 255) }.toByte()

/** The native V2 and V3 binding modules share this encrypted envelope. */
class AimaV2Codec {
    private val key = AimaCrypto.fromHex("FBBEC2E10221F96FB56E625AB71D91B2")
    private val iv = AimaCrypto.fromHex("E3177768FB213BAE066632E3676575F8")
    private val macKey = "01234567890123456789012345678912".toByteArray(US_ASCII)

    private fun encode(kind: Int, operation: Int, body: ByteArray): ByteArray {
        val header = byteArrayOf(0x25, 0x25, 1, 0, kind.toByte(), operation.toByte(), 0) + be16(body.size)
        val plaintext = header + body
        val encrypted = AimaCrypto.aes(plaintext + xorByte(plaintext), key, iv, true)
        return encrypted + AimaCrypto.hmac(AimaCrypto.hex(encrypted).toByteArray(US_ASCII), macKey)
    }

    fun handshake(credentials: VehicleCredentials, serial: Int, bind: Boolean = false): ByteArray {
        val operation = if (bind) 1 else 2
        val payload = byteArrayOf(0) + credentials.userId.toByteArray() + credentials.bluetoothKey.toByteArray()
        return encode(1, operation, byteArrayOf(operation.toByte(), 0xFE.toByte()) + be16(payload.size) + be16(serial) + payload)
    }

    fun command(serial: Int, command: Int, enabled: Boolean, now: LocalDateTime = LocalDateTime.now()): ByteArray {
        require(command in listOf(1, 2, 3, 4, 16))
        return application(1, timestamp(now) + be16(serial) + byteArrayOf(command.toByte(), if (enabled) 1 else 0))
    }

    fun query(serial: Int, now: LocalDateTime = LocalDateTime.now()): ByteArray = application(3, timestamp(now) + be16(serial))

    fun sensing(serial: Int, direction: Int, enabled: Boolean, now: LocalDateTime = LocalDateTime.now()): ByteArray {
        require(direction in 1..5)
        return application(4, timestamp(now) + be16(serial) + byteArrayOf(direction.toByte(), if (enabled) 1 else 0))
    }

    fun setting(serial: Int, command: Int, value: Int, now: LocalDateTime = LocalDateTime.now()): ByteArray {
        require(command in listOf(1,2,4))
        require(if(command == 4) value in 0..3 else value in 0..65535)
        val data = if(command == 4) byteArrayOf(value.toByte()) else be16(value)
        return application(2,timestamp(now)+be16(serial)+byteArrayOf(command.toByte())+data)
    }

    private fun application(operation: Int, payload: ByteArray): ByteArray = encode(3, operation,
        byteArrayOf(0x40, 0x40, operation.toByte(), 0xFE.toByte()) + be16(payload.size) + payload)

    fun decode(packet: ByteArray): ByteArray {
        require(packet.size >= 50 && packet[0] == 0x26.toByte() && packet[1] == 0x26.toByte()) { "Invalid V2 reply" }
        val encrypted = packet.copyOfRange(2, packet.size - 32)
        require(encrypted.size % 16 == 0)
        val expected = AimaCrypto.hmac(AimaCrypto.hex(encrypted).toByteArray(US_ASCII), macKey)
        require(MessageDigest.isEqual(expected, packet.copyOfRange(packet.size - 32, packet.size))) { "Invalid reply authentication" }
        val plaintext = AimaCrypto.aes(encrypted, key, iv, false)
        require(plaintext.size >= 13 && plaintext.u16(7) + 10 == plaintext.size) { "Invalid reply length" }
        require(xorByte(plaintext) == 0.toByte()) { "Invalid reply checksum" }
        val body = plaintext.copyOfRange(9,plaintext.size-1)
        if(body.size >= 2 && body.u16(0) == 0x4040) require(body.size >= 6 && body.u16(4)+6 == body.size) { "Invalid application length" }
        return body
    }
}

internal data class V1Keys(val phoneWrite: ByteArray, val bikeWrite: ByteArray, val phoneMac: ByteArray,
    val bikeMac: ByteArray, val phoneIv: ByteArray, val bikeIv: ByteArray)

class AimaV1Codec(private val credentials: VehicleCredentials) {
    private var phoneRandom = byteArrayOf()
    private var keys: V1Keys? = null
    private var counter = 0
    private fun header(kind: Int, operation: Int, length: Int) =
        byteArrayOf(0x25, 0x25, 1, 0, kind.toByte(), operation.toByte(), 1) + be16(length)
    private fun handshakeFrame(operation: Int, payload: ByteArray): ByteArray {
        val body = byteArrayOf(operation.toByte()) + be16(payload.size) + payload
        val data = header(1, operation, body.size + 1) + body
        return data + xorByte(data)
    }

    fun hello(epochSeconds: Long = System.currentTimeMillis() / 1000): ByteArray {
        phoneRandom = byteArrayOf((epochSeconds ushr 24).toByte(), (epochSeconds ushr 16).toByte(),
            (epochSeconds ushr 8).toByte(), epochSeconds.toByte()) + AimaCrypto.random(28)
        keys = null; counter = 0
        val iv = AimaCrypto.random(16)
        val encrypted = AimaCrypto.aes(phoneRandom + AimaCrypto.sha256(phoneRandom), credentials.bluetoothKey.toByteArray().copyOf(16), iv, true)
        val param = byteArrayOf(16) + iv + encrypted
        return handshakeFrame(1, byteArrayOf(1, 0, 1) + credentials.userId.toByteArray() + be16(1) + be16(1) + be16(param.size) + param)
    }

    fun answerChallenge(packet: ByteArray): ByteArray {
        require(phoneRandom.size == 32) { "Handshake has not started" }
        require(packet.size >= 24 && packet.u16(7) + 9 == packet.size && xorByte(packet) == 0.toByte()) { "Invalid challenge frame" }
        val firstLength = packet.u16(19)
        val ivSize = packet.u8(21)
        require(ivSize == 16 && firstLength > 17 && 21 + firstLength + 4 < packet.size)
        val iv = packet.copyOfRange(22, 38)
        val challenge = AimaCrypto.aes(packet.copyOfRange(38, 21 + firstLength), credentials.bluetoothKey.toByteArray().copyOf(16), iv, false)
        require(challenge.size == 64 && MessageDigest.isEqual(AimaCrypto.sha256(challenge.copyOf(32)), challenge.copyOfRange(32, 64))) { "Invalid vehicle challenge" }
        val bikeRandom = challenge.copyOf(32)
        val keyBytes = credentials.bluetoothKey.toByteArray()
        val master = AimaCrypto.prf(be16(keyBytes.size) + keyBytes, "adb ble master secret", phoneRandom + bikeRandom, 48)
        val material = AimaCrypto.prf(master, "adb ble key expansion", bikeRandom + phoneRandom, 128)
        val k = V1Keys(material.copyOfRange(0,16), material.copyOfRange(16,32), material.copyOfRange(32,48),
            material.copyOfRange(48,64), material.copyOfRange(64,80), material.copyOfRange(80,96))
        val secondOffset = firstLength + 23
        val secondLength = packet.u16(secondOffset)
        require(secondLength >= 48 && secondOffset + 2 + secondLength <= packet.size - 1)
        val encrypted = packet.copyOfRange(secondOffset + 2, secondOffset + 2 + secondLength - 32)
        val mac = packet.copyOfRange(secondOffset + 2 + secondLength - 32, secondOffset + 2 + secondLength)
        require(MessageDigest.isEqual(AimaCrypto.hmac(encrypted, k.bikeMac), mac)) { "Invalid challenge authentication" }
        val proof = AimaCrypto.aes(encrypted, k.bikeWrite, k.bikeIv, false)
        require(proof.size >= 16)
        val response = AimaCrypto.aes(proof.copyOf(16), k.phoneWrite, k.phoneIv, true)
        keys = k
        return handshakeFrame(3, response + AimaCrypto.hmac(response, k.phoneMac))
    }

    fun command(serial: Int, command: Int, enabled: Boolean, now: LocalDateTime = LocalDateTime.now()): ByteArray {
        require(command in listOf(1,2,3,4,16))
        return application(0x85, timestamp(now) + be16(serial) + byteArrayOf(command.toByte(), if(enabled) 1 else 0))
    }
    fun query(serial: Int, now: LocalDateTime = LocalDateTime.now()): ByteArray =
        application(0x86, timestamp(now) + be16(serial) + byteArrayOf(0x81.toByte()))

    private fun application(operation: Int, payload: ByteArray): ByteArray {
        val k = checkNotNull(keys) { "Vehicle session is not authenticated" }
        check(counter < Int.MAX_VALUE) { "Vehicle session must be renewed" }
        val iv = byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte()) + AimaCrypto.random(12)
        counter++
        val plain = byteArrayOf(0x40,0x40,operation.toByte(),0xFE.toByte()) + be16(payload.size) + payload
        val encrypted = AimaCrypto.aes(plain, k.phoneWrite, iv, true)
        val body = byteArrayOf(16) + iv + encrypted
        val frame = header(3, operation, body.size + 32) + body
        return frame + AimaCrypto.hmac(frame, k.phoneMac)
    }

    fun decode(packet: ByteArray): ByteArray {
        val k = checkNotNull(keys)
        require(packet.size >= 74 && packet.u16(7) + 9 == packet.size && packet.u8(9) == 16) { "Invalid V1 reply length" }
        val data = packet.copyOfRange(0,packet.size-32)
        require(MessageDigest.isEqual(AimaCrypto.hmac(data,k.bikeMac),packet.copyOfRange(packet.size-32,packet.size))) { "Invalid reply authentication" }
        val result = AimaCrypto.aes(packet.copyOfRange(26,packet.size-32),k.bikeWrite,packet.copyOfRange(10,26),false)
        require(result.size >= 6 && result.u8(0) == 0x40 && result.u8(1) == 0x40 && result.u16(4) + 6 == result.size) { "Invalid application length" }
        return result
    }
}

/** Reassembles fragmented indications; V2 authenticates a candidate before accepting its boundary. */
internal class AimaFrames(private val protocol: AimaProtocol, private val v2: AimaV2Codec) {
    private var pending = byteArrayOf()
    fun append(fragment: ByteArray): List<ByteArray> {
        require(fragment.isNotEmpty() && pending.size + fragment.size <= 8192) { "Invalid indication length" }
        pending += fragment
        val frames = mutableListOf<ByteArray>()
        while (pending.isNotEmpty()) {
            val size = if (protocol == AimaProtocol.V1) {
                if (pending.size < 9) break
                require(pending.u8(0) == 0x25 && pending.u8(1) == 0x25)
                val length = 9 + pending.u16(7)
                require(length in 10..4096)
                if (pending.size < length) break
                length
            } else {
                if (pending.size < 50) break
                require(pending.u8(0) == 0x26 && pending.u8(1) == 0x26)
                (50..minOf(pending.size,4098) step 16).firstOrNull { length ->
                    runCatching { v2.decode(pending.copyOf(length)) }.isSuccess
                } ?: break
            }
            frames += pending.copyOf(size)
            pending = pending.copyOfRange(size,pending.size)
        }
        return frames
    }
}

/** Performs owner authentication and reports a command only after a fresh vehicle state query. */
class AimaVehicleDriver(private val credentials: VehicleCredentials, private val transport: VehicleTransport,
    private val timeoutMs: Long = 8000) : ConfigurableVehicleDriver {
    init { require(credentials.protocol in listOf(VehicleProtocol.V1,VehicleProtocol.V2,VehicleProtocol.V3_BIND)) }
    init { require(credentials.protocol in listOf(AimaProtocol.V1,AimaProtocol.V2,AimaProtocol.V3_BIND)) }
    private val v2 = AimaV2Codec()
    private val v1 = AimaV1Codec(credentials)
    private var frames = AimaFrames(credentials.protocol,v2)
    private val inbox = ArrayDeque<ByteArray>()
    private var serial = 0
    override val supportsUnlock = true
    override var isAuthorized = false; private set
    override var isLocked: Boolean? = null; private set
    override var isPowered: Boolean? = null; private set
    private fun nextSerial(): Int { serial = if(serial >= 32767) 1 else serial+1; return serial }

    @Synchronized override fun authenticate() {
        isAuthorized = false; isLocked = null; isPowered = null; serial = 0
        frames = AimaFrames(credentials.protocol,v2); inbox.clear()
        try {
            transport.connect()
            if(credentials.protocol == AimaProtocol.V1) {
                transport.write(v1.hello())
                transport.write(v1.answerChallenge(receive { it.size > 9 && it.u8(4) == 1 }))
            } else {
                transport.write(v2.handshake(credentials,1,credentials.protocol == AimaProtocol.V3_BIND))
                val operation = if(credentials.protocol == AimaProtocol.V3_BIND) 1 else 2
                val reply = v2.decode(receive { frame -> v2.decode(frame).let { it.size >= 2 && it.u8(0) == operation } })
                require(reply.u8(1) == 1) { "Vehicle rejected owner credentials" }
            }
            queryState()
            isAuthorized = true
        } catch(error: Exception) { close(); throw error }
    }

    @Synchronized override fun queryState() {
        val requestSerial = nextSerial()
        discardResponses()
        transport.write(if(credentials.protocol == AimaProtocol.V1) v1.query(requestSerial) else v2.query(requestSerial))
        val reply = decode(receive { frame -> isApplication(frame) && decode(frame).let { it.size >= 20 && it.u16(12) == requestSerial && it.u8(2) == if(credentials.protocol == AimaProtocol.V1) 0x86 else 3 } })
        require(reply.u8(3) == 1) { "Vehicle state query failed" }
        if(credentials.protocol == AimaProtocol.V1) {
            require(reply.size >= 23)
            val count = reply.u8(22)
            require(count <= 32 && count*2 <= reply.size-23)
            val values = (reply.size-count*2 until reply.size step 2).associate { reply.u8(it) to reply.u8(it+1) }
            isLocked = values[1]?.takeIf { it in 0..1 }?.let { it == 1 }
            isPowered = values[2]?.takeIf { it in 0..1 }?.let { it == 1 }
        } else {
            require(reply.size >= 25)
            isLocked = reply.u8(22).takeIf { it in 0..1 }?.let { it == 1 }
            isPowered = reply.u8(23).takeIf { it in 0..1 }?.let { it == 1 }
        }
        require(isLocked != null) { "Vehicle returned an unknown lock state" }
    }

    @Synchronized override fun unlock(): VehicleDriver.Result = control(2,false)
    @Synchronized override fun lock(): VehicleDriver.Result = control(2,true)
    @Synchronized override fun power(enabled: Boolean): VehicleDriver.Result = control(3,enabled)
    @Synchronized override fun find(): VehicleDriver.Result = control(1,true)

    @Synchronized override fun setFeature(feature: VehicleFeature, value: Int): FeatureValue {
        require(feature.supports(credentials.protocol) && value in feature.values)
        check(isAuthorized) { "Vehicle authentication is required" }
        when(feature) {
            VehicleFeature.SEAT_LOCK, VehicleFeature.BOOT_LOCK -> {
                require(value == 1)
                check(control(if(feature == VehicleFeature.SEAT_LOCK) 4 else 16,true) == VehicleDriver.Result.CONFIRMED) { "Vehicle did not confirm lock release" }
            }
            VehicleFeature.NATIVE_SENSING -> {
                val requestSerial = nextSerial()
                discardResponses()
                transport.write(v2.sensing(requestSerial,5,value == 1))
                val reply = decode(receive { frame -> isApplication(frame) && decode(frame).let {
                    it.size >= 22 && it.u16(12) == requestSerial && it.u8(2) == 4 && it.u8(20) == 5
                } })
                require(reply.u8(3) == 1 && reply.u8(21) == value) { "Vehicle did not confirm sensing setting" }
            }
            VehicleFeature.AUTO_POWER_OFF -> {
                val requestSerial = nextSerial()
                discardResponses()
                transport.write(v2.setting(requestSerial,1,value))
                val reply = decode(receive { frame -> isApplication(frame) && decode(frame).let {
                    it.size >= 21 && it.u16(12) == requestSerial && it.u8(2) == 2 && it.u8(20) == 1
                } })
                require(reply.u8(3) == 1) { "Vehicle did not confirm power-off timer" }
            }
            else -> throw UnsupportedOperationException("Feature is unavailable on this protocol")
        }
        return FeatureValue(value,readBack=false)
    }

    override fun readFeature(feature: VehicleFeature): FeatureValue =
        throw UnsupportedOperationException("This protocol has no individual feature query")

    private fun control(command: Int, enabled: Boolean): VehicleDriver.Result {
        if(!isAuthorized) return VehicleDriver.Result.NOT_AUTHORIZED
        return try {
            val requestSerial = nextSerial()
            discardResponses()
            transport.write(if(credentials.protocol == AimaProtocol.V1) v1.command(requestSerial,command,enabled) else v2.command(requestSerial,command,enabled))
            val reply = decode(receive { frame -> isApplication(frame) && decode(frame).let {
                it.size >= (if(credentials.protocol == AimaProtocol.V1) 23 else 22) && it.u16(12) == requestSerial && it.u8(2) == (if(credentials.protocol == AimaProtocol.V1) 0x85 else 1) && it.u8(20) == command
            } })
            val parameterOffset = if(credentials.protocol == AimaProtocol.V1) 22 else 21
            require(reply.u8(3) == 1 && reply.u8(parameterOffset) == if(enabled) 1 else 0) { "Vehicle rejected command" }
            queryState()
            val confirmed = when(command) { 2 -> isLocked == enabled; 3 -> isPowered == enabled; else -> true }
            if(confirmed) VehicleDriver.Result.CONFIRMED else VehicleDriver.Result.FAILED
        } catch (_: Exception) { close(); VehicleDriver.Result.FAILED }
    }

    private fun decode(packet: ByteArray) = if(credentials.protocol == AimaProtocol.V1) v1.decode(packet) else v2.decode(packet)
    private fun isApplication(packet: ByteArray) = if(credentials.protocol == AimaProtocol.V1) packet.size >= 9 && packet.u8(4) == 3
        else v2.decode(packet).let { it.size >= 2 && it.u16(0) == 0x4040 }
    private fun discardResponses() { inbox.clear(); frames = AimaFrames(credentials.protocol,v2); transport.discardResponses() }
    private fun receive(accept: (ByteArray) -> Boolean): ByteArray {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while(true) {
            while(inbox.isNotEmpty()) {
                val frame = inbox.removeFirst()
                if(accept(frame)) return frame
            }
            val remaining = (end-System.nanoTime())/1_000_000
            check(remaining > 0) { "Vehicle reply timed out" }
            inbox.addAll(frames.append(transport.read(remaining)))
        }
    }
    @Synchronized override fun close() {
        isAuthorized = false; isLocked = null; isPowered = null; inbox.clear()
        transport.close()
    }
}
