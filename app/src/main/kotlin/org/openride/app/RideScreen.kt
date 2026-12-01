package org.openride.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteItem
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.emptyFlow
import org.openride.core.ProximityState
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

private enum class Page(val title: String, val icon: ImageVector) {
    VEHICLES("车辆",Icons.Outlined.DirectionsBike), HISTORY("活动",Icons.Outlined.History), SETTINGS("设置",Icons.Outlined.Settings)
}
private fun proximityLabel(state: ProximityState, signal: Int?): String = if(signal==null) "等待信号" else when(state) {
    ProximityState.WAITING -> "车辆较远"
    ProximityState.APPROACHING -> "正在确认接近"
    ProximityState.NEAR -> "车辆就在附近"
    ProximityState.LEAVING -> "正在确认远离"
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RideScreen(
    settings: RideSettings = RideSettings(), vehicles: List<AssociatedVehicle> = emptyList(),
    monitor: MonitorSnapshot = MonitorSnapshot(), demo: DemoSnapshot = DemoSnapshot(), events: List<RideEvent> = emptyList(),
    ready: Boolean = true, busy: Boolean = false, messages: Flow<String> = emptyFlow(),
    onAdd: () -> Unit = {}, onSelect: (AssociatedVehicle) -> Unit = {}, onRemove: (AssociatedVehicle) -> Unit = {},
    onMonitor: (Boolean) -> Unit = {}, onOpenOfficial: () -> Unit = {}, onRecoverMonitor: () -> Unit = {},
    onStartDemo: () -> Unit = {}, onEndDemo: () -> Unit = {}, onDemoSignal: (Int) -> Unit = {},
    onDemoAuto: (Boolean) -> Unit = {}, onDemoLock: () -> Unit = {},
    onSettings: ((RideSettings) -> RideSettings) -> Unit = {}, onClearHistory: () -> Unit = {},
    calibrating: Boolean = false, onStartCalibration: () -> Unit = {},
    onCancelCalibration: () -> Unit = {}, onFinishCalibration: () -> Unit = {},
    control: ControlSnapshot = ControlSnapshot(), onVehicleAction: (VehicleAction) -> Unit = {}, onImportKey: () -> Unit = {},
    onFeatureAction: (FeatureRequest) -> Unit = {},
    cloudContent: @Composable () -> Unit = {},
    onCancelOperation: () -> Unit = {},
) {
    var page by rememberSaveable { mutableStateOf(Page.VEHICLES.name) }
    val current = Page.valueOf(page)
    if(control.busy) androidx.compose.ui.window.Dialog(onDismissRequest={}) {
        Surface(shape=MaterialTheme.shapes.large) {
            Column(Modifier.padding(24.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
                Text(control.message ?: "正在操作车辆")
                LinearProgressIndicator(Modifier.fillMaxWidth())
                TextButton(onClick=onCancelOperation) { Text("取消操作") }
            }
        }
    }
    LaunchedEffect(current) { if (current != Page.SETTINGS) onCancelCalibration() }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(messages) { messages.collect { snackbar.showSnackbar(it) } }
    var removeTarget by remember { mutableStateOf<AssociatedVehicle?>(null) }
    removeTarget?.let { vehicle ->
        AlertDialog(onDismissRequest={removeTarget=null},title={Text("移除车辆？")},text={Text("将停止此车辆的监测并移除本应用的蓝牙设备关联。")},
            confirmButton={TextButton(onClick={removeTarget=null;onRemove(vehicle)}){Text("移除")}},dismissButton={TextButton(onClick={removeTarget=null}){Text("取消")}})
    }
    NavigationSuiteScaffold(
        modifier = Modifier.fillMaxSize(),
        navigationItems = {
            Page.entries.forEach { destination ->
                NavigationSuiteItem(
                    selected = destination == current,
                    onClick = { page = destination.name },
                    icon = { Icon(destination.icon, null) },
                    label = { Text(destination.title) },
                )
            }
        },
    ) {
        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            topBar = {
                TopAppBar(
                    title = { Text(if (current == Page.VEHICLES) "OpenRide" else current.title, fontWeight = FontWeight.SemiBold) },
                    actions = {
                        if (current == Page.VEHICLES && vehicles.isNotEmpty()) {
                            IconButton(onClick = onAdd, enabled = ready && !busy) { Icon(Icons.Outlined.Add, "添加车辆") }
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { padding ->
            val padded = Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
            if (!ready) Box(padded, contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(40.dp)) }
            else Box(padded, contentAlignment = Alignment.TopCenter) {
                val contentModifier = Modifier.widthIn(max = if (current == Page.VEHICLES) 1120.dp else 760.dp).fillMaxWidth()
                when (current) {
                    Page.VEHICLES -> VehiclePage(contentModifier, settings, vehicles, monitor, demo, busy, onAdd, onSelect, { removeTarget = it }, onMonitor, onOpenOfficial, onRecoverMonitor, onStartDemo, onEndDemo, onDemoSignal, onDemoAuto, onDemoLock,control,onVehicleAction,onImportKey,{ enabled -> onSettings { it.copy(automaticPowerOn=enabled) } },onFeatureAction,cloudContent,{enabled->onSettings{it.copy(automaticUnlock=enabled,automaticPowerOn=if(enabled) false else it.automaticPowerOn)}})
                    Page.HISTORY -> HistoryPage(contentModifier, events, onClearHistory)
                    Page.SETTINGS -> SettingsPage(contentModifier, settings, monitor, calibrating, onSettings, onStartCalibration, onCancelCalibration, onFinishCalibration, onStartDemo = { onStartDemo(); page = Page.VEHICLES.name })
                }
            }
        }
    }
}

@Composable
private fun VehiclePage(modifier: Modifier, settings: RideSettings, vehicles: List<AssociatedVehicle>, monitor: MonitorSnapshot, demo: DemoSnapshot, busy: Boolean,
                        onAdd:()->Unit,onSelect:(AssociatedVehicle)->Unit,onRemove:(AssociatedVehicle)->Unit,onMonitor:(Boolean)->Unit,onOpenOfficial:()->Unit,onRecoverMonitor:()->Unit,
                        onStartDemo:()->Unit,onEndDemo:()->Unit,onDemoSignal:(Int)->Unit,onDemoAuto:(Boolean)->Unit,onDemoLock:()->Unit,
                        control:ControlSnapshot,onVehicleAction:(VehicleAction)->Unit,onImportKey:()->Unit,onAutomatic:(Boolean)->Unit,onFeatureAction:(FeatureRequest)->Unit,
                        cloudContent: @Composable () -> Unit,onUnlockAutomatic:(Boolean)->Unit) {
    val selected = vehicles.firstOrNull { it.address==settings.selected }
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal=20.dp,vertical=12.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
        if(selected == null && !demo.active) cloudContent()
        if(demo.active) {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
                Text("演示模式",style=MaterialTheme.typography.titleMedium,color=MaterialTheme.colorScheme.primary,modifier=Modifier.semantics{heading()})
                TextButton(onClick=onEndDemo){Text("退出演示")}
            }
            ResponsivePair(first={DemoHero(demo,onDemoLock)},second={DemoControls(demo,onDemoSignal,onDemoAuto)})
        } else if(selected==null) {
            Card(shape=RoundedCornerShape(32.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.primaryContainer),modifier=Modifier.fillMaxWidth()) {
                Column(Modifier.padding(24.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
                    Box(Modifier.size(80.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary),contentAlignment=Alignment.Center){Icon(Icons.Outlined.DirectionsBike,null,Modifier.size(42.dp),tint=MaterialTheme.colorScheme.onPrimary)}
                    Text("你的车钥匙，随身携带",style=MaterialTheme.typography.headlineMedium,color=MaterialTheme.colorScheme.onPrimaryContainer,modifier=Modifier.semantics{heading()})
                    Text("关联自己的蓝牙车辆，查看附近状态。也可以先体验感应解锁。",style=MaterialTheme.typography.bodyLarge,color=MaterialTheme.colorScheme.onPrimaryContainer)
                    Button(onClick=onAdd,enabled=!busy,modifier=Modifier.fillMaxWidth().heightIn(min=56.dp).testTag("addVehicle")){Icon(Icons.Outlined.Add,null);Spacer(Modifier.width(8.dp));Text("添加车辆")}
                    OutlinedButton(onClick=onStartDemo,modifier=Modifier.fillMaxWidth().heightIn(min=52.dp).testTag("startDemo")){Text("体验演示")}
                }
            }
            InfoPanel(Icons.Outlined.Info,"车辆钥匙","登录官方账号可首次绑定新车辆，或同步已有车辆和蓝牙钥匙。添加蓝牙车辆后，也可以离线配对或导入钥匙文件。")
            AssociatedVehicleList(vehicles,null,busy,onSelect,onRemove)
        } else {
            val currentControl = if(control.address == selected.address) control else ControlSnapshot(address=selected.address)
            ResponsivePair(first={RealVehicleHero(selected,settings,monitor,currentControl)},second={RealVehicleControls(settings,monitor,busy,onMonitor,onOpenOfficial,onRecoverMonitor,currentControl,onVehicleAction,onImportKey,onAutomatic,onUnlockAutomatic)})
            AssociatedVehicleList(vehicles,selected.address,busy,onSelect,onRemove)
            cloudContent()
            InfoPanel(Icons.Outlined.VerifiedUser,"车辆钥匙","车辆钥匙和连接配置经加密后保存在此手机中。开启后台监测后，会保留当前车辆的蓝牙连接并复用有效认证。连接恢复后重新认证。关闭监测或移除车辆时释放连接。")
            VehicleFeaturePanel(currentControl,busy,onFeatureAction)
        }
        Spacer(Modifier.height(12.dp))
    }
}

@Composable
private fun AssociatedVehicleList(vehicles:List<AssociatedVehicle>,selectedAddress:String?,busy:Boolean,
                                 onSelect:(AssociatedVehicle)->Unit,onRemove:(AssociatedVehicle)->Unit) {
    if(vehicles.isNotEmpty()) {
        SectionTitle("我的车辆")
        vehicles.forEach { vehicle ->
            val chosen = selectedAddress==vehicle.address
            Card(colors=CardDefaults.cardColors(containerColor=if(chosen)MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow),modifier=Modifier.fillMaxWidth()) {
                Row(Modifier.fillMaxWidth().padding(start=8.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically){
                    Row(Modifier.weight(1f).heightIn(min=76.dp).selectable(selected=chosen,enabled=!busy,role=Role.RadioButton,onClick={onSelect(vehicle)}).padding(8.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                        RadioButton(selected=chosen,onClick=null)
                        Column(Modifier.weight(1f)) { Text(vehicle.name,style=MaterialTheme.typography.titleMedium,maxLines=2,overflow=TextOverflow.Ellipsis);Text(if(chosen)"当前车辆" else "已关联设备",style=MaterialTheme.typography.bodyMedium) }
                    }
                    IconButton(onClick={onRemove(vehicle)},enabled=!busy){Icon(Icons.Outlined.DeleteOutline,"移除 ${vehicle.name}")}
                }
            }
        }
    }
}

@Composable
private fun ResponsivePair(first:@Composable ()->Unit,second:@Composable ()->Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if(maxWidth>=720.dp) Row(horizontalArrangement=Arrangement.spacedBy(16.dp),verticalAlignment=Alignment.Top) { Column(Modifier.weight(1f)){first()};Column(Modifier.weight(1f)){second()} }
        else Column(verticalArrangement=Arrangement.spacedBy(16.dp)){first();second()}
    }
}

@Composable
private fun DemoHero(demo: DemoSnapshot, onLock:()->Unit) {
    val container by animateColorAsState(if(demo.locked)MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.primaryContainer,label="lockContainer")
    Card(shape=RoundedCornerShape(32.dp),colors=CardDefaults.cardColors(containerColor=container, contentColor=MaterialTheme.colorScheme.onSurface),modifier=Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
            Text("小金豆 · 模拟车辆",style=MaterialTheme.typography.titleLarge)
            VehicleIllustration(Modifier.fillMaxWidth().height(156.dp))
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Icon(if(demo.locked)Icons.Outlined.Lock else Icons.Outlined.LockOpen,null,Modifier.size(32.dp))
                Column { Text(if(demo.locked)"已锁车" else "已解锁",style=MaterialTheme.typography.headlineMedium,modifier=Modifier.testTag("lockState"));Text(proximityLabel(demo.proximity,demo.signal),style=MaterialTheme.typography.bodyMedium) }
            }
            Button(onClick=onLock,modifier=Modifier.fillMaxWidth().heightIn(min=56.dp).testTag("manualLock")){Icon(if(demo.locked)Icons.Outlined.LockOpen else Icons.Outlined.Lock,null);Spacer(Modifier.width(8.dp));Text(if(demo.locked)"模拟解锁" else "模拟锁车")}
        }
    }
}

@Composable
private fun VehicleIllustration(modifier: Modifier) {
    // A decorative vector icon adapts to the user's dynamic color palette and screen size.
    Box(modifier.clip(RoundedCornerShape(24.dp)).background(MaterialTheme.colorScheme.surfaceContainer),contentAlignment=Alignment.Center) {
        Icon(painterResource(R.drawable.vehicle_illustration), contentDescription = null, modifier = Modifier.fillMaxWidth(0.88f).height(124.dp), tint = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun DemoControls(demo: DemoSnapshot,onSignal:(Int)->Unit,onAuto:(Boolean)->Unit) {
    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(28.dp)) {
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                SwitchRow("感应解锁","接近模拟车辆时自动解锁",Icons.Outlined.Sensors,demo.automatic,onAuto,tag="demoAutoUnlock")
                HorizontalDivider()
                Text("模拟接近车辆",style=MaterialTheme.typography.titleMedium)
                Text("调整信号强度，观察解锁状态。",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(value=demo.inputRssi.toFloat(),onValueChange={onSignal(it.roundToInt())},valueRange=-100f..-35f,modifier=Modifier.testTag("demoSignal"))
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){Text("远离",style=MaterialTheme.typography.labelMedium);Text("接近",style=MaterialTheme.typography.labelMedium)}
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick={onSignal(-95)},modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text("走远")}
                    FilledTonalButton(onClick={onSignal(-40)},modifier=Modifier.weight(1f).heightIn(min=48.dp).testTag("approachDemo")){Text("走近")}
                }
                SignalIndicator(demo.signal,demo.proximity)
            }
        }
        InfoPanel(Icons.Outlined.Info,"安全演示","此模式独立运行，不需要连接车辆，也不会发送任何蓝牙指令。")
    }
}

@Composable
private fun RealVehicleHero(vehicle: AssociatedVehicle, settings: RideSettings, monitor: MonitorSnapshot,control:ControlSnapshot) {
    val displayedLocked=control.locked
    Card(colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerHigh),shape=RoundedCornerShape(32.dp),modifier=Modifier.fillMaxWidth()) {
        Column(Modifier.padding(24.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
            Text(vehicle.name,style=MaterialTheme.typography.titleLarge)
            VehicleStateIllustration(displayedLocked,Modifier.fillMaxWidth().height(160.dp))
            Text(if(control.powered == true) "上次确认：已上电" else when(displayedLocked){true->"上次确认：已锁车";false->"上次确认：已解锁";null->"车辆状态未知"},style=MaterialTheme.typography.titleLarge,maxLines=1,overflow=TextOverflow.Ellipsis,modifier=Modifier.semantics{heading()})
            Text(when { control.connected -> "蓝牙已连接"; monitor.running -> "蓝牙监测中"; settings.monitoring && monitor.error == null -> "等待车辆信号"; settings.monitoring -> "监测暂不可用"; else -> "设备已关联" },style=MaterialTheme.typography.bodyMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
            if(control.powered == false) Text("上次确认：已下电",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
            if(control.powered == true && control.locked == true) Text("防盗状态：已设防",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
            SignalIndicator(monitor.signal,monitor.proximity)
            val meters = monitor.signal?.let { settings.calibration()?.estimateMeters(it) }
            if (meters != null) Text(if (meters > 20) "估计距离：超过 20 米" else "估计距离：约 ${distanceText((meters*2).roundToInt().coerceAtLeast(1))}",style=MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun VehicleStateIllustration(locked: Boolean?,modifier: Modifier) {
    val accent=when(locked) {
        true -> androidx.compose.ui.graphics.Color(0xFF1565C0)
        false -> androidx.compose.ui.graphics.Color(0xFF168447)
        null -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val symbol=when(locked) { true -> Icons.Outlined.Lock; false -> Icons.Outlined.LockOpen; null -> Icons.Outlined.HelpOutline }
    val label=when(locked) { true -> "已锁车"; false -> "已解锁"; null -> "状态未知" }
    Box(modifier.clip(RoundedCornerShape(24.dp)).background(accent.copy(alpha=0.10f)).padding(16.dp),contentAlignment=Alignment.Center) {
        Icon(painterResource(R.drawable.vehicle_illustration),null,Modifier.fillMaxWidth(0.76f).height(116.dp).align(Alignment.CenterStart),tint=accent)
        Surface(shape=if(locked == null) CircleShape else RoundedCornerShape(20.dp),color=accent,modifier=Modifier.size(80.dp).align(Alignment.BottomEnd)) {
            Box(contentAlignment=Alignment.Center) { Icon(symbol,label,Modifier.size(48.dp),tint=if(locked == null) MaterialTheme.colorScheme.surface else androidx.compose.ui.graphics.Color.White) }
        }
    }
}

@Composable
private fun RealVehicleControls(settings:RideSettings,monitor:MonitorSnapshot,busy:Boolean,onMonitor:(Boolean)->Unit,onOpenOfficial:()->Unit,onRecoverMonitor:()->Unit,
                                control:ControlSnapshot,onAction:(VehicleAction)->Unit,onImportKey:()->Unit,onAutomatic:(Boolean)->Unit,onUnlockAutomatic:(Boolean)->Unit) {
    Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(28.dp)) {
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                control.error?.let { Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodyMedium) }
                control.message?.let { Text(it,style=MaterialTheme.typography.bodyMedium) }
                if(control.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                val enabled = control.hasKey && !control.busy && !busy
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Button(onClick={onAction(VehicleAction.POWER_ON)},enabled=enabled && control.protocol?.supportsPowerControl != false,modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text("上电")}
                    FilledTonalButton(onClick={onAction(VehicleAction.UNLOCK)},enabled=enabled,modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text("解锁")}
                }
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick={onAction(VehicleAction.FIND)},enabled=enabled && control.protocol?.supportsFind != false,modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text("鸣笛寻车")}
                    OutlinedButton(onClick={onAction(VehicleAction.REFRESH)},enabled=enabled,modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text("读取状态")}
                }
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick={onAction(VehicleAction.LOCK)},enabled=enabled,modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text("锁车")}
                    OutlinedButton(onClick={onAction(VehicleAction.POWER_OFF)},enabled=enabled && control.protocol?.supportsPowerControl != false,modifier=Modifier.weight(1f).heightIn(min=48.dp)){Text("下电")}
                }
                HorizontalDivider()
                SwitchRow("后台感应监测","车辆在附近时才启动应用监测",Icons.Outlined.BluetoothSearching,settings.monitoring,onMonitor,enabled=!busy)
                monitor.error?.let {
                    Text(it,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodyMedium)
                    if (settings.monitoring) FilledTonalButton(onClick=onRecoverMonitor,enabled=!busy,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){Text("恢复监测")}
                }
                HorizontalDivider()
                SwitchRow("感应上电","确认接近后连接车辆并上电",Icons.Outlined.Sensors,settings.automaticPowerOn,onAutomatic,enabled=control.hasKey && !control.busy && !busy,tag="realAutoPowerOn")
                SwitchRow("感应解锁","开启后关闭感应上电",Icons.Outlined.LockOpen,settings.automaticUnlock,onUnlockAutomatic,enabled=control.hasKey && !control.busy && !busy,tag="realAutoUnlock")
                if(!control.hasKey) Text("请登录官方账号同步车辆钥匙，或手动导入钥匙文件。",style=MaterialTheme.typography.bodyMedium)
                OutlinedButton(onClick=onImportKey,enabled=!control.busy,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("importVehicleKey")){Text(if(control.hasKey)"更换车辆钥匙" else "导入车辆钥匙")}
                TextButton(onClick=onOpenOfficial,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){Text(control.protocol?.brand?.let { "打开${it.officialAppName}" } ?: "打开官方应用");Spacer(Modifier.width(8.dp));Icon(Icons.AutoMirrored.Outlined.ArrowForward,null)}
            }
        }
    }
}

@Composable
private fun SignalIndicator(signal:Int?,state:ProximityState) {
    val progress by animateFloatAsState(if(signal==null)0f else ((signal+100)/65f).coerceIn(0f,1f),label="signalStrength")
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
        Text(proximityLabel(state,signal),style=MaterialTheme.typography.bodyMedium,maxLines=1,overflow=TextOverflow.Ellipsis, modifier=Modifier.weight(1f).padding(end=8.dp))
        Text(signal?.let{"$it dBm"}?:"无信号",style=MaterialTheme.typography.labelMedium)
    }
    LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(8.dp)))
}

