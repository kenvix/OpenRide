package org.openride.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.IntentSender
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.core.view.WindowCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.openride.core.VehicleBrand

@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class MainActivity : ComponentActivity() {
    private val repo get() = rideRepository
    private val cloudAccounts get() = (application as RideApplication).cloudAccounts
    private val bluetooth by lazy { BluetoothVehicles(this) }
    private var pairing by mutableStateOf(false)
    private var busy by mutableStateOf(false)
    private var bluetoothIssue by mutableStateOf<String?>(null)
    private var receiverRegistered = false
    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateBluetoothIssue()
            if (intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE,-1) == BluetoothAdapter.STATE_ON) {
                lifecycleScope.launch { runCatching { presenceRegistration.synchronize() } }
            }
        }
    }
    private fun updateBluetoothIssue() {
        bluetoothIssue = when {
            adapter() == null -> "此手机不支持蓝牙"
            !bluetoothPermissionsGranted() -> "请授予附近设备权限"
            !runCatching { adapter()?.isEnabled == true }.getOrDefault(false) -> "蓝牙已关闭，重新开启后将恢复监测"
            else -> null
        }
    }
    private enum class PendingAction { PAIR, MONITOR, CONTROL }
    private var pendingAction: PendingAction? = null
    private var pendingControl: (() -> Unit)? = null
    private var beforePair = emptySet<String>()
    private var keyImportAddress: String? = null
    private var requestedCloudAddress: String? = null
    private val keyDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val address = keyImportAddress; keyImportAddress = null
        if(uri != null && address != null) lifecycleScope.launch {
            try {
                val json = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        val bytes = ByteArray(8193)
                        var count = 0
                        while(count < bytes.size) {
                            val read = input.read(bytes,count,bytes.size-count)
                            if(read < 0) break
                            if(read == 0) continue
                            count += read
                        }
                        require(count <= 8192)
                        bytes.copyOf(count).toString(Charsets.UTF_8)
                    } ?: error("无法读取钥匙文件")
                }
                vehicleControl.importKey(address,json)
            } catch(_: Exception) { repo.notify("无法读取车辆钥匙文件") }
        }
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val action = pendingAction; pendingAction = null
        updateBluetoothIssue()
        if (!bluetoothPermissionsGranted()) { repo.notify("请授予附近设备权限后重试"); return@registerForActivityResult }
        when (action) {
            PendingAction.PAIR -> pair()
            PendingAction.MONITOR -> setMonitoring(true)
            PendingAction.CONTROL -> resumeControl()
            null -> Unit
        }
    }
    private val enableBluetooth = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val action = pendingAction; pendingAction = null
        updateBluetoothIssue()
        if (result.resultCode != Activity.RESULT_OK) { repo.notify("蓝牙未开启"); return@registerForActivityResult }
        when (action) {
            PendingAction.PAIR -> pair()
            PendingAction.MONITOR -> setMonitoring(true)
            PendingAction.CONTROL -> resumeControl()
            null -> Unit
        }
    }
    private val association = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        pairing = false
        requestedCloudAddress=null
        bluetooth.refresh()
        if (result.resultCode == Activity.RESULT_OK) {
            val found = repo.vehicles.value.firstOrNull { it.address !in beforePair }
            if (found != null) select(found)
            else if (repo.vehicles.value.isNotEmpty()) repo.notify("设备已关联，可从车辆列表选择")
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val settings by repo.settings.collectAsStateWithLifecycle()
            val vehicles by repo.vehicles.collectAsStateWithLifecycle()
            val monitoring by repo.monitor.collectAsStateWithLifecycle()
            val demo by repo.demo.collectAsStateWithLifecycle()
            val registrationError by repo.registrationError.collectAsStateWithLifecycle()
            val calibrating by repo.calibrationStarted.collectAsStateWithLifecycle()
            val history by repo.history.collectAsStateWithLifecycle()
            val ready by repo.ready.collectAsStateWithLifecycle()
            val control by vehicleControl.state.collectAsStateWithLifecycle()
            val accounts by cloudAccounts.state.collectAsStateWithLifecycle()
            LaunchedEffect(settings.selected) { vehicleControl.selected(settings.selected) }
            val systemDark = isSystemInDarkTheme()
            val dark = when (settings.theme) { ThemeMode.SYSTEM -> systemDark; ThemeMode.DARK -> true; ThemeMode.LIGHT -> false }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
            OpenRideTheme(settings) {
                RideScreen(
                    settings = settings, vehicles = vehicles, monitor = monitoring.copy(error = (if (settings.monitoring) bluetoothIssue else null) ?: registrationError ?: monitoring.error), demo = demo,
                    calibrating = calibrating != null, onStartCalibration = repo::startCalibration,
                    onCancelCalibration = repo::cancelCalibration, onFinishCalibration = repo::finishCalibration,
                    events = history, ready = ready, busy = busy || pairing || control.busy, messages = repo.message,
                    onAdd = { requestedCloudAddress=null; pair() }, onSelect = ::select, onRemove = ::remove,
                    onMonitor = ::setMonitoring, onOpenOfficial = ::openOfficial, onRecoverMonitor = { setMonitoring(true) },
                    onStartDemo = repo::startDemo, onEndDemo = repo::endDemo,
                    onDemoSignal = repo::demoSignal, onDemoAuto = repo::demoAuto,
                    onDemoLock = repo::demoToggleLock, onSettings = repo::update, onClearHistory = repo::clearHistory,
                    control = control, onVehicleAction = ::runVehicleAction, onFeatureAction = ::runFeatureAction, onImportKey = {
                        keyImportAddress = repo.settings.value.selected
                        keyDocument.launch(arrayOf("application/json","text/plain","application/octet-stream"))
                    },
                    cloudContent = {
                        CloudAccountPanel(accounts,vehicles.map { it.address }.toSet(),!busy && !pairing && !control.busy,
                            cloudAccounts::sendCode,cloudAccounts::login,cloudAccounts::refresh,cloudAccounts::logout,::associateCloudVehicle,
                            cloudAccounts::chooseProtocol,cloudAccounts::submitCaptcha,cloudAccounts::cancelCaptcha,selectedAddress=settings.selected)
                    },
                )
            }
        }
    }
    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this,bluetoothReceiver,IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true
    }
    override fun onResume() {
        super.onResume()
        bluetooth.refresh()
        vehicleControl.selected(repo.settings.value.selected)
        updateBluetoothIssue()
        lifecycleScope.launch {
            runCatching { presenceRegistration.synchronize() }
                .onFailure { repo.notify("无法恢复系统车辆监测") }
        }
    }
    override fun onStop() {
        if (receiverRegistered) { unregisterReceiver(bluetoothReceiver); receiverRegistered = false }
        super.onStop()
        repo.cancelCalibration()
        repo.endDemo()
    }
    private fun ensureBluetooth(action: PendingAction): Boolean {
        if (!bluetoothPermissionsGranted()) {
            pendingAction = action
            permissions.launch(arrayOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)); return false
        }
        val a = adapter()
        if (a == null) { repo.notify("此设备不支持蓝牙"); return false }
        if (!a.isEnabled) {
            pendingAction = action
            runCatching { enableBluetooth.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }.onFailure { pendingAction=null; repo.notify("请在系统设置中开启蓝牙") }
            return false
        }
        return true
    }
    private fun runVehicleAction(action: VehicleAction) {
        queueControl { vehicleControl.action(action) }
    }
    private fun runFeatureAction(request: FeatureRequest) {
        if(request.advanced == org.openride.core.AimaSettingAction.StopPattern && vehicleControl.state.value.uploadingPattern) {
            vehicleControl.feature(request)
            return
        }
        if(request.advanced == org.openride.core.AimaSettingAction.StopAudio && vehicleControl.state.value.uploadingAudio) {
            vehicleControl.feature(request)
            return
        }
        if(request.advanced == org.openride.core.AimaSettingAction.StopNfc && vehicleControl.state.value.learningNfc) {
            vehicleControl.feature(request)
            return
        }
        queueControl { vehicleControl.feature(request) }
    }
    private fun queueControl(operation: () -> Unit) {
        if(busy || pairing || vehicleControl.state.value.busy) return
        val address = repo.settings.value.selected
        pendingControl = { if(repo.settings.value.selected == address) operation() }
        resumeControl()
    }
    private fun resumeControl() {
        if(ensureBluetooth(PendingAction.CONTROL)) {
            val operation = pendingControl
            pendingControl = null
            operation?.invoke()
        }
    }
    private fun pair() {
        if (pairing || busy || !ensureBluetooth(PendingAction.PAIR)) return
        val manager = bluetooth.manager ?: run { repo.notify("此设备不支持蓝牙设备关联"); return }
        beforePair = repo.vehicles.value.map { it.address }.toSet()
        pairing = true
        val filter=BluetoothLeDeviceFilter.Builder().apply {
            requestedCloudAddress?.let { setScanFilter(ScanFilter.Builder().setDeviceAddress(it).build()) }
        }.build()
        val request = AssociationRequest.Builder().setSingleDevice(requestedCloudAddress != null).addDeviceFilter(filter).build()
        val callback = object : CompanionDeviceManager.Callback() {
            private fun launch(sender: IntentSender) {
                runCatching { association.launch(IntentSenderRequest.Builder(sender).build()) }.onFailure { pairing=false; repo.notify("无法打开系统设备选择器") }
            }
            override fun onDeviceFound(chooserLauncher: IntentSender) = launch(chooserLauncher)
            override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)
            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                if(Build.VERSION.SDK_INT < 33) return
                pairing = false
                requestedCloudAddress=null
                bluetooth.refresh()
                val address = associationInfo.deviceMacAddress?.toString()?.uppercase()
                repo.vehicles.value.firstOrNull { it.address == address }?.let(::select)
            }
            override fun onFailure(error: CharSequence?) { pairing=false; requestedCloudAddress=null; repo.notify("未完成设备关联") }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) manager.associate(request, mainExecutor, callback)
            else manager.associate(request, callback, Handler(Looper.getMainLooper()))
        }.onFailure { pairing=false; requestedCloudAddress=null; repo.notify("无法关联蓝牙设备") }
    }
    private fun associateCloudVehicle(address: String) {
        if(busy || pairing || vehicleControl.state.value.busy) return
        repo.vehicles.value.firstOrNull { it.address.equals(address,true) }?.let { select(it); return }
        requestedCloudAddress=address
        pair()
    }
    private fun select(vehicle: AssociatedVehicle) {
        if (busy) return
        busy = true
        lifecycleScope.launch {
            try {
                val current = repo.freshSettings()
                if (current.selected != vehicle.address) {
                    stopMonitoring()
                    repo.change { it.copy(selected=vehicle.address,monitoring=false,automaticUnlock=false) }
                    vehicleControl.selected(vehicle.address)
                    repo.record("选择蓝牙车辆",vehicle.name)
                }
                repo.endDemo()
            } catch (_: Exception) { repo.notify("无法选择车辆") }
            finally { busy=false }
        }
    }
    private suspend fun stopMonitoring() {
        repo.change { it.copy(monitoring=false) }
        repo.cancelCalibration()
        presenceRegistration.synchronize()
        repo.monitor.value = MonitorSnapshot()
    }
    private fun remove(vehicle: AssociatedVehicle) {
        if (busy) return
        busy=true
        lifecycleScope.launch {
            try {
                val current = repo.freshSettings()
                if (current.selected == vehicle.address) stopMonitoring()
                bluetooth.remove(vehicle)
                vehicleControl.forget(vehicle.address)
                repo.forgetCalibration(vehicle.address)
                if (current.selected == vehicle.address) repo.change { it.copy(selected="",monitoring=false) }
                repo.record("移除蓝牙车辆",vehicle.name)
            } catch (_: Exception) { repo.notify("无法移除设备关联") }
            finally { busy=false }
        }
    }
    private fun setMonitoring(enabled: Boolean) {
        if (busy || (enabled && !ensureBluetooth(PendingAction.MONITOR))) return
        busy=true
        lifecycleScope.launch {
            try {
                val current = repo.freshSettings()
                if (!enabled) stopMonitoring()
                else {
                    check(bluetooth.list().any { it.address == current.selected })
                    if (current.monitoring && repo.monitor.value.error != null) stopMonitoring()
                    repo.change { it.copy(monitoring=true) }
                    presenceRegistration.synchronize()
                }
            } catch (_: Exception) { repo.notify("无法更新监测状态") }
            finally { busy=false }
        }
    }
    private fun openOfficial() {
        val selectedBrand = vehicleControl.state.value.protocol?.brand
        val brands = selectedBrand?.let(::listOf) ?: VehicleBrand.entries
        val intents = brands.mapNotNull { packageManager.getLaunchIntentForPackage(it.officialPackage) }
        if(intents.isEmpty()) { repo.notify("未安装对应车辆的官方应用"); return }
        val intent = if(intents.size == 1) intents.first() else Intent.createChooser(intents.first(),"选择车辆官方应用")
            .putExtra(Intent.EXTRA_INITIAL_INTENTS,intents.drop(1).toTypedArray())
        runCatching { startActivity(intent) }.onFailure { repo.notify("无法打开车辆官方应用") }
    }
}
