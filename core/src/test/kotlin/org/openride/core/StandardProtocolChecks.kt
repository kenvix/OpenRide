package org.openride.core

import java.nio.charset.StandardCharsets.US_ASCII
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

private fun standardHex(value: String): ByteArray = ByteArray(value.length / 2) {
    value.substring(it * 2, it * 2 + 2).toInt(16).toByte()
}

private fun standardHex(value: ByteArray): String = value.joinToString("") { "%02X".format(it.toInt() and 255) }

private fun standardAssertBytes(expected: ByteArray, actual: ByteArray) {
    check(expected.contentEquals(actual)) {
        "Expected ${standardHex(expected)}, got ${standardHex(actual)}"
    }
}

private fun standardExpectFailure(block: () -> Unit) {
    check(runCatching(block).isFailure) { "Expected operation to fail" }
}

private fun verifyStandardResetPayload(data: ByteArray, key: ByteArray) {
    check(data.size == 48)
    val random = data.copyOfRange(0, 16)
    standardAssertBytes(StandardTestOracle.sha256(random + key), data.copyOfRange(16, 48))
}

private data class StandardOracleReply(val command: Int, val data: ByteArray)
private enum class StandardReplyCorruption { CRC, CIPHERTEXT }

/** Independent wire oracle used by the synthetic vehicle; expected fixed frames are hard-coded below. */
private object StandardTestOracle {
    private val crcTable = IntArray(256) { tableIndex ->
        var value = tableIndex shl 8
        repeat(8) {
            value = if (value and 0x8000 != 0) ((value shl 1) xor 0xA8B3) and 0xFFFF
            else (value shl 1) and 0xFFFF
        }
        value
    }

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun crc16(data: ByteArray): Int {
        var crc = 0
        data.forEach { value ->
            val index = ((crc ushr 8) xor (value.toInt() and 255)) and 255
            crc = ((crc shl 8) xor crcTable[index]) and 0xFFFF
        }
        return crc
    }

    fun encode(command: Int, data: ByteArray = byteArrayOf(), key: ByteArray? = null,
        corruptCrc: Boolean = false, corruptCiphertext: Boolean = false): ByteArray {
        require(command in 0..255 && data.size <= 222)
        val crcInput = byteArrayOf((data.size + 2).toByte(), command.toByte(), 0) + data
        val crc = (crc16(crcInput) and 255) xor (if (corruptCrc) 1 else 0)
        val body = byteArrayOf(command.toByte(), crc.toByte()) + data
        val encoded = if (key == null) body else aes(body, key, encrypt = true)
        if (corruptCiphertext) {
            require(key != null && encoded.isNotEmpty())
            encoded[0] = (encoded[0].toInt() xor 1).toByte()
        }
        val padding = if (key == null) 0 else encoded.size - body.size
        val flags = (if (key == null) 0 else 0x80) or (padding and 0x8F)
        return byteArrayOf(flags.toByte(), encoded.size.toByte()) + encoded
    }

    fun decode(packet: ByteArray, key: ByteArray? = null, requireEncryption: Boolean = key != null): StandardOracleReply {
        require(packet.size >= 4 && packet.u8(1) + 2 == packet.size)
        require(packet.u8(0) and 0x70 == 0)
        val encrypted = packet.u8(0) and 0x80 != 0
        require(encrypted || !requireEncryption)
        val body = if (encrypted) aes(packet.copyOfRange(2, packet.size), checkNotNull(key), encrypt = false)
        else packet.copyOfRange(2, packet.size)
        require(body.size >= 2)
        val actualPadding = packet.size - 2 - body.size
        val flaggedPadding = packet.u8(0) and 0x7F
        require(if (encrypted) flaggedPadding == actualPadding || (flaggedPadding == 0 && actualPadding == 16)
        else flaggedPadding == 0)
        val crcInput = byteArrayOf(body.size.toByte(), body[0], 0) + body.copyOfRange(2, body.size)
        require((crc16(crcInput) and 255) == body.u8(1))
        return StandardOracleReply(body.u8(0), body.copyOfRange(2, body.size))
    }

