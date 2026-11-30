package org.openride.app

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.openride.core.*

data class ControlSnapshot(val address: String = "", val hasKey: Boolean = false, val busy: Boolean = false,
    val locked: Boolean? = null, val powered: Boolean? = null, val error: String? = null,
    val protocol: AimaProtocol? = null, val features: Map<VehicleFeature,FeatureValue> = emptyMap())
enum class VehicleAction { REFRESH, UNLOCK, LOCK, FIND, POWER_ON, POWER_OFF }
data class FeatureRequest(val feature: VehicleFeature, val value: Int? = null)

internal class RealVehicleControl(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ ->
        repo.notify("无法读取或保存车辆设置")
    })
    private val mutex = Mutex()
    private val keys = VehicleKeyStore(context)
    private val repo get() = context.rideRepository
    val state = MutableStateFlow(ControlSnapshot())
    fun requiresDeparture(address: String) = keys.attempted(address)
    fun selected(address: String) {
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
        state.value = state.value.copy(address=address,hasKey=keys.has(address),busy=true,error=null)
        var driver: AuthenticatedVehicleDriver? = null
        try {
            val credentials = keys.read(address) ?: error("请先导入当前车辆的钥匙")
            driver = vehicleDriver(credentials,GattVehicleTransport(context,address,credentials.protocol),allowEnrollment=!automatic,
                onKeyEstablished={ established -> keys.save(address,established) })
            driver.authenticate()
            val current = repo.freshSettings()
            check(current.selected == address) { "当前车辆已切换" }
            if(automatic) check(current.monitoring && current.automaticUnlock && repo.monitor.value.proximity == ProximityState.NEAR) { "已取消自动解锁" }
            var featureValue: FeatureValue? = null
            if(featureRequest != null) {
                val configurable = driver as? ConfigurableVehicleDriver ?: error("当前协议不支持车辆设置")
                check(featureRequest.feature.supports(credentials.protocol)) { "当前协议不支持此功能" }
                featureValue = if(featureRequest.value == null) configurable.readFeature(featureRequest.feature)
                    else configurable.setFeature(featureRequest.feature,featureRequest.value)
            }
            if(action == VehicleAction.LOCK) keys.setAttempted(address,repo.monitor.value.let { it.signal == null || it.proximity != ProximityState.WAITING })
            val result = when(action) {
                VehicleAction.REFRESH -> VehicleDriver.Result.CONFIRMED
                VehicleAction.UNLOCK -> if(driver.isLocked == false) VehicleDriver.Result.CONFIRMED else driver.unlock()
                VehicleAction.LOCK -> driver.lock()
                VehicleAction.FIND -> driver.find()
                VehicleAction.POWER_ON -> driver.power(true)
                VehicleAction.POWER_OFF -> driver.power(false)
            }
            check(result == VehicleDriver.Result.CONFIRMED) { "车辆未确认操作结果" }
            if(repo.settings.value.selected == address) state.value = state.value.copy(address=address,hasKey=true,error=null,
                locked=driver.isLocked,powered=driver.isPowered,protocol=credentials.protocol,
                features=if(featureRequest != null && featureValue != null) state.value.features + (featureRequest.feature to featureValue) else state.value.features)
            val title = if(featureRequest != null) "${featureRequest.feature.title}：${if(featureRequest.value == null) "已读取" else if(credentials.protocol.brand == VehicleBrand.YADEA) "已发送指令" else "车辆已确认"}" else when(action) {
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
            if(repo.settings.value.selected == address) state.value = state.value.copy(hasKey=keys.has(address),error=
                if(error is VehicleCommandRejected && error.status == 2 && featureRequest?.feature?.requiresPower == true) "车辆尚未上电，请先上电再修改此设置"
                else if(error is VehicleCommandRejected) "车辆拒绝此设置（状态码 ${error.status}），请检查车辆配置和当前电源状态"
                else if(!keys.has(address)) "请先导入当前车辆的钥匙" else "无法完成车辆认证或确认操作结果，请检查蓝牙连接、车辆钥匙和协议类型")
            if(!automatic) repo.notify("车辆操作失败，请查看车辆状态")
        } finally { runCatching { driver?.close() }; if(state.value.address == address) state.value = state.value.copy(busy=false) }
    }
}

internal val Context.vehicleControl get() = (applicationContext as RideApplication).control
