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

private data class PeripheralField(val title: String, val range: IntRange = 0..255,
    val options: Map<Int,String> = emptyMap(), val initial: Int = range.first)
private data class PeripheralForm(val title: String, val group: String, val fields: List<PeripheralField>,
    val make: (List<Int>) -> AimaPeripheralSetting)

private val toggleOptions = mapOf(0 to "关闭",1 to "开启")
private val dvrTitles = linkedMapOf(0 to "前行车记录",1 to "后行车记录",2 to "哨兵模式",16 to "头盔佩戴检测",
    17 to "手势识别",32 to "前向碰撞预警",33 to "前向探测宽度",34 to "车道偏离预警",35 to "异常事件检测",
    48 to "盲区检测",49 to "后向探测宽度",50 to "后方碰撞预警",51 to "变道辅助")
private val controllerTitles = listOf("母线电流上限","相线电流上限","过压保护电压","欠压保护电压")
private fun field(title: String, options: Map<Int,String>) = PeripheralField(title,options.keys.min()..options.keys.max(),options,options.keys.first())
private val peripheralForms: List<PeripheralForm> = buildList {
    add(PeripheralForm("驾驶环境","自定义驾驶",listOf(field("自动调节",toggleOptions),
        field("天气",mapOf(0 to "关闭",1 to "晴天",2 to "雨天",3 to "雪天")),
        field("路面",mapOf(0 to "关闭",1 to "水泥路",2 to "砂石路",3 to "山地路")))) {
        AimaPeripheralSetting.DrivingConditions(it[0] == 1,it[1],it[2])
    })
    add(PeripheralForm("可用驾驶模式","自定义驾驶",listOf("ECO 经济","Comfort 舒适","Sport 运动","X1 自定义","X2 自定义")
        .map { field(it,toggleOptions).copy(initial=1) }) {
        AimaPeripheralSetting.AvailableModes(it[0] == 1,it[1] == 1,it[2] == 1,it[3] == 1,it[4] == 1)
    })
    val targets = mapOf(1 to "单色 RGB 灯",2 to "七彩灯",3 to "Q3 RGB 灯",4 to "车把 RGB 灯")
    add(PeripheralForm("亮度","RGB 灯",listOf(field("灯具",targets),PeripheralField("亮度（%）",0..100))) { AimaPeripheralSetting.Rgb(it[0],0,listOf(it[1])) })
    add(PeripheralForm("单色灯颜色","RGB 灯",listOf(PeripheralField("红色"),PeripheralField("绿色"),PeripheralField("蓝色"))) { AimaPeripheralSetting.Rgb(1,1,it) })
    add(PeripheralForm("七彩灯颜色","RGB 灯",listOf(field("灯具",targets.filterKeys { it != 1 }),
        field("颜色",mapOf(5 to "蓝色",30 to "绿色",35 to "青色",180 to "红色",185 to "紫色",210 to "黄色",215 to "白色")))) { AimaPeripheralSetting.Rgb(it[0],1,listOf(it[1])) })
    add(PeripheralForm("单色灯效果","RGB 灯",listOf(field("效果",mapOf(0 to "常亮",1 to "呼吸",16 to "流水",32 to "慢闪",33 to "快闪")))) { AimaPeripheralSetting.Rgb(1,2,it) })
    add(PeripheralForm("Q3 灯效果","RGB 灯",listOf(field("效果",mapOf(0 to "常亮",1 to "呼吸",2 to "闪烁")))) {
        AimaPeripheralSetting.Rgb(3,2,when(it[0]) { 0 -> listOf(0,255,255,255,255); 1 -> listOf(1,5,10,5,2); else -> listOf(2,5,5,255,255) })
    })
    add(PeripheralForm("单色灯主题","RGB 灯",listOf(field("主题",mapOf(0 to "无",1 to "经典",2 to "科技",3 to "多彩慢闪",4 to "多彩快闪")))) { AimaPeripheralSetting.Rgb(1,5,it) })
    add(PeripheralForm("七彩灯主题","RGB 灯",listOf(field("主题",mapOf(0 to "无",2 to "循环常亮",3 to "循环呼吸",4 to "七彩流水")))) { AimaPeripheralSetting.Rgb(3,5,it) })
    add(PeripheralForm("亮度","矩阵灯",listOf(PeripheralField("亮度（%）",0..100))) { AimaPeripheralSetting.Matrix(16,it[0]) })
    add(PeripheralForm("工作模式","矩阵灯",listOf(field("模式",mapOf(0 to "标准",1 to "灯语")))) { AimaPeripheralSetting.Matrix(17,it[0]) })
    add(PeripheralForm("节奏模式","矩阵灯",listOf(field("节奏模式",mapOf(0 to "关闭",120 to "开启")))) { AimaPeripheralSetting.Matrix(20,it[0]) })
    listOf("常态图案","开机图案","关机图案").forEachIndexed { type, name ->
        add(PeripheralForm(name,"矩阵灯",listOf(PeripheralField("图案编号",0..65535))) { AimaPeripheralSetting.Matrix(type,it[0]) })
    }
    add(PeripheralForm("删除自定义图案","矩阵灯",listOf(PeripheralField("图案编号",0..65535))) { AimaPeripheralSetting.Matrix(0xA2,it[0]) })
    add(PeripheralForm("图案延时关闭","矩阵灯",listOf(PeripheralField("播放时长",1..57600),PeripheralField("第一个图案编号",0..65535),PeripheralField("第二个图案编号",0..65535))) { AimaPeripheralSetting.Matrix(0x62,it[0],it.drop(1)) })
    add(PeripheralForm("电压显示","仪表",listOf(field("显示电压",toggleOptions))) { AimaPeripheralSetting.Dashboard(1,it[0]) })
    add(PeripheralForm("主题","仪表",listOf(field("主题",mapOf(1 to "经典",2 to "科技",4 to "自然")))) { AimaPeripheralSetting.Dashboard(2,it[0]) })
    add(PeripheralForm("颜色","仪表",listOf(field("颜色",mapOf(1 to "蓝色",2 to "橙色",3 to "绿色")))) { AimaPeripheralSetting.Dashboard(3,it[0]) })
    add(PeripheralForm("工作模式","语音助手",listOf(field("模式",mapOf(0 to "关闭",1 to "均衡",2 to "性能")))) { AimaPeripheralSetting.Voice(0,it[0]) })
    add(PeripheralForm("对话模式","语音助手",listOf(field("模式",mapOf(0 to "单次对话",30 to "连续对话")))) { AimaPeripheralSetting.Voice(2,it[0]) })
    add(PeripheralForm("音色","语音助手",listOf(field("音色",mapOf(0 to "度灵儿",1 to "度米朵",2 to "度小乐",3 to "度小乔",4 to "度小宇")))) { AimaPeripheralSetting.Voice(3,it[0]) })
    listOf(33 to "后方碰撞预警监测距离",34 to "后方盲区监测距离",43 to "两侧监测宽度").forEach { (selector,name) ->
        add(PeripheralForm(name,"雷达",listOf(PeripheralField("距离（米，0 为关闭）",0..999))) { AimaPeripheralSetting.Radar(selector,it[0]) })
    }
    add(PeripheralForm("后视镜亮度","雷达",listOf(PeripheralField("亮度（%）",0..100))) { AimaPeripheralSetting.Radar(49,it[0]) })
    dvrTitles.forEach { (selector,name) ->
        val options = when(selector) { 33,49 -> mapOf(0 to "窄",1 to "中",2 to "宽"); 32,48,50,51 -> mapOf(0 to "关闭",1 to "适中",2 to "灵敏"); else -> toggleOptions }
        add(PeripheralForm(name,"行车记录仪",listOf(field("设置",options))) { AimaPeripheralSetting.Dvr(selector,it[0]) })
    }
    controllerTitles.forEachIndexed { index, name ->
        add(PeripheralForm(name,"控制器",listOf(PeripheralField("参数值"))) { AimaPeripheralSetting.Controller(index,it[0]) })
    }
    add(PeripheralForm("导航显示","仪表",listOf(field("模式",mapOf(0 to "关闭",1 to "简洁",2 to "详细",16 to "车速")))) { AimaPeripheralSetting.NavigationDisplay(it[0]) })
    add(PeripheralForm("日间行车灯","车灯",listOf(field("设置",toggleOptions))) { AimaPeripheralSetting.Light(0,it[0] == 1) })
    add(PeripheralForm("危险警示灯","车灯",listOf(field("设置",toggleOptions))) { AimaPeripheralSetting.Light(1,it[0] == 1) })
}

