package org.openride.app

import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.openride.core.*
import java.util.concurrent.atomic.AtomicBoolean

data class ControlSnapshot(val address: String = "", val hasKey: Boolean = false, val busy: Boolean = false,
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
        { credentials,address,enroll,onEstablished -> vehicleDriver(credentials,GattVehicleTransport(context,address,credentials.protocol),
            allowEnrollment=enroll,onKeyEstablished=onEstablished,vehicleAddress=address) }) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
        repo.notify("无法读取或保存车辆设置")
    })
    private val mutex = Mutex()
    private val stopLearning = AtomicBoolean(false)
    @Volatile private var learningAddress: String? = null
    private val stopAudio=AtomicBoolean(false)
    @Volatile private var audioAddress: String? = null
    private val stopPattern=AtomicBoolean(false)
    @Volatile private var patternAddress: String? = null
    private val keys = VehicleKeyStore(context)
    private val repo get() = context.rideRepository
    val state = MutableStateFlow(ControlSnapshot())
    fun requiresDeparture(address: String) = keys.attempted(address)
    fun selected(address: String) {
        if(learningAddress != null && learningAddress != address) stopLearning.set(true)
        if(audioAddress != null && audioAddress != address) stopAudio.set(true)
        if(patternAddress != null && patternAddress != address) stopPattern.set(true)
        if(state.value.address != address) state.value = ControlSnapshot(address=address,hasKey=keys.has(address),protocol=runCatching { keys.read(address)?.protocol }.getOrNull())
    }
    fun importKey(address: String, json: String) { scope.launch {
        mutex.withLock {
            try {
                keys.import(address,json)
                if(repo.settings.value.selected == address) state.value = ControlSnapshot(address=address,hasKey=true,protocol=keys.read(address)?.protocol)
                repo.notify("车辆钥匙已保存")
            } catch(_: Exception) { repo.notify("无法导入钥匙，请检查车辆地址、协议类型和钥匙内容") }
        }
    } }
    suspend fun saveCloudKey(address: String, credentials: VehicleCredentials) = withContext(Dispatchers.IO) {
        mutex.withLock {
            val existing=runCatching { keys.read(address) }.getOrNull()
            val merged=if(credentials.k1 == null && credentials.k0 != null && existing?.protocol == credentials.protocol &&
                credentials.k0.equals(existing.k0,true) && existing.k1 != null) {
                VehicleCredentials(credentials.protocol,credentials.userId,credentials.bluetoothKey,credentials.k0,existing.k1,credentials.bindingType)
            } else credentials
            keys.save(address,merged)
            if(repo.settings.value.selected == address) state.value=ControlSnapshot(address=address,hasKey=true,protocol=merged.protocol)
        }
    }
    suspend fun forget(address: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            keys.remove(address)
            if(state.value.address == address) state.value = ControlSnapshot(address=address)
        }
    }
    fun action(action: VehicleAction) {
        val address = repo.settings.value.selected
        scope.launch { mutex.withLock { execute(address,action,false) } }
    }
    fun feature(request: FeatureRequest) {
        val address = repo.settings.value.selected
        if(request.advanced == AimaSettingAction.StopNfc && learningAddress == address) {
            stopLearning.set(true)
            return
        }
        if(request.advanced == AimaSettingAction.StopAudio && audioAddress == address) { stopAudio.set(true); return }
        if(request.advanced == AimaSettingAction.StopPattern && patternAddress == address) { stopPattern.set(true); return }
        scope.launch { mutex.withLock { execute(address,VehicleAction.REFRESH,false,request) } }
    }
    fun presenceEvent(address: String, event: ProximityEvent) {
        if(event != ProximityEvent.NEAR && event != ProximityEvent.AWAY) return
        scope.launch { mutex.withLock {
            if(repo.settings.value.selected != address) return@withLock
            if(event == ProximityEvent.AWAY) { keys.setAttempted(address,false); return@withLock }
            val settings = repo.settings.value
            if(!settings.monitoring || !settings.automaticUnlock || !keys.has(address) || keys.attempted(address)) return@withLock
            keys.setAttempted(address,true)
            val since = System.currentTimeMillis()-keys.lastAttempt(address)
            if(since < settings.cooldownSeconds*1000L) return@withLock
            keys.recordAttempt(address)
            execute(address,VehicleAction.UNLOCK,true)
        } }
    }
    private suspend fun execute(address: String, action: VehicleAction, automatic: Boolean, featureRequest: FeatureRequest? = null) {
        if(address.isEmpty() || repo.settings.value.selected != address) return
        if(state.value.busy) return
        state.value = state.value.copy(address=address,hasKey=keys.has(address),busy=true,error=null,message=null)
        var driver: AuthenticatedVehicleDriver? = null
        var authenticated=false
        try {
            val credentials = keys.read(address) ?: error("请先导入当前车辆的钥匙")
            driver = driverFactory(credentials,address,!automatic) { established -> keys.save(address,established) }
            driver.authenticate()
            authenticated=true
            val current = repo.freshSettings()
            check(current.selected == address) { "当前车辆已切换" }
            if(automatic) check(current.monitoring && current.automaticUnlock && repo.monitor.value.proximity == ProximityState.NEAR) { "已取消自动解锁" }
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
            if(action == VehicleAction.LOCK) keys.setAttempted(address,repo.monitor.value.let { it.signal == null || it.proximity != ProximityState.WAITING })
            val result = when(action) {
                VehicleAction.REFRESH -> {
                    if(featureRequest == null && (driver.isLocked == null || driver.isPowered == null)) driver.queryState()
                    VehicleDriver.Result.CONFIRMED
                }
                VehicleAction.UNLOCK -> if(driver.isLocked == false) VehicleDriver.Result.CONFIRMED else driver.unlock()
                VehicleAction.LOCK -> driver.lock()
                VehicleAction.FIND -> driver.find()
                VehicleAction.POWER_ON -> driver.power(true)
                VehicleAction.POWER_OFF -> driver.power(false)
            }
            check(result == VehicleDriver.Result.CONFIRMED || result == VehicleDriver.Result.SENT) { "车辆未确认操作结果" }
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
            val title = if(pending != null) when(action) {
                VehicleAction.UNLOCK -> "解锁指令已发送，暂未确认车辆状态"
                VehicleAction.LOCK -> "锁车指令已发送，暂未确认车辆状态"
                VehicleAction.POWER_ON -> "上电指令已发送，暂未确认车辆状态"
                VehicleAction.POWER_OFF -> "下电指令已发送，暂未确认车辆状态"
                else -> "指令已发送，暂未确认车辆状态"
            } else if(featureRequest?.yadea != null) "已发送车辆设置指令"
                else if(featureRequest?.advanced != null) advancedSettingTitle(featureRequest.advanced,advancedValue)
                else if(featureRequest != null) "${requireNotNull(featureRequest.feature).title}：${if(featureRequest.value == null) "已读取" else if(credentials.protocol.brand == VehicleBrand.YADEA) "已发送指令" else "车辆已确认"}" else when(action) {
                VehicleAction.REFRESH -> "车辆状态已更新"
                VehicleAction.UNLOCK -> if(automatic) "感应解锁成功" else "车辆已解锁"
                VehicleAction.LOCK -> "车辆已锁定"
                VehicleAction.FIND -> if(credentials.protocol.brand == VehicleBrand.YADEA) "已发送寻车指令" else "车辆已确认寻车指令"
                VehicleAction.POWER_ON -> "车辆已上电"
                VehicleAction.POWER_OFF -> "车辆已下电"
            }
            repo.record(title,repo.vehicles.value.firstOrNull { it.address == address }?.name ?: "当前车辆")
            if(!automatic) repo.notify(title)
        } catch(error: Exception) {
            Log.w("OpenRideControl","action=${action.name} phase=${if(authenticated) "command-or-state" else "authentication"} error=${error.javaClass.simpleName}")
            if(repo.settings.value.selected == address) state.value = state.value.copy(hasKey=keys.has(address),error=
                if(error is AimaAudioCancelled || error is AimaPatternCancelled) null
                else if(error is VehicleCommandRejected && error.status == 2 && (featureRequest?.feature?.requiresPower == true ||
                    (featureRequest?.advanced as? AimaSettingAction.WritePeripheral)?.setting is AimaPeripheralSetting.Player ||
                    (featureRequest?.advanced as? AimaSettingAction.WritePeripheral)?.setting is AimaPeripheralSetting.Controller)) "车辆尚未上电，请先上电再修改此设置"
                else if(error is VehicleCommandRejected) "车辆拒绝此操作（状态码 ${error.status}），请检查车辆配置和当前电源状态"
                else if(!keys.has(address)) "请先导入当前车辆的钥匙"
                else if(authenticated && action == VehicleAction.REFRESH && featureRequest == null) "未能完整读取车辆状态，请检查蓝牙连接后重试"
                else if(authenticated) "暂未确认车辆操作结果，请读取状态或检查蓝牙连接"
                else "无法完成车辆认证，请检查蓝牙连接、车辆钥匙和协议类型",
                locked=if(authenticated) driver?.isLocked else state.value.locked,
                powered=if(authenticated) driver?.isPowered else state.value.powered)
            if(!automatic) repo.notify(when(error) { is AimaAudioCancelled -> "已停止发送音效"; is AimaPatternCancelled -> "已停止发送图案"; is VehicleCommandRejected -> "车辆拒绝此操作"; else -> if(authenticated) "暂未确认车辆操作结果" else "无法完成车辆认证" })
        } finally {
            if(learningAddress == address) learningAddress = null
            if(audioAddress == address) audioAddress = null
            if(patternAddress == address) patternAddress = null
            runCatching { driver?.close() }
            if(state.value.address == address) state.value = state.value.copy(busy=false,learningNfc=false,uploadingAudio=false,uploadingPattern=false)
        }
    }
}

internal val Context.vehicleControl get() = (applicationContext as RideApplication).control
