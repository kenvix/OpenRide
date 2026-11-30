package org.openride.core

import java.nio.charset.StandardCharsets.US_ASCII
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

private fun pHex(value: String): ByteArray = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun pConcat(vararg arrays: ByteArray): ByteArray = arrays.fold(byteArrayOf()) { out, part -> out + part }
private fun pBe16(value: Int) = byteArrayOf((value ushr 8).toByte(), value.toByte())
private fun ByteArray.pU8(offset: Int) = this[offset].toInt() and 255
private fun ByteArray.pU16(offset: Int) = (pU8(offset) shl 8) or pU8(offset + 1)
private fun ByteArray.pXor(): Byte = fold(0) { acc, byte -> acc xor (byte.toInt() and 255) }.toByte()
private val pTestTimestamp = byteArrayOf(25, 1, 2, 3, 4, 5)
private fun pAssertBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Byte arrays differ: expected ${expected.joinToString("") { "%02X".format(it.toInt() and 255) }}, " +
            "actual ${actual.joinToString("") { "%02X".format(it.toInt() and 255) }}"
    }
}

/** Independent JCA oracle for test vectors and simulated vehicle responses. */
private object AimaTestOracle {
    val v2Key = pHex("FBBEC2E10221F96FB56E625AB71D91B2")
    val v2Iv = pHex("E3177768FB213BAE066632E3676575F8")
    val v2MacKey = "01234567890123456789012345678912".toByteArray(US_ASCII)
    fun sha256(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

    fun hmac(data: ByteArray, key: ByteArray): ByteArray = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        doFinal(data)
    }

    fun aes(data: ByteArray, key: ByteArray, iv: ByteArray, encrypt: Boolean): ByteArray =
        Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            doFinal(data)
        }

    fun prf(secret: ByteArray, label: String, seed: ByteArray, size: Int): ByteArray {
        val input = label.toByteArray(US_ASCII) + seed
        var a = input
        val output = ArrayList<Byte>()
        while (output.size < size) {
            a = hmac(a, secret)
            output.addAll(hmac(a + input, secret).toList())
        }
        return output.take(size).toByteArray()
    }

    private fun v2Packet(kind: Int, operation: Int, body: ByteArray, response: Boolean, badChecksum: Boolean = false): ByteArray {
        val header = byteArrayOf(0x25, 0x25, 1, 0, kind.toByte(), operation.toByte(), 0) + pBe16(body.size)
        val data = header + body
        val checksum = (data.pXor().toInt() xor if (badChecksum) 1 else 0).toByte()
        val encrypted = aes(data + checksum, v2Key, v2Iv, true)
        val mac = hmac(encrypted.joinToString("") { "%02X".format(it.toInt() and 255) }.toByteArray(US_ASCII), v2MacKey)
        val prefix = if (response) byteArrayOf(0x26, 0x26) else byteArrayOf()
        return prefix + encrypted + mac
    }

    fun v2Request(kind: Int, operation: Int, body: ByteArray) = v2Packet(kind, operation, body, response = false)
    fun v2Response(kind: Int, operation: Int, body: ByteArray, badChecksum: Boolean = false) =
        v2Packet(kind, operation, body, response = true, badChecksum = badChecksum)

    fun decodeV2Request(packet: ByteArray): ByteArray {
        require(packet.size >= 48)
        val encrypted = packet.copyOfRange(0, packet.size - 32)
        val mac = packet.copyOfRange(packet.size - 32, packet.size)
        val macInput = encrypted.joinToString("") { "%02X".format(it.toInt() and 255) }.toByteArray(US_ASCII)
        require(MessageDigest.isEqual(hmac(macInput, v2MacKey), mac))
        val plain = aes(encrypted, v2Key, v2Iv, encrypt = false)
        require(plain.pXor() == 0.toByte())
        require(plain.pU16(7) + 10 == plain.size)
        return plain
    }

    data class V1Keys(
        val phoneWrite: ByteArray,
        val bikeWrite: ByteArray,
        val phoneMac: ByteArray,
        val bikeMac: ByteArray,
        val phoneIv: ByteArray,
        val bikeIv: ByteArray,
    )

    fun v1Keys(bluetoothKey: ByteArray, phoneRandom: ByteArray, bikeRandom: ByteArray): V1Keys {
        val masterSecret = prf(pBe16(bluetoothKey.size) + bluetoothKey, "adb ble master secret", phoneRandom + bikeRandom, 48)
        val material = prf(masterSecret, "adb ble key expansion", bikeRandom + phoneRandom, 128)
        return V1Keys(
            material.copyOfRange(0, 16), material.copyOfRange(16, 32),
            material.copyOfRange(32, 48), material.copyOfRange(48, 64),
            material.copyOfRange(64, 80), material.copyOfRange(80, 96),
        )
    }

    fun v1Reply(operation: Int, plain: ByteArray, keys: V1Keys): ByteArray {
        val iv = pHex("A0A1A2A3A4A5A6A7A8A9AAABACADAEAF")
        val encrypted = aes(plain, keys.bikeWrite, iv, encrypt = true)
        val length = 17 + encrypted.size + 32
        val header = byteArrayOf(0x25, 0x25, 1, 0, 3, operation.toByte(), 1) + pBe16(length)
        val content = header + byteArrayOf(16) + iv + encrypted
        return content + hmac(content, keys.bikeMac)
    }
}

