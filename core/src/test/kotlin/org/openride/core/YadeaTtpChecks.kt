package org.openride.core

import java.time.LocalDateTime
import java.util.concurrent.TimeoutException

private fun ttpHex(value: String): ByteArray = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun assertTtpBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Expected " + expected.joinToString("") { "%02x".format(it.toInt() and 255) } +
            ", got " + actual.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

private fun expectTtpFailure(action: () -> Unit) {
    check(runCatching(action).isFailure) { "Expected the TTP operation to fail" }
}

private data class TtpFixtureState(val lockField: Int, val powerField: Int)

/** Builds the notification envelope independently from YadeaTtpCodec.decodeState. */
private fun ttpStateFrame(lockField: Int, powerField: Int, size: Int = 82): ByteArray {
    require(size >= 12)
    val frame = ByteArray(size)
    frame[0] = 0x59
    frame[1] = 0x44
    frame[2] = 0x3E
    frame[3] = (size - 7).toByte()
    if (size > 8) frame[8] = lockField.toByte()
    if (size > 78) frame[78] = powerField.toByte()
    val checksumOffset = size - 3
    frame[checksumOffset] = (2 until checksumOffset).sumOf { frame[it].toInt() and 255 }.toByte()
    frame[size - 2] = 0x4B
    frame[size - 1] = 0x4A
    return frame
}

private class TtpFakeTransport(
    private val challenge: ByteArray = ttpHex("000102030405060708090a0b0c0d"),
    private val authenticationAck: ByteArray? = ttpHex("5a96000000"),
    initialLockField: Int = 1,
    initialPowerField: Int = 8,
    private val responseStates: List<TtpFixtureState> = emptyList(),
    private val readChunk: Int = 4096,
    private val coalesceStateReplies: Boolean = false,
    applyControlChangesInitially: Boolean = true,
) : VehicleTransport {
    private var incoming = byteArrayOf()
    private var lockField = initialLockField
    private var powerField = initialPowerField
    private var stateQueryIndex = 0
    var applyControlChanges = applyControlChangesInitially
    var dropStateQueries = false
    var connected = false
        private set
    var closed = false
        private set
    var challengeReadCount = 0
        private set
    val selectedChannels = mutableListOf<Int>()
    val authenticationWrites = mutableListOf<ByteArray>()
    val commandWrites = mutableListOf<ByteArray>()
    val stateQueryCount: Int get() = stateQueryIndex
    val decodedCommands: List<Int> get() = commandWrites.map(::commandOf)

    init { require(readChunk > 0) }

    override fun connect() {
        check(!closed)
        connected = true
    }

    override fun selectChannel(channel: Int) {
        check(connected)
        require(channel in 0..1)
        selectedChannels += channel
    }

    override fun readValue(): ByteArray {
        check(connected)
        challengeReadCount++
        return challenge.copyOf()
    }

    override fun write(packet: ByteArray) {
        check(connected && !closed)
        if (packet.size >= 2 && packet[0] == 0x59.toByte() && packet[1] == 0x44.toByte()) {
            check(selectedChannels.last() == 1)
            commandWrites += packet.copyOf()
            val command = commandOf(packet)
            when (command) {
                1 -> if (applyControlChanges) powerField = 0
                2 -> if (applyControlChanges) powerField = 8
                3 -> if (applyControlChanges) lockField = 1
                4 -> if (applyControlChanges) lockField = 0
                5, 6, 9, 13 -> Unit
                else -> error("Unexpected TTP command")
            }
            if (command == 13 && !dropStateQueries) {
                val next = if (responseStates.isEmpty()) TtpFixtureState(lockField, powerField)
                    else responseStates[minOf(stateQueryIndex, responseStates.lastIndex)]
                stateQueryIndex++
                enqueue(ttpStateFrame(next.lockField, next.powerField))
                if (coalesceStateReplies) {
                    val alternate = TtpFixtureState(if (next.lockField == 0) 1 else 0,
                        if (next.powerField == 0) 8 else 0)
                    enqueue(ttpStateFrame(alternate.lockField, alternate.powerField))
                }
            }
        } else {
            check(selectedChannels.last() == 0)
            authenticationWrites += packet.copyOf()
            authenticationAck?.let(::enqueue)
        }
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0)
        if (incoming.isEmpty()) throw TimeoutException("No TTP notification arrived")
        val count = minOf(readChunk, incoming.size)
        return incoming.copyOfRange(0, count).also { incoming = incoming.copyOfRange(count, incoming.size) }
    }

    override fun discardResponses() { incoming = byteArrayOf() }

    override fun close() {
        closed = true
        connected = false
    }

    private fun enqueue(bytes: ByteArray) { incoming += bytes }

    private fun commandOf(packet: ByteArray): Int {
        check(packet.size == 37 && packet[2] == 0x3E.toByte() && packet[3] == 30.toByte())
        val mode = (packet[8].toInt() and 0xC0) ushr 6
        return when {
            (packet[10].toInt() and 255) == 0xFD -> 5
            mode == 1 -> 13
            else -> when (packet[11].toInt() and 255) {
                2 -> 1
                3 -> 2
                0 -> 3
                1 -> 4
                4 -> 6
                7 -> 9
                else -> error("Unknown TTP command parameter")
            }
        }
    }
}

