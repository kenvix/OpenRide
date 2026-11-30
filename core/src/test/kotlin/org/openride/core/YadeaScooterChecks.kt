package org.openride.core

import java.time.LocalDateTime

private fun scooterHex(value: String): ByteArray = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun scooterBytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

private fun scooterAssertBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Expected ${expected.joinToString("") { "%02X".format(it.toInt() and 255) }}, " +
            "got ${actual.joinToString("") { "%02X".format(it.toInt() and 255) }}"
    }
}

private fun scooterExpectFailure(action: () -> Unit) {
    check(runCatching(action).isFailure) { "Expected operation to fail" }
}

/** Raw arrays copied from the SDK's BleScooterControlCommands constants. */
private val scooterSdkBodies = linkedMapOf(
    1 to scooterBytes(0x5A, 0x23, 2, 2, 2, 1, 1),
    2 to scooterBytes(0x5A, 0x23, 2, 2, 2, 0, 1),
    3 to scooterBytes(0x5A, 0x23, 5, 5, 2, 33, 1),
    4 to scooterBytes(0x5A, 0x23, 5, 5, 2, 34, 1),
    5 to scooterBytes(0x5A, 0x23, 5, 5, 2, 35, 1),
    6 to scooterBytes(0x5A, 0x23, 2, 2, 2, 0, 128),
    7 to scooterBytes(0x5A, 0x23, 2, 2, 2, 128, 128),
    8 to scooterBytes(0x5A, 0x23, 4, 4, 2, 32, 32),
    9 to scooterBytes(0x5A, 0x23, 4, 4, 2, 0, 32),
    10 to scooterBytes(0x5A, 0x23, 2, 2, 2, 64, 64),
    11 to scooterBytes(0x5A, 1, 32, 32, 1, 0),
    12 to scooterBytes(0x5A, 1, 17, 17, 0),
    13 to scooterBytes(0x5A, 1, 29, 29, 1, 1),
    14 to scooterBytes(0x5A, 3, 17, 17, 0),
    15 to scooterBytes(0x5A, 33, 26, 26, 1, 1),
    16 to scooterBytes(0x5A, 33, 26, 26, 1, 2),
    17 to scooterBytes(0x5A, 33, 26, 26, 1, 3),
    18 to scooterBytes(0x5A, 1, 26, 26, 1, 3),
    19 to scooterBytes(0x5A, 35, 2, 2, 2, 4, 4),
    20 to scooterBytes(0x5A, 35, 2, 2, 2, 0, 4),
    21 to scooterBytes(0x5A, 33, 10, 10, 1, 1),
    22 to scooterBytes(0x5A, 1, 29, 29, 1, 2),
    23 to scooterBytes(0x5A, 1, 42, 42, 0),
    24 to scooterBytes(0x5A, 1, 13, 13, 1, 0),
    25 to scooterBytes(0x5A, 1, 12, 12, 1, 0),
    26 to scooterBytes(0x5A, 1, 11, 11, 3, 0, 0, 0),
    31 to scooterBytes(0x5A, 1, 2, 2, 2, 0, 4),
    34 to scooterBytes(0x5A, 1, 9, 9, 0),
    35 to scooterBytes(0x5A, 1, 16, 16, 1, 0),
    36 to scooterBytes(0x5A, 33, 6, 6, 2, 0, 255),
    37 to scooterBytes(0x5A, 33, 6, 6, 2, 1, 255),
    38 to scooterBytes(0x5A, 35, 3, 3, 2, 1, 1),
    227 to scooterBytes(0x5A, 1, 29, 29, 1, 3),
)

/** Independent bit-at-a-time XMODEM implementation, matching the SDK's polynomial and initial value. */
private fun scooterOracleCrc16(data: ByteArray): Int {
    var value = 0
    for (byte in data) {
        for (bit in 7 downTo 0) {
            val inputBit = (byte.toInt() ushr bit) and 1
            val topBit = (value ushr 15) and 1
            value = (value shl 1) and 0xFFFF
            if (inputBit xor topBit != 0) value = value xor 0x1021
        }
    }
    return value
}

