package org.openride.core

import java.time.LocalDateTime

data class YadeaTtpState(val locked: Boolean?, val powered: Boolean?)

/** Token authentication and 5944/3E command framing used by the Yadea bicycle SDK. */
class YadeaTtpCodec {
    fun authentication(token: ByteArray, now: LocalDateTime = LocalDateTime.now()): ByteArray {
        require(token.size == 16 && now.year in 2000..2099)
        fun bcd(value: Int) = ((value/10 shl 4) or (value%10)).toByte()
        val data = token + byteArrayOf(bcd(now.year-2000),bcd(now.monthValue),bcd(now.dayOfMonth),
            bcd(now.hour),bcd(now.minute),bcd(now.second),0x7F,0x10) + ByteArray(7) { 0xFF.toByte() }
        return data + byteArrayOf(data.fold(0) { value, byte -> value xor (byte.toInt() and 255) }.toByte())
    }

    fun command(command: Int, bindingType: Int = 1): ByteArray {
        require(command in listOf(1,2,3,4,5,6,9,13) && bindingType in 0..7)
        val body = ByteArray(30) { 0xFF.toByte() }
        byteArrayOf(1,0,8,8).copyInto(body)
        body[4] = (((if(command == 13) 1 else 3) shl 6) or (bindingType shl 3)).toByte()
        if(command == 5) body[6] = 0xFD.toByte()
        else if(command != 13) body[7] = when(command) { 1 -> 2; 2 -> 3; 3 -> 0; 4 -> 1; 6 -> 4; else -> 7 }.toByte()
        val checked = byteArrayOf(0x3E,body.size.toByte()) + body
        return byteArrayOf(0x59,0x44) + checked + byteArrayOf(checked.sumOf { it.toInt() and 255 }.toByte(),0x4B,0x4A)
    }

    fun decodeState(frame: ByteArray): YadeaTtpState {
        require(frame.size >= 12 && frame.u16(0) == 0x5944 && frame.u8(3)+7 == frame.size) { "Invalid Yadea state length" }
        require(frame.u16(frame.size-2) == 0x4B4A) { "Invalid Yadea state trailer" }
        val end = frame.size-3
        require(frame.copyOfRange(2,end).sumOf { it.toInt() and 255 } and 255 == frame.u8(end)) { "Invalid Yadea state checksum" }
        val locked = if(end > 77) when(frame.u8(77) and 3) { 0 -> false; 1 -> true; else -> null } else null
        val powered = if(end > 78) when(frame.u8(78) and 31) { in 0..7 -> true; in 8..16 -> false; else -> null } else null
        return YadeaTtpState(locked,powered)
    }
}

internal class YadeaTtpFrames {
    private var pending = byteArrayOf()
    fun append(fragment: ByteArray): List<ByteArray> {
        require(fragment.isNotEmpty() && pending.size+fragment.size <= 4096)
        pending += fragment
        val result = mutableListOf<ByteArray>()
        while(pending.size >= 4) {
            require(pending.u16(0) == 0x5944) { "Unexpected Yadea notification" }
            val size = pending.u8(3)+7
            if(pending.size < size) break
            result += pending.copyOf(size)
            pending = pending.copyOfRange(size,pending.size)
        }
        return result
    }
}

