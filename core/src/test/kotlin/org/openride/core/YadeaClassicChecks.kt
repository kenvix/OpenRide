package org.openride.core

import java.time.LocalDateTime
import java.util.concurrent.TimeoutException

private fun classicHex(value: String): ByteArray = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun assertClassicBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Expected " + expected.joinToString("") { "%02x".format(it.toInt() and 255) } +
            ", got " + actual.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

private fun expectClassicFailure(action: () -> Unit) {
    check(runCatching(action).isFailure) { "Expected the Classic operation to fail" }
}

/** Direct translation of the manufacturer's Java challenge/MAC/time expression in com.yadea.blecontrol.control.a.s(). */
private fun officialClassicAuthentication(address: String, challenge: ByteArray, now: LocalDateTime): ByteArray {
    val challengeWord =
        (((challenge[0].toInt() and -1).toByte().toInt()) shl 16) +
            (((challenge[1].toInt() and -1).toByte().toInt()) shl 8) +
            ((challenge[2].toInt() and 255).toByte().toInt() and 255)
    val clockWord = (now.hour shl 16) + (now.minute shl 8) + (now.second and 255)
    val mixed = challengeWord or clockWord
    val compactAddress = address.replace(":", "")
    val macFirst = compactAddress.substring(0, 6).toInt(16)
    val macSecond = compactAddress.substring(6, 12).toInt(16)
    val firstProof = macFirst xor mixed
    val secondProof = macSecond xor mixed
    return byteArrayOf(
        (mixed shr 16 and 255).toByte(), (mixed shr 8 and 255).toByte(), (mixed and 255).toByte(),
        (firstProof shr 16 and 255).toByte(), (firstProof shr 8 and 255).toByte(), (firstProof and 255).toByte(),
        (secondProof shr 16 and 255).toByte(), (secondProof shr 8 and 255).toByte(), (secondProof and 255).toByte(),
    )
}

private fun classicStatus(marker: Int): ByteArray = byteArrayOf(4, 2, 0, marker.toByte(), 0)

/** Emits each status packet when the driver selects the status channel. */
private class ClassicFakeTransport(
    private val challenge: ByteArray = classicHex("a5fe80010203040506"),
    private val authenticationReply: ByteArray? = classicHex("5a9600"),
    initiallyLocked: Boolean = true,
    initiallyPowered: Boolean = true,
) : VehicleTransport {
    private var selected = -1
    private var pending = byteArrayOf()
    private var locked = initiallyLocked
    private var powered = initiallyPowered
    var rejectControlChanges = false
    var unknownStatus = false
    var authenticationReadChunk = Int.MAX_VALUE
    var connected = false
        private set
    var closed = false
        private set
    var challengeReadCount = 0
        private set
    val selectedChannels = mutableListOf<Int>()
    val authenticationWrites = mutableListOf<ByteArray>()
    val commandWrites = mutableListOf<ByteArray>()

    override fun connect() {
        check(!closed)
        connected = true
    }

    override fun selectChannel(channel: Int) {
        check(connected && !closed)
        require(channel in 0..1)
        selected = channel
        selectedChannels += channel
        if (channel == 1) {
            pending += when {
                unknownStatus -> classicStatus(0x7E)
                locked && powered -> classicStatus(0xF0)
                !locked && powered -> classicStatus(0xF1)
                !locked && !powered -> classicStatus(0xF2)
                else -> classicStatus(0x7E)
            }
        }
    }

    override fun readValue(): ByteArray {
        check(connected && !closed && selected == 0)
        challengeReadCount++
        return challenge.copyOf()
    }

    override fun write(packet: ByteArray) {
        check(connected && !closed)
        if (selected == 0) {
            authenticationWrites += packet.copyOf()
            authenticationReply?.let { pending += it }
            return
        }
        check(selected == 1)
        commandWrites += packet.copyOf()
        if (packet.size == 5 && packet[0] == 39.toByte() && packet[1] == 2.toByte()) return
        if (packet.size != 3 || packet[0] != 7.toByte() || packet[1] != 1.toByte() || rejectControlChanges) return
        when (packet[2].toInt() and 255) {
            4 -> powered = true
            14 -> powered = false
            1 -> locked = true
            2 -> locked = false
            3, 9, 13, 10 -> Unit
            else -> error("Unexpected Classic wire command")
        }
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0 && connected && !closed)
        if (pending.isEmpty()) throw TimeoutException("No Classic notification arrived")
        val limit = if (selected == 0) authenticationReadChunk else Int.MAX_VALUE
        val count = minOf(limit, pending.size)
        return pending.copyOfRange(0, count).also { pending = pending.copyOfRange(count, pending.size) }
    }

    override fun discardResponses() {
        pending = byteArrayOf()
    }

    override fun close() {
        closed = true
        connected = false
    }
}

