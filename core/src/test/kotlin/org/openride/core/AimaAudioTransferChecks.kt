package org.openride.core

import java.util.concurrent.TimeoutException

private fun audioHex(value: String): ByteArray = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun audioHex(value: ByteArray): String = value.joinToString("") { "%02X".format(it.toInt() and 255) }

private fun audioAssertBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) { "Expected ${audioHex(expected)}, got ${audioHex(actual)}" }
}

private fun audioFailure(action: () -> Unit): Throwable =
    checkNotNull(runCatching(action).exceptionOrNull()) { "Expected audio transfer operation to fail" }

private fun audioLe32(value: Int): ByteArray = ByteArray(4) { (value ushr (it * 8)).toByte() }

private fun ByteArray.audioReadLe32(offset: Int = 0): Int {
    require(size >= offset + 4)
    return (this[offset].toInt() and 255) or
        ((this[offset + 1].toInt() and 255) shl 8) or
        ((this[offset + 2].toInt() and 255) shl 16) or
        ((this[offset + 3].toInt() and 255) shl 24)
}

private data class AudioObservedMessage(val channel: Int, val command: Int, val data: ByteArray, val encrypted: Boolean)

/** A synthetic vehicle that independently parses the standard frame envelope and records application bytes. */
private class AudioFakeTransport(
    ownerKey: ByteArray,
    private val readLimit: Int = Int.MAX_VALUE,
) : VehicleTransport {
    private val ownerKey = ownerKey.copyOf()
    private val authChallenge = audioHex("101112131415161718191A1B1C1D1E1F")
    private var sessionKey: ByteArray? = null
    private var resetSeen = false
    private var connected = false
    private var channel = 0
    private var pending = byteArrayOf()
    private val packetAttempts = mutableMapOf<Int, Int>()
    private var completionAttempts = 0
    private var corruptCommand: Int? = null

    var readyStatus = 1
    var completionStatus = 0
    var retryPacketOnce: Int? = null
    var alwaysRetryPacketIndex: Int? = null
    var completionRetryOnce: Int? = null
    var noReadyReply = false
    var noCompletionReply = false
    var malformedRetryIndex = false
    var corruptAudioResponseCommand: Int?
        get() = corruptCommand
        set(value) { corruptCommand = value }
    var coalesceUnknownAfterReady = false
    var installationProgress: List<Int> = listOf(100)

    val messages = mutableListOf<AudioObservedMessage>()
    val wirePackets = mutableListOf<ByteArray>()
    var closed = false
        private set

    override fun connect() {
        check(!closed)
        connected = true
    }

    override fun selectChannel(channel: Int) {
        check(connected)
        require(channel in 0..3)
        this.channel = channel
    }

    override fun discardResponses() {
        pending = byteArrayOf()
    }

    override fun write(packet: ByteArray) {
        check(connected)
        wirePackets += packet.copyOf()
        val encrypted = packet[0].toInt() and 0x80 != 0
        val key = when {
            !encrypted -> null
            channel == 0 -> ownerKey
            channel in 1..3 -> checkNotNull(sessionKey) { "Authentication has not established a session key" }
            else -> error("Unexpected encrypted channel $channel")
        }
        val request = featureOracleDecode(packet, key, requireEncryption = encrypted)
        messages += AudioObservedMessage(channel, request.command, request.data, encrypted)

        when {
            channel == 0 && request.command == 5 -> {
                check(!encrypted && request.data.size == 48)
                val random = request.data.copyOfRange(0, 16)
                audioAssertBytes(featureOracleSha256(random + ownerKey), request.data.copyOfRange(16, 48))
                resetSeen = true
            }
            channel == 0 && request.command == 3 -> {
                check(encrypted && resetSeen && request.data.contentEquals(byteArrayOf(0)))
                sessionKey = featureOracleSha256(ownerKey + authChallenge.copyOf(16)).copyOf(16)
                respond(request.command or 0x80, authChallenge, ownerKey)
            }
            channel == 2 && request.command == 8 -> respond(request.command or 0x80, byteArrayOf(1), checkNotNull(sessionKey))
            channel == 2 && request.command == 2 -> respond(request.command or 0x80, byteArrayOf(0), checkNotNull(sessionKey))
            channel == 3 && request.command == 0xDA -> {
                check(!encrypted)
                if (!noReadyReply) {
                    respond(0xDA, byteArrayOf(readyStatus.toByte()), null)
                    if (coalesceUnknownAfterReady) respond(0x44, byteArrayOf(0x55), null)
                }
            }
            channel == 3 && request.command == 0xDB -> {
                check(!encrypted && request.data.size >= 4)
                val index = request.data.audioReadLe32()
                val attempt = (packetAttempts[index] ?: 0) + 1
                packetAttempts[index] = attempt
                if (alwaysRetryPacketIndex == index || (retryPacketOnce == index && attempt == 1)) {
                    respondRetry(index)
                }
            }
            channel == 3 && request.command == 0xDC -> {
                check(!encrypted && request.data.contentEquals(byteArrayOf(1)))
                completionAttempts++
                when {
                    completionRetryOnce != null && completionAttempts == 1 -> respondRetry(checkNotNull(completionRetryOnce))
                    noCompletionReply -> Unit
                    else -> respond(0xDC, byteArrayOf(completionStatus.toByte()), null)
                }
            }
            channel == 3 && request.command == 0xFD -> {
                check(!encrypted && request.data.contentEquals(byteArrayOf(0)))
                installationProgress.forEach { respond(0xFD, byteArrayOf(it.toByte()), null) }
            }
            else -> error("Unexpected request channel=$channel command=0x${request.command.toString(16)}")
        }
    }

    private fun respondRetry(index: Int) {
        respond(0xDB, if (malformedRetryIndex) audioLe32(index) else audioLe32(index) + byteArrayOf(0), null)
    }

    private fun respond(command: Int, data: ByteArray, key: ByteArray?) {
        val packet = featureOracleEncode(command, data, key)
        if (corruptCommand == command) {
            corruptCommand = null
            if (packet.size < 4) error("Cannot corrupt short fake reply")
            packet[3] = (packet[3].toInt() xor 1).toByte()
        }
        pending += packet
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0)
        if (pending.isEmpty()) throw TimeoutException("No synthetic response is queued")
        val count = minOf(readLimit, pending.size)
        return pending.copyOfRange(0, count).also { pending = pending.copyOfRange(count, pending.size) }
    }

    override fun close() {
        closed = true
        connected = false
    }
}

