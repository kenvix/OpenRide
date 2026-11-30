package org.openride.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.*
import android.companion.AssociationInfo
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.content.*
import android.os.Build
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import org.openride.core.*

/** Android binds this service only for a present associated device. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class VehiclePresenceService : CompanionDeviceService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val repo get() = rideRepository
    private val presence = PresencePolicy()
    private val calibration = CalibrationSamples()
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private var address = ""
    private var engine: ProximityEngine? = null
    private var expiry: Job? = null
    private var lastSample = -1L
    private var lastEngineTime = -1L
    private val sampleGate = ScanSampleGate()
    private var failedAddress: String? = null
    private var retryJob: Job? = null
    private val retryPolicy = ScanRetryPolicy()
    private var registered = false
    private var calibrationSession: Long? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE,-1)) {
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    presence.clear(); resetRetry(); stopScan()
                }
                BluetoothAdapter.STATE_ON -> { resetRetry(); reconcile() }
            }
        }
    }
    override fun onCreate() {
        super.onCreate()
        ContextCompat.registerReceiver(this,receiver,IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),ContextCompat.RECEIVER_EXPORTED)
        registered = true
        scope.launch { combine(repo.settings, repo.ready) { _, ready -> ready }.collect { if (it) reconcile() } }
    }
    private fun presenceChanged(key: String, source: PresencePolicy.Source, available: Boolean) {
        presence.update(key,source,available)
        if (!available && !presence.contains(key) && failedAddress == key) { resetRetry(); repo.monitor.value = MonitorSnapshot() }
        reconcile()
    }
    override fun onDeviceAppeared(address: String) { if (Build.VERSION.SDK_INT < 33) presenceChanged(address.uppercase(),PresencePolicy.Source.LEGACY,true) }
    override fun onDeviceDisappeared(address: String) { if (Build.VERSION.SDK_INT < 33) presenceChanged(address.uppercase(),PresencePolicy.Source.LEGACY,false) }
    @RequiresApi(33)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) { if (Build.VERSION.SDK_INT < 36) associationInfo.deviceMacAddress?.toString()?.uppercase()?.let { presenceChanged(it,PresencePolicy.Source.LEGACY,true) } }
    @RequiresApi(33)
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) { if (Build.VERSION.SDK_INT < 36) associationInfo.deviceMacAddress?.toString()?.uppercase()?.let { presenceChanged(it,PresencePolicy.Source.LEGACY,false) } }
    @RequiresApi(36)
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        val associations = runCatching { BluetoothVehicles(this).list() }.getOrDefault(emptyList())
        val key = associations.firstOrNull { it.id == event.associationId }?.address?.uppercase()
        if (key == null) {
            if (address.isNotEmpty() && associations.none { it.address == address }) {
                presence.clear(); resetRetry(); stopScan()
            }
            return
        }
        when (event.event) {
            DevicePresenceEvent.EVENT_BLE_APPEARED -> presenceChanged(key,PresencePolicy.Source.BLE,true)
            DevicePresenceEvent.EVENT_BLE_DISAPPEARED -> presenceChanged(key,PresencePolicy.Source.BLE,false)
            DevicePresenceEvent.EVENT_BT_CONNECTED -> presenceChanged(key,PresencePolicy.Source.CONNECTION,true)
            DevicePresenceEvent.EVENT_BT_DISCONNECTED -> presenceChanged(key,PresencePolicy.Source.CONNECTION,false)
        }
    }
    private fun reconcile() {
        if (!repo.ready.value) return
        val s = repo.settings.value
        val key = s.selected.uppercase()
        val permission = bluetoothPermissionsGranted()
        val enabled = permission && runCatching { adapter()?.isEnabled == true }.getOrDefault(false)
        if (!presence.shouldScan(key,s.monitoring,enabled,permission)) {
            if (!s.monitoring || !presence.contains(key) || !enabled || !permission || failedAddress != key) resetRetry()
            if (address.isNotEmpty()) stopScan()
            return
        }
        if (failedAddress != null && failedAddress != key) resetRetry()
        if (address == key && callback != null) { engine?.reconfigure(s.proximity(background=true)); return }
        if (failedAddress == key) return
        stopScan()
        try {
            val scan = adapter()?.bluetoothLeScanner ?: error("No scanner")
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    // Callbacks are dispatched on the main thread by BluetoothLeScanner.
                    if (callback !== this || !result.device.address.equals(key,true)) return
                    val now = SystemClock.elapsedRealtime()
                    val at = result.timestampNanos / 1_000_000L
                    if (at < lastEngineTime || !sampleGate.accept(result.rssi,at,now)) return
                    if (!repo.settings.value.monitoring || repo.settings.value.selected.uppercase() != key || !bluetoothPermissionsGranted()) { stopScan(); return }
                    val e = engine ?: return
                    lastSample = at; lastEngineTime = at
                    retryPolicy.reset()
                    val session = repo.calibrationStarted.value
                    if (session != calibrationSession) { calibration.clear(); calibrationSession = session }
                    if (session != null && at >= session) calibration.add(result.rssi,at)
                    publish(e.sample(result.rssi,at),now)
                    scheduleExpiry()
                }
                override fun onScanFailed(errorCode: Int) { if (callback === this) fail(key,"蓝牙扫描失败（$errorCode）") }
            }
            address = key
            engine = ProximityEngine(s.proximity(background=true)).also { if(vehicleControl.requiresDeparture(key)) it.requireDeparture() }
            callback = cb; scanner = scan
            scan.startScan(listOf(ScanFilter.Builder().setDeviceAddress(key).build()),lowPowerSettings(),cb)
            repo.monitor.value = MonitorSnapshot(running = true)
        } catch (_: Exception) { fail(key,"无法扫描车辆，请检查蓝牙权限与设备状态") }
    }
    @SuppressLint("NewApi")
    private fun lowPowerSettings(): ScanSettings {
        val builder = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).setReportDelay(0)
        // Only RSSI and advertiser identity are needed; newer Android releases can omit scan responses.
        if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
            builder.setScanType(ScanSettings.SCAN_TYPE_PASSIVE)
        }
        return builder.build()
    }
    private fun publish(event: ProximityEvent, now: Long) {
        val e = engine ?: return
        repo.monitor.value = MonitorSnapshot(running=true,signal=e.signal,proximity=e.state,calibrationRssi=if (repo.calibrationStarted.value != null) calibration.median(now) else null,sampleTime=lastSample)
        vehicleControl.presenceEvent(address,event)
        val name = repo.vehicles.value.firstOrNull { it.address.equals(address,true) }?.name ?: "已关联车辆"
        when (event) {
            ProximityEvent.NEAR -> repo.record("检测到车辆接近",name)
            ProximityEvent.AWAY -> repo.record("检测到车辆远离",name)
            ProximityEvent.LOST -> repo.record("车辆信号消失",name)
            else -> Unit
        }
    }
    private fun scheduleExpiry() {
        if (expiry?.isActive == true) return
        expiry = scope.launch {
            while (lastSample >= 0) {
                val due = lastSample + repo.settings.value.proximity(background=true).lossMs
                val wait = due-SystemClock.elapsedRealtime()
                if (wait > 0) { delay(wait); continue }
                val now = SystemClock.elapsedRealtime()
                lastEngineTime = now; lastSample = -1; calibration.clear()
                val e = engine ?: break
                publish(e.tick(now),now)
                break
            }
        }
    }
    private fun resetRetry() {
        retryJob?.cancel(); retryJob = null; failedAddress = null; retryPolicy.reset()
    }
    private fun fail(key: String, message: String) {
        stopScan(); failedAddress = key
        val wait = retryPolicy.nextDelay()
        val retry = wait != null && presence.contains(key) && repo.settings.value.monitoring && bluetoothPermissionsGranted()
        repo.monitor.value = MonitorSnapshot(error=if (retry) "$message，稍后自动重试" else "$message，请重新开启监测")
        if (retry && wait != null) {
            retryJob?.cancel()
            retryJob = scope.launch {
                delay(wait)
                retryJob = null; failedAddress = null
                reconcile()
            }
        }
    }
    private fun stopScan() {
        val cb = callback; callback = null
        cb?.let { runCatching { scanner?.stopScan(it) } }
        scanner = null; engine = null; address = ""
        expiry?.cancel(); expiry = null; lastSample = -1; lastEngineTime = -1; sampleGate.reset(); calibration.clear(); calibrationSession = null
        if (repo.calibrationStarted.value != null) repo.cancelCalibration()
        repo.monitor.value = MonitorSnapshot()
    }
    override fun onDestroy() {
        resetRetry(); stopScan(); if (registered) runCatching { unregisterReceiver(receiver) }
        scope.cancel(); super.onDestroy()
    }
}