@Composable
private fun SectionTitle(title:String) { Text(title,style=MaterialTheme.typography.titleLarge,modifier=Modifier.semantics{heading()}.padding(top=6.dp)) }

@Composable
private fun InfoPanel(icon:ImageVector,title:String,body:String) {
    Surface(shape=RoundedCornerShape(24.dp),color=MaterialTheme.colorScheme.secondaryContainer,modifier=Modifier.fillMaxWidth()) {
        Row(Modifier.padding(18.dp),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.Top){Icon(icon,null,Modifier.size(24.dp),tint=MaterialTheme.colorScheme.onSecondaryContainer);Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)){Text(title,style=MaterialTheme.typography.titleSmall,color=MaterialTheme.colorScheme.onSecondaryContainer);Text(body,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSecondaryContainer)}}
    }
}

@Composable
private fun SwitchRow(title:String,subtitle:String,icon:ImageVector,checked:Boolean,onChange:(Boolean)->Unit,enabled:Boolean=true,tag:String="") {
    Row(Modifier.fillMaxWidth().heightIn(min=64.dp).then(if (tag.isNotBlank()) Modifier.testTag(tag) else Modifier).toggleable(value=checked,enabled=enabled,role=Role.Switch,onValueChange=onChange),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Icon(icon,null,tint=MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f)){Text(title,style=MaterialTheme.typography.titleMedium);Text(subtitle,style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)}
        Switch(checked=checked,onCheckedChange=null,enabled=enabled)
    }
}

