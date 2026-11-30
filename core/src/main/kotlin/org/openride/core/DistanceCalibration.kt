package org.openride.core

import java.util.ArrayDeque
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/** One-point RSSI calibration using an assumed indoor path-loss exponent of 2. */
data class DistanceCalibration(val referenceRssi: Int, val referenceHalfMeters: Int = 2) {
    init { require(referenceRssi in -110..-20 && referenceHalfMeters in 1..10) }
    fun threshold(halfMeters: Int): Int {
        require(halfMeters in 1..10)
        return (referenceRssi - 20 * log10(halfMeters.toDouble() / referenceHalfMeters)).roundToInt().coerceIn(-85,-45)
    }
    fun estimateMeters(rssi: Int): Double = referenceHalfMeters / 2.0 * 10.0.pow((referenceRssi-rssi)/20.0)
}

/** A bounded collection of time-separated measurements; transient or stale signals cannot calibrate. */
class CalibrationSamples {
    private data class Sample(val rssi: Int, val at: Long)
    private val samples = ArrayDeque<Sample>()
    fun clear() = samples.clear()
    fun add(rssi: Int, at: Long) {
        if (rssi !in -110..-20 || at < 0 || samples.lastOrNull()?.let { at-it.at < 500 } == true) return
        while (samples.isNotEmpty() && at-samples.first().at > 30000) samples.removeFirst()
        if (samples.size == 20) samples.removeFirst()
        samples.addLast(Sample(rssi,at))
    }
    fun median(now: Long): Int? {
        val recent = samples.filter { now-it.at in 0..30000 }
        if (recent.size < 5 || recent.last().at-recent.first().at < 2000 || now-recent.last().at > 6000) return null
        val sorted = recent.map { it.rssi }.sorted()
        if (sorted[sorted.size*3/4]-sorted[sorted.size/4] > 10) return null
        return sorted[sorted.size/2]
    }
}
