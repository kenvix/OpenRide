package org.openride.core

private data class YadeaSettingFrameGolden(val command: Int, val value: Int, val expected: ByteArray)

private object YadeaSettingFrameOracle {
    fun load(): List<YadeaSettingFrameGolden> {
        val stream = requireNotNull(
            Thread.currentThread().contextClassLoader.getResourceAsStream("yadea-setting-frames.tsv"),
        ) { "Missing Yadea setting frame oracle resource" }
        return stream.bufferedReader().useLines { lines ->
            lines.filter { it.isNotBlank() && !it.startsWith("#") }
                .map { line ->
                    val fields = line.split('\t')
                    require(fields.size == 3) { "Malformed Yadea setting oracle row: $line" }
                    YadeaSettingFrameGolden(
                        command = fields[0].toInt(),
                        value = fields[1].toInt(),
                        expected = decodeHex(fields[2]),
                    )
                }
                .toList()
        }
    }

    private fun decodeHex(value: String): ByteArray {
        require(value.length % 2 == 0) { "Odd-length Yadea setting frame hex" }
        return ByteArray(value.length / 2) { index ->
            value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}

private fun assertYadeaSettingFrameMatchesOracle(
    command: Int,
    value: Int,
    expected: ByteArray,
    actual: ByteArray,
) {
    if (expected.contentEquals(actual)) return
    val commonLength = minOf(expected.size, actual.size)
    val difference = (0 until commonLength).firstOrNull { expected[it] != actual[it] } ?: commonLength
    fun byteAt(bytes: ByteArray): String =
        if (difference >= bytes.size) "<end>" else "%02x".format(bytes[difference].toInt() and 0xff)
    error(
        "Yadea SDK frame mismatch: command=$command value=$value firstDifference=$difference " +
            "expectedByte=${byteAt(expected)} actualByte=${byteAt(actual)} " +
            "expectedSize=${expected.size} actualSize=${actual.size}",
    )
}

private fun expectYadeaSettingRejected(command: Int, value: Int) {
    check(runCatching {
        YadeaSettingsCodec.frame(YadeaSettingAction.Scalar(command, value), bindingType = 1)
    }.isFailure) { "Expected Yadea setting rejection: command=$command value=$value" }
}

fun runYadeaSettingRuleChecks() {
    val definitions = YadeaSettingsCodec.definitions.associateBy { it.command }
    check(definitions.size == 242) { "Expected 242 scalar setting definitions, got ${definitions.size}" }
    val vectors = YadeaSettingFrameOracle.load()
    check(vectors.size == 696) { "Expected 696 valid SDK frame vectors, got ${vectors.size}" }
    val goldenCommands = vectors.map { it.command }.toSet()
    check(goldenCommands == definitions.keys) {
        "SDK vectors must cover every scalar setting: missing=${definitions.keys - goldenCommands}, " +
            "unexpected=${goldenCommands - definitions.keys}"
    }

    for ((command, value, expected) in vectors) {
        val definition = requireNotNull(definitions[command]) { "No Yadea definition for command=$command" }
        if (definition.values == null) {
            check(value == 0) { "Null-range setting must use value 0: command=$command value=$value" }
        } else {
            check(value in definition.values) {
                "SDK vector is outside the defined range: command=$command value=$value range=${definition.values}"
            }
        }
        if (definition.options.isNotEmpty()) {
            check(value in definition.options) {
                "SDK vector is not an allowed option: command=$command value=$value options=${definition.options}"
            }
        }

        val actual = YadeaSettingsCodec.frame(YadeaSettingAction.Scalar(command, value), bindingType = 1)
        check(actual.size >= 8 && actual.copyOfRange(4, 8).contentEquals(byteArrayOf(1, 0, 8, 8))) {
            "Unexpected binding-1 metadata for command=$command value=$value"
        }
        assertYadeaSettingFrameMatchesOracle(command, value, expected, actual)
    }

    for (definition in definitions.values) {
        val range = definition.values
        if (range == null) {
            expectYadeaSettingRejected(definition.command, 1)
        } else {
            expectYadeaSettingRejected(definition.command, range.first - 1)
            expectYadeaSettingRejected(definition.command, range.last + 1)
        }
        if (definition.options.isNotEmpty()) {
            for (option in definition.options) {
                check(runCatching {
                    YadeaSettingsCodec.frame(YadeaSettingAction.Scalar(definition.command, option), bindingType = 1)
                }.isSuccess) { "Listed Yadea option was rejected: command=${definition.command} value=$option" }
            }
            val optionRange = requireNotNull(range) { "Options require a bounded setting range: command=${definition.command}" }
            val unsupportedOption = (optionRange.first..optionRange.last).firstOrNull { it !in definition.options }
            if (unsupportedOption != null) expectYadeaSettingRejected(definition.command, unsupportedOption)
        }
    }

    for (command in listOf(185, 192, 200, 214, 227, 247)) {
        check(command !in definitions) { "Multi-argument command unexpectedly has a scalar rule: $command" }
        expectYadeaSettingRejected(command, 0)
    }
}
