package org.openride.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal val Context.presenceRegistration get() = (applicationContext as RideApplication).registration

/** Register once per process and let Android retain the observation and wake the app. */
internal class PresenceRegistration(private val context: Context) {
    private val mutex = Mutex()
    private var registeredAddress: String? = null
    suspend fun synchronize() = mutex.withLock {
        val repo = context.rideRepository
        try {
            val settings = repo.freshSettings()
            val vehicles = BluetoothVehicles(context)
            val all = vehicles.list()
            val selected = all.firstOrNull { it.address == settings.selected }
            val desired = selected?.takeIf { settings.monitoring }
            if (registeredAddress == desired?.address && registeredAddress != null && context.bluetoothPermissionsGranted()) return@withLock
            // Clean up observations left by a process termination during vehicle selection.
            all.filter { it.address != desired?.address }.forEach { runCatching { vehicles.observe(it,false) } }
            if (desired == null) {
                registeredAddress = null
                repo.registrationError.value = if (settings.monitoring) "车辆关联已失效，请重新选择车辆" else null
                return@withLock
            }
            check(context.packageManager.hasSystemFeature(PackageManager.FEATURE_COMPANION_DEVICE_SETUP)) { "Companion devices unavailable" }
            check(context.bluetoothPermissionsGranted()) { "Bluetooth permissions unavailable" }
            vehicles.observe(desired,true)
            registeredAddress = desired.address
            repo.registrationError.value = null
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            registeredAddress = null
            repo.registrationError.value = if (!context.bluetoothPermissionsGranted()) "请授予附近设备权限" else "无法注册系统车辆监测，请重新开启监测"
        }
    }
}

/** User-unlocked boot and app update restore the requested setting without starting a service. */
class RestorePresenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val result = goAsync()
        val app = context.applicationContext
        CoroutineScope(Dispatchers.Main.immediate).launch {
            try { withTimeout(8000) { app.presenceRegistration.synchronize() } }
            catch (_: Exception) { }
            finally { result.finish() }
        }
    }
}
