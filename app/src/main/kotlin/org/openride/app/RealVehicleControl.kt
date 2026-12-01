package org.openride.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.openride.core.*
import java.util.concurrent.atomic.AtomicBoolean

data class ControlSnapshot(val address: String = "", val hasKey: Boolean = false, val busy: Boolean = false, val connected: Boolean = false,
    val locked: Boolean? = null, val powered: Boolean? = null, val error: String? = null,
    val protocol: AimaProtocol? = null, val features: Map<VehicleFeature,FeatureValue> = emptyMap(),
    val nfc: AimaNfcSettings? = null, val sound: AimaSoundSettings? = null,
    val learningNfc: Boolean = false, val nfcResult: NfcLearningResult? = null,
    val dvr: AimaDvrSettings? = null, val controllerLimits: AimaControllerLimits? = null,
    val uploadingAudio: Boolean = false, val audioProgress: Int = 0,
    val playerModes: Map<Int,AimaPeripheralSetting.Player> = emptyMap(),
    val uploadingPattern: Boolean = false, val patternProgress: Int = 0,
    val peripherals: Map<AimaPeripheralRead,AimaPeripheralStatus> = emptyMap(), val message: String? = null)
enum class VehicleAction { REFRESH, UNLOCK, LOCK, FIND, POWER_ON, POWER_OFF }
data class FeatureRequest(val feature: VehicleFeature? = null, val value: Int? = null, val advanced: AimaSettingAction? = null,
    val yadea: YadeaSettingAction? = null) {
    init { require(listOf(feature,advanced,yadea).count { it != null } == 1 && (feature != null || value == null)) }
}