private var protocolFailureNames = mutableListOf<String>()
private var protocolCheckCount = 0
private fun protocolCheck(name: String, action: () -> Unit) {
    protocolCheckCount++
    val failure = runCatching(action).exceptionOrNull()
    if (failure == null) {
        println("PASS protocol: $name")
    } else {
        protocolFailureNames += name
        System.err.println("FAIL protocol: $name: ${failure.message}")
        System.err.println(failure.stackTraceToString())
    }
}

private fun expectProtocolFailure(action: () -> Unit) {
    check(runCatching(action).isFailure) { "Expected the protocol operation to fail" }
}

private fun pQueryReply(status: Int, serial: Int, lock: Int, powered: Int): ByteArray =
    ByteArray(25).also {
        it[0] = 0x40; it[1] = 0x40; it[2] = 3; it[3] = status.toByte()
        it[4] = 0; it[5] = (it.size - 6).toByte()
        pTestTimestamp.copyInto(it, destinationOffset = 6)
        // Request serial echoes at 12..13 by layout inference; native parsers do not read it directly.
        it[12] = (serial ushr 8).toByte(); it[13] = serial.toByte()
        pTestTimestamp.copyInto(it, destinationOffset = 14)
        it[22] = lock.toByte(); it[23] = powered.toByte()
    }

private fun pCommandReply(status: Int, serial: Int, command: Int, enabled: Int): ByteArray =
    ByteArray(22).also {
        it[0] = 0x40; it[1] = 0x40; it[2] = 1; it[3] = status.toByte()
        it[4] = 0; it[5] = (it.size - 6).toByte()
        pTestTimestamp.copyInto(it, destinationOffset = 6)
        // Request serial echoes at 12..13 by layout inference; native parsers do not read it directly.
        it[12] = (serial ushr 8).toByte(); it[13] = serial.toByte()
        pTestTimestamp.copyInto(it, destinationOffset = 14)
        it[20] = command.toByte(); it[21] = enabled.toByte()
    }

private fun pSensingReply(serial: Int, operation: Int, direction: Int, enabled: Int): ByteArray =
    ByteArray(22).also {
        it[0] = 0x40; it[1] = 0x40; it[2] = operation.toByte(); it[3] = 1
        it[4] = 0; it[5] = (it.size - 6).toByte()
        pTestTimestamp.copyInto(it, destinationOffset = 6)
        it[12] = (serial ushr 8).toByte(); it[13] = serial.toByte()
        pTestTimestamp.copyInto(it, destinationOffset = 14)
        it[20] = direction.toByte(); it[21] = enabled.toByte()
    }

private fun pSettingReply(serial: Int, operation: Int, command: Int, success: Int): ByteArray =
    ByteArray(21).also {
        it[0] = 0x40; it[1] = 0x40; it[2] = operation.toByte(); it[3] = success.toByte()
        it[4] = 0; it[5] = (it.size - 6).toByte()
        pTestTimestamp.copyInto(it, destinationOffset = 6)
        it[12] = (serial ushr 8).toByte(); it[13] = serial.toByte()
        pTestTimestamp.copyInto(it, destinationOffset = 14)
        it[20] = command.toByte()
    }

