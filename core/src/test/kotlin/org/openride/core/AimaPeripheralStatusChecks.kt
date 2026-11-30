package org.openride.core

import java.security.MessageDigest
import java.util.concurrent.TimeoutException

private fun statusTestBytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

private fun statusTestExpectFailure(block: () -> Any?): Throwable =
    checkNotNull(runCatching(block).exceptionOrNull()) { "Expected operation to fail" }

private data class StatusTestRequest(val channel: Int, val command: Int, val data: ByteArray)

/** A small authenticated standard-protocol peer whose peripheral payloads are fixed test vectors. */
private class AimaPeripheralStatusFake : VehicleTransport {
    private val codec = AimaStandardCodec()
    private val ownerKey = statusTestBytes(0x00,0x11,0x22,0x33,0x44,0x55,0x66,0x77,
        0x88,0x99,0xAA,0xBB,0xCC,0xDD,0xEE,0xFF)
    private val challenge = statusTestBytes(0x10,0x11,0x12,0x13,0x14,0x15,0x16,0x17,
        0x18,0x19,0x1A,0x1B,0x1C,0x1D,0x1E,0x1F)
    private var key: ByteArray? = null
    private var channel = 0
    private var pending = byteArrayOf()
    private var connected = false

    val requests = mutableListOf<StatusTestRequest>()
    var queryReplies: (StatusTestRequest) -> List<ByteArray> = { request ->
        when (request.command) {
            59 -> listOf(statusTestBytes(request.data[0].toInt() and 255))
            58 -> listOf(statusTestBytes(request.data[0].toInt() and 255, request.data[1].toInt() and 255))
            63 -> if ((request.data[0].toInt() and 255) == 0)
                listOf(statusTestBytes(2,1,2,3,4,0)) else listOf(statusTestBytes(1,4,30,3))
            33 -> listOf(statusTestBytes(1,2,3))
            54 -> listOf(statusTestRadarVector())
            else -> error("Unexpected status query ${request.command}")
        }
    }
    var settingAck: (StatusTestRequest) -> ByteArray = { statusTestBytes(0) }
    var readChunkSize: Int = 0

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
            channel == 1 || channel == 2 -> checkNotNull(key)
            else -> error("Unexpected encrypted channel $channel")
        }
        val message = codec.decode(packet, requestKey, requireEncryption = encrypted)
        val request = StatusTestRequest(channel, message.command, message.data)
        requests += request

        val replies = when {
            channel == 0 && message.command == 5 -> emptyList()
            channel == 0 && message.command == 3 -> {
                check(encrypted && message.data.contentEquals(byteArrayOf(0)))
                key = MessageDigest.getInstance("SHA-256")
                    .digest(ownerKey + challenge).copyOf(16)
                listOf(codec.encode(message.command or 0x80, challenge, ownerKey))
            }
            channel == 2 && message.command == 8 ->
                listOf(codec.encode(message.command or 0x80, statusTestBytes(1), checkNotNull(key)))
            channel == 2 && message.command == 2 ->
                listOf(codec.encode(message.command or 0x80, statusTestBytes(0), checkNotNull(key)))
            channel == 2 -> queryReplies(request).map {
                codec.encode(message.command or 0x80, it, checkNotNull(key))
            }
            channel == 1 -> listOf(codec.encode(
                message.command or 0x80, settingAck(request), checkNotNull(key),
            ))
            else -> error("Unexpected request: channel=$channel command=${message.command}")
        }
        replies.forEach { pending += it }
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0)
        if (pending.isEmpty()) throw TimeoutException("No fake response queued")
        val count = if (readChunkSize <= 0) pending.size else minOf(readChunkSize, pending.size)
        return pending.copyOfRange(0, count).also { pending = pending.copyOfRange(count, pending.size) }
    }

    override fun close() {
        connected = false
    }
}