internal class RealVehicleControl(private val context: Context,
    private val driverFactory: (VehicleCredentials,String,Boolean,(VehicleCredentials) -> Unit) -> AuthenticatedVehicleDriver =
        { credentials,address,enroll,onEstablished -> vehicleDriver(credentials,context.vehicleConnections.acquire(address,credentials.protocol),
            allowEnrollment=enroll,onKeyEstablished=onEstablished,vehicleAddress=address) }) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
        repo.notify("无法读取或保存车辆设置")
    })
    private val mutex = Mutex()
    @Volatile private var operationThread: Thread? = null
    @Volatile private var cancelled=false
    @Volatile private var operationAddress: String? = null
    @Volatile private var backgroundReading=false
    private val foregroundRequests=java.util.concurrent.atomic.AtomicLong()
    private val queuedOperations=java.util.concurrent.atomic.AtomicInteger()
    private fun launchOperation(action: suspend () -> Unit) {
        if(!queuedOperations.compareAndSet(0,1)) return
        cancelAutomaticRequest()
        preemptBackgroundRead()
        scope.launch {
            try { mutex.withLock { action() } }
            finally { queuedOperations.decrementAndGet() }
        }
    }
    private fun preemptBackgroundRead() { foregroundRequests.incrementAndGet(); if(backgroundReading) cancelOperation() }
    fun readWhenDetected(address: String): Deferred<Boolean> {
        val generation=foregroundRequests.get()
        return scope.async {
            if(queuedOperations.get() > 0 || !mutex.tryLock()) {
                Log.i("OpenRideControl","background_prepare_deferred reason=operation_busy")
                return@async false
            }
            try {
                currentCoroutineContext().ensureActive()
                if(queuedOperations.get() == 0 && repo.settings.value.monitoring && repo.settings.value.selected == address && keys.has(address))
                    execute(address,VehicleAction.REFRESH,false,backgroundRead=true,backgroundGeneration=generation)
                else Log.i("OpenRideControl","background_prepare_skipped reason=selection_or_key")
                context.vehicleConnections.generation(address) != null
            } finally { mutex.unlock() }
        }
    }
    fun cancelOperation(address: String? = null, userRequested: Boolean = true) {
        if(address != null && operationAddress != address) return
        if(userRequested && automaticOperating) automaticJob?.cancel()
        cancelled=true
        operationThread?.interrupt()
        GattVehicleTransport.cancelActive()
    }
    fun cancelBackgroundRead(address: String) {
        foregroundRequests.incrementAndGet()
        if(backgroundReading && operationAddress == address) cancelOperation(address,userRequested=false)
    }
    private val stopLearning = AtomicBoolean(false)
    @Volatile private var learningAddress: String? = null
    private val stopAudio=AtomicBoolean(false)
    @Volatile private var audioAddress: String? = null
    private val stopPattern=AtomicBoolean(false)
    @Volatile private var patternAddress: String? = null
    private val keys = VehicleKeyStore(context)
    private val repo get() = context.rideRepository
    val state = MutableStateFlow(ControlSnapshot())
    private data class Session(val address: String, val protocol: VehicleProtocol, val generation: Long, val driver: AuthenticatedVehicleDriver)
    private var session: Session? = null
    val operating get() = operationThread != null
    init {
        scope.launch { repo.settings.collect { settings ->
            context.vehicleConnections.retain(settings.selected.takeIf { settings.monitoring })
            mutex.withLock {
                if(session?.let { !settings.monitoring || it.address != settings.selected } == true) closeSession()
            }
        } }
        scope.launch { context.vehicleConnections.connected.collect { connected ->
            state.update { it.copy(connected=connected[it.address] == true) }
        } }
    }
    private fun closeSession() {
        val previous=session; session=null
        runCatching { previous?.driver?.close() }
    }
    fun requiresDeparture(address: String) = keys.attempted(address)
    fun selected(address: String) {
        if(learningAddress != null && learningAddress != address) stopLearning.set(true)
        if(audioAddress != null && audioAddress != address) stopAudio.set(true)
        if(patternAddress != null && patternAddress != address) stopPattern.set(true)
        if(state.value.address != address) state.value = ControlSnapshot(address=address,hasKey=keys.has(address),connected=context.vehicleConnections.connected.value[address] == true,protocol=runCatching { keys.read(address)?.protocol }.getOrNull())
    }
    fun importKey(address: String, json: String) { scope.launch {
        mutex.withLock {
            try {
                keys.import(address,json)
                if(session?.address == address) closeSession()
                context.vehicleConnections.invalidate(address)
                if(repo.settings.value.selected == address) state.value = ControlSnapshot(address=address,hasKey=true,protocol=keys.read(address)?.protocol)
                repo.notify("车辆钥匙已保存")
            } catch(_: Exception) { repo.notify("无法导入钥匙，请检查车辆地址、协议类型和钥匙内容") }
        }
    } }
    suspend fun exportKey(vehicle: AssociatedVehicle): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            check(repo.vehicles.value.any { it.address == vehicle.address }) { "车辆已移除" }
            keys.export(vehicle.address,vehicle.name)
        }
    }
    suspend fun saveCloudKey(address: String, credentials: VehicleCredentials) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val existing=runCatching { keys.read(address) }.getOrNull()
            val merged=if(credentials.k1 == null && credentials.k0 != null && existing?.protocol == credentials.protocol &&
                credentials.k0.equals(existing.k0,true) && existing.k1 != null) {
                VehicleCredentials(credentials.protocol,credentials.userId,credentials.bluetoothKey,credentials.k0,existing.k1,credentials.bindingType)
            } else credentials
            keys.save(address,merged)
            if(session?.address == address) closeSession()
            context.vehicleConnections.invalidate(address)
            if(repo.settings.value.selected == address) state.value=ControlSnapshot(address=address,hasKey=true,protocol=merged.protocol)
        }
    }
    suspend fun forget(address: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            keys.remove(address)
            if(session?.address == address) closeSession()
            context.vehicleConnections.invalidate(address)
            if(state.value.address == address) state.value = ControlSnapshot(address=address)
        }
    }
    fun action(action: VehicleAction) {
        preemptBackgroundRead()
        val address = repo.settings.value.selected
        launchOperation { execute(address,action,false) }
    }
    fun bindOffline(address: String, credentials: VehicleCredentials) {
        launchOperation { execute(address,VehicleAction.REFRESH,false,suppliedCredentials=credentials) }
    }
    suspend fun establishOwner(plan: CloudBindingPlan): VehicleCredentials? = withContext(Dispatchers.IO) {
        queuedOperations.incrementAndGet()
        cancelAutomaticRequest(); preemptBackgroundRead()
        try { mutex.withLock {
            closeSession()
            val supplied=plan.credentials
            val previous=runCatching { keys.read(plan.address) }.getOrNull()
            val credentials=if(supplied != null && previous?.protocol == supplied.protocol && supplied.k0 != null && previous.k1 != null &&
                supplied.k0.equals(previous.k0,true)) previous else supplied
            context.vehicleConnections.invalidate(plan.address)
            var established: VehicleCredentials? = null
            var driver: AuthenticatedVehicleDriver? = null
            val worker=Thread.currentThread()
            val wake=context.acquireVehicleWakeLock("binding",61000L)
            val timer=java.util.Timer(true)
            cancelled=false; operationThread=worker; operationAddress=plan.address
            state.update { it.copy(busy=true,error=null,message="正在配对${plan.name}") }
            timer.schedule(object : java.util.TimerTask() {
                override fun run() { if(operationThread === worker) cancelOperation(plan.address,userRequested=false) }
            },60000L)
            try {
                if(credentials == null) {
                    check(plan.data.optBoolean("verifyAdvertisement"))
                    state.update { it.copy(message="请在 20 秒内开启车辆电源，正在等待车辆验证广播") }
                    YadeaBindingVerification.await(context,plan.address)
                    check(!cancelled)
                    return@withLock null
                }
                driver=driverFactory(credentials,plan.address,true) { owner -> established=owner; keys.save(plan.address,owner) }
                if(driver is AimaStandardVehicleDriver) {
                    val advertisement=bindingAdvertisement(plan.address)
                    if(advertisement?.isEbike == true && advertisement.supplier == 3) plan.data.put("evcuType","30")
                    val iot=plan.data.optJSONObject("iotProp")
                    driver.prepareInitialOwner(iot?.cloudString("productKey"),iot?.cloudString("deviceName"),iot?.cloudString("deviceSecret"),
                        verifyPhysicalOwner=advertisement?.skipPhysicalVerification != true) { stage ->
                        state.update { it.copy(message=if(stage == 1) "请开启车辆电源并按住刹车，等待验证" else "正在完成车辆配对") }
                    }
                }
                driver.authenticate()
                check(!cancelled && driver.isAuthorized)
                val result=established ?: credentials
                keys.save(plan.address,result)
                result
            } catch(error: Exception) {
                if(error is CancellationException) throw error
                if(error is CloudFailure && !cancelled) throw error
                throw CloudFailure(if(cancelled) "车辆配对已取消或超时；已生成的钥匙会保留在本机，可稍后重试账号绑定"
                    else "车辆配对未完成，请确认车辆已上电、蓝牙协议正确，并完成刹车验证")
            } finally {
                timer.cancel(); operationThread=null; operationAddress=null
                Thread.interrupted()
                runCatching { driver?.close() }
                state.update { it.copy(busy=false,message=null) }
                wake?.let { runCatching { if(it.isHeld) it.release() } }
            }
        } } finally { queuedOperations.decrementAndGet() }
    }
    private fun bindingAdvertisement(address: String): AimaBindingAdvertisement? = try {
        scanBindingAdvertisement(context,address,3) { AimaBindingAdvertisement.parse(it) }
    } catch(error: Exception) {
        if(error is InterruptedException || error is CancellationException) throw error
        null
    }
    suspend fun powerOnFromShortcut(address: String, shouldCancel: () -> Boolean = { false }): String {
        cancelAutomaticRequest()
        queuedOperations.incrementAndGet()
        preemptBackgroundRead()
        try {
        while(!mutex.tryLock()) {
            if(shouldCancel()) return "操作已取消"
            delay(100)
        }
        return try {
            if(shouldCancel()) "操作已取消" else execute(address,VehicleAction.POWER_ON,false,shortcut=true)
        } finally { mutex.unlock() }
        } finally { queuedOperations.decrementAndGet() }
    }
    fun feature(request: FeatureRequest) {
        preemptBackgroundRead()
        val address = repo.settings.value.selected
        if(request.advanced == AimaSettingAction.StopNfc && learningAddress == address) {
            stopLearning.set(true)
            return
        }
        if(request.advanced == AimaSettingAction.StopAudio && audioAddress == address) { stopAudio.set(true); return }
        if(request.advanced == AimaSettingAction.StopPattern && patternAddress == address) { stopPattern.set(true); return }
        launchOperation { execute(address,VehicleAction.REFRESH,false,request) }
    }
    private val automaticScheduled=AtomicBoolean(false)
    @Volatile private var automaticJob: Job? = null
    @Volatile private var automaticOperating=false
    private fun cancelAutomaticRequest() {
        automaticJob?.cancel()
        if(automaticOperating) cancelOperation()
    }
    fun automaticModeChanged(address: String) {
        cancelAutomaticRequest()
        scope.launch { mutex.withLock { keys.resetAutomaticAttempt(address) } }
    }
    fun presenceEvent(address: String, event: ProximityEvent) {
        if(event == ProximityEvent.AWAY) {
            cancelAutomaticRequest()
            scope.launch { mutex.withLock { keys.setAttempted(address,false) } }
            return
        }
        if(event != ProximityEvent.NEAR || !automaticScheduled.compareAndSet(false,true)) return
        automaticJob=scope.launch {
            var wake: android.os.PowerManager.WakeLock? = null
            try {
                val settings=repo.settings.value
                val power=settings.automaticPowerOn
                if(settings.selected != address || !settings.monitoring || (!power && !settings.automaticUnlock)) return@launch
                fun waiting(text: String) {
                    if(state.value.address == address && !state.value.busy && state.value.message != text) {
                        Log.i("OpenRideControl","automatic_wait reason=$text")
                        state.value=state.value.copy(message=text)
                    }
                }
                if(!keys.has(address)) { waiting("感应操作未触发：尚未保存车辆钥匙"); return@launch }
                if(keys.attempted(address)) { waiting("本次接近已完成尝试，需确认远离后再靠近"); return@launch }
                val remaining=settings.cooldownSeconds*1000L-(System.currentTimeMillis()-keys.lastAttempt(address))
                if(remaining > 0) { waiting("感应操作冷却中，还需 ${(remaining+999)/1000} 秒"); return@launch }
                wake=context.acquireVehicleWakeLock("automatic",(settings.automaticRetries+1)*16000L+
                    settings.automaticRetries*settings.automaticRetrySeconds*1000L+20000L)
                preemptBackgroundRead()
                val action=if(power) VehicleAction.POWER_ON else VehicleAction.UNLOCK
                repeat(settings.automaticRetries+1) { attempt ->
                    if(attempt > 0) delay(settings.automaticRetrySeconds*1000L)
                    ensureActive()
                    val finished=mutex.withLock {
                        val current=repo.settings.value
                        val near=repo.monitor.value
                        if(current.selected != address || !current.monitoring || current.automaticPowerOn != power ||
                            (!power && !current.automaticUnlock) || near.proximity != ProximityState.NEAR || near.signal == null) return@launch
                        if(attempt == 0) {
                            if(keys.attempted(address)) return@launch
                            keys.setAttempted(address,true)
                            keys.recordAttempt(address)
                        }
                        Log.i("OpenRideControl","automatic_execute action=${action.name} attempt=${attempt+1}")
                        execute(address,action,true)
                        if(power) state.value.powered == true else state.value.locked == false
                    }
                    if(finished) return@launch
                }
            } finally {
                wake?.let { runCatching { if(it.isHeld) it.release() } }
                automaticScheduled.set(false)
            }
        }
    }
    private suspend fun execute(address: String, action: VehicleAction, automatic: Boolean, featureRequest: FeatureRequest? = null, shortcut: Boolean = false, backgroundRead: Boolean = false, backgroundGeneration: Long = 0,
        suppliedCredentials: VehicleCredentials? = null): String {
        if(address.isEmpty() || (!shortcut && repo.settings.value.selected != address)) return "车辆不可用"
        if(shortcut && repo.vehicles.value.none { it.address.equals(address,true) }) return "车辆已移除，请重新关联"
        if(state.value.busy) return "其他车辆操作正在进行"
        var outcome=if(suppliedCredentials != null) "车辆配对未完成" else "未能完成上电"
        val operationTimeout=if(suppliedCredentials != null) 60000L else if(featureRequest == null) 15000L else 90000L
        val wake=context.acquireVehicleWakeLock("control",operationTimeout+1000L)
        cancelled=false
        val worker=Thread.currentThread()
        operationThread=worker
        operationAddress=address
        automaticOperating=automatic
        backgroundReading=backgroundRead
        val timer=java.util.Timer(true)
        timer.schedule(object : java.util.TimerTask() {
            override fun run() { if(operationThread === worker) cancelOperation(address,userRequested=false) }
        },operationTimeout)
        if(!shortcut || repo.settings.value.selected == address)
            state.value = state.value.copy(address=address,hasKey=keys.has(address),busy=!backgroundRead && !automatic,error=null,message=null)
        var driver: AuthenticatedVehicleDriver? = null
        var authenticated=false
        var usedProtocol: VehicleProtocol? = null
        try {
            check(!backgroundRead || foregroundRequests.get() == backgroundGeneration) { "Background read superseded" }
            if(suppliedCredentials != null) { closeSession(); context.vehicleConnections.invalidate(address) }
            val credentials = suppliedCredentials ?: keys.read(address) ?: error("请先导入当前车辆的钥匙")
            var establishedCredentials: VehicleCredentials? = null
            usedProtocol=credentials.protocol
            val cached=session?.takeIf { it.address == address && it.protocol == credentials.protocol && it.driver.isAuthorized &&
                context.vehicleConnections.generation(address) == it.generation }
            if(cached == null) closeSession()
            driver=cached?.driver
            if(driver != null) {
                try { driver.queryState() }
                catch(error: Exception) {
                    if(cancelled || error is InterruptedException || error is CancellationException) throw error
                    closeSession(); driver=null
                }
            }
            if(driver == null) {
                driver = driverFactory(credentials,address,!automatic && !shortcut && !backgroundRead) { established ->
                    establishedCredentials=established
                    keys.save(address,established)
                }
                if(suppliedCredentials != null && driver is AimaStandardVehicleDriver) driver.prepareInitialOwner(
                    verifyPhysicalOwner=if(credentials.k1 == null) bindingAdvertisement(address)?.skipPhysicalVerification != true else true,onStage={ stage ->
                    state.update { it.copy(message=if(stage == 1) "请开启车辆电源并按住刹车，等待验证" else "正在完成车辆配对") }
                })
                driver.authenticate()
            }
            authenticated=true
            check(!cancelled) { "Operation cancelled" }
            val current = repo.freshSettings()
            check(if(shortcut) repo.vehicles.value.any { it.address.equals(address,true) } else current.selected == address) { "车辆不可用" }
            if(suppliedCredentials != null && establishedCredentials == null) keys.save(address,credentials)
            if(automatic) check(current.monitoring && (if(action == VehicleAction.POWER_ON) current.automaticPowerOn else current.automaticUnlock) && repo.monitor.value.proximity == ProximityState.NEAR) { "已取消感应操作" }
            var featureValue: FeatureValue? = null
            var advancedValue: AimaSettingResult? = null
            if(featureRequest?.yadea != null) {
                when(val currentDriver = driver) {
                    is YadeaTtpVehicleDriver -> currentDriver.setting(featureRequest.yadea)
                    is YadeaClassicVehicleDriver -> currentDriver.setting(featureRequest.yadea)
                    else -> error("当前协议不支持此设置")
                }
            } else if(featureRequest?.advanced != null) {
                val standard = driver as? AimaStandardVehicleDriver ?: error("当前协议不支持此设置")
                if(featureRequest.advanced is AimaSettingAction.LearnNfc) {
                    stopLearning.set(false)
                    learningAddress = address
                    if(state.value.address == address) state.value = state.value.copy(learningNfc=true,nfcResult=null)
                }
                if(featureRequest.advanced is AimaSettingAction.UploadSound) {
                    stopAudio.set(false)
                    audioAddress=address
                    if(state.value.address == address) state.value=state.value.copy(uploadingAudio=true,audioProgress=0)
                    advancedValue=standard.setting(featureRequest.advanced,stopAudio::get) { value ->
                        if(state.value.address == address) state.value=state.value.copy(audioProgress=value)
                    }
                } else if(featureRequest.advanced is AimaSettingAction.UploadPattern) {
                    stopPattern.set(false)
                    patternAddress=address
                    if(state.value.address == address) state.value=state.value.copy(uploadingPattern=true,patternProgress=0)
                    advancedValue=standard.setting(featureRequest.advanced,stopPattern::get) { value ->
                        if(state.value.address == address) state.value=state.value.copy(patternProgress=value)
                    }
                } else advancedValue = standard.setting(featureRequest.advanced,stopLearning::get)
            } else if(featureRequest != null) {
                val feature = requireNotNull(featureRequest.feature)
                val configurable = driver as? ConfigurableVehicleDriver ?: error("当前协议不支持车辆设置")
                check(feature.supports(credentials.protocol)) { "当前协议不支持此功能" }
                featureValue = if(featureRequest.value == null) configurable.readFeature(feature)
                    else configurable.setFeature(feature,featureRequest.value)
            }
            if(action == VehicleAction.LOCK || (!automatic && action in listOf(VehicleAction.POWER_ON,VehicleAction.POWER_OFF)))
                keys.setAttempted(address,repo.monitor.value.let { it.signal == null || it.proximity != ProximityState.WAITING })
            val alreadyPowered=action == VehicleAction.POWER_ON && driver.isPowered == true
            val result = when(action) {
                VehicleAction.REFRESH -> {
                    if(featureRequest == null && (driver.isLocked == null || driver.isPowered == null)) driver.queryState()
                    VehicleDriver.Result.CONFIRMED
                }
                VehicleAction.UNLOCK -> if(driver.isLocked == false) VehicleDriver.Result.CONFIRMED else driver.unlock()
                VehicleAction.LOCK -> driver.lock()
                VehicleAction.FIND -> driver.find()
                VehicleAction.POWER_ON -> if(driver.isPowered == true) VehicleDriver.Result.CONFIRMED else driver.power(true)
                VehicleAction.POWER_OFF -> driver.power(false)
            }
            check(result == VehicleDriver.Result.CONFIRMED || result == VehicleDriver.Result.SENT) { "车辆未确认操作结果" }
            val findOutcome=if(shortcut && action == VehicleAction.POWER_ON && current.shortcutFindWhenPowered &&
                (alreadyPowered || (driver as? AimaStandardVehicleDriver)?.powerOnAlreadyPowered == true)) {
                check(!cancelled) { "Operation cancelled" }
                try {
                    when(driver.find()) {
                        VehicleDriver.Result.CONFIRMED -> "车辆已上电，已鸣笛找车"
                        VehicleDriver.Result.SENT -> "车辆已上电，找车指令已发送"
                        else -> "车辆已上电，鸣笛找车失败"
                    }
                } catch(error: Exception) {
                    if(cancelled || error is InterruptedException || error is CancellationException) throw error
                    "车辆已上电，鸣笛找车失败"
                }
            } else null
            val pending=if(result == VehicleDriver.Result.SENT) "指令已发送，暂未确认车辆状态，可点击“读取状态”更新。" else null
            if(pending != null) Log.i("OpenRideControl","action=${action.name} result=SENT")
            if(repo.settings.value.selected == address) state.value = state.value.copy(address=address,hasKey=true,error=null,
                message=pending,
                locked=driver.isLocked,powered=driver.isPowered,protocol=credentials.protocol,
                features=if(featureRequest?.feature != null && featureValue != null) state.value.features + (featureRequest.feature to featureValue) else state.value.features,
                nfc=advancedValue?.nfc ?: state.value.nfc,sound=advancedValue?.sound ?: state.value.sound,
                dvr=advancedValue?.dvr ?: state.value.dvr,controllerLimits=advancedValue?.controllerLimits ?: state.value.controllerLimits,
                playerModes=advancedValue?.player?.let { state.value.playerModes+(it.mode to it) } ?: state.value.playerModes,
                peripherals=advancedValue?.peripheral?.let { state.value.peripherals+it } ?: state.value.peripherals,
                nfcResult=advancedValue?.learning ?: state.value.nfcResult)
            val title = if(findOutcome != null) findOutcome else if(pending != null) when(action) {
                VehicleAction.UNLOCK -> "解锁指令已发送，暂未确认车辆状态"
                VehicleAction.LOCK -> "锁车指令已发送，暂未确认车辆状态"
                VehicleAction.POWER_ON -> "上电指令已发送，暂未确认车辆状态"
                VehicleAction.POWER_OFF -> "下电指令已发送，暂未确认车辆状态"
                else -> "指令已发送，暂未确认车辆状态"
            } else if(featureRequest?.yadea != null) "已发送车辆设置指令"
                else if(featureRequest?.advanced != null) advancedSettingTitle(featureRequest.advanced,advancedValue)
                else if(featureRequest != null) "${requireNotNull(featureRequest.feature).title}：${if(featureRequest.value == null) "已读取" else if(credentials.protocol.brand == VehicleBrand.YADEA) "已发送指令" else "车辆已确认"}" else when(action) {
                VehicleAction.REFRESH -> if(suppliedCredentials != null) "车辆配对成功，钥匙已保存" else "车辆状态已更新"
                VehicleAction.UNLOCK -> if(automatic) "感应解锁成功" else "车辆已解锁"
                VehicleAction.LOCK -> "车辆已锁定"
                VehicleAction.FIND -> if(credentials.protocol.brand == VehicleBrand.YADEA) "已发送寻车指令" else "车辆已确认寻车指令"
                VehicleAction.POWER_ON -> if(automatic) "感应上电成功" else "车辆已上电"
                VehicleAction.POWER_OFF -> "车辆已下电"
            }
            if(!backgroundRead) repo.record(title,repo.vehicles.value.firstOrNull { it.address == address }?.name ?: "当前车辆")
            outcome=if(cancelled) "操作已取消，车辆状态请另行确认" else title
            if(!automatic && !shortcut && !backgroundRead) repo.notify(outcome)
        } catch(error: Exception) {
            if(cancelled) outcome="操作已取消或超时，车辆状态请另行确认"
            Log.w("OpenRideControl","action=${action.name} phase=${if(authenticated) "command-or-state" else "authentication"} error=${error.javaClass.simpleName}")
            if(repo.settings.value.selected == address) state.value = state.value.copy(hasKey=keys.has(address),error=
                if(error is AimaAudioCancelled || error is AimaPatternCancelled) null
                else if(error is VehicleCommandRejected && error.status == 2 && (featureRequest?.feature?.requiresPower == true ||
                    (featureRequest?.advanced as? AimaSettingAction.WritePeripheral)?.setting is AimaPeripheralSetting.Player ||
                    (featureRequest?.advanced as? AimaSettingAction.WritePeripheral)?.setting is AimaPeripheralSetting.Controller)) "车辆尚未上电，请先上电再修改此设置"
                else if(error is VehicleCommandRejected) "车辆拒绝此操作（状态码 ${error.status}），请检查车辆配置和当前电源状态"
                else if(suppliedCredentials != null) "车辆配对未完成，请检查密钥和车型协议，并完成车辆现场验证"
                else if(!keys.has(address)) "请先导入当前车辆的钥匙"
                else if(authenticated && action == VehicleAction.REFRESH && featureRequest == null) "未能完整读取车辆状态，请检查蓝牙连接后重试"
                else if(authenticated) "暂未确认车辆操作结果，请读取状态或检查蓝牙连接"
                else "无法完成车辆认证，请检查蓝牙连接、车辆钥匙和协议类型",
                locked=if(authenticated) driver?.isLocked else state.value.locked,
                powered=if(authenticated) driver?.isPowered else state.value.powered)
            if(!automatic && !shortcut && !backgroundRead) repo.notify(if(cancelled) outcome else when(error) { is AimaAudioCancelled -> "已停止发送音效"; is AimaPatternCancelled -> "已停止发送图案"; is VehicleCommandRejected -> "车辆拒绝此操作"; else -> if(authenticated) "暂未确认车辆操作结果" else "无法完成车辆认证" })
        } finally {
            wake?.let { runCatching { if(it.isHeld) it.release() } }
            timer.cancel()
            operationThread=null
            operationAddress=null
            automaticOperating=false
            Thread.interrupted()
            if(learningAddress == address) learningAddress = null
            if(audioAddress == address) audioAddress = null
            if(patternAddress == address) patternAddress = null
            val currentSettings=repo.settings.value
            val generation=context.vehicleConnections.generation(address)
            if(!cancelled && authenticated && currentSettings.monitoring && currentSettings.selected == address &&
                driver?.isAuthorized == true && generation != null && usedProtocol != null) {
                session=Session(address,usedProtocol,generation,driver)
            } else {
                if(session?.driver === driver) session=null
                runCatching { driver?.close() }
            }
            if(state.value.address == address) state.value = state.value.copy(busy=false,learningNfc=false,uploadingAudio=false,uploadingPattern=false)
            if(backgroundRead && state.value.address == address) state.value=state.value.copy(error=null,message=null)
            else if(cancelled && state.value.address == address) state.value=state.value.copy(error=null,message="操作已取消或超时，已发出的指令无法撤回")
            backgroundReading=false
        }
        return outcome
    }
}

internal val Context.vehicleControl get() = (applicationContext as RideApplication).control
