package org.openride.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import org.openride.core.*

internal val VehicleFeature.title: String get() = when(this) {
    VehicleFeature.SEAT_LOCK -> "座桶锁"
    VehicleFeature.BOOT_LOCK -> "尾箱锁"
    VehicleFeature.NATIVE_SENSING -> "车辆感应开关"
    VehicleFeature.MUTE -> "静音模式"
    VehicleFeature.ALARM -> "震动报警"
    VehicleFeature.ALARM_SENSITIVITY -> "震动报警灵敏度"
    VehicleFeature.AUTO_DEFENSE -> "自动设防"
    VehicleFeature.AUTO_POWER_OFF -> "自动关机时间"
    VehicleFeature.DEDICATED_MODE -> "专属模式"
    VehicleFeature.PARKING_POWER_OFF -> "停车自动断电"
    VehicleFeature.GUIDE_HOME -> "伴我回家"
    VehicleFeature.PROJECTION_LIGHT -> "投影灯"
    VehicleFeature.AUTO_HEADLIGHT -> "自动大灯"
    VehicleFeature.SEAT_POWER_ON -> "落座上电"
    VehicleFeature.SEAT_SENSOR -> "座垫感应"
    VehicleFeature.SIDE_STAND_POWER_ON -> "收起侧撑上电"
    VehicleFeature.SIDE_STAND_SENSOR -> "侧撑感应"
    VehicleFeature.PUSH_ASSIST -> "推行辅助"
    VehicleFeature.ENERGY_RECOVERY -> "能量回收"
    VehicleFeature.HILL_ASSIST -> "坡道辅助"
    VehicleFeature.TRACTION_CONTROL -> "牵引力控制"
    VehicleFeature.DESCENT_ASSIST -> "陡坡缓降"
    VehicleFeature.PRECISE_BATTERY -> "精准电量"
    VehicleFeature.DRIVER_HABIT -> "驾驶习惯学习"
    VehicleFeature.HEAD_BACK -> "倒车辅助"
    VehicleFeature.ELECTRONIC_PARKING -> "电子驻车"
    VehicleFeature.BLUETOOTH_AUDIO -> "车载蓝牙"
    VehicleFeature.LOUDSPEAKER -> "扬声器"
    VehicleFeature.BATTERY_CAPACITY -> "电池容量校准"
    VehicleFeature.SCOOTER_GEAR -> "挡位"
    VehicleFeature.SCOOTER_DISTANCE_UNIT -> "距离单位"
    VehicleFeature.SCOOTER_HEADLIGHT -> "大灯"
    VehicleFeature.CRUISE_CONTROL -> "定速巡航"
    VehicleFeature.FACTORY_RESET -> "恢复出厂设置"
}

private fun VehicleFeature.valueTitle(value: Int): String = when(this) {
    VehicleFeature.ALARM_SENSITIVITY -> "${value+1}级"
    VehicleFeature.ENERGY_RECOVERY -> when(value) { 0 -> "关闭"; 1 -> "弱"; 2 -> "中"; else -> "强" }
    VehicleFeature.AUTO_POWER_OFF -> when { value == 0 -> "关闭"; value%60 == 0 -> "${value/60}分钟"; else -> "${value}秒" }
    VehicleFeature.SCOOTER_GEAR -> "${value}挡"
    VehicleFeature.SCOOTER_DISTANCE_UNIT -> if(value == 1) "英里" else "公里"
    VehicleFeature.BATTERY_CAPACITY -> "$value Ah"
    else -> if(value == 1) "开启" else "关闭"
}

private val FeatureGroup.title: String get() = when(this) {
    FeatureGroup.SECURITY -> "防盗与电源"
    FeatureGroup.LIGHTS -> "灯光"
    FeatureGroup.RIDING -> "骑行辅助"
    FeatureGroup.CONVENIENCE -> "便捷功能"
}