@Composable
private fun SettingsPage(modifier:Modifier,settings:RideSettings,monitor:MonitorSnapshot,calibrating:Boolean,onChange:((RideSettings)->RideSettings)->Unit,onStartCalibration:()->Unit,onCancelCalibration:()->Unit,onFinishCalibration:()->Unit,onStartDemo:()->Unit) {
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal=20.dp,vertical=12.dp),verticalArrangement=Arrangement.spacedBy(16.dp)) {
        SectionTitle("感应设置")
        Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(28.dp)) {
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text("感应距离",style=MaterialTheme.typography.titleMedium)
                if (settings.calibrationRssi != null) {
                    SliderSetting("距离",settings.distanceHalfMeters,1..10,1,::distanceText){v->onChange{it.copy(distanceHalfMeters=v)}}
                    Text("当前阈值：${settings.proximity().enterRssi} dBm",style=MaterialTheme.typography.bodySmall)
                    if (settings.calibration()?.threshold(1) == settings.calibration()?.threshold(settings.distanceHalfMeters) && settings.distanceHalfMeters > 1 || settings.calibration()?.threshold(10) == settings.calibration()?.threshold(settings.distanceHalfMeters) && settings.distanceHalfMeters < 10) {
                        Text("当前信号条件限制了可调距离，部分距离可能使用相同阈值。",style=MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick={onCancelCalibration();onChange{it.copy(enterRssi=it.proximity().enterRssi,calibrationRssi=null)}}){Text("改用信号灵敏度")}
                } else {
                    SliderSetting("灵敏度",-settings.enterRssi,45..100,1,{"-${it} dBm"}){v->onChange{it.copy(enterRssi=-v)}}
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){Text("更近时触发",style=MaterialTheme.typography.labelSmall);Text("更远时触发",style=MaterialTheme.typography.labelSmall)}
                }
                Text("在距车辆约 1 米处，以日常携带手机的方式保持静止，进行校准后即可按米调节感应距离。",style=MaterialTheme.typography.bodyMedium)
                if (calibrating) {
                    Text(if(monitor.calibrationRssi == null) "正在采集稳定信号，请保持手机位置不变…" else "校准信号：${monitor.calibrationRssi} dBm",style=MaterialTheme.typography.bodyMedium)
                    if (monitor.calibrationRssi == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick=onCancelCalibration,modifier=Modifier.weight(1f)){Text("取消")}
                        Button(onClick=onFinishCalibration,enabled=monitor.calibrationRssi != null,modifier=Modifier.weight(1f)){Text("保存校准")}
                    }
                } else {
                    FilledTonalButton(onClick=onStartCalibration,enabled=settings.monitoring && monitor.running,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp).testTag("calibrateDistance")){Text(if(settings.calibrationRssi==null) "开始距离校准" else "重新校准距离")}
                    if (!monitor.running) Text("请先在车辆页面开启后台感应监测并接近车辆。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                HorizontalDivider()
                Text("自动感应操作",style=MaterialTheme.typography.titleMedium)
                SwitchRow("感应上电","蓝牙信号达到阈值后自动上电",Icons.Outlined.PowerSettingsNew,settings.automaticPowerOn,{enabled->onChange{it.copy(automaticPowerOn=enabled,automaticUnlock=if(enabled) false else it.automaticUnlock)}})
                SwitchRow("感应解锁","与感应上电互斥",Icons.Outlined.LockOpen,settings.automaticUnlock,{enabled->onChange{it.copy(automaticUnlock=enabled,automaticPowerOn=if(enabled) false else it.automaticPowerOn)}})
                SliderSetting("失败后重试次数",settings.automaticRetries,0..5,1,{"$it 次"}){v->onChange{it.copy(automaticRetries=v)}}
                SliderSetting("重试间隔",settings.automaticRetrySeconds,1..10,1,{"$it 秒"}){v->onChange{it.copy(automaticRetrySeconds=v)}}
                HorizontalDivider()
                Text("主动扫描",style=MaterialTheme.typography.titleMedium)
                SliderSetting("主动扫描触发阈值",settings.activeScanTriggerRssi,-120..0,1,{"$it dBm"}){v->onChange{it.copy(activeScanTriggerRssi=v)}}
                SliderSetting("主动扫描间隔",settings.activeScanIntervalSeconds,1..30,1,{"$it 秒"}){v->onChange{it.copy(activeScanIntervalSeconds=v)}}
                SliderSetting("每轮主动扫描次数",settings.activeScanCount,1..20,1,{"$it 次"}){v->onChange{it.copy(activeScanCount=v)}}
                Text("系统唤醒后，信号达到主动扫描触发阈值时开始定时扫描。任意一次新信号达到感应灵敏度，即执行所选的感应操作。上电与解锁共用这些设置。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider()
                Text("再次感应操作的最短间隔",style=MaterialTheme.typography.titleMedium)
                SliderSetting("间隔",settings.cooldownSeconds,15..120,15,{"$it 秒"}){v->onChange{it.copy(cooldownSeconds=v)}}
                Text("设置保存后立即生效。距离为蓝牙信号估算值，会随障碍物和手机位置变化。",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                FilledTonalButton(onClick=onStartDemo,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)){Text("试用感应设置")}
            }
        }
        SectionTitle("桌面快捷方式")
        Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(28.dp)) {
            Column(Modifier.padding(20.dp)) {
                SwitchRow("快捷方式已上电时鸣笛找车","使用快捷方式时，若车辆已上电，则鸣笛找车一次",Icons.Outlined.VolumeUp,settings.shortcutFindWhenPowered,{enabled->onChange{it.copy(shortcutFindWhenPowered=enabled)}})
            }
        }
        SectionTitle("后台与电池")
        InfoPanel(Icons.Outlined.BluetoothSearching,"系统低功耗监测","Android 系统在车辆进入蓝牙范围时唤醒应用。离开范围后停止应用扫描。手机重启并首次解锁后恢复设置，无需保持应用界面开启。若在系统设置中强行停止应用，需要重新打开应用。")
        SectionTitle("应用数据备份")
        InfoPanel(Icons.Outlined.VerifiedUser,"车辆钥匙与设置","支持 Android 系统加密备份、换机迁移和 Root 工具备份。完整备份需包含应用私有目录中的加密密钥、车辆钥匙、账号状态及设置。恢复后可重新关联蓝牙车辆。请加密保存备份文件。")
        SectionTitle("外观")
        Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(28.dp)) {
            Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("界面主题",style=MaterialTheme.typography.titleMedium)
                val themes=listOf(ThemeMode.SYSTEM to "跟随系统",ThemeMode.LIGHT to "浅色",ThemeMode.DARK to "深色")
                val fontScale = LocalDensity.current.fontScale
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    if (maxWidth >= 280.dp && fontScale <= 1.3f) {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            themes.forEachIndexed { i,(mode,label)->SegmentedButton(selected=settings.theme==mode,onClick={onChange{it.copy(theme=mode)}},shape=SegmentedButtonDefaults.itemShape(i,themes.size),icon={}){Text(label)} }
                        }
                    } else {
                        Column(Modifier.selectableGroup()) {
                            themes.forEach { (mode,label) ->
                                Row(Modifier.fillMaxWidth().heightIn(min=48.dp).selectable(selected=settings.theme==mode,onClick={onChange{it.copy(theme=mode)}},role=Role.RadioButton),verticalAlignment=Alignment.CenterVertically) {
                                    RadioButton(selected=settings.theme==mode,onClick=null)
                                    Text(label)
                                }
                            }
                        }
                    }
                }
                HorizontalDivider()
                SwitchRow("动态配色","使用系统壁纸生成的颜色",Icons.Outlined.Palette,settings.dynamicColor,{v->onChange{it.copy(dynamicColor=v)}})
            }
        }
        SectionTitle("隐私与关于")
        InfoPanel(Icons.Outlined.Shield,"数据保存在本机","无需账号；应用不访问互联网、不上传蓝牙记录或定位信息。活动记录可随时清除。")
        Text("OpenRide 0.2.0 · Apache License 2.0",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun distanceText(halfMeters: Int): String = if (halfMeters % 2 == 0) "${halfMeters/2} 米" else "${halfMeters/2}.5 米"

@Composable
private fun SliderSetting(label:String,value:Int,range:IntRange,step:Int,format:(Int)->String,onCommit:(Int)->Unit) {
    var current by remember(value) { mutableFloatStateOf(value.toFloat()) }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){Text(label,style=MaterialTheme.typography.bodyMedium);Text(format(current.roundToInt()),style=MaterialTheme.typography.labelLarge)}
    Slider(value=current,onValueChange={current=it},onValueChangeFinished={onCommit(current.roundToInt())},valueRange=range.first.toFloat()..range.last.toFloat(),steps=(range.last-range.first)/step-1,modifier=Modifier.semantics { contentDescription=label })
}

