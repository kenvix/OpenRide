package org.openride.app

import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import org.openride.core.*
import java.io.IOException
import java.util.UUID

private val Context.rideData by preferencesDataStore("openride")

enum class ThemeMode { SYSTEM, LIGHT, DARK }
data class RideSettings(
    val selected: String = "",
    val monitoring: Boolean = false,
    val automaticUnlock: Boolean = false,
    val enterRssi: Int = -62,
    val calibrationRssi: Int? = null,
    val distanceHalfMeters: Int = 4,
    val dwellSeconds: Int = 2,
    val cooldownSeconds: Int = 60,
    val theme: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
) {
    fun calibration() = calibrationRssi?.let { DistanceCalibration(it) }
    fun proximity(background: Boolean = false) = ProximityConfig(enterRssi = calibration()?.threshold(distanceHalfMeters) ?: enterRssi, dwellMs = dwellSeconds * 1000L, maxSampleGapMs = if (background) 6000 else 2500)
}
data class AssociatedVehicle(val address: String, val name: String, val id: Int? = null)
data class MonitorSnapshot(
    val running: Boolean = false,
    val signal: Int? = null,
    val proximity: ProximityState = ProximityState.WAITING,
    val error: String? = null,
    val calibrationRssi: Int? = null,
    val sampleTime: Long = -1,
)
data class DemoSnapshot(
    val active: Boolean = false,
    val locked: Boolean = true,
    val automatic: Boolean = false,
    val inputRssi: Int = -90,
    val signal: Int? = null,
    val proximity: ProximityState = ProximityState.WAITING,
)
data class RideEvent(val id: String, val time: Long, val title: String, val detail: String, val demo: Boolean)

class RideApplication : Application() {
    val repository by lazy { RideRepository(this) }
    internal val registration by lazy { PresenceRegistration(this) }
    internal val control by lazy { RealVehicleControl(this) }
    internal val cloudAccounts by lazy {
        val keys=VehicleKeyStore(this)
        val known: (String) -> VehicleProtocol? = { address -> runCatching { keys.read(address)?.protocol }.getOrNull() }
        CloudAccountController(this,mapOf(VehicleBrand.AIMA to AimaCloudClient(existingProtocol=known),
            VehicleBrand.YADEA to YadeaCloudClient(CloudDeviceIdentity.get(this),existingProtocol=known)),control::saveCloudKey)
    }
}
internal val Context.rideRepository get() = (applicationContext as RideApplication).repository

