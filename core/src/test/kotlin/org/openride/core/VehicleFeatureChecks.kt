package org.openride.core

private fun featureHex(value: String): ByteArray = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun featureAssertBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Expected ${expected.joinToString("") { "%02X".format(it.toInt() and 255) }}, " +
            "got ${actual.joinToString("") { "%02X".format(it.toInt() and 255) }}"
    }
}

private fun expectFeatureFailure(action: () -> Unit): Throwable =
    checkNotNull(runCatching(action).exceptionOrNull()) { "Expected the feature operation to fail" }

private data class FeatureObservedMessage(
    val channel: Int,
    val command: Int,
    val data: ByteArray,
    val encrypted: Boolean,
)

/** Simulates an authenticated vehicle using the independent wire oracle from StandardProtocolChecks. */
private class FeatureFakeTransport(
    ownerKey: ByteArray,
    private val featureReplyStatus: Int = 0,
    initialQueryValues: Map<Int, Int> = emptyMap(),
    private val readLimit: Int = 5,
    private val truncatedAutoPowerOffReply: Boolean = false,
    private val batteryVoltage: Int = 72,
    initialBatteryAh: Int = 20,
    private val applyBatteryChanges: Boolean = true,
    private val reportedBatteryAh: Int? = null,
    private val reportedBatteryVoltage: Int? = null,
) : VehicleTransport {
    private val ownerKey = ownerKey.copyOf()
    private val authChallenge = featureHex("101112131415161718191A1B1C1D1E1F")
    private var sessionKey: ByteArray? = null
    private var resetSeen = false
    private var connected = false
    private var channel = 0
    private var pending = byteArrayOf()
    private var batteryAh = initialBatteryAh
    val queryValues = initialQueryValues.toMutableMap()
    val observed = mutableListOf<FeatureObservedMessage>()
    val wirePackets = mutableListOf<ByteArray>()
    var closed = false
        private set

    fun sessionKeyForOracle(): ByteArray = checkNotNull(sessionKey).copyOf()

    override fun connect() {
        check(!closed)
        connected = true
    }

    override fun selectChannel(channel: Int) {
        check(connected)
        require(channel in 0..2)
        this.channel = channel
    }

    override fun discardResponses() {
        pending = byteArrayOf()
    }

    override fun write(packet: ByteArray) {
        check(connected)
        wirePackets += packet.copyOf()
        val encrypted = packet.u8(0) and 0x80 != 0
        val key = when {
            !encrypted -> null
            channel == 0 -> ownerKey
            channel == 1 || channel == 2 -> checkNotNull(sessionKey) { "No authenticated session key" }
            else -> error("Unexpected encrypted channel $channel")
        }
        val request = featureOracleDecode(packet, key, requireEncryption = encrypted)
        val message = FeatureObservedMessage(channel, request.command, request.data, encrypted)
        observed += message

        when {
            channel == 0 && request.command == 5 -> {
                check(!encrypted && request.data.size == 48)
                val random = request.data.copyOfRange(0, 16)
                featureAssertBytes(featureOracleSha256(random + ownerKey), request.data.copyOfRange(16, 48))
                resetSeen = true
            }
            channel == 0 && request.command == 3 -> {
                check(encrypted && resetSeen && request.data.contentEquals(byteArrayOf(0)))
                sessionKey = featureOracleSha256(ownerKey + authChallenge.copyOf(16)).copyOf(16)
                respond(request.command or 0x80, authChallenge, ownerKey)
            }
            channel == 2 && request.command == 8 -> {
                check(encrypted && request.data.isEmpty())
                respond(request.command or 0x80, byteArrayOf(1), checkNotNull(sessionKey))
            }
            channel == 2 && request.command == 2 -> {
                check(encrypted && request.data.isEmpty())
                respond(request.command or 0x80, byteArrayOf(0), checkNotNull(sessionKey))
            }
            channel == 1 -> {
                check(encrypted)
                if (request.command == VehicleFeature.BATTERY_CAPACITY.standardCommand &&
                    featureReplyStatus == 0 && applyBatteryChanges
                ) {
                    check(request.data.size == 2)
                    batteryAh = request.data.u8(1)
                }
                respond(request.command or 0x80, byteArrayOf(featureReplyStatus.toByte()), checkNotNull(sessionKey))
            }
            channel == 2 -> {
                check(encrypted && request.data.isEmpty())
                val value = queryValues[request.command] ?: 0
                val data = when (request.command) {
                    VehicleFeature.BATTERY_CAPACITY.queryCommand -> byteArrayOf(
                        (reportedBatteryVoltage ?: batteryVoltage).toByte(),
                        (reportedBatteryAh ?: batteryAh).toByte(),
                    )
                    VehicleFeature.AUTO_POWER_OFF.queryCommand -> if (truncatedAutoPowerOffReply) {
                        byteArrayOf(value.toByte())
                    } else byteArrayOf(value.toByte(), (value ushr 8).toByte())
                    else -> byteArrayOf(value.toByte())
                }
                respond(request.command or 0x80, data, checkNotNull(sessionKey))
            }
            else -> error("Unexpected request on channel $channel: ${request.command}")
        }
    }

    private fun respond(command: Int, data: ByteArray, key: ByteArray) {
        pending += featureOracleEncode(command, data, key)
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0 && pending.isNotEmpty()) { "Feature fake has no queued reply" }
        val size = minOf(readLimit, pending.size)
        return pending.copyOfRange(0, size).also { pending = pending.copyOfRange(size, pending.size) }
    }

    override fun close() {
        closed = true
        connected = false
    }
}