private fun scooterOracleFrame(body: ByteArray, positionXor: Boolean): ByteArray {
    val crc = scooterOracleCrc16(body)
    val framed = body + scooterBytes(crc ushr 8, crc and 255)
    return if (positionXor) ByteArray(framed.size) { index ->
        (framed[index].toInt() xor (10 + index)).toByte()
    } else framed
}

private fun scooterOracleDecodeCommand(packet: ByteArray, positionXor: Boolean): ByteArray {
    val raw = if (positionXor) ByteArray(packet.size) { index ->
        (packet[index].toInt() xor (10 + index)).toByte()
    } else packet.copyOf()
    check(raw.size >= 7 && raw[0].toInt() and 255 == 0x5A)
    check((raw[4].toInt() and 255) + 7 == raw.size)
    check(scooterOracleCrc16(raw.copyOf(raw.size - 2)) ==
        (((raw[raw.lastIndex - 1].toInt() and 255) shl 8) or (raw.last().toInt() and 255)))
    return raw.copyOfRange(0, raw.size - 2)
}

private fun scooterNotification(
    type: Int,
    data: ByteArray,
    secondary: Int = 0,
): ByteArray {
    val head = scooterBytes(0x5A, 0x40, type, secondary, data.size) + data
    val crc = scooterOracleCrc16(head)
    return head + scooterBytes(crc ushr 8, crc and 255)
}

private fun scooterHeartbeat(
    locked: Boolean,
    powered: Boolean,
    gear: Int,
    miles: Boolean,
    cruise: Boolean,
    headlight: Boolean,
    battery: Int = 83,
    voltage: Int = 512,
): ByteArray {
    val data = scooterBytes(
        battery, 0x11, 0x22,
        (gear and 7) or (if (miles) 0x20 else 0) or (if (cruise) 0x40 else 0),
        if (powered) 0x40 else 0,
        (if (locked) 0 else 0x20) or (if (headlight) 8 else 0),
        0x33, voltage and 255, voltage ushr 8, 0x44,
    )
    return scooterNotification(type = 1, data = data)
}

private data class ScooterObservedRequest(val channel: Int, val command: Int, val body: ByteArray, val packet: ByteArray)