class RideRepository(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private object Keys {
        val selected = stringPreferencesKey("selected")
        val monitoring = booleanPreferencesKey("monitoring")
        val automatic = booleanPreferencesKey("automatic_unlock")
        val enter = intPreferencesKey("enter")
        val dwell = intPreferencesKey("dwell")
        val cooldown = intPreferencesKey("cooldown")
        val theme = stringPreferencesKey("theme")
        val dynamic = booleanPreferencesKey("dynamic")
        val events = stringPreferencesKey("events")
        fun enterFor(address: String) = intPreferencesKey("enter_$address")
        fun calibrationFor(address: String) = intPreferencesKey("calibration_$address")
        fun distanceFor(address: String) = intPreferencesKey("distance_$address")
    }
    private val data = context.rideData.data.catch { if (it is IOException) emit(emptyPreferences()) else throw it }
    private fun read(p: Preferences): RideSettings {
        val selected = (p[Keys.selected] ?: "").uppercase()
        return RideSettings(
        selected = selected,
        monitoring = p[Keys.monitoring] ?: false,
        automaticUnlock = p[Keys.automatic] ?: false,
        enterRssi = (p[Keys.enterFor(selected)] ?: p[Keys.enter] ?: -62).coerceIn(-85, -45),
        calibrationRssi = p[Keys.calibrationFor(selected)]?.takeIf { it in -110..-20 },
        distanceHalfMeters = (p[Keys.distanceFor(selected)] ?: 4).coerceIn(1,10),
        dwellSeconds = (p[Keys.dwell] ?: 2).coerceIn(1, 5),
        cooldownSeconds = (p[Keys.cooldown] ?: 60).coerceIn(15, 120),
        theme = runCatching { ThemeMode.valueOf(p[Keys.theme] ?: "SYSTEM") }.getOrDefault(ThemeMode.SYSTEM),
        dynamicColor = p[Keys.dynamic] ?: true,
    )
    }
    val settings = data.map(::read).distinctUntilChanged().stateIn(scope, SharingStarted.Eagerly, RideSettings())
    suspend fun freshSettings(): RideSettings = read(context.rideData.data.first())
    val ready = MutableStateFlow(false)
    val vehicles = MutableStateFlow<List<AssociatedVehicle>>(emptyList())
    val monitor = MutableStateFlow(MonitorSnapshot())
    val registrationError = MutableStateFlow<String?>(null)
    val calibrationStarted = MutableStateFlow<Long?>(null)
    val message = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val history = data.map { it[Keys.events] }.distinctUntilChanged().map(::decode).stateIn(scope, SharingStarted.WhileSubscribed(5000), emptyList())
    val demo = MutableStateFlow(DemoSnapshot())
    private var demoJob: Job? = null
    private var demoSession: DemoSession? = null
    init {
        scope.launch { data.first(); ready.value = true }
        scope.launch { settings.collect { s -> demoSession?.reconfigure(s.proximity(),s.cooldownSeconds * 1000L) } }
    }
    suspend fun change(transform: (RideSettings) -> RideSettings) {
        context.rideData.edit { p ->
            val previous = read(p)
            val s = transform(previous)
            p[Keys.selected] = s.selected; p[Keys.monitoring] = s.monitoring
            p[Keys.automatic] = s.automaticUnlock
            if (previous.selected == s.selected) {
                p[Keys.enterFor(s.selected)] = s.enterRssi
                p[Keys.distanceFor(s.selected)] = s.distanceHalfMeters
                val key = Keys.calibrationFor(s.selected)
                if (s.calibrationRssi != null) p[key] = s.calibrationRssi else p.remove(key)
            }
            p[Keys.dwell] = s.dwellSeconds; p[Keys.cooldown] = s.cooldownSeconds
            p[Keys.theme] = s.theme.name; p[Keys.dynamic] = s.dynamicColor
        }
    }
    fun update(transform: (RideSettings) -> RideSettings) { scope.launch { runCatching { change(transform) }.onFailure { message.emit("无法保存设置") } } }
    fun notify(text: String) { message.tryEmit(text) }
    fun startCalibration() {
        if (settings.value.selected.isEmpty() || !monitor.value.running) { notify("请开启车辆监测并走近车辆"); return }
        calibrationStarted.value = SystemClock.elapsedRealtime()
        monitor.value = monitor.value.copy(calibrationRssi=null)
    }
    fun cancelCalibration() {
        calibrationStarted.value = null
        monitor.value = monitor.value.copy(calibrationRssi=null)
    }
    fun finishCalibration() {
        val start = calibrationStarted.value ?: return
        val current = monitor.value
        val rssi = current.calibrationRssi ?: return
        val now = SystemClock.elapsedRealtime()
        if (now-current.sampleTime !in 0L..6000L || current.sampleTime < start) { notify("请等待稳定的新测量结果"); return }
        val selected = settings.value.selected
        scope.launch {
            try {
                var saved = false
                change { if (it.selected == selected && it.monitoring) { saved = true; it.copy(calibrationRssi=rssi) } else it }
                cancelCalibration()
                notify(if (saved) "距离校准已保存" else "车辆已切换，请重新校准")
            } catch (_: Exception) { notify("无法保存距离校准") }
        }
    }
    suspend fun forgetCalibration(address: String) {
        context.rideData.edit { p -> p.remove(Keys.calibrationFor(address)); p.remove(Keys.distanceFor(address)); p.remove(Keys.enterFor(address)) }
    }
    private fun decode(raw: String?): List<RideEvent> = runCatching {
        val array = JSONArray(raw ?: "[]")
        (0 until array.length()).map { i -> array.getJSONObject(i).let { RideEvent(it.getString("id"), it.getLong("time"), it.getString("title"), it.getString("detail"), it.getBoolean("demo")) } }
    }.getOrDefault(emptyList())
    fun record(title: String, detail: String, demo: Boolean = false) {
        scope.launch {
            runCatching {
                val event = RideEvent(UUID.randomUUID().toString(), System.currentTimeMillis(), title, detail, demo)
                context.rideData.edit { p ->
                    val array = JSONArray()
                    (listOf(event) + decode(p[Keys.events])).take(100).forEach { e ->
                        array.put(JSONObject().put("id",e.id).put("time",e.time).put("title",e.title).put("detail",e.detail).put("demo",e.demo))
                    }
                    p[Keys.events] = array.toString()
                }
            }.onFailure { notify("无法保存活动记录") }
        }
    }
    fun clearHistory() { scope.launch { runCatching { context.rideData.edit { it.remove(Keys.events) } }.onFailure { notify("无法清除活动记录") } } }
    fun startDemo() {
        demoJob?.cancel()
        val s = settings.value
        val session = DemoSession(s.proximity(), s.cooldownSeconds * 1000L)
        demoSession = session
        demo.value = DemoSnapshot(active = true)
        demoJob = scope.launch {
            while (isActive) {
                val result = session.sample(demo.value.inputRssi, SystemClock.elapsedRealtime())
                if (result == AutoUnlockController.Outcome.CONFIRMED) record("感应解锁成功", "模拟车辆已确认解锁", true)
                syncDemo()
                delay(400)
            }
        }
    }
    fun endDemo() { demoJob?.cancel(); demoJob = null; demoSession = null; demo.value = DemoSnapshot() }
    fun demoSignal(rssi: Int) { if (demo.value.active) demo.value = demo.value.copy(inputRssi = rssi.coerceIn(-100, -35)) }
    fun demoAuto(enabled: Boolean) {
        val session = demoSession ?: return
        session.autoUnlock = enabled
        demo.value = demo.value.copy(automatic = enabled)
    }
    fun demoToggleLock() {
        val session = demoSession ?: return
        if (session.locked) { session.unlock(); record("手动解锁", "模拟车辆已确认解锁", true) }
        else { session.lock(); record("手动锁车", "模拟车辆已锁定", true) }
        syncDemo()
    }
    private fun syncDemo() {
        val session = demoSession ?: return
        demo.value = demo.value.copy(locked = session.locked, proximity = session.state, signal = session.signal)
    }
}