private fun statusTestRadarVector(): ByteArray {
    val data = ByteArray(53) { 0xFA.toByte() }
    val vector = statusTestBytes(
        0x01,0x23,0x04,0x56,0x07,0x89,0x00,0x42,
        0x10,0x01,0x02,0x34,0x05,0x67,0x08,0x90,
        0x00,0x10,0x00,0x20,0x00,0x30,0x00,0x40,
        0xFA,0xFB,0xFC,0xFD,0xFE,0xFA,0xFB,0xFC,
        0xFD,0xFE,0xFA,0xFB,0xFC,0xFD,0xFE,0xFA,
        0x02,0x46,0x03,0x57,0x04,0x68,0x05,0x79,
        3,15,127,250,77,
    )
    check(vector.size == data.size)
    vector.copyInto(data)
    return data
}

private fun statusTestDriver(transport: AimaPeripheralStatusFake): AimaStandardVehicleDriver =
    AimaStandardVehicleDriver(
        VehicleCredentials(VehicleProtocol.STANDARD, k1 = "00112233445566778899AABBCCDDEEFF"),
        transport,
        timeoutMs = 500,
    ).also { it.authenticate() }

private fun statusTestExpectBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Expected ${expected.joinToString("") { "%02X".format(it.toInt() and 255) }}, got " +
            actual.joinToString("") { "%02X".format(it.toInt() and 255) }
    }
}

private fun aimaRgbStatusVectors() {
    check(AimaPeripheralStatusCodec.rgb(statusTestBytes(1)) == AimaPeripheralStatus.Rgb(1))
    check(AimaPeripheralStatusCodec.rgb(statusTestBytes(1,5,2)) ==
        AimaPeripheralStatus.Rgb(1, colorIndex=5, effect=2))

    // The SDK's six/seven/eight-byte records place B, G, R at wire offsets 1, 2, 3.
    val six = AimaPeripheralStatusCodec.rgb(statusTestBytes(1,0x11,0x22,0x33,0x44,0x55))
    check(six == AimaPeripheralStatus.Rgb(1,red=0x33,green=0x22,blue=0x11,effect=0x44,theme=0x55))
    val seven = AimaPeripheralStatusCodec.rgb(statusTestBytes(2,0x11,0x22,0x33,0x44,0x55,0x66))
    check(seven == AimaPeripheralStatus.Rgb(2,red=0x33,green=0x22,blue=0x11,effect=0x44,theme=0x55))
    val eight = AimaPeripheralStatusCodec.rgb(statusTestBytes(2,0x11,0x22,0x33,0x44,0x55,0x66,0x77))
    check(eight == AimaPeripheralStatus.Rgb(
        2,red=0x33,green=0x22,blue=0x11,effect=0x44,theme=0x77,mode=0x55,energySaving=0x66,
    ))
    val nine = AimaPeripheralStatusCodec.rgb(statusTestBytes(3,0x10,1,4,0,0,0,2,5))
    check(nine == AimaPeripheralStatus.Rgb(3,colorIndex=0x10,effect=1,theme=2,mode=5))

    for (bad in listOf(byteArrayOf(),statusTestBytes(1,2),statusTestBytes(1,2,3,4,5),
        statusTestBytes(0),statusTestBytes(5))) {
        statusTestExpectFailure { AimaPeripheralStatusCodec.rgb(bad) }
    }
}

private fun aimaMatrixStatusVectors() {
    val panelOne = AimaPeripheralStatusCodec.matrix(
        statusTestBytes(1,0,0x34,0x12,0x78,0x56,0xBC,0x9A),
    )
    check(panelOne == AimaPeripheralStatus.Matrix(normal=0x1234,boot=0x5678,off=0x9ABC))

    val panelTwo = AimaPeripheralStatusCodec.matrix(
        statusTestBytes(2,0,0x34,0x12,0x78,0x56,0xBC,0x9A,70,1,55,2,3,4),
    )
    check(panelTwo == AimaPeripheralStatus.Matrix(
        normal=0x1234,boot=0x5678,off=0x9ABC,brightness=70,workMode=1,
        bluetoothVolume=55,energyMode=2,firstTaskRemaining=3,secondTaskRemaining=4,
    ))

    val patterns = AimaPeripheralStatusCodec.matrix(statusTestBytes(2,1,0x34,0x12,0x78,0x56))
    check(patterns == AimaPeripheralStatus.Matrix(patterns=listOf(0x1234,0x5678)))
    val storage = AimaPeripheralStatusCodec.matrix(statusTestBytes(2,2,0x34,0x12))
    check(storage == AimaPeripheralStatus.Matrix(storage=0x1234))
    for (subtype in listOf(96,97,98)) {
        val task = AimaPeripheralStatusCodec.matrix(
            statusTestBytes(2,subtype,3,0x34,0x12,0x78,0x56,0xBC,0x9A),
        )
        check(task == AimaPeripheralStatus.Matrix(
            repeatCount=3,time=0x1234,frequency=0x5678,patterns=listOf(0x9ABC),
        )) { "Wrong matrix task parsing for subtype $subtype: $task" }
    }

    statusTestExpectFailure { AimaPeripheralStatusCodec.matrix(statusTestBytes(2,1,0x34)) }
    statusTestExpectFailure { AimaPeripheralStatusCodec.matrix(statusTestBytes(2,2,0x34)) }
    statusTestExpectFailure { AimaPeripheralStatusCodec.matrix(statusTestBytes(2,99)) }
    statusTestExpectFailure { AimaPeripheralStatusCodec.matrix(statusTestBytes(2,96,1,2,3,4,5,6)) }
    statusTestExpectFailure { AimaPeripheralRead(AimaPeripheralQuery.MATRIX,1,96) }
}

