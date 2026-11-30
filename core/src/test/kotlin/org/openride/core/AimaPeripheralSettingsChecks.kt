package org.openride.core

import java.security.MessageDigest

private fun peripheralBytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

private fun peripheralHex(value: String) = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun peripheralAssertBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Expected ${expected.joinToString("") { "%02X".format(it.toInt() and 255) }}, " +
            "got ${actual.joinToString("") { "%02X".format(it.toInt() and 255) }}"
    }
}

private fun peripheralExpectFailure(block: () -> Unit): Throwable =
    checkNotNull(runCatching(block).exceptionOrNull()) { "Expected operation to fail" }

private fun playerSetting(
    mode: Int = 1,
    minimumSpeed: Int = 0,
    maximumSpeed: Int = 255,
    speed: Int = 0,
    acceleration: List<Int> = List(10) { 0 },
    recovery: Int = 0,
    traction: Int = 0,
    sensitivity: Int = 0,
    theme: Int = 0,
    name: String = "",
) = AimaPeripheralSetting.Player(
    mode, minimumSpeed, maximumSpeed, speed, acceleration,
    recovery, traction, sensitivity, theme, name,
)

private fun playerGoldenSetting() = playerSetting(
    mode = 2,
    minimumSpeed = 4,
    maximumSpeed = 90,
    speed = 45,
    acceleration = listOf(1, 5, 10, 5, 2, 11, 12, 13, 14, 15),
    recovery = 3,
    traction = 2,
    sensitivity = 1,
    theme = 0,
    name = "Aé😀",
)

private fun playerGoldenVector() = peripheralBytes(
    2, 4, 90, 45,
    1, 5, 10, 5, 2, 11, 12, 13, 14, 15,
    3, 2, 1, 0, 7,
    0x41, 0xC3, 0xA9, 0xF0, 0x9F, 0x98, 0x80,
)

private data class PeripheralObservedMessage(
    val channel: Int,
    val command: Int,
    val data: ByteArray,
)

/** Authenticated synthetic AIMA vehicle; command payload expectations are fixed source-derived bytes below. */
private class AimaPeripheralFakeTransport : VehicleTransport {
    private val codec = AimaStandardCodec()
    private val ownerKey = peripheralHex("00112233445566778899AABBCCDDEEFF")
    private val authChallenge = peripheralHex("101112131415161718191A1B1C1D1E1F")
    private val controllerLimits = peripheralBytes(0, 100, 10, 20, 30, 40, 50, 60)
    private var sessionKey: ByteArray? = null
    private var channel = 0
    private var pending = byteArrayOf()
    private var connected = false

    val observed = mutableListOf<PeripheralObservedMessage>()
    var playerReply: ByteArray = playerGoldenVector()
    var settingReply: (PeripheralObservedMessage) -> ByteArray = { request ->
        when (request.command) {
            58 -> peripheralBytes(2, request.data[1].toInt() and 255, 0)
            63, 54, 66 -> peripheralBytes(request.data[0].toInt() and 255, 0)
            else -> peripheralBytes(0)
        }
    }

    override fun connect() {
        check(!connected)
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
        val encrypted = packet[0].toInt() and 0x80 != 0
        val requestKey = when {
            !encrypted -> null
            channel == 0 -> ownerKey
            channel == 1 || channel == 2 -> checkNotNull(sessionKey)
            else -> error("Unexpected encrypted channel")
        }
        val request = codec.decode(packet, requestKey, requireEncryption = encrypted)
        val message = PeripheralObservedMessage(channel, request.command, request.data)
        observed += message

        val reply = when {
            channel == 0 && request.command == 5 -> null
            channel == 0 && request.command == 3 -> {
                check(encrypted && request.data.contentEquals(byteArrayOf(0)))
                sessionKey = MessageDigest.getInstance("SHA-256")
                    .digest(ownerKey + authChallenge.copyOf(16)).copyOf(16)
                codec.encode(request.command or 0x80, authChallenge, ownerKey)
            }
            channel == 2 && request.command == 8 -> codec.encode(
                request.command or 0x80, peripheralBytes(1), checkNotNull(sessionKey),
            )
            channel == 2 && request.command == 2 -> codec.encode(
                request.command or 0x80, peripheralBytes(0), checkNotNull(sessionKey),
            )
            channel == 2 && request.command == 51 && request.data.isEmpty() -> codec.encode(
                request.command or 0x80, controllerLimits, checkNotNull(sessionKey),
            )
            channel == 2 && request.command == 60 -> {
                check(request.data.size == 1 && (request.data[0].toInt() and 255) in 1..2)
                codec.encode(request.command or 0x80, playerReply, checkNotNull(sessionKey))
            }
            channel == 1 -> codec.encode(
                request.command or 0x80, settingReply(message), checkNotNull(sessionKey),
            )
            else -> error("Unexpected request on channel $channel: command ${request.command}")
        }
        if (reply != null) pending += reply
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0 && pending.isNotEmpty()) { "Fake vehicle has no queued reply" }
        return pending.also { pending = byteArrayOf() }
    }

    override fun close() {
        connected = false
    }
}