@Composable
internal fun AimaPeripheralPanel(control: ControlSnapshot, enabled: Boolean, onAction: (FeatureRequest) -> Unit) {
    var group by remember(control.address) { mutableStateOf("RGB 灯") }
    var editing by remember(control.address) { mutableStateOf<PeripheralForm?>(null) }
    var player by remember(control.address) { mutableStateOf(false) }
    HorizontalDivider()
    Text("外设与仪表",style=MaterialTheme.typography.titleMedium)
    ChoiceMenu("设备",group,peripheralForms.map { it.group }.distinct(),enabled) { group=it }
    AimaPeripheralReadPanel(group,control,enabled,onAction)
    if(group == "自定义驾驶") {
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            (1..2).forEach { mode -> OutlinedButton(onClick={onAction(FeatureRequest(advanced=AimaSettingAction.ReadPlayer(mode)))},enabled=enabled) { Text("读取 X$mode") } }
        }
        OutlinedButton(onClick={player=true},enabled=enabled) { Text("配置驾驶模式") }
    }
    if(group == "控制器") {
        OutlinedButton(onClick={onAction(FeatureRequest(advanced=AimaSettingAction.ReadControllerLimits))},enabled=enabled) { Text("读取参数范围") }
        control.controllerLimits?.ranges?.forEachIndexed { index, range -> Text("${controllerTitles[index]}：${range.first}–${range.last}") }
    }
    if(group == "仪表") OutlinedButton(onClick={onAction(FeatureRequest(advanced=AimaSettingAction.WritePeripheral(
        AimaPeripheralSetting.Time(System.currentTimeMillis()/1000))))},enabled=enabled) { Text("同步手机时间") }
    if(group == "行车记录仪") {
        OutlinedButton(onClick={onAction(FeatureRequest(advanced=AimaSettingAction.ReadDvr))},enabled=enabled) { Text("读取设置") }
        control.dvr?.values?.forEach { (key,value) ->
            val form = peripheralForms.first { it.group == group && it.title == dvrTitles[key] }
            Text("${form.title}：${form.fields[0].options[value] ?: "未识别"}")
        }
    }
    if(group == "矩阵灯") AimaPatternPanel(control,enabled,onAction)
    peripheralForms.filter { it.group == group }.forEach { form ->
        TextButton(onClick={editing=form},enabled=enabled && (group != "控制器" || control.controllerLimits != null),
            modifier=Modifier.fillMaxWidth().testTag("peripheral_${form.group}_${form.title}")) { Text(form.title) }
    }
    editing?.let { form ->
        val fields = if(form.group == "控制器") {
            val index = controllerTitles.indexOf(form.title)
            listOf(form.fields[0].copy(range=control.controllerLimits!!.ranges[index],initial=control.controllerLimits.ranges[index].first))
        } else form.fields
        PeripheralDialog(form.title,fields,enabled,onDismiss={editing=null},validate={ values -> runCatching { form.make(values).payload() }.isSuccess }) { values ->
            editing=null
            onAction(FeatureRequest(advanced=AimaSettingAction.WritePeripheral(form.make(values))))
        }
    }
    if(player) PlayerSettingsDialog(control.playerModes,enabled,onDismiss={player=false}) { setting ->
        player=false
        onAction(FeatureRequest(advanced=AimaSettingAction.WritePeripheral(setting)))
    }
}

