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

internal val NfcLearningResult.title: String get() = when(this) {
    NfcLearningResult.LOADING -> "请将钥匙贴近车辆的 NFC 感应区"
    NfcLearningResult.SUCCEEDED -> "NFC 钥匙已添加"
    NfcLearningResult.FAILED -> "车辆未能添加此钥匙"
    NfcLearningResult.NOT_FOUND -> "车辆未检测到 NFC 钥匙"
    NfcLearningResult.DUPLICATE_PRIMARY -> "此钥匙已登记为主钥匙"
    NfcLearningResult.DUPLICATE_SECONDARY -> "此钥匙已登记为副钥匙"
    NfcLearningResult.NEED_POWER -> "请先给车辆上电，再添加 NFC 钥匙"
    NfcLearningResult.CANCELLED -> "已停止添加 NFC 钥匙"
    NfcLearningResult.TIMEOUT -> "添加 NFC 钥匙已超时"
    NfcLearningResult.UNKNOWN -> "车辆返回了未知的 NFC 学习结果"
}

internal fun advancedSettingTitle(action: AimaSettingAction, result: AimaSettingResult?): String = when(action) {
    AimaSettingAction.ReadNfc -> "NFC 钥匙已读取"
    is AimaSettingAction.EnableNfc -> "NFC 设置已更新"
    is AimaSettingAction.DeleteNfc -> "NFC 钥匙已删除"
    is AimaSettingAction.LearnNfc -> result?.learning?.title ?: "NFC 学习已结束"
    AimaSettingAction.StopNfc -> NfcLearningResult.CANCELLED.title
    AimaSettingAction.ReadSound -> "提示音设置已读取"
    is AimaSettingAction.WriteSound -> "提示音设置已更新"
    is AimaSettingAction.PlaySound -> "车辆已确认试听指令"
    is AimaSettingAction.WritePeripheral -> if(result?.peripheralStatus in 0x10..0x13) "设置已保存，请检查摄像头遮挡情况" else "车辆已确认外设设置"
    AimaSettingAction.ReadDvr -> "行车记录仪设置已读取"
    AimaSettingAction.ReadControllerLimits -> "控制器参数范围已读取"
    is AimaSettingAction.UploadSound -> "车辆已确认自定义音效"
    AimaSettingAction.StopAudio -> "已停止发送音效"
    is AimaSettingAction.ReadPlayer -> "自定义驾驶模式已读取"
    is AimaSettingAction.UploadPattern -> "车辆已确认自定义图案"
    AimaSettingAction.StopPattern -> "已停止发送图案"
    is AimaSettingAction.ReadPeripheral -> "外设设置已读取"
}