private class FakeV2Transport(
    private val credentials: VehicleCredentials,
    private val handshakeStatus: Int = 1,
    private val queryStatus: Int = 1,
    private var lockValue: Int = 1,
    private var poweredValue: Int = 0,
    private val readLimit: Int = 11,
    private val coalesceStaleQueryAtHandshake: Boolean = false,
    private val corruptHandshakeMac: Boolean = false,
    private val sensingReplySerialDelta: Int = 0,
    private val sensingReplyOperation: Int = 4,
    private val sensingReplyDirection: Int = 5,
    private val sensingReplyValue: Int? = null,
    private val settingReplySerialDelta: Int = 0,
    private val settingReplyOperation: Int = 2,
    private val settingReplyCommand: Int? = null,
    private val settingReplySuccess: Int = 1,
) : VehicleTransport {
    private var incoming = byteArrayOf()
    private var staleQueued = false
    var connected = false
        private set
    var closed = false
        private set
    val writes = mutableListOf<ByteArray>()

    override fun connect() { connected = true }

    private fun enqueue(bytes: ByteArray) { incoming += bytes }

    override fun write(packet: ByteArray) {
        check(connected && !closed)
        writes += packet.copyOf()
        val plain = AimaTestOracle.decodeV2Request(packet)
        check(plain.pU8(0) == 0x25 && plain.pU8(1) == 0x25)
        val kind = plain.pU8(4)
        val operation = plain.pU8(5)
        val body = plain.copyOfRange(9, plain.size - 1)
        if (kind == 1) {
            check(body.pU8(0) == operation)
            val expectedOperation = if (credentials.protocol == AimaProtocol.V3_BIND) 1 else 2
            check(operation == expectedOperation)
            val response = AimaTestOracle.v2Response(1, operation, byteArrayOf(operation.toByte(), handshakeStatus.toByte(), 0))
            if (coalesceStaleQueryAtHandshake && !staleQueued) {
                staleQueued = true
                enqueue(response + AimaTestOracle.v2Response(3, 3, pQueryReply(1, 0x7777, 0, poweredValue)))
            } else {
                enqueue(if (corruptHandshakeMac) response.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() } else response)
            }
        } else {
            check(kind == 3)
            when (operation) {
                3 -> {
                    check(body.size >= 14 && body.pU8(2) == 3)
                    val serial = body.pU16(12)
                    enqueue(AimaTestOracle.v2Response(3, 3, pQueryReply(queryStatus, serial, lockValue, poweredValue)))
                }
                1 -> {
                    check(body.size >= 16 && body.pU8(2) == 1)
                    val serial = body.pU16(12)
                    val command = body.pU8(14)
                    val enabled = body.pU8(15)
                    if (command == 2) lockValue = enabled
                    if (command == 3) poweredValue = enabled
                    enqueue(AimaTestOracle.v2Response(3, 1, pCommandReply(1, serial, command, enabled)))
                }
                4 -> {
                    check(body.size >= 16 && body.pU8(2) == 4)
                    check(body.pU8(14) == 5 && body.pU8(15) in 0..1)
                    val serial = body.pU16(12)
                    val enabled = body.pU8(15)
                    enqueue(AimaTestOracle.v2Response(3, sensingReplyOperation,
                        pSensingReply(serial + sensingReplySerialDelta, sensingReplyOperation, sensingReplyDirection,
                            sensingReplyValue ?: enabled)))
                }
                2 -> {
                    check(body.size >= 17 && body.pU8(2) == 2)
                    val serial = body.pU16(12)
                    val command = body.pU8(14)
                    check(command == 1)
                    enqueue(AimaTestOracle.v2Response(3, settingReplyOperation,
                        pSettingReply(
                            serial + settingReplySerialDelta,
                            settingReplyOperation,
                            settingReplyCommand ?: command,
                            settingReplySuccess,
                        )))
                }
                else -> error("Unexpected V2 operation")
            }
        }
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0 && incoming.isNotEmpty()) { "Fake vehicle has no queued reply after ${writes.size} writes" }
        val size = minOf(readLimit, incoming.size)
        return incoming.copyOfRange(0, size).also { incoming = incoming.copyOfRange(size, incoming.size) }
    }

    override fun close() { closed = true; connected = false }

    override fun discardResponses() { incoming = byteArrayOf() }
}

