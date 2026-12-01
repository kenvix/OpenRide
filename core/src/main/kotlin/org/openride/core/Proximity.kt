package org.openride.core

import kotlin.math.max

/** Signal strength estimates proximity, not a calibrated distance. All timestamps are monotonic. */
data class ProximityConfig(
    val enterRssi: Int = -62,
    val hysteresis: Int = 13,
    val dwellMs: Long = 1800,
    val lossMs: Long = 15000,
    val minSamples: Int = 3,
    val maxSampleGapMs: Long = 2500,
) {
    val exitRssi: Int get() = enterRssi - hysteresis
    init {
        require(enterRssi in -100..-40)
        require(hysteresis in 6..25 && exitRssi >= -120)
        require(dwellMs in 0..10000 && lossMs > dwellMs && minSamples >= 1)
        require(maxSampleGapMs in 500 until lossMs)
    }
}

enum class ProximityEvent { NONE, NEAR, AWAY, LOST }
enum class ProximityState { WAITING, APPROACHING, NEAR, LEAVING }

/** Hysteresis, a minimum sampling interval and continuous dwell suppress transient peaks. */
class ProximityEngine(initialConfig: ProximityConfig = ProximityConfig()) {
    private var config = initialConfig
    private var departureRequired = false
    fun reconfigure(value: ProximityConfig) {
        if (config == value) return
        config = value; clearCandidate(); filtered = null
    }
    fun requireDeparture() { departureRequired = true; clearCandidate() }
    private var near = false
    private var lastSample = -1L
    private var lastClock = -1L
    private var candidateStart = -1L
    private var candidateLast = -1L
    private var count = 0
    private var filtered: Double? = null
    val signal: Int? get() = filtered?.toInt()
    val state: ProximityState get() = when {
        filtered == null -> ProximityState.WAITING
        near && candidateStart >= 0 -> ProximityState.LEAVING
        near -> ProximityState.NEAR
        candidateStart >= 0 && departureRequired -> ProximityState.LEAVING
        candidateStart >= 0 -> ProximityState.APPROACHING
        else -> ProximityState.WAITING
    }
    private fun clock(now: Long) { require(now >= 0 && now >= lastClock); lastClock = now }
    private fun clearCandidate() { candidateStart = -1; candidateLast = -1; count = 0 }
    private fun expire(now: Long): ProximityEvent {
        if (lastSample >= 0 && now - lastSample >= config.lossMs) {
            lastSample = -1; filtered = null; clearCandidate()
            return ProximityEvent.LOST
        }
        return ProximityEvent.NONE
    }
    fun tick(now: Long): ProximityEvent { clock(now); return expire(now) }
    fun confirmNear(rssi: Int, now: Long): ProximityEvent {
        require(rssi in -127..-1)
        clock(now)
        val wasNear=near
        lastSample=now; filtered=rssi.toDouble()
        near=true; departureRequired=true; clearCandidate()
        return if(wasNear) ProximityEvent.NONE else ProximityEvent.NEAR
    }
    fun sample(rssi: Int, now: Long): ProximityEvent {
        clock(now)
        val expiration = expire(now)
        if (rssi !in -127..-1) return expiration
        if (lastSample >= 0 && now - lastSample > max(config.maxSampleGapMs, config.dwellMs)) {
            clearCandidate(); filtered = null
        }
        // Coalesce bursts; a burst must not make the filter or dwell converge prematurely.
        if (lastSample >= 0 && now - lastSample < 250) return expiration
        lastSample = now
        filtered = filtered?.let { it * 0.60 + rssi * 0.40 } ?: rssi.toDouble()
        val level = filtered!!
        val leaving = near || departureRequired
        val qualifies = if (leaving) level <= config.exitRssi else level >= config.enterRssi
        if (!qualifies) {
            if (departureRequired && !near && level >= config.enterRssi) near = true
            clearCandidate(); return expiration
        }
        if (candidateStart < 0) { candidateStart = now; candidateLast = now; count = 1 }
        else if (now - candidateLast >= 250) { count++; candidateLast = now }
        if (count >= config.minSamples && now - candidateStart >= config.dwellMs) {
            near = !leaving; clearCandidate()
            departureRequired = near
            return if (near) ProximityEvent.NEAR else ProximityEvent.AWAY
        }
        return expiration
    }
}
