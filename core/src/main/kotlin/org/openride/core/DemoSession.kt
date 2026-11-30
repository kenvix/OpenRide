package org.openride.core

/** A deterministic, isolated simulation used by UI previews and application tests. */
class DemoSession(config: ProximityConfig, cooldownMs: Long = 60000) {
    private val engine = ProximityEngine(config)
    private val driver = DemoVehicle()
    private val controller = AutoUnlockController(driver, cooldownMs)
    var autoUnlock: Boolean
        get() = controller.enabled
        set(value) { controller.enabled = value }
    val locked get() = driver.locked
    val state get() = engine.state
    val signal get() = engine.signal
    fun sample(rssi: Int, now: Long) = controller.onEvent(engine.sample(rssi, now), now)
    fun tick(now: Long) = controller.onEvent(engine.tick(now), now)
    fun reconfigure(config: ProximityConfig, cooldownMs: Long) { engine.reconfigure(config); controller.reconfigureCooldown(cooldownMs) }
    fun lock() { driver.lock(); engine.requireDeparture(); controller.suppressCurrentApproach() }
    fun unlock(): VehicleDriver.Result {
        engine.requireDeparture(); controller.suppressCurrentApproach()
        return driver.unlock()
    }
}
