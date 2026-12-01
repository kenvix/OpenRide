package org.openride.core

import java.time.LocalDateTime

internal fun authenticateYadeaToken(credentials: VehicleCredentials, transport: VehicleTransport, timeoutMs: Long,
    clock: () -> LocalDateTime) {
    transport.selectChannel(0)
    val challenge = transport.readValue()
    require(challenge.size > 10 && challenge.u8(9) < 255 && challenge.u8(10) < 255 &&
        !(challenge.size == 14 && challenge.u8(9) == 65 && challenge.u8(10) == 5)) { "This Yadea module does not use token authentication" }
    transport.discardResponses()
    transport.write(YadeaTtpCodec().authentication(AimaCrypto.fromHex(credentials.bluetoothKey),clock()))
    var response = byteArrayOf()
    val deadline = System.nanoTime()+timeoutMs*1_000_000
    while(response.size < 5) {
        val remaining = (deadline-System.nanoTime())/1_000_000
        check(remaining > 0) { "Yadea authentication timed out" }
        response += transport.read(remaining)
        require(response.size <= 64)
    }
    require(response.u16(0) == 0x5A96 && response.u8(4) == 0) { "Yadea rejected the owner token" }
}

class YadeaClassicVehicleDriver(private val credentials: VehicleCredentials, private val transport: VehicleTransport,
    private val address: String, private val timeoutMs: Long = 8000,
    private val clock: () -> LocalDateTime = LocalDateTime::now) : ConfigurableVehicleDriver {
    init { require(credentials.protocol == VehicleProtocol.YADEA_CLASSIC) }
    private val codec = YadeaClassicCodec()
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
            require(challenge.size >= 3 && (challenge.size <= 10 ||
                (challenge.size == 14 && challenge.u8(9) == 65 && challenge.u8(10) == 5) ||
                challenge.u8(9) == 255 || challenge.u8(10) == 255)) { "This Yadea module does not use Classic authentication" }
            transport.discardResponses()
            transport.write(codec.authentication(address,challenge,clock()))
            var response = byteArrayOf()
            val deadline = System.nanoTime()+timeoutMs*1_000_000
            while(response.size < 3) {
                val remaining = (deadline-System.nanoTime())/1_000_000
                check(remaining > 0) { "Classic authentication timed out" }
                response += transport.read(remaining)
                require(response.size <= 3) { "Invalid Classic authentication reply" }
            }
            require(response.contentEquals(byteArrayOf(0x5A,0x96.toByte(),0))) { "Vehicle rejected Classic authentication" }
            isAuthorized = true
            try { queryState() }
            catch(error: Exception) {
                if(error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            }
        } catch(error: Exception) { close(); throw error }
    }

    @Synchronized override fun queryState() {
        check(isAuthorized)
        transport.selectChannel(1)
        val deadline = System.nanoTime()+timeoutMs*1_000_000
        while(true) {
            val remaining = (deadline-System.nanoTime())/1_000_000
            check(remaining > 0) { "Classic state notification timed out" }
            val state = codec.state(transport.read(remaining)) ?: continue
            if(state.locked == null || state.powered == null) continue
            isLocked = state.locked; isPowered = state.powered
            return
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
            transport.selectChannel(1)
            transport.discardResponses()
            transport.write(codec.command(command))
            written=true
            if(command in 1..2) isPowered=null
            if(command in 3..4) isLocked=null
            if(command in listOf(1,2,3,4)) {
                repeat(3) {
                    queryState()
                    if(when(command) { 1 -> isPowered == true; 2 -> isPowered == false; 3 -> isLocked == true; else -> isLocked == false })
                        return VehicleDriver.Result.CONFIRMED
                }
                VehicleDriver.Result.SENT
            } else if(command == 5) VehicleDriver.Result.SENT else VehicleDriver.Result.CONFIRMED
        } catch(error: Exception) {
            if(error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            if(written) VehicleDriver.Result.SENT else { close(); VehicleDriver.Result.FAILED }
        }
    }

    @Synchronized override fun setFeature(feature: VehicleFeature, value: Int): FeatureValue {
        require(feature == VehicleFeature.SEAT_LOCK && value == 1)
        check(control(9) == VehicleDriver.Result.CONFIRMED) { "Unable to send the Classic seat command" }
        return FeatureValue(value,false)
    }
    override fun readFeature(feature: VehicleFeature): FeatureValue = throw UnsupportedOperationException("Classic settings have no individual query")
    @Synchronized fun setting(action: YadeaSettingAction) {
        check(isAuthorized) { "Vehicle authentication is required" }
        val payload = when(action) {
            is YadeaSettingAction.ClassicColor -> {
                require(action.red in 0..255 && action.green in 0..255 && action.blue in 0..255)
                val red = if(action.red == 255 && action.green < 100 && action.blue < 100) action.green+70 else action.red
                bytes(39,2,red,action.green,action.blue)
            }
            YadeaSettingAction.ClassicDiagnosis -> codec.command(6)
            YadeaSettingAction.ClassicTripReset -> codec.command(49)
            else -> error("This setting is unavailable on Classic")
        }
        transport.selectChannel(1)
        transport.discardResponses()
        transport.write(payload)
    }
    @Synchronized override fun close() { isAuthorized=false; isLocked=null; isPowered=null; transport.close() }
}