private class FakeV1Transport(
    private val credentials: VehicleCredentials,
    private val queryStatus: Int = 1,
    private var lockValue: Int = 1,
    private var poweredValue: Int = 0,
    private val readLimit: Int = 13,
    private val corruptChallengeMac: Boolean = false,
    private val corruptChallengeDigest: Boolean = false,
) : VehicleTransport {
    private val keyBytes = credentials.bluetoothKey.toByteArray()
    private val bikeRandom = pHex("102132435465768798A9BACBDCEDFE0F00112233445566778899AABBCCDDEEFF")
    private var keys: AimaTestOracle.V1Keys? = null
    private var incoming = byteArrayOf()
    private var stage = 0
    var connected = false
        private set
    var closed = false
        private set
    val writes = mutableListOf<ByteArray>()
    val decodedApplications = mutableListOf<ByteArray>()
    val encryptedApplicationFrames = mutableListOf<ByteArray>()

    override fun connect() { connected = true }
    private fun enqueue(bytes: ByteArray) { incoming += bytes }

    private fun checkFrameChecksum(packet: ByteArray) {
        check(packet.size >= 10 && packet.pU16(7) + 9 == packet.size && packet.pXor() == 0.toByte())
    }

    private fun challengeFor(hello: ByteArray): ByteArray {
        checkFrameChecksum(hello)
        check(hello.pU8(4) == 1 && hello.pU8(5) == 1)
        val body = hello.copyOfRange(9, hello.size - 1)
        val payloadSize = body.pU16(1)
        val payload = body.copyOfRange(3, 3 + payloadSize)
        check(payload.copyOfRange(0, 3).contentEquals(byteArrayOf(1, 0, 1)))
        check(payload.copyOfRange(3, 35).contentEquals(credentials.userId.toByteArray()))
        val parameterSize = payload.pU16(39)
        val parameter = payload.copyOfRange(41, 41 + parameterSize)
        check(parameter.pU8(0) == 16)
        val phoneIv = parameter.copyOfRange(1, 17)
        val encryptedPhoneRandom = parameter.copyOfRange(17, parameter.size)
        val phoneMaterial = AimaTestOracle.aes(encryptedPhoneRandom, keyBytes.copyOf(16), phoneIv, encrypt = false)
        check(phoneMaterial.size == 64)
        val parsedPhoneRandom = phoneMaterial.copyOfRange(0, 32)
        check(MessageDigest.isEqual(AimaTestOracle.sha256(parsedPhoneRandom), phoneMaterial.copyOfRange(32, 64)))
        keys = AimaTestOracle.v1Keys(keyBytes, parsedPhoneRandom, bikeRandom)

        val challengeDigest = AimaTestOracle.sha256(bikeRandom).also {
            if (corruptChallengeDigest) it[0] = (it[0].toInt() xor 1).toByte()
        }
        val challengeIv = pHex("202122232425262728292A2B2C2D2E2F")
        val encryptedChallenge = AimaTestOracle.aes(bikeRandom + challengeDigest, keyBytes.copyOf(16), challengeIv, encrypt = true)
        val first = byteArrayOf(16) + challengeIv + encryptedChallenge
        val proof = pHex("D0D1D2D3D4D5D6D7D8D9DADBDCDDDEDF")
        val sessionKeys = checkNotNull(keys)
        val encryptedProof = AimaTestOracle.aes(proof, sessionKeys.bikeWrite, sessionKeys.bikeIv, encrypt = true)
        val proofMac = AimaTestOracle.hmac(encryptedProof, sessionKeys.bikeMac).also {
            if (corruptChallengeMac) it[0] = (it[0].toInt() xor 1).toByte()
        }
        val second = encryptedProof + proofMac
        val prefix = byteArrayOf(1, 0, 1, 0, 0, 0, 0, 0, 0, 0)
        val contents = prefix + pBe16(first.size) + first + byteArrayOf(0, 0) + pBe16(second.size) + second
        val packetSize = 9 + contents.size + 1
        val header = byteArrayOf(0x25, 0x25, 1, 0, 1, 2, 1) + pBe16(packetSize - 9)
        val withoutChecksum = header + contents
        return withoutChecksum + withoutChecksum.pXor()
    }

    private fun verifyChallengeResponse(packet: ByteArray) {
        checkFrameChecksum(packet)
        check(packet.pU8(4) == 1 && packet.pU8(5) == 3)
        val body = packet.copyOfRange(9, packet.size - 1)
        check(body.pU8(0) == 3)
        val length = body.pU16(1)
        val payload = body.copyOfRange(3, 3 + length)
        check(payload.size == 64)
        val sessionKeys = checkNotNull(keys)
        val response = payload.copyOfRange(0, 32)
        check(MessageDigest.isEqual(AimaTestOracle.hmac(response, sessionKeys.phoneMac), payload.copyOfRange(32, 64)))
        val proof = pHex("D0D1D2D3D4D5D6D7D8D9DADBDCDDDEDF")
        val expectedResponse = AimaTestOracle.aes(proof, sessionKeys.phoneWrite, sessionKeys.phoneIv, encrypt = true)
        pAssertBytes(expectedResponse, response)
    }

    private fun decodeApplicationRequest(packet: ByteArray): ByteArray {
        check(packet.size >= 74 && packet.pU16(7) + 9 == packet.size && packet.pU8(4) == 3)
        check(packet.pU8(9) == 16)
        val sessionKeys = checkNotNull(keys)
        val content = packet.copyOfRange(0, packet.size - 32)
        check(MessageDigest.isEqual(AimaTestOracle.hmac(content, sessionKeys.phoneMac), packet.copyOfRange(packet.size - 32, packet.size)))
        val plain = AimaTestOracle.aes(
            packet.copyOfRange(26, packet.size - 32), sessionKeys.phoneWrite, packet.copyOfRange(10, 26), encrypt = false,
        )
        check(plain.size >= 6 && plain.pU16(4) + 6 == plain.size)
        return plain
    }

    private fun makeQueryReply(request: ByteArray): ByteArray {
        val payload = ByteArray(21)
        payload[6] = request[12]
        payload[7] = request[13]
        pTestTimestamp.copyInto(payload, destinationOffset = 8)
        payload[16] = 2
        payload[17] = 1; payload[18] = lockValue.toByte()
        payload[19] = 2; payload[20] = poweredValue.toByte()
        val plain = byteArrayOf(0x40, 0x40, 0x86.toByte(), queryStatus.toByte()) + pBe16(payload.size) + payload
        val sessionKeys = checkNotNull(keys)
        return AimaTestOracle.v1Reply(0x86, plain, sessionKeys)
    }

    private fun makeCommandReply(request: ByteArray): ByteArray {
        val command = request.pU8(14)
        val enabled = request.pU8(15)
        if (command == 2) lockValue = enabled
        if (command == 3) poweredValue = enabled
        val payload = ByteArray(17)
        payload[6] = request[12]; payload[7] = request[13]
        pTestTimestamp.copyInto(payload, destinationOffset = 8)
        payload[14] = command.toByte(); payload[16] = enabled.toByte()
        val plain = byteArrayOf(0x40, 0x40, 0x85.toByte(), 1) + pBe16(payload.size) + payload
        return AimaTestOracle.v1Reply(0x85, plain, checkNotNull(keys))
    }

    override fun write(packet: ByteArray) {
        check(connected && !closed)
        writes += packet.copyOf()
        when {
            stage == 0 -> {
                enqueue(challengeFor(packet))
                stage = 1
            }
            packet.pU8(4) == 1 -> {
                verifyChallengeResponse(packet)
                stage = 2
            }
            else -> {
                val plain = decodeApplicationRequest(packet)
                decodedApplications += plain.copyOf()
                encryptedApplicationFrames += packet.copyOf()
                when (plain.pU8(2)) {
                    0x86 -> enqueue(makeQueryReply(plain))
                    0x85 -> enqueue(makeCommandReply(plain))
                    else -> error("Unexpected V1 operation")
                }
            }
        }
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0 && incoming.isNotEmpty()) { "Fake vehicle has no queued reply" }
        val size = minOf(readLimit, incoming.size)
        return incoming.copyOfRange(0, size).also { incoming = incoming.copyOfRange(size, incoming.size) }
    }

    override fun close() { closed = true; connected = false }

    override fun discardResponses() { incoming = byteArrayOf() }
}