private fun aimaVoiceAndDrivingStatusVectors() {
    val voice = AimaPeripheralStatusCodec.voice(
        statusTestBytes(2,1,2,3,4,0),
        statusTestBytes(1,4,30,3),
    )
    check(voice == AimaPeripheralStatus.Voice(
        workMode=1,networkMode=2,workStatus=3,signal=4,
        dialogueSeconds=30,timbre=3,bluetoothNetworkMode=4,
    ))
    statusTestExpectFailure { AimaPeripheralStatusCodec.voice(statusTestBytes(1,1,2,3,4,0),statusTestBytes(1,0,2,3)) }
    statusTestExpectFailure { AimaPeripheralStatusCodec.voice(statusTestBytes(2,1),statusTestBytes(1,0,2,3)) }
    statusTestExpectFailure { AimaPeripheralStatusCodec.voice(statusTestBytes(2,1,2,3,4,0),statusTestBytes(2,0,2,3)) }

    check(AimaPeripheralStatusCodec.driving(statusTestBytes(1)) ==
        AimaPeripheralStatus.Driving(automatic=true,weather=null,road=null))
    check(AimaPeripheralStatusCodec.driving(statusTestBytes(0,1,2,0)) ==
        AimaPeripheralStatus.Driving(automatic=false,weather=1,road=2))
    check(AimaPeripheralStatusCodec.driving(statusTestBytes(2,3,3)) ==
        AimaPeripheralStatus.Driving(automatic=false,weather=3,road=3))
    check(AimaPeripheralStatusCodec.driving(statusTestBytes(9,4,0)) ==
        AimaPeripheralStatus.Driving(automatic=null,weather=null,road=0))
    statusTestExpectFailure { AimaPeripheralStatusCodec.driving(byteArrayOf()) }
}

private fun aimaRadarStatusVector(): AimaPeripheralStatus.Radar {
    val data = statusTestRadarVector()
    val radar = AimaPeripheralStatusCodec.radar(data)
    check(radar.distance == AimaPeripheralStatus.RadarRange(12.3,45.6,78.9,4.2))
    check(radar.width == AimaPeripheralStatus.RadarRange(100.1,23.4,56.7,89.0))
    check(radar.blindArea == AimaPeripheralStatus.RadarRange(1.0,2.0,3.0,4.0))
    check(radar.sides == AimaPeripheralStatus.RadarRange(24.6,35.7,46.8,57.9))
    check(radar.angle == AimaPeripheralStatus.RadarRange(3.0,15.0,127.0,250.0))
    check(radar.brightness == 77)

    statusTestExpectFailure { AimaPeripheralStatusCodec.radar(data.copyOf(52)) }
    val invalidBcd = data.copyOf().also { it[0] = 0xFA.toByte() }
    statusTestExpectFailure { AimaPeripheralStatusCodec.radar(invalidBcd) }
    return radar
}

