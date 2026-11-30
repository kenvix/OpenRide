package org.openride.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.openride.core.*
import java.time.LocalTime

private data class YadeaForm(val title: String, val fields: List<Pair<String,IntRange>>, val options: List<Int> = emptyList(),
    val make: (List<Int>) -> YadeaSettingAction)

private val yadeaMultiForms = listOf(
    YadeaForm("自定义驾驶模式",listOf("回收模式" to 0..3,"回收级别" to 0..7,"油门灵敏度" to 0..7,"牵引力控制" to 0..3)) {
        YadeaSettingAction.Riding(it[0],it[1],it[2],it[3])
    },
    YadeaForm("距离校准参数",listOf("距离参考值" to 0..255,"环境系数" to 0..65535)) { YadeaSettingAction.Calibration(it[0],it[1]) },
    YadeaForm("氛围灯",listOf("颜色模式" to 0..3,"主颜色红色" to 0..255,"主颜色绿色" to 0..255,"主颜色蓝色" to 0..255,
        "副颜色红色" to 0..255,"副颜色绿色" to 0..255,"副颜色蓝色" to 0..255,"显示效果" to 0..7,"工作模式" to 0..7)) {
        YadeaSettingAction.Atmosphere(it[0],(it[1] shl 16) or (it[2] shl 8) or it[3],
            (it[4] shl 16) or (it[5] shl 8) or it[6],it[7],it[8])
    },
    YadeaForm("超速提示设置",listOf("原模块提示设置" to 0..3,"新模块提示设置" to 0..3)) { YadeaSettingAction.OverspeedAlert(it[0],it[1]) }
)

@Composable
internal fun YadeaAdvancedPanel(control: ControlSnapshot, enabled: Boolean, onAction: (FeatureRequest) -> Unit) {
    var editing by remember(control.address) { mutableStateOf<YadeaForm?>(null) }
    var selected by remember(control.address) { mutableIntStateOf(7) }
    val classic = control.protocol == VehicleProtocol.YADEA_CLASSIC
    HorizontalDivider()
    Text(if(classic) "Classic 车辆设置" else "雅迪车辆设置",style=MaterialTheme.typography.titleMedium)
    if(classic) {
        OutlinedButton(onClick={editing=YadeaForm("氛围灯颜色",listOf("红色" to 0..255,"绿色" to 0..255,"蓝色" to 0..255)) { YadeaSettingAction.ClassicColor(it[0],it[1],it[2]) }},enabled=enabled) { Text("氛围灯颜色") }
        OutlinedButton(onClick={editing=YadeaForm("车辆自检",emptyList()) { YadeaSettingAction.ClassicDiagnosis }},enabled=enabled) { Text("车辆自检") }
        OutlinedButton(onClick={editing=YadeaForm("清除本次里程",emptyList()) { YadeaSettingAction.ClassicTripReset }},enabled=enabled) { Text("清除本次里程") }
    } else {
        val definitions = remember { YadeaSettingsCodec.definitions.associateBy { it.command } }
        val titles = remember { yadeaSettingTitles.filterKeys { it in definitions } }
        ChoiceMenu("功能",titles[selected].orEmpty(),titles.values.toList(),enabled) { title -> selected=titles.entries.first { it.value == title }.key }
        OutlinedButton(onClick={
            val definition=definitions.getValue(selected)
            val range=when(selected) {
                202 -> 200..2000
                203 -> 75..100
                308 -> 0..100
                319 -> 0..1
                else -> definition.values
            }
            editing=YadeaForm(titles.getValue(selected),if(range == null) emptyList() else listOf(
                when(selected) { 202 -> "充电功率（W）"; 203 -> "充电上限（%）"; 130 -> "解锁密码"; 54 -> "速度上限（km/h）"; 308 -> "亮度"; else -> "设置值" } to range),
                if(selected == 202) (200..2000 step 50).toList() else definition.options.filter { range == null || it in range }) {
                YadeaSettingAction.Scalar(selected,it.firstOrNull() ?: 0)
            }
        },enabled=enabled,modifier=Modifier.testTag("yadeaSettingEdit")) { Text("设置所选功能") }
        yadeaMultiForms.forEach { form -> OutlinedButton(onClick={editing=form},enabled=enabled) { Text(form.title) } }
        OutlinedButton(onClick={
            val now=LocalTime.now()
            onAction(FeatureRequest(yadea=YadeaSettingAction.Time(now.hour,now.minute,now.second)))
        },enabled=enabled) { Text("同步手机时间") }
    }
    editing?.let { form ->
        YadeaSettingsDialog(form,enabled,onDismiss={editing=null}) { action ->
            editing=null
            onAction(FeatureRequest(yadea=action))
        }
    }
}

@Composable
private fun YadeaSettingsDialog(form: YadeaForm, enabled: Boolean, onDismiss: () -> Unit, onSave: (YadeaSettingAction) -> Unit) {
    val inputs = remember(form) { form.fields.map { mutableStateOf(it.second.first.toString()) } }
    val values=inputs.map { it.value.toIntOrNull() }
    val valid=form.fields.indices.all { i -> values[i]?.let { it in form.fields[i].second } == true } &&
        (form.options.isEmpty() || values.firstOrNull() in form.options)
    AlertDialog(onDismissRequest=onDismiss,title={Text(form.title)},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            if(form.fields.isEmpty()) Text("连接车辆并发送${form.title}指令。")
            form.fields.forEachIndexed { index, (title,range) ->
                if(index == 0 && form.options.isNotEmpty()) ChoiceMenu(title,inputs[index].value,form.options.map(Int::toString),enabled) { inputs[index].value=it }
                else OutlinedTextField(value=inputs[index].value,onValueChange={inputs[index].value=it},enabled=enabled,singleLine=true,
                    label={Text(title)},supportingText={Text("${range.first}–${range.last}")},isError=values[index] !in range,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.testTag("yadeaSettingValue_$index"))
            }
        }
    },confirmButton={TextButton(onClick={onSave(form.make(values.map(::requireNotNull)))},enabled=enabled && valid) { Text("发送设置") }},
        dismissButton={TextButton(onClick=onDismiss) { Text("取消") }})
}
