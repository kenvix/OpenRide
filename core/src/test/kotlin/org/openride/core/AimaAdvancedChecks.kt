package org.openride.core

private fun advancedHex(value: String): ByteArray = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun advancedAssertBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Expected ${expected.joinToString("") { "%02X".format(it.toInt() and 255) }}, " +
            "got ${actual.joinToString("") { "%02X".format(it.toInt() and 255) }}"
    }
}

private fun advancedExpectFailure(action: () -> Unit) {
    check(runCatching(action).isFailure) { "Expected operation to fail" }
}

private data class AdvancedObservedMessage(
    val channel: Int,
    val command: Int,
    val data: ByteArray,
    val encrypted: Boolean,
)

/** A synthetic authenticated vehicle that encodes replies with the independent standard-frame oracle. */
private class AdvancedSettingsFakeTransport(
    ownerKey: ByteArray,
    private val nfcIdReply: ByteArray = advancedHex("04030201FFFFFFFF00000000"),
    private val nfcAvailabilityReply: ByteArray = byteArrayOf(2),
    private val soundReply: ByteArray = byteArrayOf(7, 64, 1, 0x0B, 0x0D),
    private val learningReplies: List<ByteArray> = listOf(byteArrayOf(1)),
    private val readLimit: Int = 7,
) : VehicleTransport {
    private val ownerKey = ownerKey.copyOf()
    private val authChallenge = advancedHex("101112131415161718191A1B1C1D1E1F")
    private var sessionKey: ByteArray? = null
    private var resetSeen = false
    private var connected = false
    private var channel = 0
    private var pending = byteArrayOf()
    val observed = mutableListOf<AdvancedObservedMessage>()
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
        val message = AdvancedObservedMessage(channel, request.command, request.data, encrypted)
        observed += message

        when {
            channel == 0 && request.command == 5 -> {
                check(!encrypted && request.data.size == 48)
                val random = request.data.copyOfRange(0, 16)
                advancedAssertBytes(featureOracleSha256(random + ownerKey), request.data.copyOfRange(16, 48))
                resetSeen = true
            }
            channel == 0 && request.command == 3 -> {
                check(encrypted && resetSeen && request.data.contentEquals(byteArrayOf(0)))
                sessionKey = featureOracleSha256(ownerKey + authChallenge).copyOf(16)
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
            channel == 2 -> handleQuery(request.command, request.data, encrypted)
            channel == 1 -> handleControl(request.command, request.data, encrypted)
            else -> error("Unexpected request on channel $channel: ${request.command}")
        }
    }

    private fun handleQuery(command: Int, data: ByteArray, encrypted: Boolean) {
        check(encrypted && data.isEmpty())
        val reply = when (command) {
            25 -> soundReply
            36 -> nfcIdReply
            37 -> nfcAvailabilityReply
            else -> error("Unexpected query command $command")
        }
        respond(command or 0x80, reply, checkNotNull(sessionKey))
    }

    private fun handleControl(command: Int, data: ByteArray, encrypted: Boolean) {
        check(encrypted)
        val key = checkNotNull(sessionKey)
        when (command) {
            16 -> {
                check(data.size == 2 && data.u8(0) == 0)
                respond(command or 0x80, byteArrayOf(0), key)
            }
            25 -> {
                check(data.size == 4)
                respond(command or 0x80, byteArrayOf(0), key)
            }
            36 -> {
                check(data.size == 1 && data.u8(0) in 1..3)
                learningReplies.forEach { reply -> respond(0xA4, reply, key) }
            }
            37 -> {
                check(data.size == 4)
                respond(0xA5, byteArrayOf(0), key)
            }
            38 -> {
                check(data.isEmpty())
                respond(0xA6, byteArrayOf(0), key)
            }
            39 -> {
                check(data.contentEquals(byteArrayOf(0)) || data.contentEquals(byteArrayOf(1)))
                respond(0xA7, byteArrayOf(0), key)
            }
            else -> error("Unexpected control command $command")
        }
    }

    private fun respond(command: Int, data: ByteArray, key: ByteArray) {
        pending += featureOracleEncode(command, data, key)
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0 && pending.isNotEmpty()) { "Advanced fake has no queued reply" }
        val size = minOf(readLimit, pending.size)
        return pending.copyOfRange(0, size).also { pending = pending.copyOfRange(size, pending.size) }
    }

    override fun close() {
        closed = true
        connected = false
    }
}