@Composable
internal fun VehicleFeaturePanel(control: ControlSnapshot, busy: Boolean, onAction: (FeatureRequest) -> Unit) {
    var expanded by remember(control.address) { mutableStateOf(false) }
    var editing by remember(control.address) { mutableStateOf<VehicleFeature?>(null) }
    val protocol = control.protocol
    val enabled = control.hasKey && !control.busy && !busy
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("车辆设置与更多功能",style=MaterialTheme.typography.titleLarge)
            Text("功能是否可用以车辆配置及车辆返回结果为准。",style=MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick={expanded=!expanded},enabled=protocol != null,
                modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("vehicleFeatures")) {
                Text(if(expanded) "收起车辆功能" else "查看车辆功能")
            }
            if(expanded && protocol != null) {
                FeatureGroup.entries.forEach { group ->
                    val features = VehicleFeature.entries.filter { it.group == group && it.supports(protocol) }
                    if(features.isNotEmpty()) {
                        Text(group.title,style=MaterialTheme.typography.titleMedium)
                        features.forEach { feature ->
                            val confirmed = control.features[feature]
                            val status = when {
                                feature.momentary && confirmed == null -> "等待操作"
                                confirmed == null -> "未读取"
                                feature.momentary -> if(protocol.brand == VehicleBrand.YADEA) "已发送指令" else "车辆已确认指令"
                                else -> "${feature.valueTitle(confirmed.value)} · ${if(confirmed.readBack) "车辆返回" else if(protocol.brand == VehicleBrand.YADEA) "已发送指令" else "车辆已确认设置"}"
                            }
                            ListItem(headlineContent={Text(feature.title)}, supportingContent={Text(status)},
                                trailingContent={TextButton(onClick={editing=feature},enabled=enabled,
                                    modifier=Modifier.testTag("feature_${feature.name}")){Text(if(feature.momentary) "操作" else "设置")}})
                        }
                    }
                }
                if(protocol in listOf(VehicleProtocol.STANDARD,VehicleProtocol.STANDARD_2_1)) AimaAdvancedPanel(control,enabled,onAction)
                if(protocol in listOf(VehicleProtocol.YADEA_TTP,VehicleProtocol.YADEA_CLASSIC)) YadeaAdvancedPanel(control,enabled,onAction)
            }
        }
    }
    editing?.let { feature ->
        AlertDialog(onDismissRequest={editing=null},title={Text(feature.title)},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text(when {
                    feature == VehicleFeature.FACTORY_RESET -> "恢复车辆的出厂设置。车辆中保存的个性化设置会被清除。"
                    feature.momentary -> "连接车辆并打开${feature.title}。"
                    else -> "连接车辆后发送设置，车辆确认后更新显示。"
                })
                if(!feature.momentary) {
                    if(feature.values != 0..1) {
                        (protocol?.let(feature::choices) ?: feature.choices).forEach { value ->
                            OutlinedButton(onClick={editing=null;onAction(FeatureRequest(feature,value))},enabled=enabled,
                                modifier=Modifier.fillMaxWidth()){Text(feature.valueTitle(value))}
                        }
                    } else {
                        Button(onClick={editing=null;onAction(FeatureRequest(feature,1))},enabled=enabled,
                                    modifier=Modifier.fillMaxWidth().testTag("featureEnable")){Text(if(feature == VehicleFeature.SCOOTER_DISTANCE_UNIT) "英里" else "开启")}
                        OutlinedButton(onClick={editing=null;onAction(FeatureRequest(feature,0))},enabled=enabled,
                            modifier=Modifier.fillMaxWidth().testTag("featureDisable")){Text(if(feature == VehicleFeature.SCOOTER_DISTANCE_UNIT) "公里" else "关闭")}
                    }
                    if(protocol != null && feature.canRead(protocol)) OutlinedButton(onClick={editing=null;onAction(FeatureRequest(feature))},enabled=enabled,
                        modifier=Modifier.fillMaxWidth().testTag("featureRead")){Text("读取车辆设置")}
                }
            }
        },confirmButton={
            if(feature.momentary) TextButton(onClick={editing=null;onAction(FeatureRequest(feature,1))},enabled=enabled){Text(if(feature == VehicleFeature.FACTORY_RESET) "恢复出厂设置" else "打开${feature.title}")}
        },dismissButton={TextButton(onClick={editing=null}){Text("取消")}})
    }
}