private class ScooterFakeTransport(
    val protocol: VehicleProtocol,
    initialLocked: Boolean = false,
    initialPowered: Boolean = true,
    initialGear: Int = 2,
    initialMiles: Boolean = false,
    initialCruise: Boolean = false,
    initialHeadlight: Boolean = false,
    initialRecovery: Int = 2,
    private val challenge: ByteArray = ByteArray(16).also { it[9] = 7; it[10] = 8 },
    private val authenticationReply: ByteArray = scooterBytes(0x5A, 0x96, 0, 0, 0),
    private val readLimit: Int = 5,
    private val aggregateInitialNotifications: Boolean = false,
    private val ignoreLockWrites: Boolean = false,
) : VehicleTransport {
    private var channel = 0
    private var pending = byteArrayOf()
    private var connected = false
    private var locked = initialLocked
    private var powered = initialPowered
    private var gear = initialGear
    private var miles = initialMiles
    private var cruise = initialCruise
    private var headlight = initialHeadlight
    private var recovery = initialRecovery
    var closed = false
        private set
    var readValueCalls = 0
        private set
    val selectedChannels = mutableListOf<Int>()
    val authPackets = mutableListOf<ByteArray>()
    val requests = mutableListOf<ScooterObservedRequest>()

    override fun connect() {
        check(!closed)
        connected = true
    }

    override fun selectChannel(channel: Int) {
        check(connected)
        require(channel in 0..1)
        this.channel = channel
        selectedChannels += channel
    }

    override fun readValue(): ByteArray {
        check(connected && protocol == VehicleProtocol.YADEA_SCOOTER_TTP && channel == 0)
        readValueCalls++
        return challenge.copyOf()
    }

    override fun discardResponses() {
        pending = byteArrayOf()
    }

    override fun write(packet: ByteArray) {
        check(connected)
        if (protocol == VehicleProtocol.YADEA_SCOOTER_TTP && channel == 0) {
            authPackets += packet.copyOf()
            pending += authenticationReply
            return
        }

        val positionXor = protocol == VehicleProtocol.YADEA_SCOOTER
        val body = scooterOracleDecodeCommand(packet, positionXor)
        val command = scooterSdkBodies.entries.singleOrNull { it.value.contentEquals(body) }?.key
            ?: error("Unexpected scooter SDK body ${body.joinToString("") { "%02X".format(it.toInt() and 255) }}")
        requests += ScooterObservedRequest(channel, command, body, packet.copyOf())
        when (command) {
            1 -> if (!ignoreLockWrites) locked = true
            2 -> if (!ignoreLockWrites) locked = false
            3, 4, 5 -> gear = command - 2
            6 -> miles = false
            7 -> miles = true
            8 -> headlight = true
            9 -> headlight = false
            15, 16, 17 -> recovery = command - 14
            19 -> cruise = true
            20 -> cruise = false
            10 -> {
                if (aggregateInitialNotifications) {
                    pending += scooterNotification(type = 0, data = byteArrayOf())
                }
                pending += currentHeartbeat()
            }
            18 -> pending += scooterNotification(type = 26, data = scooterBytes(recovery), secondary = 26)
            else -> Unit
        }
        if (command in 1..9 || command in 15..17 || command in 19..20 || command in 36..38) {
            pending += currentHeartbeat()
        }
    }

    private fun currentHeartbeat() = scooterHeartbeat(locked, powered, gear, miles, cruise, headlight)

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0)
        if (pending.isEmpty()) pending = currentHeartbeat()
        val size = minOf(readLimit, pending.size)
        return pending.copyOfRange(0, size).also { pending = pending.copyOfRange(size, pending.size) }
    }

    override fun close() {
        closed = true
        connected = false
    }
}

private fun scooterCredentials(protocol: VehicleProtocol): VehicleCredentials = when (protocol) {
    VehicleProtocol.YADEA_SCOOTER -> VehicleCredentials(protocol)
    VehicleProtocol.YADEA_SCOOTER_TTP -> VehicleCredentials(protocol, bluetoothKey = "00112233445566778899AABBCCDDEEFF")
    else -> error("Unsupported scooter test protocol")
}

private fun scooterDriver(transport: ScooterFakeTransport): YadeaScooterVehicleDriver =
    YadeaScooterVehicleDriver(scooterCredentials(transport.protocol), transport, timeoutMs = 500) {
        LocalDateTime.of(2025, 2, 3, 4, 5, 6)
    }

private fun assertScooterRequest(transport: ScooterFakeTransport, command: Int) {
    val request = transport.requests.lastOrNull { it.command == command }
        ?: error("Missing scooter command $command")
    val positionXor = transport.protocol == VehicleProtocol.YADEA_SCOOTER
    val expectedBody = checkNotNull(scooterSdkBodies[command])
    scooterAssertBytes(expectedBody, request.body)
    scooterAssertBytes(scooterOracleFrame(expectedBody, positionXor), request.packet)
    scooterAssertBytes(expectedBody, scooterOracleDecodeCommand(request.packet, positionXor))
}