private fun authenticateFeatureDriver(
    transport: FeatureFakeTransport,
): AimaStandardVehicleDriver {
    val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
    val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = ownerKey.joinToString("") { "%02x".format(it.toInt() and 255) })
    return AimaStandardVehicleDriver(credentials, transport, timeoutMs = 500).also { it.authenticate() }
}

private fun assertActualStandardFeaturePacket(
    transport: FeatureFakeTransport,
    channel: Int,
    command: Int,
    data: ByteArray,
) {
    val request = transport.observed.last()
    check(request.channel == channel && request.command == command && request.encrypted)
    featureAssertBytes(data, request.data)
    val actual = transport.wirePackets.last()
    check(actual.u8(0) and 0x80 != 0)
    val expected = featureOracleEncode(command, data, transport.sessionKeyForOracle())
    featureAssertBytes(expected, actual)
    val independentlyDecoded = featureOracleDecode(actual, transport.sessionKeyForOracle(), requireEncryption = true)
    check(independentlyDecoded.command == command)
    featureAssertBytes(data, independentlyDecoded.data)
}

fun runVehicleFeatureChecks() {
    val checks = linkedMapOf<String, () -> Unit>(
        "standard feature writes use encrypted value and trailing-zero payloads" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey)
            val driver = authenticateFeatureDriver(transport)
            val cases = listOf(
                Triple(VehicleFeature.MUTE, 1, byteArrayOf(1)),
                Triple(VehicleFeature.DEDICATED_MODE, 1, byteArrayOf(1, 0)),
                Triple(VehicleFeature.SEAT_POWER_ON, 1, byteArrayOf(1)),
            )
            cases.forEach { (feature, value, payload) ->
                check(driver.setFeature(feature, value) == FeatureValue(value, readBack = false))
                assertActualStandardFeaturePacket(transport, 1, feature.standardCommand, payload)
            }
            driver.close()
        },
        "auto power-off writes use little-endian seconds across the unsigned 16-bit range" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey)
            val driver = authenticateFeatureDriver(transport)
            val feature = VehicleFeature.AUTO_POWER_OFF
            check(feature.values == 0..65535)
            check(feature.choices == listOf(0, 180, 300, 600))
            check(!feature.supports(AimaProtocol.V1))
            check(feature.supports(AimaProtocol.V2) && feature.supports(AimaProtocol.V3_BIND))
            check(feature.canRead(AimaProtocol.STANDARD))
            check(!feature.canRead(AimaProtocol.V2))
            for (value in listOf(0, 1, 180, 255, 256, 300, 600, 0x1234, 65535)) {
                val expected = byteArrayOf(value.toByte(), (value ushr 8).toByte())
                featureAssertBytes(expected, feature.standardPayload(value))
                check(driver.setFeature(feature, value) == FeatureValue(value, readBack = false))
                assertActualStandardFeaturePacket(transport, 1, 10, expected)
            }
            val writesBeforeInvalidValues = transport.wirePackets.size
            expectFeatureFailure { driver.setFeature(feature, -1) }
            expectFeatureFailure { driver.setFeature(feature, 65536) }
            check(transport.wirePackets.size == writesBeforeInvalidValues)
            driver.close()
        },
        "auto power-off query decodes little-endian values and rejects truncated replies" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey, initialQueryValues = mapOf(15 to 0))
            val driver = authenticateFeatureDriver(transport)
            for (value in listOf(0, 1, 180, 255, 256, 300, 600, 0x1234, 65535)) {
                transport.queryValues[15] = value
                check(driver.readFeature(VehicleFeature.AUTO_POWER_OFF) == FeatureValue(value, readBack = true))
                assertActualStandardFeaturePacket(transport, 2, 15, byteArrayOf())
            }
            driver.close()

            val truncated = FeatureFakeTransport(
                ownerKey,
                initialQueryValues = mapOf(15 to 300),
                truncatedAutoPowerOffReply = true,
            )
            val truncatedDriver = authenticateFeatureDriver(truncated)
            expectFeatureFailure { truncatedDriver.readFeature(VehicleFeature.AUTO_POWER_OFF) }
            check(truncatedDriver.isAuthorized)
            truncatedDriver.close()
        },
        "auto power-off setting rejection status is surfaced" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey, featureReplyStatus = 6)
            val driver = authenticateFeatureDriver(transport)
            val failure = expectFeatureFailure { driver.setFeature(VehicleFeature.AUTO_POWER_OFF, 600) }
            check(failure is VehicleCommandRejected && failure.status == 6)
            assertActualStandardFeaturePacket(transport, 1, 10, byteArrayOf(0x58, 0x02))
            check(driver.isAuthorized)
            driver.close()
        },
        "battery capacity preserves voltage and confirms the requested amp-hour value" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey, batteryVoltage = 84, initialBatteryAh = 18)
            val driver = authenticateFeatureDriver(transport)
            val feature = VehicleFeature.BATTERY_CAPACITY
            check(feature.standardCommand == 50 && feature.queryCommand == 50 && feature.values == 11..49)
            check(driver.setFeature(feature, 37) == FeatureValue(37, readBack = true))
            val messages = transport.observed
            val initialRead = messages.last { it.channel == 2 && it.command == 50 }
            check(initialRead.data.isEmpty() && initialRead.encrypted)
            val setting = messages.last { it.channel == 1 && it.command == 50 }
            check(setting.encrypted)
            featureAssertBytes(byteArrayOf(84.toByte(), 37), setting.data)
            val finalRead = messages.last { it.channel == 2 && it.command == 50 }
            check(finalRead.data.isEmpty() && finalRead.encrypted)
            driver.close()
        },
        "battery capacity refuses unknown voltage before sending a setting" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey, reportedBatteryVoltage = 255)
            val driver = authenticateFeatureDriver(transport)
            val before = transport.wirePackets.size
            expectFeatureFailure { driver.setFeature(VehicleFeature.BATTERY_CAPACITY, 30) }
            check(transport.wirePackets.size == before + 1)
            check(transport.observed.last().let { it.channel == 2 && it.command == 50 })
            check(transport.observed.none { it.channel == 1 && it.command == 50 })
            driver.close()
        },
        "battery capacity setting is not reported confirmed when readback stays old" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(
                ownerKey,
                batteryVoltage = 72,
                initialBatteryAh = 20,
                applyBatteryChanges = false,
            )
            val driver = AimaStandardVehicleDriver(
                VehicleCredentials(AimaProtocol.STANDARD, k1 = "00112233445566778899aabbccddeeff"),
                transport,
                timeoutMs = 40,
            ).also { it.authenticate() }
            expectFeatureFailure { driver.setFeature(VehicleFeature.BATTERY_CAPACITY, 30) }
            val setting = transport.observed.last { it.channel == 1 && it.command == 50 }
            featureAssertBytes(byteArrayOf(72, 30), setting.data)
            driver.close()
        },
        "battery capacity query rejects a value outside the official range" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey, initialBatteryAh = 50)
            val driver = authenticateFeatureDriver(transport)
            expectFeatureFailure { driver.readFeature(VehicleFeature.BATTERY_CAPACITY) }
            check(driver.isAuthorized)
            driver.close()
        },
        "alarm feature values keep identity wire encoding" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey)
            val driver = authenticateFeatureDriver(transport)
            for (value in 0..1) {
                featureAssertBytes(byteArrayOf(value.toByte()), VehicleFeature.ALARM.standardPayload(value))
                check(driver.setFeature(VehicleFeature.ALARM, value) == FeatureValue(value, readBack = false))
                assertActualStandardFeaturePacket(transport, 1, VehicleFeature.ALARM.standardCommand, byteArrayOf(value.toByte()))
            }
            driver.close()
        },
        "alarm sensitivity accepts and sends boundary values 0 and 4" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey)
            val driver = authenticateFeatureDriver(transport)
            check(VehicleFeature.ALARM_SENSITIVITY.values == 0..4)
            for (value in listOf(0, 4)) {
                check(driver.setFeature(VehicleFeature.ALARM_SENSITIVITY, value) == FeatureValue(value, readBack = false))
                assertActualStandardFeaturePacket(
                    transport, 1, VehicleFeature.ALARM_SENSITIVITY.standardCommand, byteArrayOf(value.toByte()),
                )
            }
            val writesBeforeInvalidValue = transport.wirePackets.size
            expectFeatureFailure { driver.setFeature(VehicleFeature.ALARM_SENSITIVITY, 5) }
            check(transport.wirePackets.size == writesBeforeInvalidValue)
            driver.close()
        },
        "energy recovery writes levels 0 through 3 with trailing zero" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey)
            val driver = authenticateFeatureDriver(transport)
            val feature = VehicleFeature.ENERGY_RECOVERY
            check(feature.values.toList() == listOf(0, 1, 2, 3))
            check(feature.standardCommand == 22 && feature.queryCommand == 41)
            for (value in feature.values) {
                val payload = byteArrayOf(value.toByte(), 0)
                featureAssertBytes(payload, feature.standardPayload(value))
                check(driver.setFeature(feature, value) == FeatureValue(value, readBack = false))
                assertActualStandardFeaturePacket(transport, 1, 22, payload)
            }
            val writesBeforeInvalidValue = transport.wirePackets.size
            expectFeatureFailure { driver.setFeature(feature, 4) }
            check(transport.wirePackets.size == writesBeforeInvalidValue)
            driver.close()
        },
        "energy recovery reads levels 0 through 3 and rejects unknown values" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey, initialQueryValues = mapOf(41 to 0))
            val driver = authenticateFeatureDriver(transport)
            val feature = VehicleFeature.ENERGY_RECOVERY
            for (value in feature.values) {
                transport.queryValues[41] = value
                check(driver.readFeature(feature) == FeatureValue(value, readBack = true))
                assertActualStandardFeaturePacket(transport, 2, 41, byteArrayOf())
            }
            transport.queryValues[41] = 4
            expectFeatureFailure { driver.readFeature(feature) }
            check(driver.isAuthorized)
            driver.close()
        },
        "standard feature query is encrypted and rejects unknown values" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey, initialQueryValues = mapOf(29 to 4))
            val driver = authenticateFeatureDriver(transport)
            for (value in listOf(0, 4)) {
                transport.queryValues[29] = value
                check(driver.readFeature(VehicleFeature.ALARM_SENSITIVITY) == FeatureValue(value, readBack = true))
                assertActualStandardFeaturePacket(transport, 2, 29, byteArrayOf())
            }
            transport.queryValues[29] = 5
            expectFeatureFailure { driver.readFeature(VehicleFeature.ALARM_SENSITIVITY) }
            check(driver.isAuthorized)
            driver.close()
        },
        "standard feature rejection status is surfaced" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey, featureReplyStatus = 7)
            val driver = authenticateFeatureDriver(transport)
            val failure = expectFeatureFailure { driver.setFeature(VehicleFeature.MUTE, 1) }
            check(failure is VehicleCommandRejected && failure.status == 7)
            assertActualStandardFeaturePacket(transport, 1, VehicleFeature.MUTE.standardCommand, byteArrayOf(1))
            check(driver.isAuthorized)
            driver.close()
        },
        "feature calls require authentication and protocol payloads reject native-only features" to {
            val ownerKey = featureHex("00112233445566778899AABBCCDDEEFF")
            val transport = FeatureFakeTransport(ownerKey)
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = "00112233445566778899aabbccddeeff")
            val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 250)
            expectFeatureFailure { driver.setFeature(VehicleFeature.MUTE, 1) }
            expectFeatureFailure { driver.readFeature(VehicleFeature.ALARM_SENSITIVITY) }
            check(transport.wirePackets.isEmpty())
            expectFeatureFailure { VehicleFeature.BOOT_LOCK.standardPayload(1) }
            expectFeatureFailure { VehicleFeature.NATIVE_SENSING.standardPayload(0) }
            check(!VehicleFeature.NATIVE_SENSING.supports(AimaProtocol.V1))
            check(VehicleFeature.NATIVE_SENSING.supports(AimaProtocol.V2))
            check(VehicleFeature.NATIVE_SENSING.supports(AimaProtocol.V3_BIND))
            check(VehicleFeature.BOOT_LOCK.supports(AimaProtocol.V1))
            check(VehicleFeature.BOOT_LOCK.supports(AimaProtocol.V2))
            check(VehicleFeature.BOOT_LOCK.supports(AimaProtocol.V3_BIND))
        },
        "native sensing and lock features use protocol-specific wire commands" to {
            featureAssertBytes(byteArrayOf(1), VehicleFeature.SEAT_LOCK.standardPayload(1))
            expectFeatureFailure { VehicleFeature.SEAT_LOCK.standardPayload(0) }
            runNativeVehicleFeatureChecks()
        },
    )

    checks.forEach { (name, test) ->
        test()
        println("PASS feature $name")
    }
    println("${checks.size} vehicle feature checks passed")
}
