package org.openride.app

import android.annotation.SuppressLint
import android.content.Context
import android.os.PowerManager

@SuppressLint("WakelockTimeout")
internal fun Context.acquireVehicleWakeLock(phase: String, timeoutMs: Long): PowerManager.WakeLock? = runCatching {
    getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"OpenRide:$phase").apply {
        setReferenceCounted(false)
        acquire(timeoutMs.coerceIn(1000L,660000L))
    }
}.getOrNull()