private fun authenticatedPeripheralDriver(
    transport: AimaPeripheralFakeTransport,
): AimaStandardVehicleDriver {
    val key = "00112233445566778899AABBCCDDEEFF"
    return AimaStandardVehicleDriver(
        VehicleCredentials(AimaProtocol.STANDARD, k1 = key),
        transport,
        timeoutMs = 500,
    ).also { it.authenticate() }
}

fun runAimaPeripheralSettingsChecks() {
    val payloadChecks = linkedMapOf<String, () -> Unit>(
        "AIMA RGB payloads follow target, type, and source data order" to {
            peripheralAssertBytes(
                peripheralBytes(3, 0, 75),
                AimaPeripheralSetting.Rgb(3, 0, listOf(75)).payload(),
            )
            peripheralAssertBytes(
                peripheralBytes(1, 1, 0x12, 0x34, 0x56),
                AimaPeripheralSetting.Rgb(1, 1, listOf(0x12, 0x34, 0x56)).payload(),
            )
            val q3 = AimaPeripheralSetting.Rgb(3, 2, listOf(2, 1, 0, 3, 4)).payload()
            peripheralAssertBytes(peripheralBytes(3, 2, 2, 1, 0, 3, 4), q3)
            check(q3.size == 7) { "Q3 uses five data bytes after the two-byte target/type prefix" }
        },
        "AIMA matrix task uses its fixed header and little-endian words" to {
            peripheralAssertBytes(
                peripheralBytes(2, 98, 238, 0x34, 0x12, 0xFF, 0xFF, 0x02, 0x01, 0x04, 0x03),
                AimaPeripheralSetting.Matrix(98, 0x1234, listOf(0x0102, 0x0304)).payload(),
            )
        },
        "AIMA dashboard settings use selectors one through three" to {
            peripheralAssertBytes(peripheralBytes(1, 1), AimaPeripheralSetting.Dashboard(1, 1).payload())
            peripheralAssertBytes(peripheralBytes(2, 4), AimaPeripheralSetting.Dashboard(2, 4).payload())
            peripheralAssertBytes(peripheralBytes(3, 2), AimaPeripheralSetting.Dashboard(3, 2).payload())
        },
        "AIMA voice settings use selectors zero, two, and three" to {
            peripheralAssertBytes(peripheralBytes(0, 1), AimaPeripheralSetting.Voice(0, 1).payload())
            peripheralAssertBytes(peripheralBytes(2, 30), AimaPeripheralSetting.Voice(2, 30).payload())
            peripheralAssertBytes(peripheralBytes(3, 4), AimaPeripheralSetting.Voice(3, 4).payload())
        },
        "AIMA radar and DVR payloads retain their selectors" to {
            peripheralAssertBytes(peripheralBytes(33, 0x03, 0x50), AimaPeripheralSetting.Radar(33, 35).payload())
            peripheralAssertBytes(peripheralBytes(49, 40), AimaPeripheralSetting.Radar(49, 45).payload())
            peripheralAssertBytes(peripheralBytes(34, 1), AimaPeripheralSetting.Dvr(34, 1).payload())
        },
        "AIMA controller command stores the selected index and value" to {
            peripheralAssertBytes(peripheralBytes(2, 77), AimaPeripheralSetting.Controller(2, 77).payload())
        },
        "AIMA player mode matches the original field order and UTF-8 bytes" to {
            val setting = playerGoldenSetting()
            peripheralAssertBytes(playerGoldenVector(), setting.payload())
            peripheralAssertBytes(
                peripheralBytes(1, 5, 10, 5, 2, 11, 12, 13, 14, 15),
                setting.payload().copyOfRange(4, 14),
            )
            check(setting.command == 60)
        },
        "AIMA player mode accepts documented mode, theme, speed, and name bounds" to {
            check(playerSetting(mode = 1, theme = 0).payload().isNotEmpty())
            check(playerSetting(mode = 2, theme = 1).payload().isNotEmpty())
            check(playerSetting(mode = 2, theme = 2).payload().isNotEmpty())
            check(playerSetting(mode = 2, theme = 3).payload().isNotEmpty())
            check(playerSetting(minimumSpeed = 0, maximumSpeed = 0, speed = 0).payload().isNotEmpty())
            check(playerSetting(minimumSpeed = 255, maximumSpeed = 255, speed = 255).payload().isNotEmpty())
            val maxAsciiName = playerSetting(name = "x".repeat(100)).payload()
            check((maxAsciiName[18].toInt() and 255) == 100)
            val maxName = playerSetting(name = "x".repeat(203)).payload()
            check(maxName.size == 222 && (maxName[18].toInt() and 255) == 203)
            check((playerSetting(name = "é".repeat(101)).payload()[18].toInt() and 255) == 202)
            peripheralExpectFailure { playerSetting(mode = 0).payload() }
            peripheralExpectFailure { playerSetting(mode = 3).payload() }
            peripheralExpectFailure { playerSetting(minimumSpeed = 10, maximumSpeed = 9, speed = 9).payload() }
            peripheralExpectFailure { playerSetting(minimumSpeed = 10, maximumSpeed = 20, speed = 21).payload() }
            peripheralExpectFailure { playerSetting(acceleration = List(9) { it }).payload() }
            peripheralExpectFailure { playerSetting(acceleration = List(11) { it }).payload() }
            peripheralExpectFailure { playerSetting(acceleration = listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 256)).payload() }
            peripheralExpectFailure { playerSetting(recovery = 4).payload() }
            peripheralExpectFailure { playerSetting(traction = 3).payload() }
            peripheralExpectFailure { playerSetting(sensitivity = 3).payload() }
            peripheralExpectFailure { playerSetting(theme = 4).payload() }
            peripheralExpectFailure { playerSetting(name = "x".repeat(204)).payload() }
            peripheralExpectFailure { playerSetting(name = "é".repeat(102)).payload() }
        },
        "AIMA player decoder handles current and legacy records and validates names" to {
            check(AimaSettingsCodec.player(playerGoldenVector()) == playerGoldenSetting())

            val legacy = peripheralBytes(1, 2, 80, 40) + List(10) { (it + 1).toByte() }.toByteArray() +
                peripheralBytes(3, 2, 1)
            check(legacy.size == 17)
            val decodedLegacy = AimaSettingsCodec.player(legacy)
            check(decodedLegacy.mode == 1 && decodedLegacy.minimumSpeed == 2 && decodedLegacy.maximumSpeed == 80)
            check(decodedLegacy.speed == 40 && decodedLegacy.acceleration == (1..10).toList())
            check(decodedLegacy.recovery == 3 && decodedLegacy.traction == 2 && decodedLegacy.sensitivity == 1)
            check(decodedLegacy.theme == 0 && decodedLegacy.name.isEmpty())

            val themedLegacy = legacy + byteArrayOf(3)
            check(AimaSettingsCodec.player(themedLegacy).theme == 3)
            peripheralExpectFailure { AimaSettingsCodec.player(legacy.copyOf(16)) }
            peripheralExpectFailure { AimaSettingsCodec.player(themedLegacy + byteArrayOf(4, 0x41, 0x42, 0x43)) }
            peripheralExpectFailure { AimaSettingsCodec.player(themedLegacy + peripheralBytes(1, 0xC3)) }
        },
        "AIMA peripheral values reject unsupported payload shapes" to {
            peripheralExpectFailure { AimaPeripheralSetting.Rgb(1, 0, listOf(101)).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Rgb(1, 1, listOf(1, 2)).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Rgb(3, 2, listOf(1, 2, 3, 4)).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Rgb(3, 2, List(10) { it }).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Matrix(98, 10, listOf(1)).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Dashboard(4, 1).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Voice(3, 5).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Radar(33, 1000).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Dvr(34, 2).payload() }
            peripheralExpectFailure { AimaPeripheralSetting.Controller(4, 1).payload() }
        },
    )
    payloadChecks.forEach { (name, test) -> test(); println("PASS $name") }

    val unauthenticatedTransport = AimaPeripheralFakeTransport()
    val unauthenticatedDriver = AimaStandardVehicleDriver(
        VehicleCredentials(AimaProtocol.STANDARD, k1 = "00112233445566778899AABBCCDDEEFF"),
        unauthenticatedTransport,
        timeoutMs = 500,
    )
    check(runCatching {
        unauthenticatedDriver.writePeripheral(AimaPeripheralSetting.Dashboard(1, 1))
    }.isFailure)

    val transport = AimaPeripheralFakeTransport()
    val driver = authenticatedPeripheralDriver(transport)
    check(driver.isAuthorized)

    val settings = listOf(
        AimaPeripheralSetting.Rgb(1, 0, listOf(40)) to peripheralBytes(1, 0, 40),
        AimaPeripheralSetting.Dashboard(2, 4) to peripheralBytes(2, 4),
        AimaPeripheralSetting.Voice(0, 2) to peripheralBytes(0, 2),
        AimaPeripheralSetting.Radar(49, 70) to peripheralBytes(49, 100),
        AimaPeripheralSetting.Dvr(16, 1) to peripheralBytes(16, 1),
        AimaPeripheralSetting.Matrix(98, 300, listOf(1, 2)) to
            peripheralBytes(2, 98, 238, 0x2C, 0x01, 0xFF, 0xFF, 1, 0, 2, 0),
        playerGoldenSetting() to playerGoldenVector(),
    )
    settings.forEach { (setting, expectedPayload) ->
        val before = transport.observed.size
        check(driver.writePeripheral(setting) == 0)
        val request = transport.observed.last()
        check(request.channel == 1 && request.command == setting.command)
        peripheralAssertBytes(expectedPayload, request.data)
        check(transport.observed.size == before + 1)
    }

    val readPlayerBefore = transport.observed.size
    val readPlayer = driver.setting(AimaSettingAction.ReadPlayer(2)).player
    check(readPlayer == playerGoldenSetting())
    val readPlayerQuery = transport.observed[readPlayerBefore]
    check(readPlayerQuery.channel == 2 && readPlayerQuery.command == 60)
    peripheralAssertBytes(peripheralBytes(2), readPlayerQuery.data)

    transport.playerReply = peripheralBytes(1, 2, 80, 40) + List(10) { (it + 1).toByte() }.toByteArray() +
        peripheralBytes(3, 2, 1)
    val legacyRead = driver.setting(AimaSettingAction.ReadPlayer(1)).player
    check(legacyRead?.theme == 0 && legacyRead.name.isEmpty())
    peripheralAssertBytes(peripheralBytes(1), transport.observed.last().data)

    transport.playerReply = playerGoldenVector()
    val writePlayerBefore = transport.observed.size
    val writePlayerResult = driver.setting(AimaSettingAction.WritePeripheral(playerGoldenSetting()))
    check(writePlayerResult.peripheralStatus == 0 && writePlayerResult.player == playerGoldenSetting())
    val playerWrite = transport.observed[writePlayerBefore]
    val playerReadAfterWrite = transport.observed[writePlayerBefore + 1]
    check(playerWrite.channel == 1 && playerWrite.command == 60)
    peripheralAssertBytes(playerGoldenVector(), playerWrite.data)
    check(playerReadAfterWrite.channel == 2 && playerReadAfterWrite.command == 60)
    peripheralAssertBytes(peripheralBytes(2), playerReadAfterWrite.data)

    val controllerBefore = transport.observed.size
    check(driver.writePeripheral(AimaPeripheralSetting.Controller(0, 77)) == 0)
    val controllerQuery = transport.observed[controllerBefore]
    val controllerWrite = transport.observed[controllerBefore + 1]
    check(controllerQuery.channel == 2 && controllerQuery.command == 51 && controllerQuery.data.isEmpty())
    check(controllerWrite.channel == 1 && controllerWrite.command == 51)
    peripheralAssertBytes(peripheralBytes(0, 77), controllerWrite.data)
    val writesBeforeOutOfRange = transport.observed.size
    peripheralExpectFailure { driver.writePeripheral(AimaPeripheralSetting.Controller(2, 77)) }
    check(transport.observed.size == writesBeforeOutOfRange + 1) {
        "An out-of-range controller value may query limits but must not issue a setting write"
    }

    transport.settingReply = { peripheralBytes(3, 0) }
    peripheralExpectFailure { driver.writePeripheral(AimaPeripheralSetting.Voice(0, 1)) }
    transport.settingReply = { peripheralBytes(33, 0) }
    peripheralExpectFailure { driver.writePeripheral(AimaPeripheralSetting.Radar(49, 25)) }
    transport.settingReply = { peripheralBytes(17, 0) }
    peripheralExpectFailure { driver.writePeripheral(AimaPeripheralSetting.Dvr(16, 1)) }
    transport.settingReply = { peripheralBytes(2, 97, 0) }
    peripheralExpectFailure { driver.writePeripheral(AimaPeripheralSetting.Matrix(98, 300, listOf(1, 2))) }
    transport.settingReply = { peripheralBytes(2, 98) }
    peripheralExpectFailure { driver.writePeripheral(AimaPeripheralSetting.Matrix(98, 300, listOf(1, 2))) }

    transport.settingReply = { peripheralBytes(0x06) }
    val dashboardRejected = peripheralExpectFailure {
        driver.writePeripheral(AimaPeripheralSetting.Dashboard(1, 1))
    }
    check(dashboardRejected is VehicleCommandRejected && dashboardRejected.status == 0x06)
    transport.settingReply = { peripheralBytes(4) }
    val rejectedRgb = peripheralExpectFailure {
        driver.writePeripheral(AimaPeripheralSetting.Rgb(1, 0, listOf(40)))
    }
    check(rejectedRgb is VehicleCommandRejected && rejectedRgb.status == 4)

    transport.settingReply = { peripheralBytes(2, 98, 0x06) }
    val matrixRejected = peripheralExpectFailure {
        driver.writePeripheral(AimaPeripheralSetting.Matrix(98, 300, listOf(1, 2)))
    }
    check(matrixRejected is VehicleCommandRejected && matrixRejected.status == 0x06)
    transport.settingReply = { peripheralBytes(0, 0x06) }
    val voiceRejected = peripheralExpectFailure {
        driver.writePeripheral(AimaPeripheralSetting.Voice(0, 1))
    }
    check(voiceRejected is VehicleCommandRejected && voiceRejected.status == 0x06)
    transport.settingReply = { peripheralBytes(49, 0x06) }
    val radarRejected = peripheralExpectFailure {
        driver.writePeripheral(AimaPeripheralSetting.Radar(49, 25))
    }
    check(radarRejected is VehicleCommandRejected && radarRejected.status == 0x06)
    transport.settingReply = { peripheralBytes(0x06) }
    val controllerRejected = peripheralExpectFailure {
        driver.writePeripheral(AimaPeripheralSetting.Controller(0, 77))
    }
    check(controllerRejected is VehicleCommandRejected && controllerRejected.status == 0x06)

    transport.settingReply = { request ->
        when (request.command) {
            58 -> peripheralBytes(2, request.data[1].toInt() and 255, 0x10)
            63, 54, 66 -> peripheralBytes(request.data[0].toInt() and 255, 0x10)
            else -> peripheralBytes(0x10)
        }
    }
    val nonDvrRejected = peripheralExpectFailure {
        driver.writePeripheral(AimaPeripheralSetting.Voice(0, 1))
    }
    check(nonDvrRejected is VehicleCommandRejected && nonDvrRejected.status == 0x10)

    for (status in 0x10..0x13) {
        transport.settingReply = { request -> peripheralBytes(request.data[0].toInt() and 255, status) }
        check(driver.writePeripheral(AimaPeripheralSetting.Dvr(16, 1)) == status)
    }
    for (status in listOf(0x20, 0x21, 0x22, 0x23, 0x30, 0x31, 0x32, 0x33)) {
        transport.settingReply = { request -> peripheralBytes(request.data[0].toInt() and 255, status) }
        val failure = peripheralExpectFailure {
            driver.writePeripheral(AimaPeripheralSetting.Dvr(16, 1))
        }
        check(failure is VehicleCommandRejected && failure.status == status)
    }

    println("PASS AIMA peripheral authenticated commands and acknowledgement handling")
    driver.close()
    runAimaPeripheralStatusChecks()
}