private val classicTimestamp = LocalDateTime.of(2026, 11, 30, 13, 47, 59)
private const val classicAddress = "12:34:56:78:9A:BC"
private fun classicCredentials() = VehicleCredentials(VehicleProtocol.YADEA_CLASSIC)
private fun classicDriver(transport: ClassicFakeTransport, address: String = classicAddress, timeoutMs: Long = 400) =
    YadeaClassicVehicleDriver(classicCredentials(), transport, address, timeoutMs) { classicTimestamp }

private fun assertFixedTtpBody(actual: ByteArray, bodyHex: String, bodyLength: Int) {
    val body = classicHex(bodyHex)
    check(body.size == bodyLength)
    assertClassicBytes(classicHex("59443e" + "%02x".format(bodyLength)), actual.copyOfRange(0, 4))
    assertClassicBytes(body, actual.copyOfRange(4, actual.size - 3))
    assertClassicBytes(classicHex("4b4a"), actual.copyOfRange(actual.size - 2, actual.size))
}

private fun checkMultiSettingGoldens() {
    // The SDK's multi-command manager writes these fields at positions 51/52, 42/43/44,
    // 21/62-64/66-69, and 1/4 respectively. Version 8.8 and binding type 1 form the prefix.
    assertFixedTtpBody(
        YadeaSettingsCodec.frame(YadeaSettingAction.Riding(2, 5, 3, 2)),
        "01000808c8" + "ff".repeat(46) + "abfe",
        53,
    )
    assertFixedTtpBody(
        YadeaSettingsCodec.frame(YadeaSettingAction.Calibration(0x37, 0x1234)),
        "01000808c8" + "ff".repeat(37) + "373412",
        45,
    )
    assertFixedTtpBody(
        YadeaSettingsCodec.frame(YadeaSettingAction.Atmosphere(2, 0x123456, 0x789abc, 5, 3)),
        "01000808c8" + "ff".repeat(16) + "fe" + "ff".repeat(40) + "123456ff789abcdd",
        70,
    )
    assertFixedTtpBody(
        YadeaSettingsCodec.frame(YadeaSettingAction.OverspeedAlert(oldModule = 2, newModule = 1)),
        "fffefffffdffffff",
        8,
    )
    // SDK command 192 reads decimal HHMMSS digits, then converts each decimal component to hex.
    assertFixedTtpBody(
        YadeaSettingsCodec.frame(YadeaSettingAction.Time(12, 34, 56)),
        "01000808c8" + "ff".repeat(40) + "0c2238",
        48,
    )
}

