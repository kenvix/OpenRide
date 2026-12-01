package org.openride.app

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.openride.core.VehicleBrand
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol

internal data class CloudVehicleView(val id: String, val address: String, val name: String, val saved: Boolean, val error: String? = null,
    val protocols: List<VehicleProtocol> = emptyList(), val selectedProtocol: VehicleProtocol? = null)
internal data class CloudAccountView(val loggedIn: Boolean = false, val account: String = "", val busy: Boolean = false,
    val error: String? = null, val message: String? = null, val codeSentAt: Long = 0,
    val vehicles: List<CloudVehicleView> = emptyList(), val codeRetryAt: Long = 0,
    val captcha: CloudCaptchaChallenge? = null, val binding: CloudBindingPlan? = null, val registrationCompleted: Boolean = false)

internal class CloudAccountController(context: Context, private val clients: Map<VehicleBrand,VehicleCloudClient>,
    private val saveCredentials: suspend (String,VehicleCredentials) -> Unit,
    private val establishOwner: suspend (CloudBindingPlan) -> VehicleCredentials? = { throw CloudFailure("无法建立车辆配对") }) {
    private val store=CloudSessionStore(context)
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val locks=VehicleBrand.entries.associateWith { Mutex() }
    private val sessions=mutableMapOf<VehicleBrand,JSONObject>()
    private val grants=mutableMapOf<VehicleBrand,List<CloudVehicleGrant>>()
    private sealed interface PendingAuth {
        data class Sms(val phone: String, val registration: Boolean = false) : PendingAuth
        data class Login(val phone: String, val code: String) : PendingAuth
        class Register(val phone: String, val code: String, val password: String) : PendingAuth
    }
    private val pending=mutableMapOf<VehicleBrand,PendingAuth>()
    val state=MutableStateFlow(VehicleBrand.entries.associateWith { CloudAccountView(busy=it in clients) })

    init {
        clients.keys.forEach { brand -> operation(brand) {
            val session=store.read(brand) ?: return@operation
            synchronized(sessions) { sessions[brand]=session }
            change(brand) { it.copy(loggedIn=true,account=maskedPhone(session.optString("phone"))) }
            synchronize(brand,session)
        } }
    }
    private fun change(brand: VehicleBrand, transform: (CloudAccountView) -> CloudAccountView) {
        state.update { current -> current+(brand to transform(current.getValue(brand))) }
    }
    private fun operation(brand: VehicleBrand, action: suspend () -> Unit) {
        scope.launch {
            val lock=locks.getValue(brand)
            synchronized(lock) {
                if(!lock.tryLock()) return@launch
                change(brand) { it.copy(busy=true,error=null,message=null) }
            }
            try { action() }
            catch(error: Exception) {
                if(error is CancellationException) throw error
                if(error is CloudCaptchaRequired) {
                    change(brand) { it.copy(captcha=error.challenge,message="请先完成安全验证") }
                    return@launch
                }
                if(state.value.getValue(brand).captcha == null) synchronized(pending) { pending.remove(brand) }
                if(error is CloudFailure && error.requiresLogin) {
                    synchronized(sessions) { sessions.remove(brand) }
                    synchronized(grants) { grants.remove(brand) }
                    synchronized(pending) { pending.remove(brand) }
                    runCatching { store.remove(brand) }
                    change(brand) { it.copy(loggedIn=false,account="",vehicles=emptyList(),captcha=null,binding=null) }
                }
                change(brand) { it.copy(codeRetryAt=(error as? CloudFailure)?.retryAfterSeconds?.let { seconds -> System.currentTimeMillis()+seconds.coerceIn(1,3600)*1000L } ?: it.codeRetryAt,error=when(error) {
                    is CloudFailure -> error.message
                    is IllegalArgumentException -> "请求参数无效，请检查输入内容"
                    else -> "无法完成账号同步，请稍后重试"
                }) }
            } finally {
                synchronized(lock) {
                    change(brand) { it.copy(busy=false) }
                    lock.unlock()
                }
            }
        }
    }
    fun sendCode(brand: VehicleBrand, phone: String) = requestCode(brand,phone,false)
    fun sendRegistrationCode(brand: VehicleBrand, phone: String) = requestCode(brand,phone,true)
    private fun requestCode(brand: VehicleBrand, phone: String, registration: Boolean) = operation(brand) {
        requireCloudPhone(phone)
        synchronized(pending) { pending[brand]=PendingAuth.Sms(phone,registration) }
        change(brand) { it.copy(captcha=null) }
        sendSms(brand,phone,registration)
    }
    private fun sendSms(brand: VehicleBrand, phone: String, registration: Boolean = false) {
        val current=state.value.getValue(brand)
        val retryAt=if(current.codeRetryAt > 0) current.codeRetryAt else current.codeSentAt+60_000
        if(System.currentTimeMillis() < retryAt) throw CloudFailure("请稍后再获取验证码")
        if(registration) clients.getValue(brand).sendRegistrationCode(phone) else clients.getValue(brand).sendCode(phone)
        val now=System.currentTimeMillis()
        change(brand) { it.copy(codeSentAt=now,codeRetryAt=now+clients.getValue(brand).smsRetrySeconds.coerceIn(1,3600)*1000L,message="验证码已发送") }
        synchronized(pending) { pending.remove(brand) }
    }
    fun login(brand: VehicleBrand, phone: String, code: String) = operation(brand) {
        requireCloudPhone(phone); requireCloudCode(code)
        synchronized(pending) { pending[brand]=PendingAuth.Login(phone,code) }
        change(brand) { it.copy(captcha=null) }
        signIn(brand,phone,code)
    }
    private suspend fun signIn(brand: VehicleBrand, phone: String, code: String) {
        acceptSession(brand,phone,clients.getValue(brand).login(phone,code))
    }
    fun register(brand: VehicleBrand, phone: String, code: String, password: String) = operation(brand) {
        requireCloudPhone(phone); requireCloudCode(code); requireCloudPassword(password)
        synchronized(pending) { pending[brand]=PendingAuth.Register(phone,code,password) }
        change(brand) { it.copy(captcha=null,registrationCompleted=false) }
        signUp(brand,phone,code,password)
    }
    private suspend fun signUp(brand: VehicleBrand, phone: String, code: String, password: String) {
        val session=clients.getValue(brand).register(phone,code,password)
        synchronized(pending) { pending.remove(brand) }
        if(session != null) acceptSession(brand,phone,session)
        else change(brand) { it.copy(registrationCompleted=true,message="注册成功，请获取登录验证码后登录") }
    }
    private suspend fun acceptSession(brand: VehicleBrand, phone: String, value: JSONObject) {
        val session=value.put("phone",phone)
        store.save(brand,session)
        synchronized(sessions) { sessions[brand]=session }
        change(brand) { it.copy(loggedIn=true,account=maskedPhone(phone),vehicles=emptyList()) }
        synchronized(pending) { pending.remove(brand) }
        synchronize(brand,session)
    }
    fun submitCaptcha(brand: VehicleBrand, reply: CloudCaptchaReply, completed: (Boolean) -> Unit) = operation(brand) {
        val challenge=state.value.getValue(brand).captcha ?: run { completed(false); throw CloudFailure("验证已过期，请重新获取验证码") }
        if(System.currentTimeMillis()-challenge.createdAt > 300_000) {
            synchronized(pending) { pending.remove(brand) }
            change(brand) { it.copy(captcha=null) }
            completed(false)
            throw CloudFailure("验证已过期，请重新获取验证码")
        }
        val action=synchronized(pending) { pending[brand] } ?: run { completed(false); throw CloudFailure("验证已取消，请重试") }
        val accepted=try { clients.getValue(brand).verifyCaptcha(challenge,reply) }
            catch(error: Exception) { completed(false); throw error }
        completed(accepted)
        if(!accepted) throw CloudFailure("验证未通过，请重试")
        change(brand) { it.copy(captcha=null) }
        when(action) {
            is PendingAuth.Sms -> sendSms(brand,action.phone,action.registration)
            is PendingAuth.Login -> signIn(brand,action.phone,action.code)
            is PendingAuth.Register -> signUp(brand,action.phone,action.code,action.password)
        }
    }
    fun cancelCaptcha(brand: VehicleBrand) {
        if(state.value.getValue(brand).busy) return
        synchronized(pending) { pending.remove(brand) }
        change(brand) { it.copy(captcha=null,message=null) }
    }
    fun refresh(brand: VehicleBrand) = operation(brand) {
        val session=synchronized(sessions) { sessions[brand] } ?: throw CloudFailure("请先登录账号",true)
        synchronize(brand,session,true)
    }
    fun prepareBinding(brand: VehicleBrand, code: String) = operation(brand) {
        val value=code.trim()
        if(value.isEmpty() || value.length > 2048 || value.any { it == '\r' || it == '\n' })
            throw CloudFailure(if(brand == VehicleBrand.YADEA) "请输入有效的车辆蓝牙地址" else "请输入有效的车辆激活码")
        val session=synchronized(sessions) { sessions[brand] } ?: throw CloudFailure("请先登录账号",true)
        val plan=clients.getValue(brand).prepareBinding(session,value)
        change(brand) { it.copy(binding=plan,message="请确认车辆信息后绑定") }
    }
    fun cancelBinding(brand: VehicleBrand) {
        if(state.value.getValue(brand).busy) return
        change(brand) { it.copy(binding=null,message=null) }
    }
    fun chooseBindingProtocol(brand: VehicleBrand, protocol: VehicleProtocol) {
        if(state.value.getValue(brand).busy || protocol !in listOf(VehicleProtocol.STANDARD,VehicleProtocol.STANDARD_2_1)) return
        change(brand) { current ->
            val plan=current.binding ?: return@change current
            val k0=plan.credentials?.k0 ?: return@change current
            current.copy(binding=CloudBindingPlan(plan.code,plan.address,plan.name,VehicleCredentials(protocol,k0=k0),plan.data))
        }
    }
    fun bind(brand: VehicleBrand) = operation(brand) {
        val session=synchronized(sessions) { sessions[brand] } ?: throw CloudFailure("请先登录账号",true)
        val plan=state.value.getValue(brand).binding ?: throw CloudFailure("请先查询车辆信息")
        val credentials=if(plan.requiresNearby) {
            change(brand) { it.copy(message="正在与车辆配对，请按车型要求完成现场验证") }
            establishOwner(plan)
        } else null
        try { clients.getValue(brand).completeBinding(session,plan,credentials) }
        finally { store.save(brand,session) }
        change(brand) { it.copy(binding=null,message="车辆已绑定到当前账号，正在同步钥匙") }
        synchronize(brand,session,true)
    }
    fun logout(brand: VehicleBrand) = operation(brand) {
        store.remove(brand)
        synchronized(sessions) { sessions.remove(brand) }
        synchronized(grants) { grants.remove(brand) }
        synchronized(pending) { pending.remove(brand) }
        change(brand) { CloudAccountView(busy=it.busy,message="已退出账号") }
    }
    fun chooseProtocol(brand: VehicleBrand, vehicleId: String, protocol: VehicleProtocol) = operation(brand) {
        if(!state.value.getValue(brand).loggedIn) throw CloudFailure("请先登录账号",true)
        val grant=synchronized(grants) { grants[brand]?.firstOrNull { it.id == vehicleId } }
            ?: throw CloudFailure("车辆列表已更新，请重新同步")
        val credentials=grant.protocolOptions[protocol] ?: throw CloudFailure("该车辆没有对应协议的授权数据")
        saveCredentials(grant.address,credentials)
        change(brand) { it.copy(vehicles=it.vehicles.map { vehicle -> if(vehicle.id == vehicleId) vehicle.copy(saved=true,error=null,selectedProtocol=protocol) else vehicle },message="车辆钥匙已保存") }
    }
    private suspend fun synchronize(brand: VehicleBrand, session: JSONObject, refreshKeys: Boolean = false) {
        val client=clients.getValue(brand)
        val fetched=try { if(refreshKeys) client.refreshVehicles(session) else client.vehicles(session) }
            finally { store.save(brand,session) }
        synchronized(grants) { grants[brand]=fetched }
        val views=fetched.map { grant ->
            val credentials=grant.credentials
            val failure=if(credentials != null && grant.address.isNotEmpty()) {
                try { saveCredentials(grant.address,credentials); null }
                catch(cancelled: CancellationException) { throw cancelled }
                catch(_: Exception) { "无法在本机保存车辆钥匙" }
            } else grant.unavailableReason ?: if(grant.protocolOptions.isNotEmpty()) "已取得钥匙，请选择车辆使用的蓝牙协议" else "该车辆没有可用的蓝牙授权数据"
            CloudVehicleView(grant.id,grant.address,grant.name,credentials != null && failure == null,failure,
                grant.protocolOptions.keys.toList(),credentials?.protocol)
        }
        change(brand) { it.copy(vehicles=views,message=if(views.isEmpty()) "账号下没有已绑定车辆" else "已同步 ${views.size} 辆车，已保存 ${views.count { vehicle -> vehicle.saved }} 把钥匙") }
    }
}