    private fun aes(data: ByteArray, key: ByteArray, encrypt: Boolean): ByteArray {
        require(key.size == 16)
        return Cipher.getInstance("AES/ECB/PKCS5Padding").run {
            init(if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            doFinal(data)
        }
    }
}

private fun ByteArray.u8(index: Int): Int = this[index].toInt() and 255

private data class StandardObservedMessage(
    val channel: Int,
    val command: Int,
    val data: ByteArray,
    val encrypted: Boolean,
)

private class StandardFakeTransport(
    private val enrollment: Boolean,
    ownerKey: ByteArray? = null,
    factoryKey: ByteArray? = null,
    initialGuard: Int = 1,
    initialPower: Int = 0,
    private val applyControlStateChanges: Boolean = true,
    private val corruptFactoryProof: Boolean = false,
    private val suppressControlAck: Boolean = false,
    private val rejectControlCommand: Int? = null,
    private val rejectedControlCode: Int = 1,
    private val controlReplyCorruption: StandardReplyCorruption? = null,
    private val initialOwnerVerificationReply: ByteArray = byteArrayOf(0),
    private val iotConfigurationReply: ByteArray = byteArrayOf(0),
    private val readLimit: Int = Int.MAX_VALUE,
) : VehicleTransport {
    private var ownerKey = ownerKey?.copyOf()
    private val factoryKey = factoryKey?.copyOf()
    private var phoneRandom: ByteArray? = null
    private var sessionKey: ByteArray? = null
    private var channel = 0
    private var pending = byteArrayOf()
    private var resetSeen = false
    private var connected = false
    var connectCalls = 0
        private set
    var closed = false
        private set
    var guard = initialGuard
        private set
    var powerState = initialPower
        private set
    var failNextGuardQuery = false
    var failNextPowerQuery = false
    var droppedGuardQueries = 0
    val observed = mutableListOf<StandardObservedMessage>()
    val selectedChannels = mutableListOf<Int>()

    fun setGuardState(value: Int) {
        require(value in 0..3)
        guard = value
    }

    private val authChallenge = standardHex("101112131415161718191A1B1C1D1E1F")
    private val bikeRandom = standardHex("A0A1A2A3A4A5A6A7A8A9AAABACADAEAF")
    private val bindChallenge = standardHex("202122232425262728292A2B2C2D2E2F")

    override fun connect() {
        check(!closed)
        connectCalls++
        connected = true
    }

    override fun selectChannel(channel: Int) {
        check(connected)
        require(channel in 0..4)
        this.channel = channel
        selectedChannels += channel
    }

    override fun discardResponses() {
        pending = byteArrayOf()
    }

    override fun write(packet: ByteArray) {
        check(connected)
        val encrypted = packet.u8(0) and 0x80 != 0
        val key = if (!encrypted) null else when (channel) {
            0 -> checkNotNull(ownerKey) { "No owner key is available for the bind channel" }
            1, 2 -> checkNotNull(sessionKey) { "No session key is available for this channel" }
            else -> error("Unexpected encrypted channel $channel")
        }
        val request = StandardTestOracle.decode(packet, key, requireEncryption = encrypted)
        val message = StandardObservedMessage(channel, request.command, request.data, encrypted)
        observed += message

        when {
            channel == 0 && request.command == 5 -> handleReset(message)
            channel == 0 && request.command == 3 -> handleOwnerAuth(message)
            channel == 0 && request.command == 1 && enrollment -> handleBind(message)
            channel == 0 && request.command == 2 && enrollment -> handleBindConfirmation(message)
            channel == 0 && (request.command == 6 || request.command == 22) -> handleInitialOwnerVerification(message)
            channel == 4 && request.command == 13 -> handleIotConfiguration(message)
            channel == 2 && request.command == 8 -> handleGuardQuery(message)
            channel == 2 && request.command == 2 -> handlePowerQuery(message)
            channel == 1 -> handleControl(message)
            else -> error("Unexpected vehicle request on channel $channel: command ${request.command}")
        }
    }

    private fun handleInitialOwnerVerification(message: StandardObservedMessage) {
        check(enrollment && message.channel == 0 && !message.encrypted)
        when (message.command) {
            6 -> check(message.data.isEmpty())
            22 -> check(message.data.contentEquals(byteArrayOf(0)))
            else -> error("Unexpected initial-owner command ${message.command}")
        }
        respond(message.command or 0x80, initialOwnerVerificationReply, null)
    }

    private fun handleIotConfiguration(message: StandardObservedMessage) {
        check(enrollment && message.channel == 4 && message.command == 13 && !message.encrypted)
        respond(message.command or 0x80, iotConfigurationReply, null)
    }

    private fun handleReset(message: StandardObservedMessage) {
        check(!enrollment && !message.encrypted)
        val key = checkNotNull(ownerKey)
        verifyStandardResetPayload(message.data, key)
        resetSeen = true
    }

    private fun handleOwnerAuth(message: StandardObservedMessage) {
        check(!enrollment && resetSeen && message.encrypted)
        check(message.data.contentEquals(byteArrayOf(0)))
        val key = checkNotNull(ownerKey)
        sessionKey = StandardTestOracle.sha256(key + authChallenge.copyOf(16)).copyOf(16)
        respond(message.command or 0x80, authChallenge, key)
    }

    private fun handleBind(message: StandardObservedMessage) {
        check(enrollment && !message.encrypted)
        val factory = checkNotNull(factoryKey)
        check(message.data.size == 48)
        val random = message.data.copyOfRange(0, 16)
        standardAssertBytes(StandardTestOracle.sha256(random + factory), message.data.copyOfRange(16, 48))
        phoneRandom = random
        val proof = StandardTestOracle.sha256(bikeRandom + factory)
        if (corruptFactoryProof) proof[0] = (proof[0].toInt() xor 1).toByte()
        ownerKey = StandardTestOracle.sha256(random + bikeRandom + factory).copyOf(16)
        respond(message.command or 0x80, bikeRandom + proof, null)
    }

    private fun handleBindConfirmation(message: StandardObservedMessage) {
        check(enrollment && message.encrypted)
        check(message.data.contentEquals(byteArrayOf(0)))
        val key = checkNotNull(ownerKey)
        check(phoneRandom != null)
        sessionKey = StandardTestOracle.sha256(key + bindChallenge.copyOf(16)).copyOf(16)
        respond(message.command or 0x80, bindChallenge, key)
    }

    private fun handleGuardQuery(message: StandardObservedMessage) {
        check(message.encrypted && message.data.isEmpty())
        if (droppedGuardQueries > 0) {
            droppedGuardQueries--
            return
        }
        if (failNextGuardQuery) {
            failNextGuardQuery = false
            return
        }
        respond(message.command or 0x80, byteArrayOf(guard.toByte()), checkNotNull(sessionKey))
    }

    private fun handlePowerQuery(message: StandardObservedMessage) {
        check(message.encrypted && message.data.isEmpty())
        if (failNextPowerQuery) {
            failNextPowerQuery = false
            return
        }
        respond(message.command or 0x80, byteArrayOf(powerState.toByte()), checkNotNull(sessionKey))
    }

    private fun handleControl(message: StandardObservedMessage) {
        check(message.encrypted)
        val key = checkNotNull(sessionKey)
        if (message.command == rejectControlCommand) {
            respond(message.command or 0x80, byteArrayOf(rejectedControlCode.toByte()), key)
            return
        }
        when (message.command) {
            1 -> {
                check(message.data.size == 1 && message.data.u8(0) in 0..1)
                if (applyControlStateChanges) guard = message.data.u8(0)
            }
            2 -> {
                check(message.data.size == 1 && message.data.u8(0) in 0..1)
                if (applyControlStateChanges) powerState = message.data.u8(0)
            }
            4 -> check(message.data.contentEquals(byteArrayOf(1, 3)))
            else -> error("Unexpected control command ${message.command}")
        }
        if (suppressControlAck) return
        val reply = StandardTestOracle.encode(
            message.command or 0x80,
            byteArrayOf(0),
            key,
            corruptCrc = controlReplyCorruption == StandardReplyCorruption.CRC,
            corruptCiphertext = controlReplyCorruption == StandardReplyCorruption.CIPHERTEXT,
        )
        pending += reply
    }

    private fun respond(command: Int, data: ByteArray, key: ByteArray?) {
        pending += StandardTestOracle.encode(command, data, key)
    }

    override fun read(timeoutMs: Long): ByteArray {
        check(timeoutMs > 0)
        if (pending.isEmpty()) throw java.util.concurrent.TimeoutException("Fake vehicle reply timed out")
        val size = minOf(readLimit, pending.size)
        return pending.copyOfRange(0, size).also { pending = pending.copyOfRange(size, pending.size) }
    }

    override fun close() {
        closed = true
        connected = false
    }
}

fun runStandardProtocolChecks() {
    val checks = linkedMapOf<String, () -> Unit>(
        "CRC, plaintext frame, and encrypted golden frame" to {
            val codec = AimaStandardCodec()
            val crcInput = standardHex("0325005A")
            check(codec.crc16(crcInput) == 0xC895) { "Unexpected CRC-16 value" }

            val plaintextGolden = standardHex("000325955A")
            standardAssertBytes(plaintextGolden, codec.encode(0x25, standardHex("5A")))
            val plaintextReply = codec.decode(plaintextGolden)
            check(plaintextReply.command == 0x25)
            standardAssertBytes(standardHex("5A"), plaintextReply.data)

            val key = standardHex("000102030405060708090A0B0C0D0E0F")
            val encryptedGolden = standardHex("8D10A6BB8F09EF154E05693E2C3ECF43176E")
            standardAssertBytes(encryptedGolden, codec.encode(0x25, standardHex("5A"), key))
            val encryptedReply = codec.decode(encryptedGolden, key)
            check(encryptedReply.command == 0x25)
            standardAssertBytes(standardHex("5A"), encryptedReply.data)
        },
        "NIST AES-128 ECB known answer" to {
            val key = standardHex("2B7E151628AED2A6ABF7158809CF4F3C")
            val plaintext = standardHex("6BC1BEE22E409F96E93D7E117393172A")
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
            standardAssertBytes(standardHex("3AD77BB40D7A3660A89ECAF32466EF97"), cipher.doFinal(plaintext))
        },
        "SHA-256 known answer used by vehicle key derivation" to {
            standardAssertBytes(
                standardHex("BA7816BF8F01CFEA414140DE5DAE2223B00361A396177A9CB410FF61F20015AD"),
                StandardTestOracle.sha256("abc".toByteArray(US_ASCII)),
            )
        },
        "reset proof uses random then digest and rejects the former reversed layout" to {
            val key = standardHex("00112233445566778899AABBCCDDEEFF")
            val random = standardHex("101112131415161718191A1B1C1D1E1F")
            verifyStandardResetPayload(random + StandardTestOracle.sha256(random + key), key)
            standardExpectFailure {
                verifyStandardResetPayload(StandardTestOracle.sha256(random + key) + random, key)
            }
        },
        "decoder rejects bad CRC, tampered ciphertext, invalid length, and plaintext auth reply" to {
            val codec = AimaStandardCodec()
            val plaintextGolden = standardHex("000325955A")
            val badCrc = plaintextGolden.copyOf().also { it[3] = (it[3].toInt() xor 1).toByte() }
            standardExpectFailure { codec.decode(badCrc) }

            val key = standardHex("000102030405060708090A0B0C0D0E0F")
            val encrypted = codec.encode(0x25, ByteArray(24) { it.toByte() }, key)
            val tampered = encrypted.copyOf().also { it[2] = (it[2].toInt() xor 1).toByte() }
            standardExpectFailure { codec.decode(tampered, key) }

            val invalidLength = plaintextGolden.copyOf().also { it[1] = (it[1].toInt() + 1).toByte() }
            standardExpectFailure { codec.decode(invalidLength) }
            standardExpectFailure {
                codec.decode(StandardTestOracle.encode(0x83, byteArrayOf(1)), key, requireEncryption = true)
            }
        },
        "encrypted block-aligned body accepts the protocol zero padding flag" to {
            val codec = AimaStandardCodec()
            val key = standardHex("000102030405060708090A0B0C0D0E0F")
            val data = ByteArray(14) { (it + 1).toByte() }
            val packet = codec.encode(0x31, data, key)
            check(packet.u8(0) == 0x80)
            check(codec.decode(packet, key).data.contentEquals(data))
        },
        "frame assembler handles fragments and combined packets" to {
            val first = standardHex("000325955A")
            val second = standardHex("8D10A6BB8F09EF154E05693E2C3ECF43176E")
            val frames = StandardFrames()
            check(frames.append(first.copyOfRange(0, 3)).isEmpty())
            val parsed = frames.append(first.copyOfRange(3, first.size) + second)
            check(parsed.size == 2)
            standardAssertBytes(first, parsed[0])
            standardAssertBytes(second, parsed[1])
            standardExpectFailure { StandardFrames().append(byteArrayOf()) }
            standardExpectFailure { StandardFrames().append(byteArrayOf(0, 1)) }
        },
        "initial owner verification uses the profile-specific command and body" to {
            val profiles = listOf(
                Triple(AimaProtocol.STANDARD, 6, byteArrayOf()),
                Triple(AimaProtocol.STANDARD_2_1, 22, byteArrayOf(0)),
            )
            for ((protocol, expectedCommand, expectedData) in profiles) {
                val credentials = VehicleCredentials(protocol, k0 = "102132435465768798a9bacbdcedfe0f")
                val transport = StandardFakeTransport(enrollment = true)
                val stages = mutableListOf<Int>()
                val driver = AimaStandardVehicleDriver(credentials, transport, allowEnrollment = true, timeoutMs = 250)
                driver.prepareInitialOwner(onStage = { stages.add(it) })
                val request = transport.observed.single()
                check(request.channel == 0 && request.command == expectedCommand && !request.encrypted)
                standardAssertBytes(expectedData, request.data)
                check(transport.selectedChannels == listOf(0))
                check(transport.connectCalls == 1)
                check(stages == listOf(1, 2))
                driver.close()
            }
        },
        "IoT owner setup sends channel-four command 13 with ordered length-prefixed fields" to {
            val transport = StandardFakeTransport(enrollment = true)
            val driver = AimaStandardVehicleDriver(VehicleCredentials(AimaProtocol.STANDARD,
                k0 = "102132435465768798a9bacbdcedfe0f"), transport,
                allowEnrollment = true, timeoutMs = 250)
            val stages = mutableListOf<Int>()
            driver.prepareInitialOwner("AB", "CDE", "A1B2C3D4") { stages.add(it) }
            check(transport.selectedChannels == listOf(4, 0))
            check(transport.observed.size == 2)
            val iot = transport.observed[0]
            check(iot.channel == 4 && iot.command == 13 && !iot.encrypted)
            standardAssertBytes(standardHex("0241420343444504A1B2C3D4"), iot.data)
            val physicalVerification = transport.observed[1]
            check(physicalVerification.channel == 0 && physicalVerification.command == 6 && !physicalVerification.encrypted)
            check(physicalVerification.data.isEmpty())
            check(stages == listOf(0, 1, 2))
            driver.close()
        },
        "skipping physical owner verification keeps IoT setup and completes K0 enrollment" to {
            val factoryKey = standardHex("102132435465768798A9BACBDCEDFE0F")
            for (protocol in listOf(AimaProtocol.STANDARD, AimaProtocol.STANDARD_2_1)) {
                val credentials = VehicleCredentials(protocol, k0 = standardHex(factoryKey).lowercase())
                val transport = StandardFakeTransport(enrollment = true, factoryKey = factoryKey)
                var established: VehicleCredentials? = null
                val stages = mutableListOf<Int>()
                val driver = AimaStandardVehicleDriver(credentials, transport, allowEnrollment = true,
                    onKeyEstablished = { established = it }, timeoutMs = 500)

                driver.prepareInitialOwner("AB", "CDE", "A1B2C3D4", verifyPhysicalOwner = false) {
                    stages.add(it)
                }
                check(stages == listOf(0, 2))
                check(transport.observed.size == 1)
                check(transport.observed.single().let { it.channel == 4 && it.command == 13 && !it.encrypted })
                standardAssertBytes(standardHex("0241420343444504A1B2C3D4"), transport.observed.single().data)
                check(transport.observed.none { it.channel == 0 && it.command in listOf(6, 22) })

                driver.authenticate()
                check(driver.isAuthorized)
                val bind = transport.observed.single { it.channel == 0 && it.command == 1 }
                check(!bind.encrypted && bind.data.size == 48)
                val confirmation = transport.observed.single { it.channel == 0 && it.command == 2 }
                check(confirmation.encrypted && confirmation.data.contentEquals(byteArrayOf(0)))
                check(transport.observed.none { it.channel == 0 && it.command in listOf(6, 22) })

                val phoneRandom = bind.data.copyOfRange(0, 16)
                val bikeRandom = standardHex("A0A1A2A3A4A5A6A7A8A9AAABACADAEAF")
                val expectedOwnerKey = StandardTestOracle.sha256(phoneRandom + bikeRandom + factoryKey).copyOf(16)
                standardAssertBytes(expectedOwnerKey, standardHex(checkNotNull(established?.k1)))
                driver.close()
            }
        },
        "skipping physical owner verification does not skip K0 proof validation" to {
            val factoryKey = standardHex("102132435465768798A9BACBDCEDFE0F")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k0 = standardHex(factoryKey).lowercase())
            val transport = StandardFakeTransport(enrollment = true, factoryKey = factoryKey, corruptFactoryProof = true)
            val driver = AimaStandardVehicleDriver(credentials, transport, allowEnrollment = true, timeoutMs = 500)
            driver.prepareInitialOwner("AB", "CDE", "A1B2C3D4", verifyPhysicalOwner = false)
            standardExpectFailure { driver.authenticate() }
            check(!driver.isAuthorized && transport.closed)
            check(transport.observed.any { it.channel == 0 && it.command == 1 })
            check(transport.observed.none { it.channel == 0 && it.command == 2 })
        },
        "initial owner verification rejects nonzero and empty acknowledgements" to {
            for (acknowledgement in listOf(byteArrayOf(1), byteArrayOf())) {
                val transport = StandardFakeTransport(enrollment = true,
                    initialOwnerVerificationReply = acknowledgement)
                val driver = AimaStandardVehicleDriver(VehicleCredentials(AimaProtocol.STANDARD,
                    k0 = "102132435465768798a9bacbdcedfe0f"), transport,
                    allowEnrollment = true, timeoutMs = 250)
                standardExpectFailure { driver.prepareInitialOwner() }
                check(transport.observed.single().let { it.channel == 0 && it.command == 6 && it.data.isEmpty() })
                driver.close()
            }
        },
        "IoT configuration rejects nonzero and empty acknowledgements before owner verification" to {
            for (acknowledgement in listOf(byteArrayOf(1), byteArrayOf())) {
                val transport = StandardFakeTransport(enrollment = true, iotConfigurationReply = acknowledgement)
                val driver = AimaStandardVehicleDriver(VehicleCredentials(AimaProtocol.STANDARD,
                    k0 = "102132435465768798a9bacbdcedfe0f"), transport,
                    allowEnrollment = true, timeoutMs = 250)
                standardExpectFailure { driver.prepareInitialOwner("AB", "CDE", "A1B2C3D4") }
                check(transport.observed.single().let { it.channel == 4 && it.command == 13 })
                check(transport.observed.none { it.channel == 0 && it.command == 6 })
                driver.close()
            }
        },
        "known K1 skips initial owner verification without connecting" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey)
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val driver = AimaStandardVehicleDriver(credentials, transport, allowEnrollment = true, timeoutMs = 250)
            driver.prepareInitialOwner()
            check(transport.connectCalls == 0)
            check(transport.selectedChannels.isEmpty() && transport.observed.isEmpty())
            driver.close()
        },
        "K1 resume validates reset proof, auth nonce, queries, and control mappings" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey, readLimit = 7)
            val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 500)
            driver.authenticate()
            check(driver.isAuthorized)
            check(driver.isLocked == true && driver.isPowered == false)

            check(driver.unlock() == VehicleDriver.Result.CONFIRMED)
            check(driver.isLocked == false)
            check(driver.power(true) == VehicleDriver.Result.CONFIRMED)
            check(driver.isPowered == true)
            check(driver.find() == VehicleDriver.Result.CONFIRMED)
            check(driver.lock() == VehicleDriver.Result.CONFIRMED)
            check(driver.isLocked == true)

            val reset = transport.observed.first()
            val auth = transport.observed[1]
            check(reset.channel == 0 && reset.command == 5 && !reset.encrypted)
            check(reset.data.size == 48)
            check(auth.channel == 0 && auth.command == 3 && auth.encrypted)
            standardAssertBytes(byteArrayOf(0), auth.data)
            val find = transport.observed.single { it.channel == 1 && it.command == 4 }
            standardAssertBytes(byteArrayOf(1, 3), find.data)
            check(transport.observed.any { it.channel == 2 && it.command == 8 && it.encrypted })
            check(transport.observed.any { it.channel == 2 && it.command == 2 && it.encrypted })
            check(transport.selectedChannels.first() == 0)
            driver.close()
            check(transport.closed)
        },
        "missing initial power query preserves authentication and allows a confirmed unlock" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey).also {
                it.failNextPowerQuery = true
            }
            val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 120)
            driver.authenticate()
            check(driver.isAuthorized)
            check(driver.isLocked == true)
            check(driver.isPowered == null)
            check(driver.unlock() == VehicleDriver.Result.CONFIRMED)
            check(driver.isLocked == false)
            check(transport.observed.count { it.channel == 1 && it.command == 1 } == 1)
            driver.close()
        },
        "K0 enrollment verifies bike proof and reports the derived K1" to {
            val factoryKey = standardHex("102132435465768798A9BACBDCEDFE0F")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k0 = standardHex(factoryKey).lowercase())
            val transport = StandardFakeTransport(enrollment = true, factoryKey = factoryKey, readLimit = 5)
            var established: VehicleCredentials? = null
            val driver = AimaStandardVehicleDriver(credentials, transport, allowEnrollment = true,
                onKeyEstablished = { established = it }, timeoutMs = 500)
            driver.authenticate()
            check(driver.isAuthorized && driver.isLocked == true && driver.isPowered == false)
            val bind = transport.observed.first()
            check(bind.channel == 0 && bind.command == 1 && !bind.encrypted)
            check(bind.data.size == 48)
            val confirmation = transport.observed.single { it.channel == 0 && it.command == 2 }
            check(confirmation.encrypted)
            standardAssertBytes(byteArrayOf(0), confirmation.data)

            val phoneRandom = bind.data.copyOfRange(0, 16)
            val bikeRandom = standardHex("A0A1A2A3A4A5A6A7A8A9AAABACADAEAF")
            val expectedOwnerKey = StandardTestOracle.sha256(phoneRandom + bikeRandom + factoryKey).copyOf(16)
            val saved = checkNotNull(established)
            standardAssertBytes(expectedOwnerKey, standardHex(checkNotNull(saved.k1)))
            driver.close()
        },
        "K0 enrollment rejects an invalid bike proof before confirmation" to {
            val factoryKey = standardHex("102132435465768798A9BACBDCEDFE0F")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k0 = standardHex(factoryKey).lowercase())
            val transport = StandardFakeTransport(enrollment = true, factoryKey = factoryKey, corruptFactoryProof = true)
            val driver = AimaStandardVehicleDriver(credentials, transport, allowEnrollment = true, timeoutMs = 500)
            standardExpectFailure { driver.authenticate() }
            check(!driver.isAuthorized && transport.closed)
            check(transport.observed.none { it.channel == 0 && it.command == 2 })
        },
        "confirmed binding saves K1 before a later state-query failure" to {
            val factoryKey = standardHex("102132435465768798A9BACBDCEDFE0F")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k0 = standardHex(factoryKey).lowercase())
            val transport = StandardFakeTransport(enrollment = true, factoryKey = factoryKey, initialGuard = 9)
            var established: VehicleCredentials? = null
            val driver = AimaStandardVehicleDriver(credentials, transport, allowEnrollment = true,
                onKeyEstablished = { established = it }, timeoutMs = 500)
            driver.authenticate()
            check(driver.isAuthorized && !transport.closed)
            check(driver.isLocked == null && driver.isPowered == false)
            val bind = transport.observed.single { it.channel == 0 && it.command == 1 }
            val phoneRandom = bind.data.copyOfRange(0, 16)
            val bikeRandom = standardHex("A0A1A2A3A4A5A6A7A8A9AAABACADAEAF")
            val expectedOwnerKey = StandardTestOracle.sha256(phoneRandom + bikeRandom + factoryKey).copyOf(16)
            val saved = checkNotNull(established)
            standardAssertBytes(expectedOwnerKey, standardHex(checkNotNull(saved.k1)))
            check(transport.observed.any { it.channel == 0 && it.command == 2 })
            check(transport.observed.any { it.channel == 2 && it.command == 8 })
        },
        "control acknowledgement without target-state confirmation reports sent and writes once" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey,
                initialGuard = 1, applyControlStateChanges = false, readLimit = 9)
            val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 500)
            driver.authenticate()
            val previousGuardQueries = transport.observed.count { it.channel == 2 && it.command == 8 }
            check(driver.unlock() == VehicleDriver.Result.SENT)
            check(driver.isLocked == true)
            check(transport.observed.count { it.channel == 1 && it.command == 1 && it.data.contentEquals(byteArrayOf(0)) } == 1)
            check(transport.observed.count { it.channel == 2 && it.command == 8 } in (previousGuardQueries + 1)..(previousGuardQueries + 3))
            driver.close()
        },
        "state confirmation succeeds after a control acknowledgement timeout" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey, suppressControlAck = true)
            val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 500)
            driver.authenticate()
            check(driver.unlock() == VehicleDriver.Result.CONFIRMED)
            check(driver.isLocked == false)
            check(transport.observed.count { it.channel == 1 && it.command == 1 } == 1)
            driver.close()
        },
        "guard and power controls confirm from only their corresponding state" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val unlockTransport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey, suppressControlAck = true)
            val unlockDriver = AimaStandardVehicleDriver(credentials, unlockTransport, timeoutMs = 500)
            unlockDriver.authenticate()
            val priorPowerQueries = unlockTransport.observed.count { it.channel == 2 && it.command == 2 }
            unlockTransport.failNextPowerQuery = true
            check(unlockDriver.unlock() == VehicleDriver.Result.CONFIRMED)
            check(unlockDriver.isLocked == false)
            check(unlockTransport.observed.count { it.channel == 2 && it.command == 2 } == priorPowerQueries)
            unlockDriver.close()

            val powerTransport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey)
            val powerDriver = AimaStandardVehicleDriver(credentials, powerTransport, timeoutMs = 500)
            powerDriver.authenticate()
            val priorGuardQueries = powerTransport.observed.count { it.channel == 2 && it.command == 8 }
            powerTransport.failNextGuardQuery = true
            check(powerDriver.power(true) == VehicleDriver.Result.CONFIRMED)
            check(powerDriver.isPowered == true)
            check(powerTransport.observed.count { it.channel == 2 && it.command == 8 } == priorGuardQueries)
            powerDriver.close()
        },
        "state query retains guard confirmed before power query failure" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey)
            val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 250)
            driver.authenticate()
            transport.setGuardState(0)
            transport.failNextPowerQuery = true
            check(runCatching { driver.queryState() }.isFailure)
            check(driver.isLocked == false)
            check(driver.isPowered == null)
            driver.close()
        },
        "missing target-state replies after acknowledgement report sent without another write" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey)
            val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 500)
            driver.authenticate()
            val previousGuardQueries = transport.observed.count { it.channel == 2 && it.command == 8 }
            transport.droppedGuardQueries = 3
            check(driver.unlock() == VehicleDriver.Result.SENT)
            check(driver.isLocked == null)
            check(transport.observed.count { it.channel == 1 && it.command == 1 } == 1)
            check(transport.observed.count { it.channel == 2 && it.command == 8 } in (previousGuardQueries + 1)..(previousGuardQueries + 3))
            driver.close()
        },
        "vehicle explicitly rejects a control command" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey,
                rejectControlCommand = 1, rejectedControlCode = 0x2A)
            val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 500)
            driver.authenticate()
            val rejection = runCatching { driver.unlock() }.exceptionOrNull()
            check(rejection is VehicleCommandRejected && rejection.status == 0x2A)
            check(driver.isLocked == true)
            check(transport.observed.count { it.channel == 1 && it.command == 1 } == 1)
            driver.close()
        },
        "damaged control acknowledgement CRC or ciphertext remains failed" to {
            val ownerKey = standardHex("00112233445566778899AABBCCDDEEFF")
            val credentials = VehicleCredentials(AimaProtocol.STANDARD, k1 = standardHex(ownerKey).lowercase())
            for (corruption in listOf(StandardReplyCorruption.CRC, StandardReplyCorruption.CIPHERTEXT)) {
                val transport = StandardFakeTransport(enrollment = false, ownerKey = ownerKey,
                    controlReplyCorruption = corruption)
                val driver = AimaStandardVehicleDriver(credentials, transport, timeoutMs = 500)
                driver.authenticate()
                check(driver.unlock() == VehicleDriver.Result.FAILED)
                check(transport.observed.count { it.channel == 1 && it.command == 1 } == 1)
                driver.close()
            }
        },
        "automatic unlock does not retry a sent command during the same approach" to {
            val driver = object : VehicleDriver {
                override val supportsUnlock = true
                override val isAuthorized = true
                override val isLocked: Boolean? = true
                var writes = 0
                override fun unlock(): VehicleDriver.Result {
                    writes++
                    return VehicleDriver.Result.SENT
                }
            }
            val controller = AutoUnlockController(driver, cooldownMs = 0).also { it.enabled = true }
            check(controller.onEvent(ProximityEvent.NEAR, 0) == AutoUnlockController.Outcome.SENT)
            check(controller.onEvent(ProximityEvent.NEAR, 1) == AutoUnlockController.Outcome.IGNORED)
            check(controller.onEvent(ProximityEvent.LOST, 2) == AutoUnlockController.Outcome.IGNORED)
            check(controller.onEvent(ProximityEvent.NEAR, 3) == AutoUnlockController.Outcome.IGNORED)
            check(driver.writes == 1)
            check(controller.onEvent(ProximityEvent.AWAY, 4) == AutoUnlockController.Outcome.IGNORED)
            check(controller.onEvent(ProximityEvent.NEAR, 5) == AutoUnlockController.Outcome.SENT)
            check(driver.writes == 2)
        },
        "STANDARD_2_1 selects the standard driver" to {
            val key = "00112233445566778899aabbccddeeff"
            val driver = vehicleDriver(VehicleCredentials(AimaProtocol.STANDARD_2_1, k1 = key),
                StandardFakeTransport(enrollment = false, ownerKey = standardHex(key)))
            check(driver is AimaStandardVehicleDriver)
            driver.authenticate()
            check(driver.isAuthorized && driver.isLocked == true)
            check(driver.unlock() == VehicleDriver.Result.CONFIRMED)
            check(driver.isLocked == false)
            driver.close()
        },
    )

    checks.forEach { (name, test) ->
        test()
        println("PASS standard $name")
    }
    println("${checks.size} standard protocol checks passed")
}

internal data class FeatureOracleReply(val command: Int, val data: ByteArray)

internal fun featureOracleEncode(command: Int, data: ByteArray, key: ByteArray?): ByteArray =
    StandardTestOracle.encode(command, data, key)

internal fun featureOracleDecode(packet: ByteArray, key: ByteArray?, requireEncryption: Boolean): FeatureOracleReply =
    StandardTestOracle.decode(packet, key, requireEncryption).let { FeatureOracleReply(it.command, it.data) }

internal fun featureOracleSha256(data: ByteArray): ByteArray = StandardTestOracle.sha256(data)