private fun runV2DriverCheck(protocol: AimaProtocol, staleCoalesced: Boolean = false) {
    val credentials = VehicleCredentials(protocol, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
    val transport = FakeV2Transport(credentials, readLimit = 7, coalesceStaleQueryAtHandshake = staleCoalesced)
    val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 500)
    driver.authenticate()
    check(driver.isAuthorized)
    check(driver.isLocked == true)
    check(driver.isPowered == false)
    check(driver.unlock() == VehicleDriver.Result.CONFIRMED)
    check(driver.isLocked == false)
    check(driver.power(true) == VehicleDriver.Result.CONFIRMED)
    check(driver.isPowered == true)
    check(transport.writes.size == 6)
    driver.close()
}

fun runProtocolChecks() {
    protocolFailureNames = mutableListOf()
    protocolCheckCount = 0
    protocolCheck("RFC 4231 HMAC-SHA256 known answer") {
        val expected = pHex("B0344C61D8DB38535CA8AFCEAF0BF12B881DC200C9833DA726E9376C2E32CFF7")
        pAssertBytes(expected, AimaCrypto.hmac("Hi There".toByteArray(US_ASCII), ByteArray(20) { 0x0b }))
    }
    protocolCheck("TLS 1.2 SHA-256 PRF known answer") {
        val secret = ByteArray(32) { it.toByte() }
        val seed = ByteArray(32) { (it + 32).toByte() }
        val expected = pHex("AAC32D2E63047AE4FF412114B5E05BD888000230BCF1E51D9B3A2E3C10CB7AB1B1D0B314C548EACF00901BE024E53A3025F263567A7BBC52E54E310A20C371A4")
        pAssertBytes(expected, AimaCrypto.prf(secret, "test label", seed, 64))
        pAssertBytes(expected, AimaTestOracle.prf(secret, "test label", seed, 64))
    }
    protocolCheck("AES-CBC known answer and decrypt") {
        val key = pHex("2B7E151628AED2A6ABF7158809CF4F3C")
        val iv = pHex("000102030405060708090A0B0C0D0E0F")
        val plaintext = pHex("6BC1BEE22E409F96E93D7E117393172A")
        val ciphertext = AimaCrypto.aes(plaintext, key, iv, encrypt = true)
        pAssertBytes(pHex("7649ABAC8119B246CEE98E9B12E9197D"), ciphertext.copyOfRange(0, 16))
        pAssertBytes(plaintext, AimaCrypto.aes(ciphertext, key, iv, encrypt = false).copyOfRange(0, 16))
    }
    protocolCheck("native V2 and V3 request vectors") {
        val id = "12345678901234567890123456789012"
        val key = "0123456789abcdef0123456789abcdef"
        val codec = AimaV2Codec()
        val creds = VehicleCredentials(AimaProtocol.V2, id, key)
        val payload = byteArrayOf(0) + id.toByteArray() + key.toByteArray()
        val handshakeBody = byteArrayOf(2, 0xFE.toByte()) + pBe16(payload.size) + pBe16(0x1234) + payload
        pAssertBytes(AimaTestOracle.v2Request(1, 2, handshakeBody), codec.handshake(creds, 0x1234))
        val bindBody = byteArrayOf(1, 0xFE.toByte()) + pBe16(payload.size) + pBe16(0x1234) + payload
        pAssertBytes(AimaTestOracle.v2Request(1, 1, bindBody), codec.handshake(creds, 0x1234, bind = true))
        val now = java.time.LocalDateTime.of(2025, 1, 2, 3, 4, 5)
        val stamp = byteArrayOf(25, 1, 2, 3, 4, 5)
        val commandPayload = stamp + pBe16(0x1234) + byteArrayOf(2, 0)
        val commandBody = byteArrayOf(0x40, 0x40, 1, 0xFE.toByte()) + pBe16(commandPayload.size) + commandPayload
        pAssertBytes(AimaTestOracle.v2Request(3, 1, commandBody), codec.command(0x1234, 2, false, now))
        val queryPayload = stamp + pBe16(0x1234)
        val queryBody = byteArrayOf(0x40, 0x40, 3, 0xFE.toByte()) + pBe16(queryPayload.size) + queryPayload
        pAssertBytes(AimaTestOracle.v2Request(3, 3, queryBody), codec.query(0x1234, now))
        val sensingPayload = stamp + pBe16(0x1234) + byteArrayOf(4, 1)
        val sensingBody = byteArrayOf(0x40, 0x40, 4, 0xFE.toByte()) + pBe16(sensingPayload.size) + sensingPayload
        pAssertBytes(AimaTestOracle.v2Request(3, 4, sensingBody), codec.sensing(0x1234, 4, true, now))
        val settingPayload = stamp + pBe16(0x1234) + byteArrayOf(1) + pBe16(0x1234)
        val settingBody = byteArrayOf(0x40, 0x40, 2, 0xFE.toByte()) + pBe16(settingPayload.size) + settingPayload
        pAssertBytes(AimaTestOracle.v2Request(3, 2, settingBody), codec.setting(0x1234, 1, 0x1234, now))
        expectProtocolFailure { codec.setting(0x1234, 1, -1, now) }
        expectProtocolFailure { codec.setting(0x1234, 1, 65536, now) }
    }
    protocolCheck("V2 authentication, controls, and fragmented replies") { runV2DriverCheck(AimaProtocol.V2) }
    protocolCheck("V3 binding authentication and controls") { runV2DriverCheck(AimaProtocol.V3_BIND) }
    protocolCheck("V2 ignores a coalesced stale query response") { runV2DriverCheck(AimaProtocol.V2, staleCoalesced = true) }
    protocolCheck("V2 rejects handshake status failure") {
        val credentials = VehicleCredentials(AimaProtocol.V2, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val transport = FakeV2Transport(credentials, handshakeStatus = 0)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 250)
        expectProtocolFailure { driver.authenticate() }
        check(!driver.isAuthorized && transport.closed)
    }
    protocolCheck("V2 rejects query status failure") {
        val credentials = VehicleCredentials(AimaProtocol.V2, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val transport = FakeV2Transport(credentials, queryStatus = 0)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 250)
        expectProtocolFailure { driver.authenticate() }
        check(!driver.isAuthorized && transport.closed)
    }
    protocolCheck("V2 rejects unknown lock state") {
        val credentials = VehicleCredentials(AimaProtocol.V2, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val transport = FakeV2Transport(credentials, lockValue = 0xFF)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 250)
        expectProtocolFailure { driver.authenticate() }
        check(!driver.isAuthorized && driver.isLocked == null && transport.closed)
    }
    protocolCheck("V2 rejects a tampered handshake MAC") {
        val credentials = VehicleCredentials(AimaProtocol.V2, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val transport = FakeV2Transport(credentials, corruptHandshakeMac = true)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 250)
        expectProtocolFailure { driver.authenticate() }
        check(!driver.isAuthorized && transport.closed)
    }
    protocolCheck("V2 authenticated decode rejects malformed and tampered frames") {
        val codec = AimaV2Codec()
        val body = pQueryReply(1, 0x1234, 1, 0)
        val frame = AimaTestOracle.v2Response(3, 3, body)
        pAssertBytes(body, codec.decode(frame))
        expectProtocolFailure { codec.decode(byteArrayOf(0x26, 0x26)) }
        expectProtocolFailure { codec.decode(frame.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }) }
        expectProtocolFailure { codec.decode(AimaTestOracle.v2Response(3, 3, body, badChecksum = true)) }
    }
    protocolCheck("V2 frame assembler handles fragmentation and coalescing") {
        val codec = AimaV2Codec()
        val first = AimaTestOracle.v2Response(3, 3, pQueryReply(1, 7, 1, 0))
        val second = AimaTestOracle.v2Response(1, 2, byteArrayOf(2, 1, 0))
        val frames = AimaFrames(AimaProtocol.V2, codec)
        check(frames.append(first.copyOfRange(0, 17)).isEmpty())
        val parsed = frames.append(first.copyOfRange(17, first.size) + second)
        check(parsed.size == 2)
        pAssertBytes(first, parsed[0]); pAssertBytes(second, parsed[1])
        expectProtocolFailure { frames.append(byteArrayOf()) }
        expectProtocolFailure { AimaFrames(AimaProtocol.V2, codec).append(ByteArray(8193)) }
        expectProtocolFailure { AimaFrames(AimaProtocol.V2, codec).append(ByteArray(50)) }
    }
    protocolCheck("V1 independent vehicle challenge, proof, session, and unlock") {
        val credentials = VehicleCredentials(AimaProtocol.V1, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val transport = FakeV1Transport(credentials, readLimit = 9)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 500)
        driver.authenticate()
        check(driver.isAuthorized && driver.isLocked == true && driver.isPowered == false)
        val unlockResult = driver.unlock()
        check(unlockResult == VehicleDriver.Result.CONFIRMED) { "V1 unlock returned $unlockResult; lock state is ${driver.isLocked}; closed=${transport.closed}; writes=${transport.writes.size}" }
        check(driver.isLocked == false)
        check(transport.writes.size == 5)
        driver.close()
    }
    protocolCheck("V1 rejects invalid vehicle challenge digest") {
        val credentials = VehicleCredentials(AimaProtocol.V1, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val transport = FakeV1Transport(credentials, corruptChallengeDigest = true)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 250)
        expectProtocolFailure { driver.authenticate() }
        check(!driver.isAuthorized && transport.closed)
    }
    protocolCheck("V1 rejects invalid vehicle proof MAC") {
        val credentials = VehicleCredentials(AimaProtocol.V1, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val transport = FakeV1Transport(credentials, corruptChallengeMac = true)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 250)
        expectProtocolFailure { driver.authenticate() }
        check(!driver.isAuthorized && transport.closed)
    }
    protocolCheck("V1 rejects query failure and unknown lock state") {
        val credentials = VehicleCredentials(AimaProtocol.V1, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val rejected = FakeV1Transport(credentials, queryStatus = 0)
        val rejectedDriver = AimaVehicleDriver(credentials, rejected, timeoutMs = 250)
        expectProtocolFailure { rejectedDriver.authenticate() }
        check(!rejectedDriver.isAuthorized && rejected.closed)

        val unknown = FakeV1Transport(credentials, lockValue = 2)
        val unknownDriver = AimaVehicleDriver(credentials, unknown, timeoutMs = 250)
        expectProtocolFailure { unknownDriver.authenticate() }
        check(!unknownDriver.isAuthorized && unknownDriver.isLocked == null && unknown.closed)
    }
    protocolCheck("V1 short frames and challenge tampering are rejected") {
        val credentials = VehicleCredentials(AimaProtocol.V1, "12345678901234567890123456789012", "0123456789abcdef0123456789abcdef")
        val codec = AimaV1Codec(credentials)
        expectProtocolFailure { codec.decode(byteArrayOf()) }
        expectProtocolFailure { codec.answerChallenge(ByteArray(23)) }
        val frame = AimaTestOracle.v2Response(3, 3, pQueryReply(1, 1, 1, 0))
        expectProtocolFailure { AimaFrames(AimaProtocol.V1, AimaV2Codec()).append(frame) }
    }

    println("$protocolCheckCount protocol checks completed")
    check(protocolFailureNames.isEmpty()) {
        "Protocol check failures: ${protocolFailureNames.joinToString(", ")}"
    }
}