fun runYadeaScooterChecks() {
    val checks = linkedMapOf<String, () -> Unit>(
        "SDK scooter command vectors match independent CRC and position-XOR encoding" to {
            val codec = YadeaScooterCodec()
            check(scooterOracleCrc16("123456789".toByteArray()) == 0x31C3)
            check(codec.crc16("123456789".toByteArray()) == 0x31C3)
            for ((command, body) in scooterSdkBodies) {
                scooterAssertBytes(scooterOracleFrame(body, positionXor = true), codec.command(command, positionXor = true))
                if (command == 38) {
                    scooterExpectFailure { codec.command(command, positionXor = false) }
                } else {
                    scooterAssertBytes(scooterOracleFrame(body, positionXor = false), codec.command(command, positionXor = false))
                }
            }
            for (unsupported in listOf(0, 27, 28, 29, 30, 32, 33, 39, 226, 228)) {
                scooterExpectFailure { codec.command(unsupported, positionXor = true) }
            }
        },
        "scooter notifications assemble fragments and coalesced frames" to {
            val first = scooterNotification(type = 0, data = byteArrayOf())
            val heartbeat = scooterHeartbeat(locked = true, powered = false, gear = 3,
                miles = true, cruise = true, headlight = true)
            val frames = YadeaScooterFrames()
            check(frames.append(first.copyOfRange(0, 3)).isEmpty())
            val parsed = frames.append(first.copyOfRange(3, first.size) + heartbeat)
            check(parsed.size == 2)
            scooterAssertBytes(first, parsed[0])
            scooterAssertBytes(heartbeat, parsed[1])
            scooterExpectFailure { YadeaScooterFrames().append(byteArrayOf()) }
            scooterExpectFailure { YadeaScooterFrames().append(byteArrayOf(0x51, 0, 0, 0, 0)) }
        },
        "scooter notifications reject malformed length and CRC" to {
            val codec = YadeaScooterCodec()
            val valid = scooterHeartbeat(locked = false, powered = true, gear = 2,
                miles = false, cruise = false, headlight = false)
            scooterAssertBytes(valid, codec.validate(valid))
            scooterExpectFailure { codec.validate(valid.copyOf(valid.size - 1)) }
            scooterExpectFailure { codec.validate(valid + byteArrayOf(0)) }
            scooterExpectFailure { codec.validate(valid.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }) }
            scooterExpectFailure { codec.validate(byteArrayOf(0x5A, 1, 1, 0, 10, 0, 0)) }
        },
        "heartbeat status bits map lock, power, riding flags, and voltage" to {
            val codec = YadeaScooterCodec()
            val lockedFrame = scooterHeartbeat(locked = true, powered = false, gear = 3,
                miles = true, cruise = true, headlight = true, battery = 72, voltage = 498)
            check(codec.state(lockedFrame) == YadeaScooterState(true, false, 3, true, true, true, 72, 498))
            val unlockedFrame = scooterHeartbeat(locked = false, powered = true, gear = 1,
                miles = false, cruise = false, headlight = false)
            check(codec.state(unlockedFrame)?.locked == false)
            check(codec.state(unlockedFrame)?.powered == true)
        },
        "NUS driver connects with command 10 and skips token authentication" to {
            val transport = ScooterFakeTransport(VehicleProtocol.YADEA_SCOOTER,
                readLimit = 2, aggregateInitialNotifications = true)
            val driver = scooterDriver(transport)
            driver.authenticate()
            check(driver.isAuthorized && driver.isLocked == false && driver.isPowered == true)
            check(transport.readValueCalls == 0 && transport.authPackets.isEmpty())
            check(transport.requests.first().channel == 0 && transport.requests.first().command == 10)
            assertScooterRequest(transport, 10)
            driver.close()
            check(transport.closed && !driver.isAuthorized)
        },
        "TTP scooter authenticates token before command 10 on the control channel" to {
            val transport = ScooterFakeTransport(VehicleProtocol.YADEA_SCOOTER_TTP, readLimit = 2)
            val driver = scooterDriver(transport)
            driver.authenticate()
            check(driver.isAuthorized && driver.isLocked == false)
            check(transport.readValueCalls == 1 && transport.authPackets.size == 1)
            check(transport.requests.single().channel == 1 && transport.requests.single().command == 10)
            check(transport.selectedChannels.take(2) == listOf(0, 1))
            assertScooterRequest(transport, 10)
            driver.close()
        },
        "TTP token handshake rejects invalid challenge and authentication status" to {
            val invalidChallenge = ByteArray(14).also { it[9] = 65; it[10] = 5 }
            val challengeTransport = ScooterFakeTransport(VehicleProtocol.YADEA_SCOOTER_TTP, challenge = invalidChallenge)
            val challengeDriver = scooterDriver(challengeTransport)
            scooterExpectFailure { challengeDriver.authenticate() }
            check(challengeTransport.closed && challengeTransport.requests.isEmpty())

            val failedReply = scooterBytes(0x5A, 0x96, 0, 0, 1)
            val authTransport = ScooterFakeTransport(VehicleProtocol.YADEA_SCOOTER_TTP, authenticationReply = failedReply)
            val authDriver = scooterDriver(authTransport)
            scooterExpectFailure { authDriver.authenticate() }
            check(authTransport.closed && authTransport.requests.isEmpty())
        },
        "lock and unlock commands confirm heartbeat state, unavailable controls stay unavailable" to {
            for (protocol in listOf(VehicleProtocol.YADEA_SCOOTER, VehicleProtocol.YADEA_SCOOTER_TTP)) {
                val transport = ScooterFakeTransport(protocol, initialLocked = false)
                val driver = scooterDriver(transport)
                driver.authenticate()
                val writesBeforeUnavailable = transport.requests.size
                check(driver.power(true) == VehicleDriver.Result.UNAVAILABLE)
                check(driver.power(false) == VehicleDriver.Result.UNAVAILABLE)
                check(driver.find() == VehicleDriver.Result.UNAVAILABLE)
                check(transport.requests.size == writesBeforeUnavailable)
                check(driver.lock() == VehicleDriver.Result.CONFIRMED && driver.isLocked == true)
                check(driver.unlock() == VehicleDriver.Result.CONFIRMED && driver.isLocked == false)
                assertScooterRequest(transport, 1)
                assertScooterRequest(transport, 2)
                driver.close()
            }

            val noChange = ScooterFakeTransport(VehicleProtocol.YADEA_SCOOTER, initialLocked = false,
                ignoreLockWrites = true)
            val noChangeDriver = scooterDriver(noChange)
            noChangeDriver.authenticate()
            check(noChangeDriver.lock() == VehicleDriver.Result.FAILED)
            check(noChangeDriver.isAuthorized && noChangeDriver.isLocked == false)
            noChangeDriver.close()
        },
        "gear, unit, headlight, cruise, recovery, and TCS features use SDK vectors" to {
            for (protocol in listOf(VehicleProtocol.YADEA_SCOOTER, VehicleProtocol.YADEA_SCOOTER_TTP)) {
                val transport = ScooterFakeTransport(protocol)
                val driver = scooterDriver(transport)
                driver.authenticate()

                for (gear in 1..3) {
                    check(driver.setFeature(VehicleFeature.SCOOTER_GEAR, gear) == FeatureValue(gear, true))
                    assertScooterRequest(transport, gear + 2)
                }
                for (unit in 0..1) {
                    check(driver.setFeature(VehicleFeature.SCOOTER_DISTANCE_UNIT, unit) == FeatureValue(unit, true))
                    assertScooterRequest(transport, unit + 6)
                }
                for (enabled in 0..1) {
                    check(driver.setFeature(VehicleFeature.SCOOTER_HEADLIGHT, enabled) == FeatureValue(enabled, true))
                    assertScooterRequest(transport, if (enabled == 1) 8 else 9)
                    check(driver.setFeature(VehicleFeature.CRUISE_CONTROL, enabled) == FeatureValue(enabled, true))
                    assertScooterRequest(transport, if (enabled == 1) 19 else 20)
                }
                for (level in 1..3) {
                    check(driver.setFeature(VehicleFeature.ENERGY_RECOVERY, level) == FeatureValue(level, true))
                    assertScooterRequest(transport, level + 14)
                    assertScooterRequest(transport, 18)
                }
                for (enabled in 0..1) {
                    check(driver.setFeature(VehicleFeature.TRACTION_CONTROL, enabled) == FeatureValue(enabled, false))
                    assertScooterRequest(transport, if (enabled == 1) 36 else 37)
                }
                scooterExpectFailure { driver.readFeature(VehicleFeature.TRACTION_CONTROL) }
                scooterExpectFailure { driver.setFeature(VehicleFeature.SCOOTER_GEAR, 0) }
                scooterExpectFailure { driver.setFeature(VehicleFeature.ENERGY_RECOVERY, 0) }
                driver.close()
            }
        },
        "feature support differs only for reset and reading availability" to {
            val common = listOf(
                VehicleFeature.SCOOTER_GEAR,
                VehicleFeature.SCOOTER_DISTANCE_UNIT,
                VehicleFeature.SCOOTER_HEADLIGHT,
                VehicleFeature.ENERGY_RECOVERY,
                VehicleFeature.CRUISE_CONTROL,
                VehicleFeature.TRACTION_CONTROL,
            )
            for (protocol in listOf(VehicleProtocol.YADEA_SCOOTER, VehicleProtocol.YADEA_SCOOTER_TTP)) {
                common.forEach { check(it.supports(protocol)) }
                check(VehicleFeature.FACTORY_RESET.supports(protocol) == (protocol == VehicleProtocol.YADEA_SCOOTER))
                check(VehicleFeature.SCOOTER_GEAR.canRead(protocol))
                check(VehicleFeature.ENERGY_RECOVERY.canRead(protocol))
                check(!VehicleFeature.TRACTION_CONTROL.canRead(protocol))
                check(VehicleFeature.ENERGY_RECOVERY.choices(protocol) == listOf(1, 2, 3))

                val transport = ScooterFakeTransport(protocol)
                val driver = scooterDriver(transport)
                driver.authenticate()
                if (protocol == VehicleProtocol.YADEA_SCOOTER) {
                    check(driver.setFeature(VehicleFeature.FACTORY_RESET, 1) == FeatureValue(1, false))
                    assertScooterRequest(transport, 38)
                    scooterExpectFailure { driver.setFeature(VehicleFeature.FACTORY_RESET, 0) }
                } else {
                    val count = transport.requests.size
                    scooterExpectFailure { driver.setFeature(VehicleFeature.FACTORY_RESET, 1) }
                    check(transport.requests.size == count)
                }
                driver.close()
            }
        },
        "scooter credentials and protocol factory validate profile selection" to {
            check(VehicleCredentials(VehicleProtocol.YADEA_SCOOTER).protocol == VehicleProtocol.YADEA_SCOOTER)
            scooterExpectFailure { VehicleCredentials(VehicleProtocol.YADEA_SCOOTER, userId = "owner") }
            scooterExpectFailure { VehicleCredentials(VehicleProtocol.YADEA_SCOOTER, bluetoothKey = "0011") }
            scooterExpectFailure { VehicleCredentials(VehicleProtocol.YADEA_SCOOTER_TTP) }
            scooterExpectFailure { VehicleCredentials(VehicleProtocol.YADEA_SCOOTER_TTP, bluetoothKey = "not-hex") }
            scooterExpectFailure {
                VehicleCredentials(VehicleProtocol.YADEA_SCOOTER_TTP,
                    bluetoothKey = "00112233445566778899AABBCCDDEEFF", bindingType = 8)
            }

            for (protocol in listOf(VehicleProtocol.YADEA_SCOOTER, VehicleProtocol.YADEA_SCOOTER_TTP)) {
                val driver = vehicleDriver(scooterCredentials(protocol), ScooterFakeTransport(protocol))
                check(driver is YadeaScooterVehicleDriver)
            }
            val unrelated = VehicleCredentials(VehicleProtocol.V1, userId = "0".repeat(32), bluetoothKey = "x".repeat(16))
            scooterExpectFailure { YadeaScooterVehicleDriver(unrelated, ScooterFakeTransport(VehicleProtocol.YADEA_SCOOTER)) }
        },
    )

    checks.forEach { (name, test) ->
        test()
        println("PASS Yadea scooter $name")
    }
    println("${checks.size} Yadea scooter checks passed")
}