private fun ttpCredentials(bindingType: Int = 1) = VehicleCredentials(
    VehicleProtocol.YADEA_TTP,
    bluetoothKey = "00112233445566778899aabbccddeeff",
    bindingType = bindingType,
)

private fun ttpDriver(
    transport: TtpFakeTransport,
    credentials: VehicleCredentials = ttpCredentials(),
    timeoutMs: Long = 800,
) = YadeaTtpVehicleDriver(
    credentials,
    transport,
    timeoutMs,
    clock = { LocalDateTime.of(2026, 11, 30, 16, 21, 18) },
)

fun runYadeaTtpChecks() {
    val codec = YadeaTtpCodec()
    val token = ttpHex("00112233445566778899aabbccddeeff")
    val timestamp = LocalDateTime.of(2026, 11, 30, 16, 21, 18)

    val officialCommands = listOf(
        1 to "59443e1e01000808c8ffff02ffffffffffffffffffffffffffffffffffffffffffff1f4b4a",
        2 to "59443e1e01000808c8ffff03ffffffffffffffffffffffffffffffffffffffffffff204b4a",
        3 to "59443e1e01000808c8ffff00ffffffffffffffffffffffffffffffffffffffffffff1d4b4a",
        4 to "59443e1e01000808c8ffff01ffffffffffffffffffffffffffffffffffffffffffff1e4b4a",
        5 to "59443e1e01000808c8fffdffffffffffffffffffffffffffffffffffffffffffffff1a4b4a",
        6 to "59443e1e01000808c8ffff04ffffffffffffffffffffffffffffffffffffffffffff214b4a",
        9 to "59443e1e01000808c8ffff07ffffffffffffffffffffffffffffffffffffffffffff244b4a",
        13 to "59443e1e0100080848ffffffffffffffffffffffffffffffffffffffffffffffffff9c4b4a",
    )
    for ((command, expected) in officialCommands) {
        assertTtpBytes(ttpHex(expected), codec.command(command))
    }
    assertTtpBytes(
        ttpHex("00112233445566778899aabbccddeeff2611301621187f10ffffffffffffffb8"),
        codec.authentication(token, timestamp),
    )
    expectTtpFailure { codec.command(8) }
    expectTtpFailure { codec.command(1, 8) }
    expectTtpFailure { codec.authentication(ByteArray(15), timestamp) }

    check(ttpCredentials(bindingType = 0).bindingType == 0)
    check(ttpCredentials(bindingType = 7).bindingType == 7)
    expectTtpFailure { VehicleCredentials(VehicleProtocol.YADEA_TTP, bluetoothKey = "0011", bindingType = 1) }
    expectTtpFailure { ttpCredentials(bindingType = -1) }
    expectTtpFailure { ttpCredentials(bindingType = 8) }
    val factoryTransport = TtpFakeTransport()
    check(vehicleDriver(ttpCredentials(), factoryTransport) is YadeaTtpVehicleDriver)
    val aimaCredentials = VehicleCredentials(VehicleProtocol.V2, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
    check(vehicleDriver(aimaCredentials, factoryTransport) is AimaVehicleDriver)

    check(VehicleFeature.SEAT_LOCK.supports(VehicleProtocol.YADEA_TTP))
    check(!VehicleFeature.BOOT_LOCK.supports(VehicleProtocol.YADEA_TTP))
    check(!VehicleFeature.MUTE.supports(VehicleProtocol.YADEA_TTP))

    val unauthTransport = TtpFakeTransport()
    val unauth = ttpDriver(unauthTransport)
    check(unauth.unlock() == VehicleDriver.Result.NOT_AUTHORIZED)
    check(unauth.lock() == VehicleDriver.Result.NOT_AUTHORIZED)
    check(unauth.power(true) == VehicleDriver.Result.NOT_AUTHORIZED)
    check(unauth.find() == VehicleDriver.Result.NOT_AUTHORIZED)
    expectTtpFailure { unauth.setFeature(VehicleFeature.SEAT_LOCK, 1) }
    expectTtpFailure { unauth.setFeature(VehicleFeature.MUTE, 1) }
    check(unauthTransport.commandWrites.isEmpty())

    val fragmentedTransport = TtpFakeTransport(readChunk = 2, coalesceStateReplies = true)
    val authenticated = ttpDriver(fragmentedTransport)
    authenticated.authenticate()
    check(authenticated.isAuthorized && authenticated.isLocked == true && authenticated.isPowered == false)
    check(fragmentedTransport.challengeReadCount == 1)
    assertTtpBytes(ttpHex("00112233445566778899aabbccddeeff2611301621187f10ffffffffffffffb8"),
        fragmentedTransport.authenticationWrites.single())
    check(fragmentedTransport.selectedChannels.containsAll(listOf(0, 1)))
    check(authenticated.unlock() == VehicleDriver.Result.CONFIRMED && authenticated.isLocked == false)
    check(authenticated.lock() == VehicleDriver.Result.CONFIRMED && authenticated.isLocked == true)
    check(authenticated.power(true) == VehicleDriver.Result.CONFIRMED && authenticated.isPowered == true)
    check(authenticated.power(false) == VehicleDriver.Result.CONFIRMED && authenticated.isPowered == false)
    check(authenticated.find() == VehicleDriver.Result.CONFIRMED)
    check(authenticated.setFeature(VehicleFeature.SEAT_LOCK, 1) == FeatureValue(1, readBack = false))
    check(9 in fragmentedTransport.decodedCommands)
    val writesBeforeUnsupported = fragmentedTransport.commandWrites.size
    expectTtpFailure { authenticated.setFeature(VehicleFeature.MUTE, 1) }
    expectTtpFailure { authenticated.setFeature(VehicleFeature.SEAT_LOCK, 0) }
    expectTtpFailure { authenticated.readFeature(VehicleFeature.SEAT_LOCK) }
    check(fragmentedTransport.commandWrites.size == writesBeforeUnsupported)
    authenticated.close()

    val badAckCases = listOf(
        ttpHex("5a96000001"),
        ttpHex("0000000000"),
    )
    for (ack in badAckCases) {
        val transport = TtpFakeTransport(authenticationAck = ack)
        val driver = ttpDriver(transport)
        expectTtpFailure { driver.authenticate() }
        check(!driver.isAuthorized && transport.closed)
    }
    val noAckTransport = TtpFakeTransport(authenticationAck = null)
    val noAckDriver = ttpDriver(noAckTransport, timeoutMs = 100)
    expectTtpFailure { noAckDriver.authenticate() }
    check(!noAckDriver.isAuthorized && noAckTransport.closed)

    val rejectedChallenge = ttpHex("000102030405060708090a0b0c0d").also { it[9] = 0x41; it[10] = 5 }
    val rejectedChallengeTransport = TtpFakeTransport(challenge = rejectedChallenge)
    val rejectedChallengeDriver = ttpDriver(rejectedChallengeTransport)
    expectTtpFailure { rejectedChallengeDriver.authenticate() }
    check(rejectedChallengeTransport.authenticationWrites.isEmpty() && rejectedChallengeTransport.closed)
    val shortChallengeTransport = TtpFakeTransport(challenge = ByteArray(10))
    expectTtpFailure { ttpDriver(shortChallengeTransport).authenticate() }
    check(shortChallengeTransport.authenticationWrites.isEmpty())

    val stateCodec = YadeaTtpCodec()
    for ((field, expected) in listOf(0 to false, 1 to true, 3 to true, 2 to null)) {
        check(stateCodec.decodeState(ttpStateFrame(field, 0)).locked == expected)
    }
    for ((field, expected) in listOf(0 to true, 7 to true, 8 to false, 16 to false, 17 to null)) {
        check(stateCodec.decodeState(ttpStateFrame(0, field)).powered == expected)
    }
    check(stateCodec.decodeState(ttpStateFrame(0, 7, size = 81)).powered == null)

    val firstFrame = ttpStateFrame(0, 0)
    val secondFrame = ttpStateFrame(1, 8)
    val frameAssembler = YadeaTtpFrames()
    check(frameAssembler.append(firstFrame.copyOfRange(0, 19)).isEmpty())
    val assembled = frameAssembler.append(firstFrame.copyOfRange(19, firstFrame.size) + secondFrame)
    check(assembled.size == 2)
    assertTtpBytes(firstFrame, assembled[0])
    assertTtpBytes(secondFrame, assembled[1])

    val validStatus = ttpStateFrame(1, 8)
    expectTtpFailure { stateCodec.decodeState(validStatus.copyOfRange(0, validStatus.size - 1)) }
    expectTtpFailure { stateCodec.decodeState(validStatus.copyOf().also { it[3] = (it[3].toInt() - 1).toByte() }) }
    expectTtpFailure { stateCodec.decodeState(validStatus.copyOf().also { it[24] = (it[24].toInt() xor 1).toByte() }) }
    expectTtpFailure { stateCodec.decodeState(validStatus.copyOf().also { it[it.lastIndex] = 0 }) }
    expectTtpFailure { stateCodec.decodeState(ByteArray(11)) }
    expectTtpFailure { YadeaTtpFrames().append(byteArrayOf(0, 1, 2, 3)) }

    val delayedStates = listOf(TtpFixtureState(1, 8), TtpFixtureState(1, 8), TtpFixtureState(0, 8))
    val delayedTransport = TtpFakeTransport(responseStates = delayedStates)
    val delayedDriver = ttpDriver(delayedTransport)
    delayedDriver.authenticate()
    check(delayedDriver.unlock() == VehicleDriver.Result.CONFIRMED)
    check(delayedDriver.isLocked == false && delayedTransport.stateQueryCount == 3)
    delayedDriver.close()

    val staleStates = listOf(TtpFixtureState(1, 8), TtpFixtureState(1, 8))
    val staleTransport = TtpFakeTransport(responseStates = staleStates)
    val staleDriver = ttpDriver(staleTransport)
    staleDriver.authenticate()
    check(staleDriver.unlock() == VehicleDriver.Result.FAILED)
    check(staleDriver.isLocked == true && staleDriver.isAuthorized)
    staleDriver.close()

    val unknownTransport = TtpFakeTransport(initialLockField = 2, initialPowerField = 17,
        applyControlChangesInitially = false)
    val unknownDriver = ttpDriver(unknownTransport)
    unknownDriver.authenticate()
    check(unknownDriver.isLocked == null && unknownDriver.isPowered == null)
    check(unknownDriver.unlock() == VehicleDriver.Result.FAILED)
    check(unknownDriver.isLocked == null && unknownDriver.isAuthorized)
    unknownDriver.close()

    val timeoutTransport = TtpFakeTransport()
    val timeoutDriver = ttpDriver(timeoutTransport)
    timeoutDriver.authenticate()
    timeoutTransport.dropStateQueries = true
    check(timeoutDriver.power(true) == VehicleDriver.Result.FAILED)
    check(!timeoutDriver.isAuthorized && timeoutTransport.closed)
    println("PASS YADEA TTP protocol checks")
}