class YadeaTtpVehicleDriver(private val credentials: VehicleCredentials, private val transport: VehicleTransport,
    private val timeoutMs: Long = 8000, private val clock: () -> LocalDateTime = LocalDateTime::now) : ConfigurableVehicleDriver {
    private val codec = YadeaTtpCodec()
    init { require(credentials.protocol == VehicleProtocol.YADEA_TTP) }
    override val supportsUnlock = true
    override var isAuthorized = false; private set
    override var isLocked: Boolean? = null; private set
    override var isPowered: Boolean? = null; private set

    @Synchronized override fun authenticate() {
        isAuthorized = false; isLocked = null; isPowered = null
        try {
            transport.connect()
            transport.selectChannel(0)
            val challenge = transport.readValue()
            require(challenge.size > 10 && challenge.u8(9) < 255 && challenge.u8(10) < 255 &&
                !(challenge.size == 14 && challenge.u8(9) == 0x41 && challenge.u8(10) == 5)) { "This Yadea module does not use TTP authentication" }
            transport.discardResponses()
            transport.write(codec.authentication(AimaCrypto.fromHex(credentials.bluetoothKey),clock()))
            var response = byteArrayOf()
            val deadline = System.nanoTime()+timeoutMs*1_000_000
            while(response.size < 5) {
                val remaining = (deadline-System.nanoTime())/1_000_000
                check(remaining > 0) { "Yadea authentication timed out" }
                response += transport.read(remaining)
                require(response.size <= 64)
            }
            require(response.u16(0) == 0x5A96 && response.u8(4) == 0) { "Yadea rejected the owner token" }
            isAuthorized = true
            try { queryState() }
            catch(error: Exception) {
                if(error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            }
        } catch(error: Exception) { close(); throw error }
    }

    @Synchronized override fun queryState() = refreshState(timeoutMs)

    private fun refreshState(waitMs: Long) {
        check(isAuthorized) { "Vehicle authentication is required" }
        transport.selectChannel(1)
        transport.discardResponses()
        val frames = YadeaTtpFrames()
        transport.write(codec.command(13,credentials.bindingType))
        val deadline = System.nanoTime()+waitMs*1_000_000
        while(true) {
            val remaining = (deadline-System.nanoTime())/1_000_000
            check(remaining > 0) { "Yadea status query timed out" }
            for(frame in frames.append(transport.read(remaining))) {
                val state = codec.decodeState(frame)
                isLocked = state.locked; isPowered = state.powered
                return
            }
        }
    }

    @Synchronized override fun unlock() = control(4)
    @Synchronized override fun lock() = control(3)
    @Synchronized override fun power(enabled: Boolean) = control(if(enabled) 1 else 2)
    @Synchronized override fun find() = control(5)

    private fun control(command: Int): VehicleDriver.Result {
        if(!isAuthorized) return VehicleDriver.Result.NOT_AUTHORIZED
        var written=false
        return try {
            val deadline = System.nanoTime()+timeoutMs*1_000_000
            transport.selectChannel(1)
            transport.write(codec.command(command,credentials.bindingType))
            written=true
            if(command == 5) return VehicleDriver.Result.SENT
            if(command in 1..2) isPowered=null
            if(command in 3..4) isLocked=null
            repeat(3) { attempt ->
                val remaining = (deadline-System.nanoTime())/1_000_000
                check(remaining > 0) { "Yadea control confirmation timed out" }
                refreshState(remaining)
                val confirmed = when(command) { 1 -> isPowered == true; 2 -> isPowered == false; 3 -> isLocked == true; 4 -> isLocked == false; else -> true }
                if(confirmed) return VehicleDriver.Result.CONFIRMED
                if(attempt < 2) Thread.sleep(minOf(150L,((deadline-System.nanoTime())/1_000_000).coerceAtLeast(0)))
            }
            VehicleDriver.Result.SENT
        } catch(error: Exception) {
            if(error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            if(written) VehicleDriver.Result.SENT else { close(); VehicleDriver.Result.FAILED }
        }
    }

    @Synchronized override fun setFeature(feature: VehicleFeature, value: Int): FeatureValue {
        require(feature == VehicleFeature.SEAT_LOCK && value == 1)
        check(isAuthorized)
        check(control(9) == VehicleDriver.Result.CONFIRMED) { "Unable to send the Yadea seat command" }
        return FeatureValue(1,false)
    }
    override fun readFeature(feature: VehicleFeature): FeatureValue = throw UnsupportedOperationException("This Yadea feature has no individual query")

    @Synchronized internal fun sendSetting(action: YadeaSettingAction) {
        check(isAuthorized) { "Vehicle authentication is required" }
        val frame = YadeaSettingsCodec.frame(action,credentials.bindingType)
        transport.selectChannel(1)
        transport.discardResponses()
        transport.write(frame)
    }

    @Synchronized override fun close() {
        isAuthorized = false; isLocked = null; isPowered = null
        transport.close()
    }
}
