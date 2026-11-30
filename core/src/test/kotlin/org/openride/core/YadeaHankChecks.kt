package org.openride.core

private data class AdvertisementGolden(
    val length: Int,
    val rotateBit2: Boolean?,
    val plain: ByteArray,
    val encrypted: ByteArray,
)

private data class KeyGolden(val address: ByteArray, val key: ByteArray)
private data class DeviceCodeGolden(val address: ByteArray, val valid: ByteArray, val invalid: ByteArray)

private fun hankHex(vararg chunks: String): ByteArray {
    val value = chunks.joinToString("")
    require(value.length % 2 == 0)
    return value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}

private fun assertHankBytes(expected: ByteArray, actual: ByteArray, label: String) {
    check(expected.contentEquals(actual)) {
        "${label} expected=" + expected.joinToString("") { "%02x".format(it.toInt() and 255) } +
            " actual=" + actual.joinToString("") { "%02x".format(it.toInt() and 255) }
    }
}

private val hankAdvertisementGoldens = listOf(
        AdvertisementGolden(
            6, null,
            hankHex("1734516e8ba8"),
            hankHex("1dca539071a8")
        ),
        AdvertisementGolden(
            8, false,
            hankHex("1734516e8ba8c5e2"),
            hankHex("1dca539071a8c5e2")
        ),
        AdvertisementGolden(
            8, true,
            hankHex("1734516e8ba8c7e2"),
            hankHex("1d599a21b8a8c7e2")
        ),
        AdvertisementGolden(
            20, false,
            hankHex("1734516e8ba8c5e2ff1c39567390adcae704213e"),
            hankHex("1dca539071a8c5e235e23ba8896eaf34edfa23c0")
        ),
        AdvertisementGolden(
            20, true,
            hankHex("1734516e8ba8c7e2ff1c39567390adcae704213e"),
            hankHex("1d599a21b8a8c7e2a9c59d1589cd7d68f65f2318")
        ),
        AdvertisementGolden(
            240, false,
            hankHex(
                "1734516e8ba8c5e2ff1c39567390adcae704213e5b7895b2cfec092643607d9ab7d4f10e2b4865829fbcd9f613304d6a",
                "87a4c1defb1835526f8ca9c6e3001d3a577491aecbe805223f5c7996b3d0ed0a2744617e9bb8d5f20f2c496683a0bdda",
                "f714314e6b88a5c2dffc193653708daac7e4011e3b587592afcce90623405d7a97b4d1ee0b2845627f9cb9d6f3102d4a",
                "6784a1bedbf815324f6c89a6c3e0fd1a3754718eabc8e5021f3c597693b0cdea0724415e7b98b5d2ef0c294663809dba",
                "d7f4112e4b6885a2bfdcf91633506d8aa7c4e1fe1b3855728facc9e603203d5a7794b1ceeb0825425f7c99b6d3f00d2a",
            ),
            hankHex(
                "1dca539071a8c5e235e23ba8896eaf34edfa23c0a186974cc5120bd8b99e7f64bd2af3f0d1b6677cd542db08e9ce4f94",
                "8d5ac32001e637ac6572ab3819fe1fc45d8a9350311607dcf5a27b68492eeff42dba63806146d70c05d24b98795ebf24",
                "fdea33b09176a73c95021bc8a98e8f54cd1a03e0c1a6776ca532ebf8d9be5f849d4ad310f1d6479cb562bb2809ee2fb4",
                "6d7aa340210617cc45928b58391effe43daa73705136e7fc55c25b88694ecf140dda43a08166b72ce5f22bb8997e9f44",
                "dd0a13d0b196875c7522fbe8c9ae6f74ad3ae300e1c6578c8552cb18f9de3fa47d6ab33011f627bc15829b48290e0fd4",
            )
        ),
        AdvertisementGolden(
            240, true,
            hankHex(
                "1734516e8ba8c7e2ff1c39567390adcae704213e5b7895b2cfec092643607d9ab7d4f10e2b4865829fbcd9f613304d6a",
                "87a4c1defb1835526f8ca9c6e3001d3a577491aecbe805223f5c7996b3d0ed0a2744617e9bb8d5f20f2c496683a0bdda",
                "f714314e6b88a5c2dffc193653708daac7e4011e3b587592afcce90623405d7a97b4d1ee0b2845627f9cb9d6f3102d4a",
                "6784a1bedbf815324f6c89a6c3e0fd1a3754718eabc8e5021f3c597693b0cdea0724415e7b98b5d2ef0c294663809dba",
                "d7f4112e4b6885a2bfdcf91633506d8aa7c4e1fe1b3855728facc9e603203d5a7794b1ceeb0825425f7c99b6d3f00d2a",
            ),
            hankHex(
                "1d599a21b8a8c7e2a9c59d1589cd7d68f65f23180d0dcb89c54258b1dcd37f8ced54f91ed1d63bf8ea48db014f9da792",
                "8d4b1e4080dc37952be4d50719dff889ae51930a892c839bf554dbd0a4c5ef9e6975b11061c8be18825a4b13cbbcdf84",
                "fd5d9961c8cea787ac048d19a9d17ca8e643031c0e4dbb8da5465ff1ecd75f90ec94e902f1da3a39da4cbb0548dd9796",
                "6d4f1d8090c017992a25c50b39c3ffc99e55730e8a6cf39f5558da11b4c9cf8268b5a11481ccbd58f25e2b17ccfccf88",
                "dd4198a1d8d2878bab44fd1dc9d57be8d647e3000f8dab91854a5e30fcdb3f94ebd4d90611de39798a509b09491c879a",
            )
        )
)