private fun authenticateAudioDriver(transport: AudioFakeTransport, timeoutMs: Long = 250): AimaStandardVehicleDriver {
    val key = "00112233445566778899aabbccddeeff"
    val driver = AimaStandardVehicleDriver(VehicleCredentials(AimaProtocol.STANDARD, k1 = key), transport, timeoutMs = timeoutMs)
    driver.authenticate()
    return driver
}

fun runAimaAudioTransferChecks() {
    val checks = linkedMapOf<String, () -> Unit>(
        "audio target header matches an independent fixed MD5 vector" to {
            val source = "hello".toByteArray(Charsets.US_ASCII)
            val clip = AimaAudioClip(source, slot = 2, durationTenths = 7)
            source[0] = 'X'.code.toByte()
            audioAssertBytes(
                audioHex("08000000312E302E31050000003564343134303261626334623261373662393731396439313130313763353932417564696F3200000007"),
                clip.targetInfo(),
            )
        },
        "audio packets use little-endian indexes and preserve the short final chunk" to {
            val content = ByteArray(201) { it.toByte() }
            val clip = AimaAudioClip(content, slot = 1, durationTenths = 1)
            check(clip.packetCount == 2)
            audioAssertBytes(byteArrayOf(0, 0, 0, 0) + content.copyOfRange(0, 200), clip.packet(0))
            audioAssertBytes(byteArrayOf(1, 0, 0, 0, 200.toByte()), clip.packet(1))
            audioFailure { clip.packet(-1) }
            audioFailure { clip.packet(clip.packetCount) }
            val maxClip = AimaAudioClip(ByteArray(102400) { it.toByte() }, slot = 4, durationTenths = 255)
            check(maxClip.packetCount == 512)
            check(maxClip.packet(511).size == 204)
            check(maxClip.packet(511).audioReadLe32() == 511)
            audioAssertBytes(byteArrayOf(0, 0x90.toByte(), 1, 0), maxClip.targetInfo().copyOfRange(9, 13))
        },
        "audio clips enforce size slot and duration bounds" to {
            audioFailure { AimaAudioClip(byteArrayOf(), slot = 1, durationTenths = 1) }
            audioFailure { AimaAudioClip(ByteArray(102401), slot = 1, durationTenths = 1) }
            audioFailure { AimaAudioClip(byteArrayOf(1), slot = 0, durationTenths = 1) }
            audioFailure { AimaAudioClip(byteArrayOf(1), slot = 5, durationTenths = 1) }
            audioFailure { AimaAudioClip(byteArrayOf(1), slot = 1, durationTenths = 0) }
            audioFailure { AimaAudioClip(byteArrayOf(1), slot = 1, durationTenths = 256) }
            check(AimaAudioClip(byteArrayOf(1), slot = 1, durationTenths = 1).size == 1)
        },
        "audio transfer requires an authenticated vehicle" to {
            val transport = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF"))
            val driver = AimaStandardVehicleDriver(
                VehicleCredentials(AimaProtocol.STANDARD, k1 = "00112233445566778899aabbccddeeff"), transport,
            )
            audioFailure { driver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1)) }
            check(transport.wirePackets.isEmpty())
            driver.close()
        },
        "audio transfer sends golden target and indexed packets across fragmented replies" to {
            val transport = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF"), readLimit = 3).apply {
                coalesceUnknownAfterReady = true
            }
            val driver = authenticateAudioDriver(transport)
            val content = ByteArray(401) { (it * 13).toByte() }
            val clip = AimaAudioClip(content, slot = 3, durationTenths = 12)
            val progress = mutableListOf<Int>()
            driver.uploadAudio(clip, progress = { progress.add(it); Unit })
            val audioMessages = transport.messages.filter { it.channel == 3 }
            check(audioMessages.first().command == 0xDA && !audioMessages.first().encrypted)
            audioAssertBytes(clip.targetInfo(), audioMessages.first().data)
            val packets = audioMessages.filter { it.command == 0xDB }
            check(packets.size == 3)
            packets.forEachIndexed { index, packet -> audioAssertBytes(clip.packet(index), packet.data) }
            check(audioMessages.count { it.command == 0xDC } == 1)
            audioAssertBytes(byteArrayOf(1), audioMessages.last { it.command == 0xDC }.data)
            check(progress == listOf(0, 33, 66, 99, 100))
            driver.close()
        },
        "audio transfer repeats vehicle-requested chunks including completion re-requests" to {
            val transport = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply {
                retryPacketOnce = 0
                completionRetryOnce = 1
            }
            val driver = authenticateAudioDriver(transport)
            val clip = AimaAudioClip(ByteArray(201) { (it + 3).toByte() }, slot = 1, durationTenths = 9)
            driver.uploadAudio(clip)
            val messages = transport.messages.filter { it.channel == 3 }
            val packetIndexes = messages.filter { it.command == 0xDB }.map { it.data.audioReadLe32() }
            check(packetIndexes == listOf(0, 0, 1, 1)) { "Unexpected retried audio packets: $packetIndexes" }
            check(messages.count { it.command == 0xDC } == 2)
            driver.close()
        },
        "audio packet retry count is bounded" to {
            val transport = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply {
                alwaysRetryPacketIndex = 0
            }
            val driver = authenticateAudioDriver(transport)
            audioFailure { driver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1)) }
            check(transport.messages.count { it.channel == 3 && it.command == 0xDB } == 5)
            check(transport.messages.none { it.channel == 3 && it.command == 0xDC })
            driver.close()
        },
        "audio readiness and completion rejection statuses fail the transfer" to {
            val rejectedReady = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply { readyStatus = 2 }
            val readyDriver = authenticateAudioDriver(rejectedReady)
            val readinessFailure = audioFailure { readyDriver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1)) }
            check(readinessFailure is VehicleCommandRejected && readinessFailure.status == 2)
            readyDriver.close()

            val rejectedCompletion = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply { completionStatus = 0x22 }
            val completionDriver = authenticateAudioDriver(rejectedCompletion)
            val completionFailure = audioFailure { completionDriver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1)) }
            check(completionFailure is VehicleCommandRejected && completionFailure.status == 0x22)
            completionDriver.close()
        },
        "audio module installation waits for completion progress" to {
            val transport = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply {
                installationProgress = listOf(10, 60, 100)
            }
            val driver = authenticateAudioDriver(transport)
            driver.uploadAudio(AimaAudioClip(byteArrayOf(1, 2), 4, 255, installConfirmation = true))
            val messages = transport.messages.filter { it.channel == 3 }
            val install = messages.single { it.command == 0xFD }
            audioAssertBytes(byteArrayOf(0), install.data)
            check(messages.last().command == 0xFD)
            driver.close()
        },
        "audio transfer timeout cancellation malformed retry and damaged CRC fail safely" to {
            val noReady = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply { noReadyReply = true }
            val timeoutDriver = authenticateAudioDriver(noReady, timeoutMs = 35)
            audioFailure { timeoutDriver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1)) }
            timeoutDriver.close()

            val noCompletion = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply { noCompletionReply = true }
            val completionTimeoutDriver = authenticateAudioDriver(noCompletion, timeoutMs = 35)
            audioFailure { completionTimeoutDriver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1)) }
            completionTimeoutDriver.close()

            val malformed = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply {
                malformedRetryIndex = true
            }
            val malformedDriver = authenticateAudioDriver(malformed)
            malformed.retryPacketOnce = 0
            audioFailure { malformedDriver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1)) }
            malformedDriver.close()

            val damaged = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF")).apply {
                corruptAudioResponseCommand = 0xDA
            }
            val damagedDriver = authenticateAudioDriver(damaged)
            audioFailure { damagedDriver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1)) }
            damagedDriver.close()

            val cancelled = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF"))
            val cancelDriver = authenticateAudioDriver(cancelled)
            audioFailure { cancelDriver.uploadAudio(AimaAudioClip(byteArrayOf(1), 1, 1), cancelled = { true }) }
            check(cancelled.messages.none { it.channel == 3 })
            cancelDriver.close()

            val cancelledDuringTransfer = AudioFakeTransport(audioHex("00112233445566778899AABBCCDDEEFF"))
            val duringDriver = authenticateAudioDriver(cancelledDuringTransfer)
            var cancellationChecks = 0
            audioFailure {
                duringDriver.uploadAudio(AimaAudioClip(ByteArray(201), 1, 1), cancelled = { ++cancellationChecks >= 3 })
            }
            check(cancelledDuringTransfer.messages.filter { it.channel == 3 }.map { it.command } == listOf(0xDA))
            duringDriver.close()
        },
    )

    checks.forEach { (name, test) ->
        test()
        println("PASS AIMA audio $name")
    }
    println("${checks.size} AIMA audio transfer checks passed")
}