private fun aimaPeripheralReadCommandsAndFiltering() {
    val transport = AimaPeripheralStatusFake()
    val driver = statusTestDriver(transport)
    transport.readChunkSize = 7

    val rgbReply = statusTestBytes(3,0x01,0x02,0x30,0x04,0x05)
    transport.queryReplies = { request ->
        if (request.command == 59) listOf(rgbReply) else error("Unexpected command ${request.command}")
    }
    val rgb = driver.setting(AimaSettingAction.ReadPeripheral(AimaPeripheralRead(AimaPeripheralQuery.RGB,3))).peripheral
    check(rgb?.first == AimaPeripheralRead(AimaPeripheralQuery.RGB,3))
    check(rgb?.second == AimaPeripheralStatus.Rgb(3,red=0x30,green=2,blue=1,effect=4,theme=5))
    val rgbRequest = transport.requests.last()
    check(rgbRequest.channel == 2 && rgbRequest.command == 59)
    statusTestExpectBytes(statusTestBytes(3),rgbRequest.data)

    val wrongSubtype = statusTestBytes(2,96,1,1,0,2,0,3,0)
    val matchedSubtype = statusTestBytes(2,97,4,0x34,0x12,0x78,0x56,0xBC,0x9A)
    transport.queryReplies = { request ->
        check(request.command == 58)
        listOf(wrongSubtype,matchedSubtype)
    }
    val matrix = driver.setting(AimaSettingAction.ReadPeripheral(
        AimaPeripheralRead(AimaPeripheralQuery.MATRIX,2,97),
    )).peripheral
    check(matrix?.first == AimaPeripheralRead(AimaPeripheralQuery.MATRIX,2,97))
    check(matrix?.second == AimaPeripheralStatus.Matrix(
        repeatCount=4,time=0x1234,frequency=0x5678,patterns=listOf(0x9ABC),
    ))
    val matrixRequest = transport.requests.last()
    check(matrixRequest.channel == 2 && matrixRequest.command == 58)
    statusTestExpectBytes(statusTestBytes(2,97),matrixRequest.data)

    val voiceResponses = mutableListOf<ByteArray>()
    transport.queryReplies = { request ->
        check(request.command == 63)
        if ((request.data[0].toInt() and 255) == 0) {
            voiceResponses += request.data
            listOf(statusTestBytes(2,1,2,3,4,0))
        } else {
            voiceResponses += request.data
            listOf(statusTestBytes(1,4,30,3))
        }
    }
    val voice = driver.setting(AimaSettingAction.ReadPeripheral(
        AimaPeripheralRead(AimaPeripheralQuery.VOICE),
    )).peripheral
    check(voice?.second == AimaPeripheralStatus.Voice(1,2,3,4,30,3,4))
    check(voiceResponses.size == 2)
    statusTestExpectBytes(statusTestBytes(0),voiceResponses[0])
    statusTestExpectBytes(statusTestBytes(1),voiceResponses[1])

    transport.queryReplies = { request ->
        check(request.command == 33 && request.data.isEmpty())
        listOf(statusTestBytes(1))
    }
    val legacyDriving = driver.setting(AimaSettingAction.ReadPeripheral(
        AimaPeripheralRead(AimaPeripheralQuery.DRIVING),
    )).peripheral
    check(legacyDriving?.second == AimaPeripheralStatus.Driving(true,null,null))
    check(transport.requests.last().channel == 2 && transport.requests.last().data.isEmpty())

    transport.queryReplies = { request ->
        check(request.command == 54 && request.data.isEmpty())
        listOf(statusTestRadarVector())
    }
    val radar = driver.setting(AimaSettingAction.ReadPeripheral(
        AimaPeripheralRead(AimaPeripheralQuery.RADAR),
    )).peripheral
    check(radar?.first == AimaPeripheralRead(AimaPeripheralQuery.RADAR))
    check(radar?.second is AimaPeripheralStatus.Radar)
    check(transport.requests.last().channel == 2 && transport.requests.last().command == 54)
    check(transport.requests.last().data.isEmpty())
    driver.close()

    val unauthenticatedTransport = AimaPeripheralStatusFake()
    val unauthenticated = AimaStandardVehicleDriver(
        VehicleCredentials(VehicleProtocol.STANDARD,k1="00112233445566778899AABBCCDDEEFF"),
        unauthenticatedTransport,
        timeoutMs=100,
    )
    statusTestExpectFailure {
        unauthenticated.setting(AimaSettingAction.ReadPeripheral(AimaPeripheralRead(AimaPeripheralQuery.RADAR)))
    }
    check(unauthenticatedTransport.requests.isEmpty())
}