@Composable
internal fun AimaAdvancedPanel(control: ControlSnapshot, enabled: Boolean, onAction: (FeatureRequest) -> Unit) {
    var adding by remember(control.address) { mutableStateOf(false) }
    var deleting by remember(control.address) { mutableStateOf<String?>(null) }
    var soundDialog by remember(control.address) { mutableStateOf(false) }
    fun send(action: AimaSettingAction) = onAction(FeatureRequest(advanced=action))
    HorizontalDivider()
    Text("NFC 钥匙",style=MaterialTheme.typography.titleMedium)
    Text(when(control.nfc?.availability) { 0 -> "NFC 已启用"; 1 -> "NFC 已关闭"; else -> "NFC 状态未读取" })
    if(control.learningNfc) {
        Text(NfcLearningResult.LOADING.title)
        LinearProgressIndicator(Modifier.fillMaxWidth())
        OutlinedButton(onClick={send(AimaSettingAction.StopNfc)},modifier=Modifier.testTag("nfcCancel")) { Text("停止添加") }
    } else {
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick={send(AimaSettingAction.ReadNfc)},enabled=enabled,modifier=Modifier.testTag("nfcRead")) { Text("读取钥匙") }
            OutlinedButton(onClick={adding=true},enabled=enabled && control.nfc != null && control.nfc.ids.size < 3,modifier=Modifier.testTag("nfcAdd")) { Text("添加钥匙") }
        }
    }
    control.nfcResult?.let { Text(it.title) }
    control.nfc?.let { nfc ->
        if(nfc.ids.isEmpty()) Text("尚未登记 NFC 钥匙")
        nfc.ids.forEach { id -> ListItem(headlineContent={Text(id)},trailingContent={
            TextButton(onClick={deleting=id},enabled=enabled) { Text("删除") }
        }) }
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            TextButton(onClick={send(AimaSettingAction.EnableNfc(true))},enabled=enabled) { Text("启用 NFC") }
            TextButton(onClick={send(AimaSettingAction.EnableNfc(false))},enabled=enabled) { Text("关闭 NFC") }
        }
    }
    HorizontalDivider()
    Text("提示音设置",style=MaterialTheme.typography.titleMedium)
    control.sound?.let { Text("音效 ${it.effectId} · ${it.volume?.let { value -> if(value in 0..4) "音量 ${value+1}级" else "音量未识别" } ?: "车辆未提供音量设置"}") }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick={send(AimaSettingAction.ReadSound)},enabled=enabled,modifier=Modifier.testTag("soundRead")) { Text("读取设置") }
        OutlinedButton(onClick={soundDialog=true},enabled=enabled && control.sound != null,modifier=Modifier.testTag("soundEdit")) { Text("设置与试听") }
    }
    AimaAudioPanel(control,enabled,onAction)
    AimaPeripheralPanel(control,enabled,onAction)
    if(adding) AlertDialog(onDismissRequest={adding=false},title={Text("添加 NFC 钥匙")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("将钥匙贴近车辆的 NFC 感应区，点击开始添加，等待车辆返回结果。最多可登记 3 把钥匙。")
        }
    },confirmButton={TextButton(onClick={
        val slot = (control.nfc?.ids?.size ?: return@TextButton)+1
        adding=false
        send(AimaSettingAction.LearnNfc(slot))
    },enabled=enabled && control.nfc != null && control.nfc.ids.size < 3,modifier=Modifier.testTag("nfcLearn")) { Text("开始添加") }},
        dismissButton={TextButton(onClick={adding=false}) { Text("取消") }})
    deleting?.let { id -> AlertDialog(onDismissRequest={deleting=null},title={Text("删除 NFC 钥匙")},text={Text("删除钥匙 $id 后，该钥匙将无法继续控制车辆。")},
        confirmButton={TextButton(onClick={deleting=null;send(AimaSettingAction.DeleteNfc(id))},enabled=enabled) { Text("删除") }},
        dismissButton={TextButton(onClick={deleting=null}) { Text("取消") }}) }
    if(soundDialog) control.sound?.let { original ->
        SoundSettingsDialog(original,enabled,onDismiss={soundDialog=false},onSave={soundDialog=false;send(AimaSettingAction.WriteSound(it))},
            onPlay={soundDialog=false;send(AimaSettingAction.PlaySound(it))})
    }
}

@Composable
private fun SoundSettingsDialog(original: AimaSoundSettings, enabled: Boolean, onDismiss: () -> Unit,
    onSave: (AimaSoundSettings) -> Unit, onPlay: (Int) -> Unit) {
    var effect by remember(original) { mutableStateOf(original.effectId.toString()) }
    var volume by remember(original) { mutableStateOf(original.volume?.takeIf { it in 0..4 }?.let { (it+1).toString() }.orEmpty()) }
    var egg by remember(original) { mutableStateOf(original.eggEnabled) }
    var events by remember(original) { mutableIntStateOf(original.enabledEvents) }
    val effectValue = effect.toIntOrNull()?.takeIf { it in 0..255 }
    val volumeValue = volume.toIntOrNull()?.takeIf { it in 1..5 }?.minus(1)
    AlertDialog(onDismissRequest=onDismiss,title={Text("提示音设置")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(value=effect,onValueChange={effect=it},label={Text("音效编号")},singleLine=true,enabled=enabled,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),isError=effectValue == null,modifier=Modifier.testTag("soundEffect"))
            TextButton(onClick={effectValue?.let(onPlay)},enabled=enabled && effectValue != null) { Text("试听音效") }
            if(original.volume != null) {
                OutlinedTextField(value=volume,onValueChange={volume=it},label={Text("音量级别（1–5）")},singleLine=true,enabled=enabled,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),isError=volumeValue == null,modifier=Modifier.testTag("soundVolume"))
                SoundSwitch("彩蛋音效",egg,enabled) { egg=it }
                listOf("开机音效","关机音效","报警音效","快捷按键音效").forEachIndexed { index, title ->
                    val mask = 1 shl index
                    if(original.supportedEvents and mask != 0) SoundSwitch(title,events and mask != 0,enabled) { value ->
                        events = if(value) events or mask else events and mask.inv()
                    }
                }
            } else Text("该车辆仅返回音效编号，可试听对应音效。")
        }
    },confirmButton={TextButton(onClick={onSave(original.copy(effectId=checkNotNull(effectValue),volume=checkNotNull(volumeValue),eggEnabled=egg,enabledEvents=events))},
        enabled=enabled && original.volume != null && effectValue != null && volumeValue != null,modifier=Modifier.testTag("soundSave")) { Text("保存") }},
        dismissButton={TextButton(onClick=onDismiss) { Text("关闭") }})
}

@Composable
private fun SoundSwitch(title: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        Text(title,modifier=Modifier.weight(1f))
        Switch(checked=checked,onCheckedChange=onChange,enabled=enabled)
    }
}
