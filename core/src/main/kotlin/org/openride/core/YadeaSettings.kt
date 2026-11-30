package org.openride.core

data class YadeaSettingDefinition(val command: Int, val values: IntRange?, val options: List<Int> = emptyList())

internal class YadeaSettingRule(val definition: YadeaSettingDefinition, private val encode: (Int) -> ByteArray) {
    fun payload(value: Int): ByteArray {
        require(if(definition.values == null) value == 0 else value in definition.values)
        require(definition.options.isEmpty() || value in definition.options)
        return encode(value)
    }
    companion object {
        fun fixed(id: Int, hex: String) = YadeaSettingRule(YadeaSettingDefinition(id,null)) { AimaCrypto.fromHex(hex) }
        fun options(id: Int, values: Map<Int,String>) = YadeaSettingRule(YadeaSettingDefinition(id,values.keys.min()..values.keys.max(),values.keys.toList())) { AimaCrypto.fromHex(values.getValue(it)) }
        fun field(id: Int, range: IntRange, hex: String, position: Int, mask: Int, value: (Int) -> Int) =
            YadeaSettingRule(YadeaSettingDefinition(id,range)) { input ->
                AimaCrypto.fromHex(hex).also { data -> data[position]=((data.u8(position) and mask.inv()) or (value(input) and mask)).toByte() }
            }
        fun number(id: Int, range: IntRange, hex: String, position: Int, width: Int, value: (Int) -> Int) =
            YadeaSettingRule(YadeaSettingDefinition(id,range)) { input ->
                val result = value(input)
                require(result in 0..if(width == 2) 65535 else 255)
                AimaCrypto.fromHex(hex).also { data -> repeat(width) { index -> data[position+index]=(result ushr ((width-index-1)*8)).toByte() } }
            }
    }
}

sealed interface YadeaSettingAction {
    data class Scalar(val command: Int, val value: Int = 0) : YadeaSettingAction
    data class Riding(val recoveryMode: Int, val recoveryLevel: Int, val throttle: Int, val traction: Int) : YadeaSettingAction
    data class Calibration(val reference: Int, val environment: Int) : YadeaSettingAction
    data class Atmosphere(val mode: Int, val primary: Int, val secondary: Int, val effect: Int, val operation: Int) : YadeaSettingAction
    data class OverspeedAlert(val oldModule: Int?, val newModule: Int?) : YadeaSettingAction
    data class Time(val hour: Int, val minute: Int, val second: Int) : YadeaSettingAction
    data class ClassicColor(val red: Int, val green: Int, val blue: Int) : YadeaSettingAction
    data object ClassicDiagnosis : YadeaSettingAction
    data object ClassicTripReset : YadeaSettingAction
}

object YadeaSettingsCodec {
    val definitions: List<YadeaSettingDefinition> get() = YadeaSettingRules.values.values.map { it.definition }

    fun frame(action: YadeaSettingAction, bindingType: Int = 1): ByteArray {
        require(bindingType in 0..7)
        var order = 3
        var binding = bindingType
        val suffix = when(action) {
            is YadeaSettingAction.Scalar -> {
                if(action.command == 13) order=1
                if(action.command == 14) order=0
                if(action.command in 39..43) binding=action.command-39
                requireNotNull(YadeaSettingRules.values[action.command]) { "Unknown Yadea setting" }.payload(action.value)
            }
            is YadeaSettingAction.Riding -> {
                require(action.recoveryMode in 0..3 && action.recoveryLevel in 0..7 && action.throttle in 0..7 && action.traction in 0..3)
                ByteArray(48) { 0xFF.toByte() }.also { data ->
                    data[46]=((action.recoveryMode shl 6) or (action.recoveryLevel shl 3) or action.throttle).toByte()
                    data[47]=(0xFC or action.traction).toByte()
                }
            }
            is YadeaSettingAction.Calibration -> {
                require(action.reference in 0..255 && action.environment in 0..65535)
                ByteArray(37) { 0xFF.toByte() }+bytes(action.reference)+le16(action.environment)
            }
            is YadeaSettingAction.Atmosphere -> {
                require(action.mode in 0..3 && action.primary in 0..0xFFFFFF && action.secondary in 0..0xFFFFFF && action.effect in 0..7 && action.operation in 0..7)
                ByteArray(65) { 0xFF.toByte() }.also { data ->
                    data[16]=(0xFC or action.mode).toByte()
                    repeat(3) { i -> data[57+i]=(action.primary ushr ((2-i)*8)).toByte(); data[61+i]=(action.secondary ushr ((2-i)*8)).toByte() }
                    data[64]=(0xC0 or (action.operation shl 3) or action.effect).toByte()
                }
            }
            is YadeaSettingAction.OverspeedAlert -> {
                require(action.oldModule != null || action.newModule != null)
                require(action.oldModule == null || action.oldModule in 0..3)
                require(action.newModule == null || action.newModule in 0..3)
                ByteArray(8) { 0xFF.toByte() }.also { data ->
                    action.oldModule?.let { data[1]=(0xFC or it).toByte() }
                    action.newModule?.let { data[4]=(0xFC or it).toByte() }
                }
            }
            is YadeaSettingAction.Time -> {
                require(action.hour in 0..23 && action.minute in 0..59 && action.second in 0..59)
                ByteArray(40) { 0xFF.toByte() }+bytes(action.hour,action.minute,action.second)
            }
            else -> error("This setting uses the Classic protocol")
        }
        val body = if(action is YadeaSettingAction.OverspeedAlert) suffix else bytes(1,0,8,8,(order shl 6) or (binding shl 3))+suffix
        require(body.size <= 255)
        val checked=bytes(0x3E,body.size)+body
        return bytes(0x59,0x44)+checked+bytes(checked.sumOf { it.toInt() and 255 } and 255,0x4B,0x4A)
    }
}

@Synchronized fun YadeaTtpVehicleDriver.setting(action: YadeaSettingAction) = sendSetting(action)
