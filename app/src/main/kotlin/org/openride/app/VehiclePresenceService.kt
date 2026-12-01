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
import android.util.Log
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
    private var activeScanJob: Job? = null
    private var activeCallback: ScanCallback? = null
    private var activeRound: CompletableDeferred<Pair<Int,Long>>? = null
    private var activeRoundStarted = -1L
    private var nextActiveScan = 0L
    private var activeConfirmed = false
    private var activeConfiguration: List<Int>? = null
    private var connectedSampling: Job? = null
    private var connectionPreparation: Job? = null
    private var lastBlockedReason: String? = null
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
        Log.i("OpenRidePresence","service_created")
        ContextCompat.registerReceiver(this,receiver,IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),ContextCompat.RECEIVER_EXPORTED)
        registered = true
        scope.launch { combine(repo.settings, repo.ready) { _, ready -> ready }.collect { if (it) reconcile() } }
    }
    private fun presenceChanged(key: String, source: PresencePolicy.Source, available: Boolean) {
        Log.i("OpenRidePresence","presence source=${source.name} available=$available")
        presence.update(key,source,available)
        if(!available && !presence.contains(key)) vehicleControl.presenceEvent(key,ProximityEvent.AWAY)
        if (!available && !presence.contains(key) && failedAddress == key) { resetRetry(); repo.monitor.value = MonitorSnapshot() }
        reconcile()
        if(available && source == PresencePolicy.Source.CONNECTION && address == key) prepareConnection(key)
    }
    override fun onDeviceAppeared(address: String) { presenceChanged(address.uppercase(),legacySource(),true) }
    override fun onDeviceDisappeared(address: String) { presenceChanged(address.uppercase(),legacySource(),false) }
    private fun legacySource() = if(Build.VERSION.SDK_INT >= 36) PresencePolicy.Source.BLE else PresencePolicy.Source.LEGACY
    @RequiresApi(33)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) { associationInfo.deviceMacAddress?.toString()?.uppercase()?.let { presenceChanged(it,legacySource(),true) } }
    @RequiresApi(33)
    override fun onDeviceDisappeared(associationInfo: AssociationInfo) { associationInfo.deviceMacAddress?.toString()?.uppercase()?.let { presenceChanged(it,legacySource(),false) } }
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
        val configuration=listOf(s.activeScanTriggerRssi,s.activeScanIntervalSeconds,s.activeScanCount,s.proximity().enterRssi,
            if(s.automaticPowerOn) 1 else 0,if(s.automaticUnlock) 1 else 0)
        if(activeConfiguration != configuration) {
            activeScanJob?.cancel()
            activeConfirmed=false
            activeConfiguration=configuration
        }
        val key = s.selected.uppercase()
        val permission = bluetoothPermissionsGranted()
        val enabled = permission && runCatching { adapter()?.isEnabled == true }.getOrDefault(false)
        if (!presence.shouldScan(key,s.monitoring,enabled,permission)) {
            if (!s.monitoring || !presence.contains(key) || !enabled || !permission || failedAddress != key) resetRetry()
            if (address.isNotEmpty()) stopScan()
            return
        }
        if (failedAddress != null && failedAddress != key) resetRetry()
        if (address == key && callback != null) {
            if(!s.automaticPowerOn && !s.automaticUnlock) activeScanJob?.cancel()
            engine?.reconfigure(s.proximity(background=true))
            if(activeConfirmed && engine?.state == ProximityState.NEAR && lastSample >= 0 && SystemClock.elapsedRealtime()-lastSample <= 6000)
                vehicleControl.presenceEvent(key,ProximityEvent.NEAR)
            repo.monitor.value.signal?.let { requestActiveScan(key,it) }
            return
        }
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
                    acceptSignal(key,result.rssi,at,now)
                }
                override fun onScanFailed(errorCode: Int) { if (callback === this) fail(key,"蓝牙扫描失败（$errorCode）") }
            }
            address = key
            engine = ProximityEngine(s.proximity(background=true)).also { if(vehicleControl.requiresDeparture(key)) it.requireDeparture() }
            callback = cb; scanner = scan
            scan.startScan(listOf(ScanFilter.Builder().setDeviceAddress(key).build()),lowPowerSettings(),cb)
            Log.i("OpenRidePresence","monitor_started trigger=${s.activeScanTriggerRssi} threshold=${s.proximity().enterRssi}")
            repo.monitor.value = MonitorSnapshot(running = true)
            prepareConnection(key)
            startConnectedSampling(key)
        } catch (_: Exception) { fail(key,"无法扫描车辆，请检查蓝牙权限与设备状态") }
    }
    private fun acceptSignal(key: String, rssi: Int, at: Long, now: Long) {
        if(address != key || at < lastEngineTime || !sampleGate.accept(rssi,at,now)) return
        if(!repo.settings.value.monitoring || repo.settings.value.selected.uppercase() != key || !bluetoothPermissionsGranted()) { stopScan(); return }
        val e=engine ?: return
        lastSample=at; lastEngineTime=at
        retryPolicy.reset()
        val session=repo.calibrationStarted.value
        if(session != calibrationSession) { calibration.clear(); calibrationSession=session }
        if(session != null && at >= session) calibration.add(rssi,at)
        publish(e.sample(rssi,at),now)
        requestActiveScan(key,rssi)
        scheduleExpiry()
    }
    private fun startConnectedSampling(key: String) {
        connectedSampling?.cancel()
        connectedSampling=scope.launch {
            while(address == key && repo.settings.value.monitoring) {
                if(!vehicleControl.operating) {
                    val signal=withContext(Dispatchers.IO) { vehicleConnections.readRssi(key) }
                    if(signal != null && address == key) {
                        val now=SystemClock.elapsedRealtime()
                        if(now >= activeRoundStarted && signal >= repo.settings.value.proximity().enterRssi)
                            activeRound?.complete(signal to now)
                        acceptSignal(key,signal,now,now)
                    }
                }
                delay(1000)
            }
        }
    }
    private fun prepareConnection(key: String) {
        if(connectionPreparation?.isActive == true) return
        val wake=acquireVehicleWakeLock("presence_prepare",60000L)
        connectionPreparation=scope.launch {
            try {
                repeat(3) { attempt ->
                    val settings=repo.settings.value
                    if(address != key || !settings.monitoring || settings.selected.uppercase() != key || !presence.contains(key)) return@launch
                    Log.i("OpenRidePresence","connection_prepare attempt=${attempt+1}")
                    val preparation=vehicleControl.readWhenDetected(key)
                    val ready=try { preparation.await() }
                        catch(error: Exception) {
                            if(error is CancellationException) {
                                preparation.cancel()
                                vehicleControl.cancelBackgroundRead(key)
                                throw error
                            }
                            false
                        }
                    if(ready && !vehicleControl.operating) {
                        val signal=withContext(Dispatchers.IO) { vehicleConnections.readRssi(key) }
                        if(signal != null && address == key) {
                            val now=SystemClock.elapsedRealtime()
                            acceptSignal(key,signal,now,now)
                            Log.i("OpenRidePresence","connection_prepare_ready rssi=$signal")
                            return@launch
                        }
                    }
                    if(attempt < 2) delay(3000)
                }
                Log.i("OpenRidePresence","connection_prepare_exhausted")
                repo.record("后台连接准备未完成","已尝试三次，等待后续车辆连接事件。")
            } finally { wake?.let { runCatching { if(it.isHeld) it.release() } } }
        }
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
        if(event == ProximityEvent.AWAY || event == ProximityEvent.LOST) activeConfirmed=false
        val state=if(e.state == ProximityState.NEAR && !activeConfirmed) ProximityState.APPROACHING else e.state
        repo.monitor.value = MonitorSnapshot(running=true,signal=e.signal,proximity=state,calibrationRssi=if (repo.calibrationStarted.value != null) calibration.median(now) else null,sampleTime=lastSample)
        val controlEvent=when {
            event == ProximityEvent.NEAR && !activeConfirmed -> ProximityEvent.NONE
            activeConfirmed && state == ProximityState.NEAR && lastSample >= 0 -> ProximityEvent.NEAR
            else -> event
        }
        vehicleControl.presenceEvent(address,controlEvent)
        val name = repo.vehicles.value.firstOrNull { it.address.equals(address,true) }?.name ?: "已关联车辆"
        when (event) {
            ProximityEvent.NEAR -> repo.record("检测到车辆接近",name)
            ProximityEvent.AWAY -> repo.record("检测到车辆远离",name)
            ProximityEvent.LOST -> repo.record("车辆信号消失",name)
            else -> Unit
        }
    }
    @SuppressLint("NewApi")
    private fun requestActiveScan(key: String, rssi: Int) {
        val settings=repo.settings.value
        if(activeScanJob != null || activeConfirmed) return
        val reason=when {
            vehicleControl.requiresDeparture(key) -> "departure_required"
            !settings.automaticPowerOn && !settings.automaticUnlock -> "automatic_disabled"
            rssi < settings.activeScanTriggerRssi -> "trigger_threshold_not_met"
            else -> null
        }
        if(reason != null) {
            if(lastBlockedReason != reason) Log.i("OpenRidePresence","confirmation_wait reason=$reason")
            lastBlockedReason=reason
            return
        }
        lastBlockedReason=null
        activeScanJob=scope.launch {
            val owner=currentCoroutineContext().job
            val wake=acquireVehicleWakeLock("scan",settings.activeScanIntervalSeconds*1000L*(settings.activeScanCount+1)+15000L)
            var cb: ScanCallback? = null
            var started=false
            val scan=scanner
            try {
                val wait=maxOf(settings.activeScanIntervalSeconds*1000L,nextActiveScan-SystemClock.elapsedRealtime())
                delay(wait)
                val current=repo.settings.value
                if(address != key || !current.monitoring || !presence.contains(key) ||
                    (!current.automaticPowerOn && !current.automaticUnlock) ||
                    scan == null) return@launch
                nextActiveScan=SystemClock.elapsedRealtime()+10000L
                Log.i("OpenRidePresence","confirmation_started count=${current.activeScanCount} interval=${current.activeScanIntervalSeconds}")
                cb=object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if(activeCallback !== this || !result.device.address.equals(key,true)) return
                        val now=SystemClock.elapsedRealtime()
                        val at=result.timestampNanos/1_000_000L
                        val latest=repo.settings.value
                        if(at < activeRoundStarted || at > now || now-at > 3000 || result.rssi !in -127..-1 ||
                            !latest.monitoring || latest.selected.uppercase() != key) return
                        if(result.rssi >= latest.proximity().enterRssi) activeRound?.complete(result.rssi to at)
                    }
                    override fun onScanFailed(errorCode: Int) {
                        if(activeCallback === this) activeRound?.completeExceptionally(IllegalStateException("Active scan failed: $errorCode"))
                    }
                }
                activeCallback=cb
                val builder=ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0)
                if(Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1)
                    builder.setScanType(ScanSettings.SCAN_TYPE_ACTIVE)
                activeRoundStarted=SystemClock.elapsedRealtime()
                activeRound=CompletableDeferred()
                if(vehicleConnections.generation(key) == null) {
                    scan.startScan(listOf(ScanFilter.Builder().setDeviceAddress(key).build()),builder.build(),cb)
                    started=true
                }
                repeat(current.activeScanCount) { round ->
                    if(round > 0) { activeRoundStarted=SystemClock.elapsedRealtime(); activeRound=CompletableDeferred() }
                    val found=withTimeoutOrNull(current.activeScanIntervalSeconds*1000L) { activeRound!!.await() }
                    val latest=repo.settings.value
                    if(address != key || !latest.monitoring || (!latest.automaticPowerOn && !latest.automaticUnlock)) return@launch
                    if(found != null && found.first >= latest.proximity().enterRssi) {
                        Log.i("OpenRidePresence","confirmation_matched round=${round+1} rssi=${found.first} threshold=${latest.proximity().enterRssi}")
                        val at=maxOf(found.second,lastEngineTime)
                        lastSample=at; lastEngineTime=at
                        activeConfirmed=true
                        val event=engine?.confirmNear(found.first,at) ?: return@launch
                        publish(event,SystemClock.elapsedRealtime())
                        scheduleExpiry()
                        return@launch
                    }
                }
                Log.i("OpenRidePresence","confirmation_exhausted")
            } catch(error: Exception) {
                if(error is CancellationException) throw error
                Log.w("OpenRidePresence","confirmation_failed type=${error.javaClass.simpleName}")
                if(address == key) repo.monitor.value=repo.monitor.value.copy(error="主动扫描暂未完成，将重新尝试")
            } finally {
                wake?.let { runCatching { if(it.isHeld) it.release() } }
                if(activeCallback === cb) { activeCallback=null; activeRound=null }
                if(started) cb?.let { runCatching { scan?.stopScan(it) } }
                if(activeScanJob === owner) activeScanJob=null
            }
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
        if(connectionPreparation?.isActive == true && address.isNotEmpty()) vehicleControl.cancelBackgroundRead(address)
        connectionPreparation?.cancel(); connectionPreparation=null
        lastBlockedReason=null
        connectedSampling?.cancel(); connectedSampling=null
        activeScanJob?.cancel(); activeScanJob=null
        activeCallback?.let { runCatching { scanner?.stopScan(it) } }; activeCallback=null; activeRound=null
        activeConfirmed=false
        val cb = callback; callback = null
        cb?.let { runCatching { scanner?.stopScan(it) } }
        scanner = null; engine = null; address = ""
        expiry?.cancel(); expiry = null; lastSample = -1; lastEngineTime = -1; sampleGate.reset(); calibration.clear(); calibrationSession = null
        if (repo.calibrationStarted.value != null) repo.cancelCalibration()
        repo.monitor.value = MonitorSnapshot()
    }
    override fun onDestroy() {
        Log.i("OpenRidePresence","service_destroyed")
        resetRetry(); stopScan(); if (registered) runCatching { unregisterReceiver(receiver) }
        scope.cancel(); super.onDestroy()
    }
}