private fun advancedAuthenticatedDriver(
    transport: AdvancedSettingsFakeTransport,
): AimaStandardVehicleDriver {
    val key = advancedHex("00112233445566778899AABBCCDDEEFF")
    val credentials = VehicleCredentials(
        AimaProtocol.STANDARD,
        k1 = key.joinToString("") { "%02x".format(it.toInt() and 255) },
    )
    return AimaStandardVehicleDriver(credentials, transport, timeoutMs = 500).also { it.authenticate() }
}

private fun assertAdvancedRequest(
    transport: AdvancedSettingsFakeTransport,
    channel: Int,
    command: Int,
    data: ByteArray,
) {
    val index = transport.observed.indexOfLast {
        it.channel == channel && it.command == command && it.encrypted && it.data.contentEquals(data)
    }
    check(index >= 0) { "Missing encrypted request channel=$channel command=$command" }
    val request = transport.observed[index]
    val packet = transport.wirePackets[index]
    val expected = featureOracleEncode(command, data, transport.sessionKeyForOracle())
    advancedAssertBytes(expected, packet)
    val decoded = featureOracleDecode(packet, transport.sessionKeyForOracle(), requireEncryption = true)
    check(decoded.command == command)
    advancedAssertBytes(data, decoded.data)
}

fun runAimaAdvancedChecks() {
    val checks = linkedMapOf<String, () -> Unit>(
        "NFC IDs parse little-endian words and omit empty sentinels" to {
            val data = advancedHex("04030201D0C0B0A000000000FFFFFFFF78563412")
            check(AimaSettingsCodec.nfcIds(data) == listOf("01020304", "A0B0C0D0"))
            advancedExpectFailure { AimaSettingsCodec.nfcIds(data.copyOf(11)) }
            advancedExpectFailure { AimaSettingsCodec.nfcIds(byteArrayOf()) }
        },
        "NFC learning decoder maps every known result and unknown bytes" to {
            val expected = listOf(
                NfcLearningResult.LOADING,
                NfcLearningResult.SUCCEEDED,
                NfcLearningResult.FAILED,
                NfcLearningResult.NOT_FOUND,
                NfcLearningResult.DUPLICATE_PRIMARY,
                NfcLearningResult.DUPLICATE_SECONDARY,
                NfcLearningResult.NEED_POWER,
            )
            expected.forEachIndexed { value, result ->
                check(AimaSettingsCodec.nfcLearning(byteArrayOf(value.toByte())) == result)
            }
            check(AimaSettingsCodec.nfcLearning(byteArrayOf()) == NfcLearningResult.UNKNOWN)
            check(AimaSettingsCodec.nfcLearning(byteArrayOf(0x7F)) == NfcLearningResult.UNKNOWN)
        },
        "NFC query reads ID list and availability commands 36 and 37" to {
            val transport = AdvancedSettingsFakeTransport(
                advancedHex("00112233445566778899AABBCCDDEEFF"),
                nfcIdReply = advancedHex("04030201D0C0B0A000000000"),
            )
            val driver = advancedAuthenticatedDriver(transport)
            val result = driver.setting(AimaSettingAction.ReadNfc).nfc
            check(result == AimaNfcSettings(listOf("01020304", "A0B0C0D0"), 2))
            assertAdvancedRequest(transport, 2, 36, byteArrayOf())
            assertAdvancedRequest(transport, 2, 37, byteArrayOf())
            driver.close()
        },
        "NFC setting controls send exact bodies on commands 36 through 39" to {
            val transport = AdvancedSettingsFakeTransport(advancedHex("00112233445566778899AABBCCDDEEFF"))
            val driver = advancedAuthenticatedDriver(transport)

            val learned = driver.setting(AimaSettingAction.LearnNfc(3))
            check(learned.learning == NfcLearningResult.SUCCEEDED)
            check(transport.observed.any { it.channel == 1 && it.command == 36 && it.data.contentEquals(byteArrayOf(3)) })

            driver.setting(AimaSettingAction.DeleteNfc("01020304"))
            check(transport.observed.any { it.channel == 1 && it.command == 37 && it.data.contentEquals(advancedHex("01020304")) })

            check(driver.setting(AimaSettingAction.StopNfc).learning == NfcLearningResult.CANCELLED)
            assertAdvancedRequest(transport, 1, 38, byteArrayOf())

            driver.setting(AimaSettingAction.EnableNfc(true))
            check(transport.observed.any { it.channel == 1 && it.command == 39 && it.data.contentEquals(byteArrayOf(0)) })
            driver.setting(AimaSettingAction.EnableNfc(false))
            check(transport.observed.any { it.channel == 1 && it.command == 39 && it.data.contentEquals(byteArrayOf(1)) })
            driver.close()
        },
        "NFC learning returns all terminal results after loading frames" to {
            val terminal = listOf(
                1 to NfcLearningResult.SUCCEEDED,
                2 to NfcLearningResult.FAILED,
                3 to NfcLearningResult.NOT_FOUND,
                4 to NfcLearningResult.DUPLICATE_PRIMARY,
                5 to NfcLearningResult.DUPLICATE_SECONDARY,
                6 to NfcLearningResult.NEED_POWER,
            )
            terminal.forEach { (wire, expected) ->
                val transport = AdvancedSettingsFakeTransport(
                    advancedHex("00112233445566778899AABBCCDDEEFF"),
                    learningReplies = listOf(byteArrayOf(0), byteArrayOf(wire.toByte())),
                )
                val driver = advancedAuthenticatedDriver(transport)
                val result = driver.setting(AimaSettingAction.LearnNfc(1)).learning
                check(result == expected) { "Wire result $wire decoded as $result, expected $expected" }
                val start = transport.observed.first { it.channel == 1 && it.command == 36 }
                advancedAssertBytes(byteArrayOf(1), start.data)
                driver.close()
            }
        },
        "NFC cancellation sends command 38 and returns cancelled" to {
            val transport = AdvancedSettingsFakeTransport(
                advancedHex("00112233445566778899AABBCCDDEEFF"),
                learningReplies = listOf(byteArrayOf(0)),
            )
            val driver = advancedAuthenticatedDriver(transport)
            val result = driver.setting(AimaSettingAction.LearnNfc(2)) { true }
            check(result.learning == NfcLearningResult.CANCELLED)
            val start = transport.observed.first { it.channel == 1 && it.command == 36 }
            val stop = transport.observed.first { it.channel == 1 && it.command == 38 }
            advancedAssertBytes(byteArrayOf(2), start.data)
            advancedAssertBytes(byteArrayOf(), stop.data)
            driver.close()
        },
        "sound writes four bytes with official on off alarm hello mask order" to {
            val transport = AdvancedSettingsFakeTransport(advancedHex("00112233445566778899AABBCCDDEEFF"))
            val driver = advancedAuthenticatedDriver(transport)
            val individualFlags = listOf(
                "on" to 0x01,
                "off" to 0x02,
                "alarm" to 0x04,
                "hello" to 0x08,
            )
            for ((_, mask) in individualFlags) {
                val sound = AimaSoundSettings(effectId = 7, volume = 64, eggEnabled = true,
                    supportedEvents = 0x0F, enabledEvents = mask)
                val result = driver.setting(AimaSettingAction.WriteSound(sound)).sound
                check(result == AimaSoundSettings(7, 64, true, 0x0B, 0x0D))
                assertAdvancedRequest(transport, 1, 25, byteArrayOf(7, 64, 1, mask.toByte()))
                assertAdvancedRequest(transport, 2, 25, byteArrayOf())
            }
            driver.close()
        },
        "sound decoder reads five-byte state and accepts legacy one-to-four-byte replies" to {
            check(AimaSettingsCodec.sound(byteArrayOf(7, 64, 1, 0x0B, 0x0D)) ==
                AimaSoundSettings(7, 64, true, 0x0B, 0x0D))
            for (size in 1..4) {
                val data = byteArrayOf(9, 80, 1, 0x0F).copyOf(size)
                check(AimaSettingsCodec.sound(data) == AimaSoundSettings(9, null, false))
            }
            advancedExpectFailure { AimaSettingsCodec.sound(byteArrayOf()) }
        },
        "sound query integrates legacy reply compatibility" to {
            for (size in 1..4) {
                val legacy = byteArrayOf(9, 80, 1, 0x0F).copyOf(size)
                val transport = AdvancedSettingsFakeTransport(
                    advancedHex("00112233445566778899AABBCCDDEEFF"), soundReply = legacy,
                )
                val driver = advancedAuthenticatedDriver(transport)
                check(driver.setting(AimaSettingAction.ReadSound).sound == AimaSoundSettings(9, null, false))
                assertAdvancedRequest(transport, 2, 25, byteArrayOf())
                driver.close()
            }
        },
    )

    checks.forEach { (name, test) ->
        test()
        println("PASS Aima advanced $name")
    }
    println("${checks.size} Aima advanced checks passed")
}