class YadeaScooterVehicleDriver(private val credentials: VehicleCredentials, private val transport: VehicleTransport,
    private val timeoutMs: Long = 8000, private val clock: () -> LocalDateTime = LocalDateTime::now) : ConfigurableVehicleDriver {
    init { require(credentials.protocol in listOf(VehicleProtocol.YADEA_SCOOTER,VehicleProtocol.YADEA_SCOOTER_TTP)) }
    private val codec = YadeaScooterCodec()
    private val positionXor get() = credentials.protocol == VehicleProtocol.YADEA_SCOOTER
    private val channel get() = if(positionXor) 0 else 1
    private var frames = YadeaScooterFrames()
    private val inbox = ArrayDeque<ByteArray>()
    private var state: YadeaScooterState? = null
    override val supportsUnlock = true
    override var isAuthorized = false; private set
    override val isLocked: Boolean? get() = state?.locked
    override val isPowered: Boolean? get() = state?.powered

    @Synchronized override fun authenticate() {
        isAuthorized = false; state = null
        try {
            transport.connect()
            if(!positionXor) authenticateYadeaToken(credentials,transport,timeoutMs,clock)
            transport.selectChannel(channel)
            discard()
            transport.write(codec.command(10,positionXor))
            isAuthorized = true
            queryState()
        } catch(error: Exception) { close(); throw error }
    }
    private fun discard() { frames=YadeaScooterFrames(); inbox.clear(); transport.discardResponses() }
    private fun receive(accept: (ByteArray) -> Boolean): ByteArray {
        val deadline = System.nanoTime()+timeoutMs*1_000_000
        while(true) {
            while(inbox.isNotEmpty()) {
                val frame = codec.validate(inbox.removeFirst())
                codec.state(frame)?.let { state=it }
                if(accept(frame)) return frame
            }
            val remaining = (deadline-System.nanoTime())/1_000_000
            check(remaining > 0) { "Scooter notification timed out" }
            inbox.addAll(frames.append(transport.read(remaining)))
        }
    }
    @Synchronized override fun queryState() {
        check(isAuthorized)
        transport.selectChannel(channel)
        receive { it.u8(2) == 1 && it.u8(4) == 10 }
    }
    @Synchronized override fun unlock() = control(2,false)
    @Synchronized override fun lock() = control(1,true)
    override fun power(enabled: Boolean) = VehicleDriver.Result.UNAVAILABLE
    override fun find() = VehicleDriver.Result.UNAVAILABLE
    private fun control(command: Int, locked: Boolean): VehicleDriver.Result {
        if(!isAuthorized) return VehicleDriver.Result.NOT_AUTHORIZED
        var written=false
        return try {
            transport.selectChannel(channel)
            discard()
            transport.write(codec.command(command,positionXor))
            written=true
            state=null
            repeat(3) { queryState(); if(isLocked == locked) return VehicleDriver.Result.CONFIRMED }
            VehicleDriver.Result.SENT
        } catch(error: Exception) {
            if(error is InterruptedException || error is java.util.concurrent.CancellationException) throw error
            if(written) VehicleDriver.Result.SENT else { close(); VehicleDriver.Result.FAILED }
        }
    }

    @Synchronized override fun readFeature(feature: VehicleFeature): FeatureValue {
        check(isAuthorized && feature.canRead(credentials.protocol))
        if(feature == VehicleFeature.ENERGY_RECOVERY) {
            transport.selectChannel(channel); discard()
            transport.write(codec.command(18,positionXor))
            val reply = receive { it.u8(2) == 26 && it.u8(4) == 1 }
            require(reply.u8(5) in 1..3) { "Unknown scooter recovery level" }
            return FeatureValue(reply.u8(5),true)
        }
        queryState()
        val current = checkNotNull(state)
        return FeatureValue(when(feature) {
            VehicleFeature.SCOOTER_GEAR -> current.gear.also { require(it in 1..3) }
            VehicleFeature.SCOOTER_DISTANCE_UNIT -> if(current.miles) 1 else 0
            VehicleFeature.SCOOTER_HEADLIGHT -> if(current.headlight) 1 else 0
            VehicleFeature.CRUISE_CONTROL -> if(current.cruise) 1 else 0
            else -> throw UnsupportedOperationException("Scooter setting has no individual query")
        },true)
    }

    @Synchronized override fun setFeature(feature: VehicleFeature, value: Int): FeatureValue {
        check(isAuthorized)
        require(feature.supports(credentials.protocol) && value in feature.choices(credentials.protocol))
        val command = when(feature) {
            VehicleFeature.SCOOTER_GEAR -> value+2
            VehicleFeature.SCOOTER_DISTANCE_UNIT -> value+6
            VehicleFeature.SCOOTER_HEADLIGHT -> if(value == 1) 8 else 9
            VehicleFeature.CRUISE_CONTROL -> if(value == 1) 19 else 20
            VehicleFeature.ENERGY_RECOVERY -> value+14
            VehicleFeature.TRACTION_CONTROL -> if(value == 1) 36 else 37
            VehicleFeature.FACTORY_RESET -> { require(value == 1); 38 }
            else -> throw UnsupportedOperationException("Unsupported scooter setting")
        }
        transport.selectChannel(channel); discard()
        transport.write(codec.command(command,positionXor))
        if(feature.canRead(credentials.protocol)) {
            val actual = readFeature(feature)
            check(actual.value == value) { "Scooter did not confirm this setting" }
            return actual
        }
        return FeatureValue(value,false)
    }
    @Synchronized override fun close() { isAuthorized=false; state=null; inbox.clear(); transport.close() }
}
