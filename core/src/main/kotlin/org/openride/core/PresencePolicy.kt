package org.openride.core

/** Independent Bluetooth advertising and connection presence on API 36 and newer. */
class PresencePolicy {
    enum class Source { LEGACY, BLE, CONNECTION }
    private val present = mutableMapOf<String, MutableSet<Source>>()
    fun update(key: String, source: Source, available: Boolean) {
        if (available) present.getOrPut(key) { mutableSetOf() }.add(source)
        else present[key]?.let { it.remove(source); if (it.isEmpty()) present.remove(key) }
    }
    fun contains(key: String) = present[key]?.isNotEmpty() == true
    fun clear() = present.clear()
    fun shouldScan(key: String, enabled: Boolean, bluetoothEnabled: Boolean, permissions: Boolean): Boolean =
        key.isNotEmpty() && enabled && bluetoothEnabled && permissions && contains(key)
}

/** Suppress packet bursts and stale deliveries without a periodic sampling timer. */
class ScanSampleGate(private val minimumIntervalMs: Long = 500, private val maxAgeMs: Long = 3000) {
    private var last = -1L
    init { require(minimumIntervalMs > 0 && maxAgeMs > 0) }
    fun reset() { last = -1L }
    fun accept(rssi: Int, capturedAt: Long, now: Long): Boolean {
        if (rssi !in -127..-1 || capturedAt < 0 || capturedAt > now || now-capturedAt > maxAgeMs) return false
        if (last >= 0 && capturedAt-last < minimumIntervalMs) return false
        last = capturedAt
        return true
    }
}

/** Bounded retries for transient platform scan failures; no recurring retry when unavailable. */
class ScanRetryPolicy {
    private var attempt = 0
    fun nextDelay(): Long? = when (attempt++) {
        0 -> 30000L
        1 -> 60000L
        2 -> 120000L
        else -> null
    }
    fun reset() { attempt = 0 }
}