private fun aimaPeripheralSettingCommandsAndAcknowledgements() {
    val transport = AimaPeripheralStatusFake()
    val driver = statusTestDriver(transport)

    val sourceModes = listOf(
        AimaPeripheralSetting.AvailableModes(true,false,false,false,false) to statusTestBytes(33,0x01),
        AimaPeripheralSetting.AvailableModes(false,true,false,false,false) to statusTestBytes(33,0x02),
        AimaPeripheralSetting.AvailableModes(false,false,true,false,false) to statusTestBytes(33,0x04),
        AimaPeripheralSetting.AvailableModes(false,false,false,true,false) to statusTestBytes(33,0x08),
        AimaPeripheralSetting.AvailableModes(false,false,false,false,true) to statusTestBytes(33,0x10),
        AimaPeripheralSetting.AvailableModes(true,false,true,false,true) to statusTestBytes(33,0x15),
    )
    sourceModes.forEach { (setting,expected) -> statusTestExpectBytes(expected,setting.payload()) }

    val driving = AimaPeripheralSetting.DrivingConditions(automatic=true,weather=2,road=3)
    statusTestExpectBytes(statusTestBytes(1,2,3,0),driving.payload())
    transport.queryReplies = { request ->
        check(request.channel == 2 && request.command == 33 && request.data.isEmpty())
        listOf(statusTestBytes(1,2,3))
    }
    val result = driver.setting(AimaSettingAction.WritePeripheral(driving))
    check(result.peripheralStatus == 0)
    check(result.peripheral == (AimaPeripheralRead(AimaPeripheralQuery.DRIVING) to
        AimaPeripheralStatus.Driving(true,2,3)))
    val command = transport.requests.first { it.channel == 1 && it.command == 33 }
    statusTestExpectBytes(statusTestBytes(1,2,3,0),command.data)
    check(transport.requests.last().channel == 2 && transport.requests.last().command == 33)

    val modeSetting = sourceModes.last().first
    check(driver.writePeripheral(modeSetting) == 0)
    val modeCommand = transport.requests.last()
    check(modeCommand.channel == 1 && modeCommand.command == 47)
    statusTestExpectBytes(statusTestBytes(33,0x15),modeCommand.data)

    statusTestExpectFailure { AimaPeripheralSetting.DrivingConditions(false,-1,0).payload() }
    statusTestExpectFailure { AimaPeripheralSetting.DrivingConditions(false,0,4).payload() }
    statusTestExpectFailure { AimaPeripheralSetting.AvailableModes(false,false,false,false,false).payload() }

    transport.settingAck = { statusTestBytes(6) }
    val rejectedDriving = statusTestExpectFailure { driver.writePeripheral(driving) }
    check(rejectedDriving is VehicleCommandRejected && rejectedDriving.status == 6)
    val rejectedModes = statusTestExpectFailure { driver.writePeripheral(modeSetting) }
    check(rejectedModes is VehicleCommandRejected && rejectedModes.status == 6)
    driver.close()
}

fun runAimaPeripheralStatusChecks() {
    aimaRgbStatusVectors()
    println("PASS AIMA RGB status lengths and BGR channel order")
    aimaMatrixStatusVectors()
    println("PASS AIMA matrix current, pattern, storage, and task status layouts")
    aimaVoiceAndDrivingStatusVectors()
    println("PASS AIMA voice reply forms and driving status variants")
    val radar = aimaRadarStatusVector()
    check(radar.distance.current == 4.2 && radar.width.default == 56.7)
    println("PASS AIMA radar wrappers, BCD ranges, raw angles, and brightness")
    aimaPeripheralReadCommandsAndFiltering()
    println("PASS AIMA peripheral query payloads, subtype filtering, and authorization")
    aimaPeripheralSettingCommandsAndAcknowledgements()
    println("PASS AIMA driving mode masks, conditions payload, and ACK rejection")
}