internal fun runNativeVehicleFeatureChecks() {
    val credentialId = "12345678901234567890123456789012"
    val bluetoothKey = "0123456789abcdef0123456789abcdef"
    val nativeProtocols = listOf(AimaProtocol.V1, AimaProtocol.V2, AimaProtocol.V3_BIND)
    nativeProtocols.forEach { protocol ->
        val credentials = VehicleCredentials(protocol, credentialId, bluetoothKey)
        val transport: VehicleTransport = if (protocol == AimaProtocol.V1) FakeV1Transport(credentials)
        else FakeV2Transport(credentials)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 500)
        driver.authenticate()

        check(driver.setFeature(VehicleFeature.SEAT_LOCK, 1) == FeatureValue(1, readBack = false))
        if (protocol == AimaProtocol.V1) {
            val fake = transport as FakeV1Transport
            val command = fake.decodedApplications.single { it.pU8(2) == 0x85 && it.pU8(14) == 4 }
            check(command.pU8(15) == 1)
            check(fake.encryptedApplicationFrames.isNotEmpty())
        } else {
            val fake = transport as FakeV2Transport
            val command = fake.writes.map(AimaTestOracle::decodeV2Request).single { plain ->
                plain.pU8(4) == 3 && plain.pU8(5) == 1 && plain.pU8(23) == 4
            }
            check(command.pU8(24) == 1)
        }

        check(driver.setFeature(VehicleFeature.BOOT_LOCK, 1) == FeatureValue(1, readBack = false))
        if (protocol == AimaProtocol.V1) {
            val fake = transport as FakeV1Transport
            val command = fake.decodedApplications.single { it.pU8(2) == 0x85 && it.pU8(14) == 16 }
            check(command.pU8(15) == 1)
        } else {
            val fake = transport as FakeV2Transport
            val command = fake.writes.map(AimaTestOracle::decodeV2Request).single { plain ->
                plain.pU8(4) == 3 && plain.pU8(5) == 1 && plain.pU8(23) == 16
            }
            check(command.pU8(24) == 1)
        }
        driver.close()
        println("PASS native seat lock command 4 and boot lock command 16 on $protocol")
    }

    listOf(AimaProtocol.V2, AimaProtocol.V3_BIND).forEach { protocol ->
        val credentials = VehicleCredentials(protocol, credentialId, bluetoothKey)
        val transport = FakeV2Transport(credentials)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 500)
        driver.authenticate()
        for (value in 0..1) {
            check(driver.setFeature(VehicleFeature.NATIVE_SENSING, value) == FeatureValue(value, readBack = false))
            val request = transport.writes.map(AimaTestOracle::decodeV2Request).last()
            check(request.pU8(4) == 3 && request.pU8(5) == 4)
            check(request.pU8(23) == 5 && request.pU8(24) == value)
        }
        driver.close()
        println("PASS native sensing operation 4 on $protocol")
    }

    val badEchoes = listOf(
        FakeV2Transport(
            VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), sensingReplySerialDelta = 1,
        ),
        FakeV2Transport(
            VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), sensingReplyOperation = 3,
        ),
        FakeV2Transport(
            VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), sensingReplyDirection = 4,
        ),
    )
    badEchoes.forEachIndexed { index, transport ->
        val credentials = VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 250)
        driver.authenticate()
        expectProtocolFailure { driver.setFeature(VehicleFeature.NATIVE_SENSING, 1) }
        check(driver.isAuthorized)
        driver.close()
        println("PASS native sensing rejects mismatched response echo $index")
    }

    val wrongSensingValue = FakeV2Transport(
        VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), sensingReplyValue = 0,
    )
    val wrongValueDriver = AimaVehicleDriver(
        VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), wrongSensingValue, timeoutMs = 250,
    )
    wrongValueDriver.authenticate()
    expectProtocolFailure { wrongValueDriver.setFeature(VehicleFeature.NATIVE_SENSING, 1) }
    wrongValueDriver.close()
    println("PASS native sensing rejects mismatched value echo")

    listOf(AimaProtocol.V2, AimaProtocol.V3_BIND).forEach { protocol ->
        val credentials = VehicleCredentials(protocol, credentialId, bluetoothKey)
        val transport = FakeV2Transport(credentials, readLimit = 7)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 500)
        driver.authenticate()
        for (seconds in listOf(0, 1, 180, 255, 256, 300, 600, 0x1234, 65535)) {
            check(driver.setFeature(VehicleFeature.AUTO_POWER_OFF, seconds) == FeatureValue(seconds, readBack = false))
            val request = AimaTestOracle.decodeV2Request(transport.writes.last())
            check(request.pU8(4) == 3 && request.pU8(5) == 2)
            check(request.pU8(23) == 1)
            pAssertBytes(byteArrayOf((seconds ushr 8).toByte(), seconds.toByte()), request.copyOfRange(24, 26))
        }
        val writesBeforeInvalidValues = transport.writes.size
        expectProtocolFailure { driver.setFeature(VehicleFeature.AUTO_POWER_OFF, -1) }
        expectProtocolFailure { driver.setFeature(VehicleFeature.AUTO_POWER_OFF, 65536) }
        check(transport.writes.size == writesBeforeInvalidValues)
        driver.close()
        println("PASS native AUTO_POWER_OFF command 1 with big-endian seconds on $protocol")
    }

    val v1Credentials = VehicleCredentials(AimaProtocol.V1, credentialId, bluetoothKey)
    val v1Transport = FakeV1Transport(v1Credentials)
    val v1Driver = AimaVehicleDriver(v1Credentials, v1Transport, timeoutMs = 500)
    v1Driver.authenticate()
    val v1WritesBefore = v1Transport.writes.size
    expectProtocolFailure { v1Driver.setFeature(VehicleFeature.AUTO_POWER_OFF, 300) }
    check(v1Transport.writes.size == v1WritesBefore)
    v1Driver.close()
    println("PASS native AUTO_POWER_OFF is unavailable on V1")

    val badSettingReplies = listOf(
        FakeV2Transport(VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), settingReplySerialDelta = 1),
        FakeV2Transport(VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), settingReplyOperation = 1),
        FakeV2Transport(VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), settingReplyCommand = 2),
    )
    badSettingReplies.forEachIndexed { index, transport ->
        val credentials = VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey)
        val driver = AimaVehicleDriver(credentials, transport, timeoutMs = 250)
        driver.authenticate()
        expectProtocolFailure { driver.setFeature(VehicleFeature.AUTO_POWER_OFF, 300) }
        check(driver.isAuthorized)
        driver.close()
        println("PASS native AUTO_POWER_OFF rejects mismatched response echo $index")
    }

    val rejectedSetting = FakeV2Transport(
        VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey), settingReplySuccess = 0,
    )
    val rejectedCredentials = VehicleCredentials(AimaProtocol.V2, credentialId, bluetoothKey)
    val rejectedDriver = AimaVehicleDriver(rejectedCredentials, rejectedSetting, timeoutMs = 500)
    rejectedDriver.authenticate()
    expectProtocolFailure { rejectedDriver.setFeature(VehicleFeature.AUTO_POWER_OFF, 300) }
    check(rejectedDriver.isAuthorized)
    rejectedDriver.close()
    println("PASS native AUTO_POWER_OFF rejects unsuccessful setting response")
}
