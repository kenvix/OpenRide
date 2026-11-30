package org.openride.app

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.unit.dp
import org.openride.core.*

@Composable
internal fun AimaPeripheralReadPanel(group: String, control: ControlSnapshot, enabled: Boolean, onAction: (FeatureRequest) -> Unit) {
    var rgbTarget by remember(control.address) { mutableIntStateOf(1) }
    var matrixTarget by remember(control.address) { mutableIntStateOf(2) }
    var matrixType by remember(control.address) { mutableIntStateOf(0) }
    val rgbNames=mapOf(1 to "单色 RGB 灯",2 to "七彩灯",3 to "Q3 RGB 灯",4 to "车把 RGB 灯")
    val matrixNames=mapOf(0 to "当前设置",1 to "自定义图案",2 to "存储信息",96 to "第一个播放任务",97 to "第二个播放任务",98 to "延时关闭任务")
    val request=when(group) {
        "RGB 灯" -> {
            ChoiceMenu("灯具",rgbNames.getValue(rgbTarget),rgbNames.values.toList(),enabled) { name -> rgbTarget=rgbNames.entries.first { it.value == name }.key }
            AimaPeripheralRead(AimaPeripheralQuery.RGB,rgbTarget)
        }
        "矩阵灯" -> {
            ChoiceMenu("灯板",if(matrixTarget == 2) "矩阵屏" else "矩阵灯",listOf("矩阵屏","矩阵灯"),enabled) {
                matrixTarget=if(it == "矩阵屏") 2 else 1
                if(matrixTarget == 1 && matrixType >= 96) matrixType=0
            }
            val choices=matrixNames.filterKeys { matrixTarget == 2 || it < 3 }
            ChoiceMenu("读取内容",matrixNames.getValue(matrixType),choices.values.toList(),enabled) { name -> matrixType=choices.entries.first { it.value == name }.key }
            AimaPeripheralRead(AimaPeripheralQuery.MATRIX,matrixTarget,matrixType)
        }
        "语音助手" -> AimaPeripheralRead(AimaPeripheralQuery.VOICE)
        "自定义驾驶" -> AimaPeripheralRead(AimaPeripheralQuery.DRIVING)
        "雷达" -> AimaPeripheralRead(AimaPeripheralQuery.RADAR)
        else -> null
    } ?: return
    OutlinedButton(onClick={onAction(FeatureRequest(advanced=AimaSettingAction.ReadPeripheral(request)))},enabled=enabled) { Text("读取当前设置") }
    val status=control.peripherals[request] ?: return
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
        when(status) {
            is AimaPeripheralStatus.Rgb -> {
                if(status.red != null) Text("颜色：R ${status.red}，G ${status.green}，B ${status.blue}")
                status.colorIndex?.let { Text("颜色编号：$it") }
                status.effect?.let { Text("灯效编号：$it") }
                status.theme?.let { Text("主题编号：$it") }
                status.mode?.let { Text("模式编号：$it") }
                status.energySaving?.let { Text("节能模式：$it") }
            }
            is AimaPeripheralStatus.Matrix -> {
                status.normal?.let { Text("常态图案：$it；开机图案：${status.boot}；关机图案：${status.off}") }
                status.brightness?.let { Text("亮度：$it%") }
                status.workMode?.let { Text("工作模式：${if(it == 0) "标准" else if(it == 1) "灯语" else it.toString()}") }
                status.bluetoothVolume?.let { Text("蓝牙音量：$it") }
                status.energyMode?.let { Text("节能模式：$it") }
                status.firstTaskRemaining?.let { Text("第一个任务剩余量：$it；第二个任务剩余量：${status.secondTaskRemaining}") }
                if(request.subtype == 1 || request.subtype >= 96) Text("图案编号：${status.patterns.joinToString().ifEmpty { "无" }}")
                status.storage?.let { Text("存储总容量：$it KB") }
                status.repeatCount?.let { Text("重复次数：$it；播放时长：${status.time}；播放频率：${status.frequency}") }
            }
            is AimaPeripheralStatus.Voice -> {
                Text("工作模式：${listOf("关闭","均衡","性能").getOrNull(status.workMode) ?: status.workMode}")
                Text("对话模式：${if(status.dialogueSeconds == 0) "单次对话" else "连续对话（${status.dialogueSeconds} 秒）"}")
                Text("音色：${listOf("度灵儿","度米朵","度小乐","度小乔","度小宇").getOrNull(status.timbre) ?: status.timbre}")
                Text("网络模式：${status.networkMode}；信号强度：${status.signal}")
            }
            is AimaPeripheralStatus.Driving -> {
                Text("自动调节：${status.automatic?.let { if(it) "开启" else "关闭" } ?: "未知"}")
                Text("天气：${listOf("关闭","晴天","雨天","雪天").getOrNull(status.weather ?: -1) ?: "未知"}")
                Text("路面：${listOf("关闭","水泥路","砂石路","山地路").getOrNull(status.road ?: -1) ?: "未知"}")
            }
            is AimaPeripheralStatus.Radar -> {
                listOf("监测距离" to status.distance,"监测宽度" to status.width,"盲区距离" to status.blindArea,"两侧宽度" to status.sides).forEach { (name,value) ->
                    Text("$name：${value.current} 米（${value.minimum}–${value.maximum} 米）")
                }
                Text("探测角度：${status.angle.current}°（${status.angle.minimum}–${status.angle.maximum}°）")
                Text("后视镜亮度：${status.brightness}%")
            }
        }
    }
}