@Composable
private fun HistoryPage(modifier:Modifier,events:List<RideEvent>,onClear:()->Unit) {
    var confirm by rememberSaveable{mutableStateOf(false)}
    var filterDemo by rememberSaveable{mutableStateOf(false)}
    if(confirm)AlertDialog(onDismissRequest={confirm=false},title={Text("清除活动记录？")},text={Text("本机保存的活动记录将被删除。")},confirmButton={TextButton(onClick={confirm=false;onClear()}){Text("清除")}},dismissButton={TextButton(onClick={confirm=false}){Text("取消")}})
    val visible=if(filterDemo)events.filter{!it.demo}else events
    LazyColumn(modifier.padding(horizontal=20.dp),contentPadding=PaddingValues(vertical=12.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        item {
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween){SectionTitle("活动记录");TextButton(onClick={confirm=true},enabled=events.isNotEmpty()){Text("清除")}}
            FilterChip(selected=filterDemo,onClick={filterDemo=!filterDemo},label={Text("仅显示实车活动")})
        }
        if(visible.isEmpty()) item { InfoPanel(Icons.Outlined.History,"暂无活动","车辆监测和模拟解锁的活动会显示在这里。") }
        items(visible,key={it.id}) { event ->
            Card(Modifier.fillMaxWidth(),shape=RoundedCornerShape(20.dp)) {
                Row(Modifier.padding(16.dp),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.Top){
                    Icon(if(event.demo)Icons.Outlined.Science else Icons.Outlined.Bluetooth,null,tint=MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                        Text(event.title,style=MaterialTheme.typography.titleMedium)
                        Text(event.detail,style=MaterialTheme.typography.bodyMedium)
                        Text((if(event.demo)"演示 · " else "")+DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(event.time)),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

@Preview(name="Welcome",widthDp=393,heightDp=852,showBackground=true)
@Composable private fun WelcomePreview(){OpenRideTheme(RideSettings(dynamicColor=false)){RideScreen()}}
@Preview(name="Demo / dark",widthDp=393,heightDp=852,showBackground=true)
@Composable private fun DemoPreview(){OpenRideTheme(RideSettings(theme=ThemeMode.DARK,dynamicColor=false)){RideScreen(demo=DemoSnapshot(active=true,locked=false,automatic=true,inputRssi=-45,signal=-47,proximity=ProximityState.NEAR))}}
@Preview(name="Tablet",widthDp=1000,heightDp=800,showBackground=true)
@Composable private fun TabletPreview(){OpenRideTheme(RideSettings(dynamicColor=false)){RideScreen(settings=RideSettings(selected="00:00:00:00:00:00"),vehicles=listOf(AssociatedVehicle("00:00:00:00:00:00","小金豆 TZ")),monitor=MonitorSnapshot(true,-60,ProximityState.NEAR))}}
