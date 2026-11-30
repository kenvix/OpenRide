package org.openride.core

import java.security.MessageDigest
import java.util.concurrent.TimeoutException

private fun matrixPatternBytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

private fun matrixPatternU8(value: Byte) = value.toInt() and 255

private fun matrixPatternAssertBytes(expected: ByteArray, actual: ByteArray, context: String) {
    check(expected.contentEquals(actual)) {
        "$context: expected ${expected.joinToString("") { "%02X".format(it.toInt() and 255) }}, " +
            "got ${actual.joinToString("") { "%02X".format(it.toInt() and 255) }}"
    }
}

private fun matrixPatternExpectFailure(action: () -> Unit) {
    check(runCatching(action).isFailure) { "Expected invalid matrix pattern input to fail" }
}

private data class MatrixPatternObserved(val channel: Int, val command: Int, val data: ByteArray)

private class MatrixPatternFakeTransport(
    var droppedImageReplies: Int = 0,
    var imageAckStatus: Int = 0,
    var completionAckStatus: Int = 0,
) : VehicleTransport {
    private val codec = AimaStandardCodec()
    private val ownerKey = matrixPatternHex("00112233445566778899AABBCCDDEEFF")
    private val challenge = matrixPatternHex("101112131415161718191A1B1C1D1E1F")
    private var sessionKey: ByteArray? = null
    private var channel = 0
    private var pending = byteArrayOf()
    private var connected = false

    val observed = mutableListOf<MatrixPatternObserved>()
    var onImageRequest: (() -> Unit)? = null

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
            else -> error("Unexpected encrypted channel $channel")
        }
        val request = codec.decode(packet, requestKey, requireEncryption = encrypted)
        observed += MatrixPatternObserved(channel, request.command, request.data.copyOf())

        val reply = when {
            channel == 0 && request.command == 5 -> null
            channel == 0 && request.command == 3 -> {
                check(encrypted && request.data.contentEquals(byteArrayOf(0)))
                sessionKey = MessageDigest.getInstance("SHA-256")
                    .digest(ownerKey + challenge).copyOf(16)
                codec.encode(request.command or 0x80, challenge, ownerKey)
            }
            channel == 2 && request.command == 8 -> codec.encode(
                request.command or 0x80, matrixPatternBytes(1), checkNotNull(sessionKey),
            )
            channel == 2 && request.command == 2 -> codec.encode(
                request.command or 0x80, matrixPatternBytes(0), checkNotNull(sessionKey),
            )
            channel == 1 && request.command == 58 -> {
                check(encrypted && request.data.size >= 3)
                val type = matrixPatternU8(request.data[1])
                if (type == 0xA1) {
                    onImageRequest?.invoke()
                    if (droppedImageReplies > 0) {
                        droppedImageReplies--
                        null
                    } else {
                        codec.encode(request.command or 0x80,
                            matrixPatternBytes(2, type, imageAckStatus), checkNotNull(sessionKey))
                    }
                } else {
                    codec.encode(request.command or 0x80,
                        matrixPatternBytes(2, type, completionAckStatus), checkNotNull(sessionKey))
                }
            }
            else -> error("Unexpected request on channel $channel: ${request.command}")
        }
        if (reply != null) pending += reply
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0)
        if (pending.isEmpty()) throw TimeoutException("Synthetic matrix reply timeout")
        return pending.also { pending = byteArrayOf() }
    }

    override fun close() {
        connected = false
    }
}

private fun matrixPatternHex(value: String) = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun matrixPatternDriver(transport: MatrixPatternFakeTransport) = AimaStandardVehicleDriver(
    VehicleCredentials(AimaProtocol.STANDARD, k1 = "00112233445566778899AABBCCDDEEFF"),
    transport,
    timeoutMs = 500,
).also { it.authenticate() }

private fun matrixPatternImageRequests(transport: MatrixPatternFakeTransport) = transport.observed.filter {
    it.channel == 1 && it.command == 58 && it.data.size > 1 && matrixPatternU8(it.data[1]) == 0xA1
}