fun runYadeaClassicChecks() {
    checkMultiSettingGoldens()
    val codec = YadeaClassicCodec()
    val challenge = classicHex("a5fe80010203040506")
    val independentAuth = officialClassicAuthentication(classicAddress, challenge, classicTimestamp)
    assertClassicBytes(classicHex("adffbbbfcbed d56507".replace(" ", "")), independentAuth)
    assertClassicBytes(independentAuth, codec.authentication(classicAddress, challenge, classicTimestamp))
    assertClassicBytes(independentAuth, codec.authentication(classicAddress.lowercase(), challenge, classicTimestamp))
    expectClassicFailure { codec.authentication("not-a-mac", challenge, classicTimestamp) }
    expectClassicFailure { codec.authentication(classicAddress, byteArrayOf(1, 2), classicTimestamp) }

    val sdkCommands = mapOf(
        1 to "070104", 2 to "07010e", 3 to "070101", 4 to "070102",
        5 to "070103", 6 to "07010d", 9 to "070109", 49 to "07010a",
    )
    for ((apiCommand, nativeConstant) in sdkCommands) {
        assertClassicBytes(classicHex(nativeConstant), codec.command(apiCommand))
    }
    for (unsupported in listOf(0, 7, 8, 10, 48, 50, 255)) {
        expectClassicFailure { codec.command(unsupported) }
    }

    val expectedStates = listOf(
        0xF0 to YadeaClassicState(true, true),
        0xF1 to YadeaClassicState(false, true),
        0xF2 to YadeaClassicState(false, false),
        0x7E to YadeaClassicState(null, null),
    )
    for ((marker, expected) in expectedStates) check(codec.state(classicStatus(marker)) == expected)
    check(codec.state(byteArrayOf(0, 1, 2, 3, 4)) == null)
    expectClassicFailure { codec.state(byteArrayOf(4, 2)) }

    check(classicCredentials().protocol == VehicleProtocol.YADEA_CLASSIC)
    expectClassicFailure { VehicleCredentials(VehicleProtocol.YADEA_CLASSIC, bluetoothKey = "0011223344556677") }
    expectClassicFailure { VehicleCredentials(VehicleProtocol.YADEA_CLASSIC, userId = "not-empty") }
    expectClassicFailure { VehicleCredentials(VehicleProtocol.YADEA_CLASSIC, k0 = "00".repeat(16)) }
    expectClassicFailure { VehicleCredentials(VehicleProtocol.YADEA_CLASSIC, k1 = "00".repeat(16)) }
    expectClassicFailure { vehicleDriver(classicCredentials(), ClassicFakeTransport()) }
    check(vehicleDriver(classicCredentials(), ClassicFakeTransport(), vehicleAddress = classicAddress) is YadeaClassicVehicleDriver)
    check(vehicleDriver(
        VehicleCredentials(VehicleProtocol.YADEA_TTP, bluetoothKey = "00112233445566778899aabbccddeeff"),
        ClassicFakeTransport(),
    ) is YadeaTtpVehicleDriver)
    expectClassicFailure {
        YadeaClassicVehicleDriver(
            VehicleCredentials(VehicleProtocol.YADEA_TTP, bluetoothKey = "00112233445566778899aabbccddeeff"),
            ClassicFakeTransport(), classicAddress,
        )
    }

    val unauthenticatedTransport = ClassicFakeTransport()
    val unauthenticated = classicDriver(unauthenticatedTransport)
    check(unauthenticated.unlock() == VehicleDriver.Result.NOT_AUTHORIZED)
    check(unauthenticated.lock() == VehicleDriver.Result.NOT_AUTHORIZED)
    check(unauthenticated.power(true) == VehicleDriver.Result.NOT_AUTHORIZED)
    check(unauthenticated.find() == VehicleDriver.Result.NOT_AUTHORIZED)
    expectClassicFailure { unauthenticated.setFeature(VehicleFeature.SEAT_LOCK, 1) }
    expectClassicFailure { unauthenticated.setting(YadeaSettingAction.ClassicColor(1, 2, 3)) }
    expectClassicFailure { unauthenticated.setting(YadeaSettingAction.ClassicDiagnosis) }
    expectClassicFailure { unauthenticated.setting(YadeaSettingAction.ClassicTripReset) }
    check(unauthenticatedTransport.commandWrites.isEmpty())

    val fragmentedAckTransport = ClassicFakeTransport().also { it.authenticationReadChunk = 1 }
    val authenticated = classicDriver(fragmentedAckTransport)
    authenticated.authenticate()
    check(authenticated.isAuthorized && authenticated.isLocked == true && authenticated.isPowered == true)
    check(fragmentedAckTransport.challengeReadCount == 1)
    assertClassicBytes(independentAuth, fragmentedAckTransport.authenticationWrites.single())
    check(fragmentedAckTransport.selectedChannels.containsAll(listOf(0, 1)))

    check(authenticated.unlock() == VehicleDriver.Result.CONFIRMED)
    check(authenticated.isLocked == false && authenticated.isPowered == true)
    assertClassicBytes(classicHex("070102"), fragmentedAckTransport.commandWrites.last())
    check(authenticated.power(false) == VehicleDriver.Result.CONFIRMED)
    check(authenticated.isPowered == false)
    assertClassicBytes(classicHex("07010e"), fragmentedAckTransport.commandWrites.last())
    check(authenticated.power(true) == VehicleDriver.Result.CONFIRMED)
    check(authenticated.isPowered == true)
    assertClassicBytes(classicHex("070104"), fragmentedAckTransport.commandWrites.last())
    check(authenticated.lock() == VehicleDriver.Result.CONFIRMED)
    check(authenticated.isLocked == true)
    assertClassicBytes(classicHex("070101"), fragmentedAckTransport.commandWrites.last())
    check(authenticated.find() == VehicleDriver.Result.CONFIRMED)
    assertClassicBytes(classicHex("070103"), fragmentedAckTransport.commandWrites.last())
    authenticated.setting(YadeaSettingAction.ClassicColor(255, 20, 30))
    assertClassicBytes(classicHex("27025a141e"), fragmentedAckTransport.commandWrites.last())
    authenticated.setting(YadeaSettingAction.ClassicColor(255, 99, 99))
    assertClassicBytes(classicHex("2702a96363"), fragmentedAckTransport.commandWrites.last())
    authenticated.setting(YadeaSettingAction.ClassicColor(255, 99, 100))
    assertClassicBytes(classicHex("2702ff6364"), fragmentedAckTransport.commandWrites.last())
    authenticated.setting(YadeaSettingAction.ClassicColor(255, 100, 99))
    assertClassicBytes(classicHex("2702ff6463"), fragmentedAckTransport.commandWrites.last())
    authenticated.setting(YadeaSettingAction.ClassicDiagnosis)
    assertClassicBytes(classicHex("07010d"), fragmentedAckTransport.commandWrites.last())
    authenticated.setting(YadeaSettingAction.ClassicTripReset)
    assertClassicBytes(classicHex("07010a"), fragmentedAckTransport.commandWrites.last())
    for (color in listOf(
        YadeaSettingAction.ClassicColor(-1, 0, 0),
        YadeaSettingAction.ClassicColor(256, 0, 0),
        YadeaSettingAction.ClassicColor(0, -1, 0),
        YadeaSettingAction.ClassicColor(0, 256, 0),
        YadeaSettingAction.ClassicColor(0, 0, -1),
        YadeaSettingAction.ClassicColor(0, 0, 256),
    )) expectClassicFailure { authenticated.setting(color) }
    val writesBeforeWrongProtocolAction = fragmentedAckTransport.commandWrites.size
    expectClassicFailure { authenticated.setting(YadeaSettingAction.Riding(1, 2, 3, 1)) }
    check(fragmentedAckTransport.commandWrites.size == writesBeforeWrongProtocolAction)
    check(authenticated.setFeature(VehicleFeature.SEAT_LOCK, 1) == FeatureValue(1, readBack = false))
    assertClassicBytes(classicHex("070109"), fragmentedAckTransport.commandWrites.last())
    check(VehicleFeature.SEAT_LOCK.supports(VehicleProtocol.YADEA_CLASSIC))
    check(!VehicleFeature.MUTE.supports(VehicleProtocol.YADEA_CLASSIC))
    expectClassicFailure { authenticated.setFeature(VehicleFeature.SEAT_LOCK, 0) }
    expectClassicFailure { authenticated.setFeature(VehicleFeature.MUTE, 1) }
    expectClassicFailure { authenticated.readFeature(VehicleFeature.SEAT_LOCK) }
    authenticated.close()

    val v1StyleChallenge = ByteArray(14).also { it[9] = 0x41; it[10] = 5 }
    val v1StyleTransport = ClassicFakeTransport(challenge = v1StyleChallenge)
    val v1StyleDriver = classicDriver(v1StyleTransport)
    v1StyleDriver.authenticate()
    check(v1StyleDriver.isAuthorized && v1StyleTransport.authenticationWrites.size == 1)
    v1StyleDriver.close()

    val shortClassicTransport = ClassicFakeTransport(challenge = classicHex("0102030405060708090a"))
    val shortClassic = classicDriver(shortClassicTransport)
    shortClassic.authenticate()
    check(shortClassic.isAuthorized)
    shortClassic.close()

    val ttpChallenge = classicHex("000102030405060708090a0b0c0d")
    val ttpChallengeTransport = ClassicFakeTransport(challenge = ttpChallenge)
    val ttpChallengeDriver = classicDriver(ttpChallengeTransport)
    expectClassicFailure { ttpChallengeDriver.authenticate() }
    check(ttpChallengeTransport.authenticationWrites.isEmpty() && ttpChallengeTransport.closed)
    val unclassifiedChallenge = ByteArray(11) { 0x22 }
    val unclassifiedTransport = ClassicFakeTransport(challenge = unclassifiedChallenge)
    expectClassicFailure { classicDriver(unclassifiedTransport).authenticate() }
    check(unclassifiedTransport.authenticationWrites.isEmpty())

    for (badReply in listOf(classicHex("5a9601"), classicHex("000000"), classicHex("5a96"))) {
        val transport = ClassicFakeTransport(authenticationReply = badReply)
        val driver = classicDriver(transport)
        expectClassicFailure { driver.authenticate() }
        check(!driver.isAuthorized && transport.closed)
    }
    val invalidAddressTransport = ClassicFakeTransport()
    expectClassicFailure { classicDriver(invalidAddressTransport, "00:11:22:33:44:GG").authenticate() }
    check(invalidAddressTransport.authenticationWrites.isEmpty() && invalidAddressTransport.closed)

    val staleTransport = ClassicFakeTransport().also { it.rejectControlChanges = true }
    val staleDriver = classicDriver(staleTransport)
    staleDriver.authenticate()
    check(staleDriver.unlock() == VehicleDriver.Result.FAILED)
    check(staleDriver.isAuthorized && staleDriver.isLocked == true)
    check(staleTransport.commandWrites.count { it.contentEquals(classicHex("070102")) } == 1)
    staleDriver.close()

    val unknownTransport = ClassicFakeTransport()
    val unknownDriver = classicDriver(unknownTransport)
    unknownDriver.authenticate()
    unknownTransport.unknownStatus = true
    check(unknownDriver.unlock() == VehicleDriver.Result.FAILED)
    check(!unknownDriver.isAuthorized && unknownTransport.closed)
    println("PASS YADEA Classic protocol checks")
}
