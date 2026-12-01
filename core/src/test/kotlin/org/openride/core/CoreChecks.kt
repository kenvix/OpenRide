package org.openride.core

private val config = ProximityConfig(dwellMs = 1000, lossMs = 5000)
private fun assertEquals(expected: Any?, actual: Any?) { check(expected == actual) { "Expected $expected, got $actual" } }
private fun approach(e: ProximityEngine, start: Long = 0): ProximityEvent {
    var event = ProximityEvent.NONE
    for (i in 0..2) event = e.sample(-48, start + i * 500)
    return event
}
private fun depart(e: ProximityEngine, start: Long): List<ProximityEvent> = (0..10).map { e.sample(-95, start + it * 500) }
fun main() {
    val tests = linkedMapOf<String, () -> Unit>(
        "configuration bounds" to { check(runCatching { ProximityConfig(enterRssi = 0) }.isFailure) },
        "minimum manual sensitivity threshold is accepted" to { assertEquals(-100, ProximityConfig(enterRssi = -100).enterRssi); check(runCatching { ProximityConfig(enterRssi = -101) }.isFailure) },
        "default exit threshold" to { assertEquals(-75, ProximityConfig().exitRssi) },
        "continuous approach" to { assertEquals(ProximityEvent.NEAR, approach(ProximityEngine(config))) },
        "single strong sample" to { val e = ProximityEngine(config); assertEquals(ProximityEvent.NONE, e.sample(-45, 0)); assertEquals(ProximityEvent.NONE, e.tick(1500)) },
        "burst suppression" to { val e = ProximityEngine(config); repeat(100) { e.sample(-45, it.toLong()) }; assertEquals(ProximityEvent.NONE, e.sample(-45, 1100)) },
        "sampling gap resets dwell" to { val e = ProximityEngine(config); e.sample(-45, 0); e.sample(-45, 500); assertEquals(ProximityEvent.NONE, e.sample(-45, 4000)) },
        "weak signal never triggers" to { val e = ProximityEngine(config); repeat(30) { assertEquals(ProximityEvent.NONE, e.sample(-90, it*500L)) } },
        "invalid RSSI ignored" to { val e = ProximityEngine(config); repeat(5) { assertEquals(ProximityEvent.NONE, e.sample(127, it*500L)) }; assertEquals(null, e.signal) },
        "hysteresis holds near" to { val e = ProximityEngine(config); approach(e); repeat(15) { assertEquals(ProximityEvent.NONE, e.sample(-68, 1500 + it*500L)) }; assertEquals(ProximityState.NEAR,e.state) },
        "sustained departure" to { val e = ProximityEngine(config); approach(e); assertEquals(1, depart(e, 1500).count { it == ProximityEvent.AWAY }) },
        "signal loss distinct from departure" to { val e = ProximityEngine(config); approach(e); assertEquals(ProximityEvent.LOST, e.tick(6000)); assertEquals(null,e.signal) },
        "restored attempted state requires departure after signal loss" to {
            val e = ProximityEngine(config)
            e.requireDeparture()
            val beforeLoss = (0..2).map { e.sample(-48, it * 500L) }
            check(beforeLoss.none { it == ProximityEvent.NEAR })
            assertEquals(ProximityEvent.LOST, e.tick(6000))
            val afterReacquire = (0..2).map { e.sample(-48, 6500 + it * 500L) }
            check(afterReacquire.none { it == ProximityEvent.NEAR })

            var now = 8000L
            var departure = ProximityEvent.NONE
            val weakEvents = mutableListOf<ProximityEvent>()
            while (departure != ProximityEvent.AWAY && now <= 12000) {
                departure = e.sample(-95, now)
                weakEvents += departure
                now += 500
            }
            assertEquals(ProximityEvent.AWAY, departure)
            check(weakEvents.none { it == ProximityEvent.NEAR })
            val returnedNear = (0..12).map { e.sample(-48, now + it * 500L) }
            assertEquals(1, returnedNear.count { it == ProximityEvent.NEAR })
        },
        "restored attempted state departs from weak signal before later approach" to {
            val e = ProximityEngine(config)
            e.requireDeparture()
            var now = 0L
            var departure = ProximityEvent.NONE
            val weakEvents = mutableListOf<ProximityEvent>()
            while (departure != ProximityEvent.AWAY && now <= 5000) {
                departure = e.sample(-95, now)
                weakEvents += departure
                now += 500
            }
            assertEquals(ProximityEvent.AWAY, departure)
            check(weakEvents.dropLast(1).none { it == ProximityEvent.NEAR })
            val returnedNear = (0..8).map { e.sample(-48, now + it * 500L) }
            assertEquals(1, returnedNear.count { it == ProximityEvent.NEAR })
        },
        "clock must be monotonic" to { val e = ProximityEngine(config); e.tick(100); check(runCatching { e.tick(99) }.isFailure) },
        "disabled by default" to { val d = DemoVehicle(); val c = AutoUnlockController(d); assertEquals(AutoUnlockController.Outcome.IGNORED, c.onEvent(ProximityEvent.NEAR,0)); check(d.locked) },
        "unavailable driver" to { val c = AutoUnlockController(UnavailableVehicle); c.enabled = true; assertEquals(AutoUnlockController.Outcome.UNAVAILABLE, c.onEvent(ProximityEvent.NEAR,0)) },
        "authorization required" to { val d = object: VehicleDriver { override val supportsUnlock = true; override val isAuthorized = false; override val isLocked = true; override fun unlock(): VehicleDriver.Result = error("must not write") }; val c=AutoUnlockController(d); c.enabled=true; assertEquals(AutoUnlockController.Outcome.NOT_AUTHORIZED,c.onEvent(ProximityEvent.NEAR,0)) },
        "confirmed unlock once" to { val d=DemoVehicle(); val c=AutoUnlockController(d); c.enabled=true; assertEquals(AutoUnlockController.Outcome.CONFIRMED,c.onEvent(ProximityEvent.NEAR,0)); c.onEvent(ProximityEvent.NEAR,1000); assertEquals(1,d.unlockCount) },
        "loss does not rearm" to { val d=DemoVehicle(); val c=AutoUnlockController(d,0); c.enabled=true; c.onEvent(ProximityEvent.NEAR,0); d.lock(); c.onEvent(ProximityEvent.LOST,1000); c.onEvent(ProximityEvent.NEAR,2000); assertEquals(1,d.unlockCount) },
        "departure rearms after cooldown" to { val d=DemoVehicle(); val c=AutoUnlockController(d,1000); c.enabled=true; c.onEvent(ProximityEvent.NEAR,0); d.lock(); c.onEvent(ProximityEvent.AWAY,100); assertEquals(AutoUnlockController.Outcome.COOLDOWN,c.onEvent(ProximityEvent.NEAR,200)); c.onEvent(ProximityEvent.AWAY,900); assertEquals(AutoUnlockController.Outcome.CONFIRMED,c.onEvent(ProximityEvent.NEAR,1000)); assertEquals(2,d.unlockCount) },
        "failure does not report success" to { val d=object: VehicleDriver { override val supportsUnlock=true; override val isAuthorized=true; override val isLocked=true; override fun unlock()=VehicleDriver.Result.FAILED }; val c=AutoUnlockController(d); c.enabled=true; assertEquals(AutoUnlockController.Outcome.FAILED,c.onEvent(ProximityEvent.NEAR,0)) },
        "driver exception fails safely" to { val d=object: VehicleDriver { override val supportsUnlock=true; override val isAuthorized=true; override val isLocked=true; override fun unlock():VehicleDriver.Result=error("transport") }; val c=AutoUnlockController(d); c.enabled=true; assertEquals(AutoUnlockController.Outcome.FAILED,c.onEvent(ProximityEvent.NEAR,0)) },
        "already unlocked vehicle receives no redundant command" to { val d=DemoVehicle(); d.unlock(); val c=AutoUnlockController(d,0); c.enabled=true; assertEquals(AutoUnlockController.Outcome.IGNORED,c.onEvent(ProximityEvent.NEAR,0)); assertEquals(1,d.unlockCount) },
        "unknown lock state prevents command" to { val d=object: VehicleDriver { override val supportsUnlock=true; override val isAuthorized=true; override val isLocked: Boolean?=null; override fun unlock(): VehicleDriver.Result=error("must not write") }; val c=AutoUnlockController(d,0); c.enabled=true; assertEquals(AutoUnlockController.Outcome.IGNORED,c.onEvent(ProximityEvent.NEAR,0)) },
        "manual lock suppresses same approach" to { val s=DemoSession(config,0); s.autoUnlock=true; s.lock(); repeat(3){s.sample(-48,it*500L)}; check(s.locked) },
        "demo end to end" to { val s=DemoSession(config,0); s.autoUnlock=true; assertEquals(AutoUnlockController.Outcome.IGNORED,s.sample(-48,0)); s.sample(-48,500); assertEquals(AutoUnlockController.Outcome.CONFIRMED,s.sample(-48,1000)); check(!s.locked); s.lock(); for(i in 0..10)s.sample(-95,1500+i*500L); for(i in 0..10)s.sample(-45,7500+i*500L); check(!s.locked) },
        "system presence only scans selected vehicle" to { val p=PresencePolicy(); p.update("A",PresencePolicy.Source.BLE,true); check(!p.shouldScan("B",true,true,true)); check(p.shouldScan("A",true,true,true)) },
        "leaving BLE range stops scanning" to { val p=PresencePolicy(); p.update("A",PresencePolicy.Source.BLE,true); p.update("A",PresencePolicy.Source.BLE,false); check(!p.shouldScan("A",true,true,true)) },
        "duplicate presence events are idempotent" to { val p=PresencePolicy(); repeat(5){p.update("A",PresencePolicy.Source.BLE,true)}; p.update("A",PresencePolicy.Source.BLE,false); check(!p.contains("A")) },
        "Bluetooth connection and BLE presence are independent" to { val p=PresencePolicy(); p.update("A",PresencePolicy.Source.BLE,true); p.update("A",PresencePolicy.Source.CONNECTION,true); p.update("A",PresencePolicy.Source.BLE,false); check(p.contains("A")); p.update("A",PresencePolicy.Source.CONNECTION,false); check(!p.contains("A")) },
        "disabled monitoring never scans" to { val p=PresencePolicy(); p.update("A",PresencePolicy.Source.LEGACY,true); check(!p.shouldScan("A",false,true,true)) },
        "Bluetooth off or permission revoked stops scanning" to { val p=PresencePolicy(); p.update("A",PresencePolicy.Source.LEGACY,true); check(!p.shouldScan("A",true,false,true)); check(!p.shouldScan("A",true,true,false)) },
        "Bluetooth restart waits for new presence" to { val p=PresencePolicy(); p.update("A",PresencePolicy.Source.BLE,true); p.clear(); check(!p.shouldScan("A",true,true,true)); p.update("A",PresencePolicy.Source.BLE,true); check(p.shouldScan("A",true,true,true)) },
        "packet bursts and stale results are rejected" to { val g=ScanSampleGate(); check(g.accept(-60,1000,1000)); repeat(499){check(!g.accept(-60,1001L+it,1500))}; check(g.accept(-60,1500,1600)); check(!g.accept(-60,2000,5001)); check(!g.accept(-60,100,2000)); check(!g.accept(127,6000,6000)); check(!g.accept(-60,6001,6000)); check(g.accept(-60,6000,6000)) },
        "new scan session resets sample gate" to { val g=ScanSampleGate(); check(g.accept(-60,1000,1000)); g.reset(); check(g.accept(-60,1001,1001)) },
        "low power scan accommodates intermittent delivery" to { val e=ProximityEngine(ProximityConfig(dwellMs=2000,maxSampleGapMs=6000)); assertEquals(ProximityEvent.NONE,e.sample(-48,0)); assertEquals(ProximityEvent.NONE,e.sample(-48,5000)); assertEquals(ProximityEvent.NEAR,e.sample(-48,10000)) },
        "one meter calibration and distance thresholds" to { val c=DistanceCalibration(-60); assertEquals(-60,c.threshold(2)); assertEquals(-54,c.threshold(1)); assertEquals(-66,c.threshold(4)); check(kotlin.math.abs(c.estimateMeters(-66)-2.0)<0.01) },
        "distance threshold limited to supported range" to { assertEquals(-85,DistanceCalibration(-105).threshold(10)); assertEquals(-45,DistanceCalibration(-30).threshold(1)) },
        "calibration waits for enough stable samples" to { val c=CalibrationSamples(); repeat(4){c.add(-61,it*500L)}; assertEquals(null,c.median(1500)); c.add(-59,2000); assertEquals(-61,c.median(2000)); assertEquals(null,c.median(8500)); c.clear(); assertEquals(null,c.median(2000)) },
        "calibration accepts sparse low power scan samples" to { val c=CalibrationSamples(); repeat(5){c.add(-61,it*5000L)}; assertEquals(-61,c.median(20000)) },
        "bounded retry uses exponential backoff" to { val p=ScanRetryPolicy(); assertEquals(30000L,p.nextDelay()); assertEquals(60000L,p.nextDelay()); assertEquals(120000L,p.nextDelay()); assertEquals(null,p.nextDelay()); p.reset(); assertEquals(30000L,p.nextDelay()) },
        "unstable calibration is rejected" to { val c=CalibrationSamples(); repeat(8){c.add(if(it%2==0)-40 else -90,it*500L)}; assertEquals(null,c.median(3500)) },
        "calibration ignores burst samples" to { val c=CalibrationSamples(); repeat(100){c.add(-60,it.toLong())}; assertEquals(null,c.median(200)) },
        "configuration changes take effect without resetting approach history" to { val e=ProximityEngine(config); approach(e); e.reconfigure(config.copy(enterRssi=-70)); repeat(6){assertEquals(ProximityEvent.NONE,e.sample(-48,1500+it*500L))}; assertEquals(ProximityState.NEAR,e.state) },
        "manual lock while far permits a later confirmed approach" to { val s=DemoSession(config,0); s.autoUnlock=true; s.lock(); repeat(5){s.sample(-95,it*500L)}; repeat(8){s.sample(-40,2500+it*500L)}; check(!s.locked) },
        "manual lock and signal loss do not unlock on reacquisition" to { val s=DemoSession(config,0); s.autoUnlock=true; repeat(3){s.sample(-48,it*500L)}; s.lock(); s.tick(7000); repeat(5){s.sample(-48,7500+it*500L)}; check(s.locked); repeat(8){s.sample(-95,10000+it*500L)}; repeat(8){s.sample(-40,14000+it*500L)}; check(!s.locked) },
        "live threshold update in demo" to { val s=DemoSession(config.copy(enterRssi=-45),0); s.autoUnlock=true; repeat(5){s.sample(-55,it*500L)}; check(s.locked); s.reconfigure(config.copy(enterRssi=-65),0); repeat(5){s.sample(-55,2500+it*500L)}; check(!s.locked) },
    )
    tests.forEach { (name,test) -> test(); println("PASS $name") }
    runProtocolChecks()
    runStandardProtocolChecks()
    runVehicleFeatureChecks()
    runAimaPeripheralSettingsChecks()
    runAimaAdvancedChecks()
    runAimaMatrixPatternChecks()
    runAimaAudioTransferChecks()
    runYadeaHankChecks()
    runYadeaTtpChecks()
    runYadeaScooterChecks()
    runYadeaClassicChecks()
    runYadeaSettingRuleChecks()
    println("${tests.size} checks passed")
}