@Composable
private fun PlayerSettingsDialog(modes: Map<Int,AimaPeripheralSetting.Player>, enabled: Boolean, onDismiss: () -> Unit, onSave: (AimaPeripheralSetting.Player) -> Unit) {
    var mode by remember { mutableIntStateOf(1) }
    val original=modes[mode]
    var name by remember(mode,original) { mutableStateOf(original?.name.orEmpty()) }
    val fields=remember { listOf("最低速度" to 0..255,"最高速度" to 0..255,"当前速度" to 0..255)+
        (1..10).map { "加速曲线第 $it 点" to 0..255 }+listOf("能量回收" to 0..3,"牵引力控制" to 0..2,"油门灵敏度" to 0..2,"主题颜色" to 0..3) }
    val inputs=remember(mode,original) {
        val initial=original?.let { listOf(it.minimumSpeed,it.maximumSpeed,it.speed)+it.acceleration+listOf(it.recovery,it.traction,it.sensitivity,it.theme) }
        fields.indices.map { mutableStateOf(initial?.get(it)?.toString().orEmpty()) }
    }
    val values=inputs.map { it.value.toIntOrNull() }
    val valid=fields.indices.all { i -> values[i]?.let { it in fields[i].second } == true } &&
        values[0]!! <= values[1]!! && values[2]!! in values[0]!!..values[1]!! && name.toByteArray(Charsets.UTF_8).size <= 203
    AlertDialog(onDismissRequest=onDismiss,title={Text("自定义驾驶模式")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            ChoiceMenu("模式","X$mode",listOf("X1","X2"),enabled) { mode=if(it == "X1") 1 else 2 }
            OutlinedTextField(value=name,onValueChange={name=it},label={Text("模式名称")},enabled=enabled,singleLine=true)
            fields.forEachIndexed { index, (title,range) -> OutlinedTextField(value=inputs[index].value,onValueChange={inputs[index].value=it},
                label={Text(title)},supportingText={Text("${range.first}–${range.last}")},enabled=enabled,singleLine=true,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),isError=values[index] !in range) }
        }
    },confirmButton={TextButton(onClick={
        val v=values.map(::requireNotNull)
        onSave(AimaPeripheralSetting.Player(mode,v[0],v[1],v[2],v.subList(3,13),v[13],v[14],v[15],v[16],name))
    },enabled=enabled && valid) { Text("保存") }},dismissButton={TextButton(onClick=onDismiss) { Text("取消") }})
}