fun runAimaMatrixPatternChecks() {
    val checks = linkedMapOf<String, () -> Unit>(
        "palette maps the 6 by 6 by 6 RGB cube in red green blue order" to {
            for (red in 0..5) for (green in 0..5) for (blue in 0..5) {
                val expected = red * 36 + green * 6 + blue
                check(AimaMatrixPattern.colorIndex(red * 51, green * 51, blue * 51) == expected)
            }
            check(AimaMatrixPattern.colorIndex(25, 25, 25) == 0)
            check(AimaMatrixPattern.colorIndex(26, 26, 26) == 43)
            check(AimaMatrixPattern.colorIndex(255, 255, 255) == 215)
            matrixPatternExpectFailure { AimaMatrixPattern.colorIndex(-1, 0, 0) }
            matrixPatternExpectFailure { AimaMatrixPattern.colorIndex(0, 256, 0) }
        },
        "RLE uses byte count and splits runs above 255" to {
            val colors = ByteArray(32 * 32) { 42 }
            val pattern = AimaMatrixPattern(0x9000, 32, 32, listOf(AimaMatrixFrame(100, colors)))
            val packet = pattern.packets().single()
            check(packet.compressed)
            matrixPatternAssertBytes(
                matrixPatternBytes(2, 0xA1, 0, 0x90, 1, 0x81, 1, 1, 1,
                    255, 42, 255, 42, 255, 42, 255, 42, 4, 42),
                packet.payload(),
                "RLE packet",
            )
        },
        "uncompressed frame data is split into 128 byte packets" to {
            val colors = ByteArray(19 * 13) { (it % 2).toByte() }
            val packets = AimaMatrixPattern(
                0xAFFF, 19, 13, listOf(AimaMatrixFrame(100, colors)),
            ).packets()
            check(packets.size == 2)
            check(packets.map { it.packetCount } == listOf(2, 2))
            check(packets.map { it.packetIndex } == listOf(1, 2))
            check(packets.all { !it.compressed && it.frameIndex == 1 })
            val payloads = packets.map { it.payload() }
            check(payloads.map { it.size - 9 } == listOf(128, 119))
            check(payloads.all { matrixPatternU8(it[5]) == 1 })
            val joined = payloads.flatMap { it.copyOfRange(9, it.size).toList() }.toByteArray()
            matrixPatternAssertBytes(colors, joined, "reassembled uncompressed frame")
        },
        "frame marker and delay encode compression index and rounded duration" to {
            val twoFrames = AimaMatrixPattern(0xB000, 19, 13, listOf(
                AimaMatrixFrame(49, ByteArray(19 * 13) { 3 }),
                AimaMatrixFrame(25_500, ByteArray(19 * 13) { 4 }),
            )).packets()
            check(twoFrames.size == 2)
            val first = twoFrames[0].payload()
            val second = twoFrames[1].payload()
            check(matrixPatternU8(first[5]) == 0x81)
            check(matrixPatternU8(first[6]) == 1)
            check(matrixPatternU8(second[5]) == 0x82)
            check(matrixPatternU8(second[6]) == 250)
            check(AimaMatrixPattern(0x9000, 19, 13,
                listOf(AimaMatrixFrame(150, ByteArray(19 * 13) { 0 })))
                .packets().single().delay == 2)
        },
        "pattern ID bounds follow single and multi frame ranges" to {
            fun one(id: Int) = AimaMatrixPattern(id, 19, 13,
                listOf(AimaMatrixFrame(100, ByteArray(19 * 13))))
            fun two(id: Int) = AimaMatrixPattern(id, 19, 13, listOf(
                AimaMatrixFrame(100, ByteArray(19 * 13)),
                AimaMatrixFrame(100, ByteArray(19 * 13)),
            ))
            check(one(0x9000).id == 0x9000)
            check(one(0xAFFF).id == 0xAFFF)
            check(two(0xB000).id == 0xB000)
            check(two(0xCFFF).id == 0xCFFF)
            listOf(0x8FFF, 0xB000).forEach { id -> matrixPatternExpectFailure { one(id) } }
            listOf(0xAFFF, 0xD000).forEach { id -> matrixPatternExpectFailure { two(id) } }
        },
        "upload sends image packet and final matrix command with zero ACK status" to {
            val transport = MatrixPatternFakeTransport()
            val driver = matrixPatternDriver(transport)
            val progress = mutableListOf<Int>()
            val pattern = AimaMatrixPattern(0x9000, 19, 13,
                listOf(AimaMatrixFrame(250, ByteArray(19 * 13) { 7 })), gallery = 2)
            driver.setting(AimaSettingAction.UploadPattern(pattern), { false }, { progress += it })
            val images = matrixPatternImageRequests(transport)
            check(images.size == 1)
            matrixPatternAssertBytes(
                matrixPatternBytes(2, 0xA1, 0, 0x90, 1, 0x81, 3, 1, 1, 247, 7),
                images.single().data,
                "uploaded image body",
            )
            val completion = transport.observed.single {
                it.channel == 1 && it.command == 58 && matrixPatternU8(it.data[1]) == 2
            }
            matrixPatternAssertBytes(matrixPatternBytes(2, 2, 0, 0x90), completion.data,
                "pattern completion body")
            check(progress == listOf(99, 100))
            driver.close()
        },
        "upload retries a timed out image packet and then completes" to {
            val transport = MatrixPatternFakeTransport(droppedImageReplies = 1)
            val driver = matrixPatternDriver(transport)
            val pattern = AimaMatrixPattern(0x9000, 19, 13,
                listOf(AimaMatrixFrame(100, ByteArray(19 * 13) { 5 })))
            driver.setting(AimaSettingAction.UploadPattern(pattern))
            check(matrixPatternImageRequests(transport).size == 2)
            check(transport.observed.count {
                it.channel == 1 && it.command == 58 && matrixPatternU8(it.data[1]) != 0xA1
            } == 1)
            driver.close()
        },
        "upload cancellation after a packet write skips completion" to {
            val transport = MatrixPatternFakeTransport()
            var cancelled = false
            transport.onImageRequest = { cancelled = true }
            val driver = matrixPatternDriver(transport)
            val pattern = AimaMatrixPattern(0x9000, 19, 13,
                listOf(AimaMatrixFrame(100, ByteArray(19 * 13) { 5 })))
            val failure = runCatching {
                driver.setting(AimaSettingAction.UploadPattern(pattern), { cancelled }, {})
            }.exceptionOrNull()
            check(failure is AimaPatternCancelled) { "Expected cancellation, got $failure" }
            check(matrixPatternImageRequests(transport).size == 1)
            check(transport.observed.none {
                it.channel == 1 && it.command == 58 && matrixPatternU8(it.data[1]) != 0xA1
            })
            driver.close()
        },
        "upload rejects a nonzero image ACK and skips completion" to {
            val transport = MatrixPatternFakeTransport(imageAckStatus = 1)
            val driver = matrixPatternDriver(transport)
            val pattern = AimaMatrixPattern(0x9000, 19, 13,
                listOf(AimaMatrixFrame(100, ByteArray(19 * 13) { 5 })))
            val failure = runCatching { driver.setting(AimaSettingAction.UploadPattern(pattern)) }
                .exceptionOrNull()
            check(failure is VehicleCommandRejected) { "Expected rejection, got $failure" }
            check(matrixPatternImageRequests(transport).size == 1)
            check(transport.observed.none {
                it.channel == 1 && it.command == 58 && matrixPatternU8(it.data[1]) != 0xA1
            })
            driver.close()
        },
    )

    checks.forEach { (name, test) ->
        test()
        println("PASS Aima matrix $name")
    }
    println("${checks.size} Aima matrix pattern checks passed")
}