private val hankKeyGoldens = listOf(
        KeyGolden(
            hankHex("123456789abc"),
            hankHex("4297f44b137152d124bf2473dd797a93")
        ),
        KeyGolden(
            hankHex("001122334455"),
            hankHex("4297f54b12955335255a2597399d7a93")
        )
)

private val hankDeviceCodeGoldens = listOf(
        DeviceCodeGolden(
            hankHex("123456789abc"),
            hankHex("34567888cc0062626a"),
            hankHex("35567888cc0062626a")
        ),
        DeviceCodeGolden(
            hankHex("001122334455"),
            hankHex("34567861124b164778"),
            hankHex("35567861124b164778")
        )
)

fun runYadeaHankChecks() {
    val codec = YadeaHankCodec()
    val rotationKey = hankHex("1023456789ab")
    for (golden in hankAdvertisementGoldens) {
        check(golden.plain.size == golden.length)
        if (golden.rotateBit2 != null) {
            check(((golden.plain[6].toInt() and 2) != 0) == golden.rotateBit2)
        }
        assertHankBytes(
            golden.encrypted,
            codec.encrypt(golden.plain, rotationKey),
            "Yadea encrypt length=" + golden.length + " rotateBit2=" + golden.rotateBit2
        )
        assertHankBytes(
            golden.plain,
            codec.decrypt(golden.encrypted, rotationKey),
            "Yadea decrypt length=" + golden.length + " rotateBit2=" + golden.rotateBit2
        )
    }

    assertHankBytes(hankHex("5a9600"), codec.pks(), "Yadea PKS export")
    assertHankBytes(hankHex("5a9603"), codec.pke(), "Yadea PKE export")

    for ((index, golden) in hankKeyGoldens.withIndex()) {
        assertHankBytes(golden.key, codec.deriveKey(golden.address), "Yadea KeyEncrypt vector " + index)
    }
    for ((index, golden) in hankDeviceCodeGoldens.withIndex()) {
        check(codec.matchesDeviceCode(golden.address, golden.valid)) { "Yadea DecodingCode valid vector " + index }
        check(!codec.matchesDeviceCode(golden.address, golden.invalid)) { "Yadea DecodingCode invalid vector " + index }
    }

    check(runCatching { codec.encrypt(ByteArray(5), rotationKey) }.isFailure)
    check(runCatching { codec.decrypt(ByteArray(5), rotationKey) }.isFailure)
    check(runCatching { codec.encrypt(ByteArray(241), rotationKey) }.isFailure)
    check(runCatching { codec.decrypt(ByteArray(241), rotationKey) }.isFailure)
    check(runCatching { codec.encrypt(ByteArray(6), ByteArray(5)) }.isFailure)
    check(runCatching { codec.decrypt(ByteArray(6), ByteArray(7)) }.isFailure)
    check(runCatching { codec.deriveKey(ByteArray(5)) }.isFailure)
    check(runCatching { codec.matchesDeviceCode(ByteArray(6), ByteArray(8)) }.isFailure)
    println("PASS Yadea Hank native ELF golden vectors")
}
