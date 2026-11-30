package org.openride.core

/** A driver must implement the manufacturer's authenticated session and acknowledgement. */
interface VehicleDriver {
    val supportsUnlock: Boolean
    val isAuthorized: Boolean
    /** Null until the current authenticated session confirms lock state. */
    val isLocked: Boolean?
    fun unlock(): Result
    enum class Result { CONFIRMED, SENT, UNAVAILABLE, NOT_AUTHORIZED, FAILED }
}

object UnavailableVehicle : VehicleDriver {
    override val supportsUnlock = false
    override val isAuthorized = false
    override val isLocked: Boolean? = null
    override fun unlock() = VehicleDriver.Result.UNAVAILABLE
}

class DemoVehicle : VehicleDriver {
    override val supportsUnlock = true
    override val isAuthorized = true
    var locked = true; private set
    override val isLocked: Boolean get() = locked
    var unlockCount = 0; private set
    override fun unlock(): VehicleDriver.Result {
        locked = false; unlockCount++
        return VehicleDriver.Result.CONFIRMED
    }
    fun lock() { locked = true }
}

/** A fresh automatic attempt requires an observed departure; loss of signal does not rearm. */
class AutoUnlockController(private val driver: VehicleDriver, cooldownMs: Long = 60000) {
    enum class Outcome { IGNORED, UNAVAILABLE, NOT_AUTHORIZED, COOLDOWN, CONFIRMED, SENT, FAILED }
    private var cooldownMs = cooldownMs
    init { require(cooldownMs >= 0) }
    fun reconfigureCooldown(value: Long) { require(value >= 0); cooldownMs = value }
    var enabled = false
    private var attempted = false
    private var lastAttempt: Long? = null
    private var clock = -1L
    fun onEvent(event: ProximityEvent, now: Long): Outcome {
        require(now >= 0 && now >= clock); clock = now
        if (event == ProximityEvent.AWAY) { attempted = false; return Outcome.IGNORED }
        if (event != ProximityEvent.NEAR || !enabled || attempted) return Outcome.IGNORED
        attempted = true
        return try {
            if (!driver.supportsUnlock) return Outcome.UNAVAILABLE
            if (!driver.isAuthorized) return Outcome.NOT_AUTHORIZED
            if (driver.isLocked != true) return Outcome.IGNORED
            if (lastAttempt?.let { now - it < cooldownMs } == true) return Outcome.COOLDOWN
            lastAttempt = now
            when (driver.unlock()) {
                VehicleDriver.Result.CONFIRMED -> Outcome.CONFIRMED
                VehicleDriver.Result.SENT -> Outcome.SENT
                VehicleDriver.Result.UNAVAILABLE -> Outcome.UNAVAILABLE
                VehicleDriver.Result.NOT_AUTHORIZED -> Outcome.NOT_AUTHORIZED
                VehicleDriver.Result.FAILED -> Outcome.FAILED
            }
        } catch (_: RuntimeException) { Outcome.FAILED }
    }
    fun suppressCurrentApproach() { attempted = true }
}