@Composable
private fun PeripheralDialog(title: String, fields: List<PeripheralField>, enabled: Boolean, onDismiss: () -> Unit,
    validate: (List<Int>) -> Boolean = { true },
    onSave: (List<Int>) -> Unit) {
    val inputs = remember(title,fields) { fields.map { mutableStateOf(it.initial.toString()) } }
    val values = inputs.map { it.value.toIntOrNull() }
    val valid = fields.indices.all { i -> values[i]?.let { it in fields[i].range && (fields[i].options.isEmpty() || it in fields[i].options) } == true } && validate(values.map(::requireNotNull))
    AlertDialog(onDismissRequest=onDismiss,title={Text(title)},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            fields.forEachIndexed { index, field ->
                if(field.options.isNotEmpty()) {
                    ChoiceMenu(field.title,field.options[values[index]].orEmpty(),field.options.values.toList(),enabled) { title ->
                        inputs[index].value=field.options.entries.first { it.value == title }.key.toString()
                    }
                } else OutlinedTextField(value=inputs[index].value,onValueChange={inputs[index].value=it},singleLine=true,
                    enabled=enabled,label={Text(field.title)},supportingText={Text("${field.range.first}–${field.range.last}")},
                    isError=values[index] !in field.range,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),
                    modifier=Modifier.testTag("peripheralValue_$index"))
            }
        }
    },confirmButton={TextButton(onClick={onSave(values.map(::requireNotNull))},enabled=enabled && valid) { Text("保存") }},
        dismissButton={TextButton(onClick=onDismiss) { Text("取消") }})
}

@Composable
internal fun ChoiceMenu(title: String, value: String, options: List<String>, enabled: Boolean, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick={expanded=true},enabled=enabled,modifier=Modifier.fillMaxWidth()) { Text("$title：$value") }
        DropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) {
            options.forEach { option -> DropdownMenuItem(text={Text(option)},onClick={expanded=false;onSelect(option)}) }
        }
    }
}
