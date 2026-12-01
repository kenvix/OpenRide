package org.openride.core

import java.security.MessageDigest
import java.util.concurrent.TimeoutException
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
    private val timeoutMs: Long = 4000) : ConfigurableVehicleDriver {
    init { require(credentials.protocol in listOf(VehicleProtocol.STANDARD,VehicleProtocol.STANDARD_2_1)) }
    private val codec = AimaStandardCodec()
    internal val matrixTimeoutMs: Long get() = (timeoutMs*2).coerceIn(1,60000)
    private var sessionKey: ByteArray? = null
    private var ownerKey: ByteArray? = credentials.k1?.let(AimaCrypto::fromHex)
    override val supportsUnlock = true
    override var isAuthorized = false; private set
    override var isLocked: Boolean? = null; private set
    override var isPowered: Boolean? = null; private set
    var powerOnAlreadyPowered: Boolean = false; private set

    @Synchronized fun prepareInitialOwner(productKey: String? = null, deviceName: String? = null, deviceSecret: String? = null,
        verifyPhysicalOwner: Boolean = true, onStage: (Int) -> Unit = {}) {
        check(allowEnrollment) { "Owner enrollment is disabled" }
        if(ownerKey != null) return
        transport.connect()
        if(productKey != null || deviceName != null || deviceSecret != null) {
            val product=requireNotNull(productKey).toByteArray(Charsets.UTF_8)
            val name=requireNotNull(deviceName).toByteArray(Charsets.UTF_8)
            val secret=AimaCrypto.fromHex(requireNotNull(deviceSecret))
            require(product.size in 1..255 && name.size in 1..255 && secret.size in 1..255)
            onStage(0)
            val payload=byteArrayOf(product.size.toByte())+product+byteArrayOf(name.size.toByte())+name+byteArrayOf(secret.size.toByte())+secret
            val reply=exchange(4,13,payload,null,10000).data
            require(reply.isNotEmpty() && reply.u8(0) == 0) { "Vehicle did not accept the IoT configuration" }
        }
        if(verifyPhysicalOwner) {
            onStage(1)
            val modern=credentials.protocol == VehicleProtocol.STANDARD_2_1
            val reply=exchange(0,if(modern) 22 else 6,if(modern) byteArrayOf(0) else byteArrayOf(),null,20000).data
            require(reply.isNotEmpty() && reply.u8(0) == 0) { "Vehicle did not confirm physical owner verification" }
        }
        onStage(2)
    }

    @Synchronized override fun authenticate() {
        isAuthorized = false; isLocked = null; isPowered = null; sessionKey = null
        powerOnAlreadyPowered=false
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
                transport.write(codec.encode(5,random+AimaCrypto.sha256(random+checkNotNull(ownerKey))))
                Thread.sleep(200)
                val reply = exchange(0,3,byteArrayOf(0),ownerKey)
                require(reply.data.size >= 16) { "Invalid authentication challenge" }
                sessionKey = AimaCrypto.sha256(checkNotNull(ownerKey) + reply.data.copyOf(16)).copyOf(16)
            }
            isAuthorized = true
            try { queryState() }
            catch(error: Exception) {
                if(error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            }
        } catch(error: Exception) { close(); throw error }
    }

    private fun enroll() {
        val factory = AimaCrypto.fromHex(checkNotNull(credentials.k0))
        val phoneRandom = AimaCrypto.random(16)
        val response = exchange(0,1,phoneRandom+AimaCrypto.sha256(phoneRandom+factory),null)
        require(response.data.size >= 48) { "Vehicle rejected binding" }
        val bikeRandom = response.data.copyOf(16)
        val proof = response.data.copyOfRange(16,48)
        require(MessageDigest.isEqual(AimaCrypto.sha256(bikeRandom+factory),proof)) { "Vehicle rejected the factory key" }
        val establishedKey = AimaCrypto.sha256(phoneRandom+bikeRandom+factory).copyOf(16)
        val confirmed = exchange(0,2,byteArrayOf(0),establishedKey)
        require(confirmed.data.size >= 16) { "Vehicle did not confirm binding" }
        ownerKey = establishedKey
        sessionKey = AimaCrypto.sha256(checkNotNull(ownerKey)+confirmed.data.copyOf(16)).copyOf(16)
        onKeyEstablished(VehicleCredentials(credentials.protocol,k0=credentials.k0,k1=AimaCrypto.hex(checkNotNull(ownerKey))))
    }

    @Synchronized override fun queryState() {
        val key = checkNotNull(sessionKey) { "Vehicle authentication is required" }
        isLocked=null; isPowered=null
        var failure: Exception? = null
        fun readPart(read: () -> Unit) {
            try { read() }
            catch(error: Exception) {
                if(error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
                if(failure == null) failure=error
            }
        }
        readPart {
            val guard = exchange(2,8,byteArrayOf(),key).data
            require(guard.isNotEmpty() && guard.u8(0) in 0..3) { "Unknown vehicle guard state" }
            isLocked = guard.u8(0) != 0
        }
        readPart {
            val power = exchange(2,2,byteArrayOf(),key).data
            require(power.isNotEmpty()) { "Empty vehicle power state" }
            isPowered = power.u8(0) > 0
        }
        if(isPowered == true) isLocked=false
        failure?.let { throw it }
    }

    @Synchronized override fun unlock() = control(1,0)
    @Synchronized override fun lock() = control(1,1)
    @Synchronized override fun power(enabled: Boolean): VehicleDriver.Result {
        powerOnAlreadyPowered=false
        return control(2,if(enabled) 1 else 0)
    }
    @Synchronized override fun find() = control(4,1)

    @Synchronized override fun setFeature(feature: VehicleFeature, value: Int): FeatureValue {
        var payload = feature.standardPayload(value)
        check(isAuthorized) { "Vehicle authentication is required" }
        if(feature == VehicleFeature.BATTERY_CAPACITY) {
            val current=exchange(2,50,byteArrayOf(),checkNotNull(sessionKey)).data
            require(current.size >= 2 && current.u8(0) != 255) { "Unable to read the battery voltage setting" }
            payload=bytes(current.u8(0),value)
        }
        val reply = exchange(1,feature.standardCommand,payload,checkNotNull(sessionKey)).data
        require(reply.isNotEmpty()) { "Empty vehicle setting reply" }
        if(reply.u8(0) != 0) throw VehicleCommandRejected(reply.u8(0))
        if(feature == VehicleFeature.BATTERY_CAPACITY) {
            val deadline=System.nanoTime()+timeoutMs*1_000_000
            do {
                val confirmed=readFeature(feature)
                if(confirmed.value == value) return confirmed
                Thread.sleep(250)
            } while(System.nanoTime() < deadline)
            error("Vehicle did not confirm the battery capacity")
        }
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
        } else if(feature == VehicleFeature.BATTERY_CAPACITY) {
            require(data.size >= 2) { "Incomplete battery capacity reply" }
            data.u8(1)
        } else data.u8(0)
        require(value in feature.values) { "Unknown vehicle setting value" }
        return FeatureValue(value,readBack=true)
    }

    private fun control(command: Int, value: Int): VehicleDriver.Result {
        if(!isAuthorized) return VehicleDriver.Result.NOT_AUTHORIZED
        var written=false
        val deadline=System.nanoTime()+timeoutMs*1_000_000
        val attemptTimeout=(timeoutMs/3).coerceAtLeast(1)
        return try {
            val payload = if(command == 4) byteArrayOf(1,3) else byteArrayOf(value.toByte())
            val reply=try {
                exchange(1,command,payload,checkNotNull(sessionKey),attemptTimeout,onWritten={ written=true })
            } catch(_: TimeoutException) { null }
            if(reply != null) {
                require(reply.data.isNotEmpty()) { "Empty vehicle command reply" }
                if(command == 2 && value == 1 && reply.data.u8(0) in 0..1) {
                    powerOnAlreadyPowered=reply.data.u8(0) == 1
                    isPowered=true
                    isLocked=false
                    return VehicleDriver.Result.CONFIRMED
                }
                if(reply.data.u8(0) != 0) throw VehicleCommandRejected(reply.data.u8(0))
            }
            if(command == 4) return if(reply != null) VehicleDriver.Result.CONFIRMED else VehicleDriver.Result.SENT
            if(command == 1) { isLocked=null; isPowered=null } else isPowered=null
            repeat(3) { attempt ->
                val remaining=(deadline-System.nanoTime())/1_000_000
                if(remaining <= 0) return@repeat
                try {
                    val data=exchange(2,if(command == 1) 8 else 2,byteArrayOf(),checkNotNull(sessionKey),minOf(remaining,attemptTimeout)).data
                    require(data.isNotEmpty() && (command != 1 || data.u8(0) in 0..3)) { "Unknown vehicle state" }
                    if(command == 1) isLocked=data.u8(0) != 0 else {
                        isPowered=data.u8(0) > 0
                        if(isPowered == true) isLocked=false
                    }
                    if(if(command == 1) isLocked == (value != 0) else isPowered == (value != 0)) return VehicleDriver.Result.CONFIRMED
                } catch(_: TimeoutException) { }
                val pause=minOf(500L,(timeoutMs/4).coerceAtLeast(1),((deadline-System.nanoTime())/1_000_000).coerceAtLeast(0))
                if(attempt < 2 && pause > 0) Thread.sleep(pause)
            }
            VehicleDriver.Result.SENT
        } catch(error: VehicleCommandRejected) { throw error }
        catch(_: IllegalArgumentException) { close(); VehicleDriver.Result.FAILED }
        catch(_: java.security.GeneralSecurityException) { close(); VehicleDriver.Result.FAILED }
        catch(_: Exception) {
            if(written) {
                if(command == 1) { isLocked=null; isPowered=null } else if(command == 2) isPowered=null
                VehicleDriver.Result.SENT
            } else { close(); VehicleDriver.Result.FAILED }
        }
    }

    /** Common control and query commands retain the opcodes defined by their characteristic. */
    @Synchronized fun execute(channel: Int, command: Int, data: ByteArray, responseTimeoutMs: Long = timeoutMs,
        cancelled: () -> Boolean = { false }): StandardReply {
        check(isAuthorized)
        require(channel in 1..2 && command in 1..127)
        require(responseTimeoutMs in 1..60000)
        return exchange(channel,command,data,checkNotNull(sessionKey),responseTimeoutMs,cancelled)
    }

    @Synchronized internal fun queryMatching(command: Int, data: ByteArray, accepts: (ByteArray) -> Boolean): StandardReply {
        check(isAuthorized)
        return exchange(2,command,data,checkNotNull(sessionKey),accepts=accepts)
    }

    @Synchronized fun learnNfc(slot: Int, cancelled: () -> Boolean = { false }): NfcLearningResult {
        check(isAuthorized) { "Vehicle authentication is required" }
        require(slot in 1..3)
        val key = checkNotNull(sessionKey)
        transport.selectChannel(1)
        transport.discardResponses()
        val frames = StandardFrames()
        transport.write(codec.encode(36,byteArrayOf(slot.toByte()),key))
        val deadline = System.nanoTime()+20_000_000_000L
        var stopping = false
        while(true) {
            if(cancelled() && !stopping) {
                transport.write(codec.encode(38,byteArrayOf(),key))
                stopping = true
            }
            val remaining = (deadline-System.nanoTime())/1_000_000
            if(remaining <= 0) {
                val reply = exchange(1,38,byteArrayOf(),key).data
                require(reply.isNotEmpty() && reply.u8(0) == 0) { "Unable to stop NFC learning" }
                return if(stopping) NfcLearningResult.CANCELLED else NfcLearningResult.TIMEOUT
            }
            val fragment = try { transport.read(minOf(remaining,250)) } catch(_: TimeoutException) { continue }
            for(frame in frames.append(fragment)) {
                val response = codec.decode(frame,key)
                if(response.command == 0xA6 && stopping) {
                    require(response.data.isNotEmpty()) { "Empty NFC cancellation reply" }
                    if(response.data.u8(0) != 0) throw VehicleCommandRejected(response.data.u8(0))
                    return NfcLearningResult.CANCELLED
                }
                if(response.command == 0xA4) {
                    val result = AimaSettingsCodec.nfcLearning(response.data)
                    if(result != NfcLearningResult.LOADING) return result
                }
            }
        }
    }

    @Synchronized fun uploadAudio(clip: AimaAudioClip, cancelled: () -> Boolean = { false }, progress: (Int) -> Unit = {}) {
        check(isAuthorized) { "Vehicle authentication is required" }
        transport.selectChannel(3)
        transport.discardResponses()
        val frames=StandardFrames()
        val pending=ArrayDeque<StandardReply>()
        fun checkCancelled() { if(cancelled()) throw AimaAudioCancelled() }
        fun receive(wait: Long): StandardReply? {
            checkCancelled()
            if(pending.isNotEmpty()) return pending.removeFirst()
            val fragment=try { transport.read(wait) } catch(_: TimeoutException) { return null }
            frames.append(fragment).forEach { pending.addLast(codec.decode(it,requireEncryption=false)) }
            return pending.removeFirstOrNull()
        }
        fun send(command: Int, payload: ByteArray) { checkCancelled(); transport.write(codec.encode(command,payload)) }
        fun waitFor(command: Int): StandardReply {
            val deadline=System.nanoTime()+timeoutMs*1_000_000
            while(true) {
                val remaining=(deadline-System.nanoTime())/1_000_000
                check(remaining > 0) { "Audio transfer reply timed out" }
                val reply=receive(minOf(remaining,250)) ?: continue
                if(reply.command == command) return reply
            }
        }
        send(0xDA,clip.targetInfo())
        val ready=waitFor(0xDA).data
        require(ready.isNotEmpty()) { "Empty audio transfer readiness reply" }
        if(ready.u8(0) != 1) throw VehicleCommandRejected(ready.u8(0))
        var index=0
        var retries=0
        progress(0)
        while(true) {
            while(index < clip.packetCount) {
                send(0xDB,clip.packet(index))
                index++
                progress(index*99/clip.packetCount)
                while(true) {
                    val reply=receive(1) ?: break
                    if(reply.command == 0xDB) {
                        require(reply.data.size >= 5) { "Incomplete audio packet retry reply" }
                        val requested=reply.data.le32At(0)
                        require(requested in 0 until index) { "Invalid audio packet retry index" }
                        check(++retries < 5) { "Audio packet retry limit reached" }
                        index=requested
                        break
                    }
                }
            }
            send(0xDC,bytes(1))
            val deadline=System.nanoTime()+timeoutMs*1_000_000
            var retry=false
            while(true) {
                val remaining=(deadline-System.nanoTime())/1_000_000
                check(remaining > 0) { "Audio completion reply timed out" }
                val reply=receive(minOf(remaining,250)) ?: continue
                if(reply.command == 0xDB) {
                    require(reply.data.size >= 5) { "Incomplete audio packet retry reply" }
                    val requested=reply.data.le32At(0)
                    require(requested in 0 until clip.packetCount)
                    check(++retries < 5) { "Audio packet retry limit reached" }
                    index=requested
                    retry=true
                    break
                }
                if(reply.command == 0xDC) {
                    require(reply.data.isNotEmpty()) { "Empty audio completion reply" }
                    if(reply.data.u8(0) == 0x22) throw VehicleCommandRejected(0x22)
                    if(clip.installConfirmation) {
                        send(0xFD,bytes(0))
                        val installDeadline=System.nanoTime()+60_000_000_000L
                        while(true) {
                            check(System.nanoTime() < installDeadline) { "Audio module installation timed out" }
                            val status=receive(250) ?: continue
                            if(status.command != 0xFD) continue
                            require(status.data.isNotEmpty() && status.data.u8(0) in 0..100) { "Invalid audio module installation reply" }
                            if(status.data.u8(0) == 100) break
                        }
                    }
                    progress(100)
                    return
                }
            }
            check(retry)
        }
    }

    private fun exchange(channel: Int, command: Int, data: ByteArray, key: ByteArray?, responseTimeoutMs: Long = timeoutMs,
        cancelled: () -> Boolean = { false }, accepts: (ByteArray) -> Boolean = { true }, onWritten: () -> Unit = {}): StandardReply {
        if(cancelled()) throw AimaPatternCancelled()
        transport.selectChannel(channel)
        transport.discardResponses()
        val frames = StandardFrames()
        transport.write(codec.encode(command,data,key))
        onWritten()
        val deadline = System.nanoTime()+responseTimeoutMs*1_000_000
        while(true) {
            if(cancelled()) throw AimaPatternCancelled()
            val remaining = (deadline-System.nanoTime())/1_000_000
            if(remaining <= 0) throw TimeoutException("Vehicle reply timed out")
            val fragment=try { transport.read(minOf(remaining,250)) } catch(_: TimeoutException) { continue }
            for(frame in frames.append(fragment)) {
                val response = codec.decode(frame,key)
                if(response.command == (command or 0x80) && accepts(response.data)) return response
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
    onKeyEstablished: (VehicleCredentials) -> Unit = {}, vehicleAddress: String? = null): AuthenticatedVehicleDriver = when(credentials.protocol) {
    AimaProtocol.STANDARD, AimaProtocol.STANDARD_2_1 -> AimaStandardVehicleDriver(credentials,transport,allowEnrollment,onKeyEstablished)
    VehicleProtocol.YADEA_TTP -> YadeaTtpVehicleDriver(credentials,transport)
    VehicleProtocol.YADEA_CLASSIC -> YadeaClassicVehicleDriver(credentials,transport,requireNotNull(vehicleAddress) { "Vehicle address is required" })
    VehicleProtocol.YADEA_SCOOTER,VehicleProtocol.YADEA_SCOOTER_TTP -> YadeaScooterVehicleDriver(credentials,transport)
    else -> AimaVehicleDriver(credentials,transport)
}
