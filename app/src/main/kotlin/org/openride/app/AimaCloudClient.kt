package org.openride.app

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import org.openride.core.VehicleBrand
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol

internal class AimaCloudClient(private val http: CloudHttp = AndroidCloudHttp(),
    private val existingProtocol: (String) -> VehicleProtocol? = { null }) : VehicleCloudClient {
    override val brand=VehicleBrand.AIMA
    override var smsRetrySeconds=60
        private set

    override fun prepareBinding(session: JSONObject, code: String): CloudBindingPlan {
        val data=request("/veh/vehicle/checkVehicleCode",JSONObject().put("vehicleCode",code),session,mapOf("cdKey" to code)) as? JSONObject
            ?: throw CloudFailure("车辆校验响应不完整")
        val vehicle=data.optJSONObject("vehicleInfo") ?: throw CloudFailure("云端未返回车辆信息")
        val bluetooth=data.optJSONObject("bluetoothInfo")
        val address=cloudMac(bluetooth?.optString("bluetoothBle").orEmpty()) ?: cloudMac(vehicle.optString("bluetoothMac")) ?: ""
        val name=bluetooth?.cloudString("bluetoothName") ?: vehicle.cloudString("vehicleType") ?: "爱玛新车辆"
        val k0=bluetooth?.cloudString("bluetoothSecretK0")
        val credentials=if(k0 != null) {
            if(address.isEmpty()) throw CloudFailure("云端未返回有效的车辆蓝牙地址")
            if(!k0.matches(Regex("(?i)[0-9a-f]{32}"))) throw CloudFailure("云端返回的车辆出厂密钥格式无效")
            VehicleCredentials(existingProtocol(address)?.takeIf { it in listOf(VehicleProtocol.STANDARD,VehicleProtocol.STANDARD_2_1) } ?: VehicleProtocol.STANDARD,k0=k0)
        } else {
            if(address.isNotEmpty()) throw CloudFailure("云端未提供该车型首次蓝牙配对所需的出厂密钥")
            null
        }
        return CloudBindingPlan(code,address,name,credentials,data)
    }
    override fun completeBinding(session: JSONObject, plan: CloudBindingPlan, credentials: VehicleCredentials?) {
        val body=JSONObject().put("vehicleCode",plan.code)
        val result=if(plan.credentials != null) {
            val k1=credentials?.k1 ?: throw CloudFailure("车辆尚未完成车主钥匙配对")
            body.put("bluetoothSecretK1",k1).put("lat",JSONObject.NULL).put("lng",JSONObject.NULL)
                .put("country","").put("province","").put("city","")
            if(plan.data.optString("evcuType") == "30") body.put("evcuType","30")
            request("/veh/vehicle/bindVehicle",body,session,mapOf("cdKey" to plan.code))
        } else {
            val vin=plan.data.optJSONObject("vehicleInfo")?.cloudString("vinCode") ?: throw CloudFailure("该车辆未提供首次绑定所需的车架号")
            request("/veh/vehicle/getBluetoothSecretkey",JSONObject().put("vinCode",vin),session)
            request("/veh/vehicle/bind2",body,session)
        }
        if(result == false) throw CloudFailure("车辆绑定未完成，请检查车辆状态后重试")
    }

    override fun sendCode(phone: String) {
        sendSms(phone,"2")
    }
    override fun sendRegistrationCode(phone: String) { sendSms(phone,"1") }
    override fun register(phone: String, code: String, password: String): JSONObject? {
        requireCloudPhone(phone); requireCloudCode(code); requireCloudPassword(password)
        val digest=java.security.MessageDigest.getInstance("MD5").digest(password.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(it.toInt() and 255) }
        val result=request("/user/appUser/registration",JSONObject().put("mobile",phone).put("smsCode",code).put("password",digest))
        if(result == false) throw CloudFailure("注册未完成，请检查验证码后重试")
        return null
    }
    private fun sendSms(phone: String, type: String) {
        requireCloudPhone(phone)
        val data=request("/user/appUser/sendSmsCode",JSONObject().put("mobile",phone).put("type",type))
        if(data is JSONObject) {
            val delay=data.optInt("buttonLockedRemainingSeconds",0).coerceIn(0,3600)
            if(data.has("result") && !data.optBoolean("result")) {
                throw CloudFailure(data.cloudString("message")?.take(200) ?: "无法发送验证码，请稍后重试",retryAfterSeconds=delay.takeIf { it > 0 })
            }
            smsRetrySeconds=delay.takeIf { it > 0 } ?: 60
        }
    }
    override fun login(phone: String, code: String): JSONObject {
        requireCloudPhone(phone); requireCloudCode(code)
        val data=request("/user/appUser/ssoLoginBySms",JSONObject().put("mobile",phone).put("smsCode",code)) as? JSONObject
            ?: throw CloudFailure("登录响应不完整，请重试")
        val token=data.cloudString("accessToken") ?: throw CloudFailure("登录响应缺少授权信息")
        val session=JSONObject().put("accessToken",token)
        listOf("refreshToken","userId","uuid").forEach { name -> data.cloudString(name)?.let { session.put(name,it) } }
        return session
    }
    override fun vehicles(session: JSONObject): List<CloudVehicleGrant> {
        val list=request("/veh/userVehicleRelation/myVehicleList",session=session) as? JSONArray
            ?: throw CloudFailure("车辆列表响应不完整")
        if(list.length() > 200) throw CloudFailure("账号下的车辆数量超过处理上限")
        return (0 until list.length()).map { index ->
            val vehicle=list.optJSONObject(index) ?: throw CloudFailure("车辆列表格式无效")
            val address=cloudMac(vehicle.optString("bluetoothMac"))
            val id=vehicle.cloudString("id") ?: address ?: "vehicle-$index"
            val name=vehicle.cloudString("vehicleNick") ?: vehicle.cloudString("bluetoothName") ?: vehicle.cloudString("vehicleType") ?: "爱玛车辆"
            if(address == null) return@map CloudVehicleGrant(id,"",name,unavailableReason="该车辆未提供有效的蓝牙地址")
            try { grant(vehicle,session,id,address,name) }
            catch(error: CloudFailure) {
                if(error.requiresLogin) throw error
                CloudVehicleGrant(id,address,name,unavailableReason=error.message)
            } catch(_: IllegalArgumentException) { CloudVehicleGrant(id,address,name,unavailableReason="车辆返回的蓝牙授权数据格式无效") }
        }
    }
    private fun grant(vehicle: JSONObject, session: JSONObject, id: String, address: String, name: String): CloudVehicleGrant {
        val key=vehicle.cloudString("bluetoothKey")
        if(key != null) {
            val uuid=vehicle.cloudString("uuid").orEmpty().replace("-","")
            val options=linkedMapOf<VehicleProtocol,VehicleCredentials>()
            if(key.matches(Regex("(?i)[0-9a-f]{32}"))) {
                options[VehicleProtocol.STANDARD]=VehicleCredentials(VehicleProtocol.STANDARD,k1=key)
                options[VehicleProtocol.STANDARD_2_1]=VehicleCredentials(VehicleProtocol.STANDARD_2_1,k1=key)
            }
            if(uuid.toByteArray(Charsets.UTF_8).size == 32 && key.toByteArray(Charsets.UTF_8).size in 16..128) {
                listOf(VehicleProtocol.V1,VehicleProtocol.V2,VehicleProtocol.V3_BIND).forEach { protocol -> options[protocol]=VehicleCredentials(protocol,uuid,key) }
            }
            if(options.isEmpty()) throw CloudFailure("车辆返回的钥匙格式无法识别")
            val known=existingProtocol(address)
            val selected=options[known] ?: options[VehicleProtocol.STANDARD]
            return CloudVehicleGrant(id,address,name,selected,protocolOptions=options)
        }
        val code=vehicle.cloudString("cdKey") ?: throw CloudFailure("云端尚未提供该车辆的蓝牙钥匙")
        val data=request("/veh/vehicle/checkVehicleCode",JSONObject().put("vehicleCode",code),session,mapOf("cdKey" to code)) as? JSONObject
            ?: throw CloudFailure("车辆授权响应不完整")
        val bluetooth=data.optJSONObject("bluetoothInfo") ?: throw CloudFailure("云端未返回蓝牙授权信息")
        val returned=cloudMac(bluetooth.optString("bluetoothBle")) ?: data.optJSONObject("vehicleInfo")?.let { cloudMac(it.optString("bluetoothMac")) }
        if(returned != null && returned != address) throw CloudFailure("云端返回的车辆地址与所选车辆不一致")
        val k0=bluetooth.cloudString("bluetoothSecretK0") ?: bluetooth.cloudString("secretKey")?.let { legacy ->
            return grant(JSONObject(vehicle.toString()).put("bluetoothKey",legacy),session,id,address,name)
        } ?: throw CloudFailure("云端尚未提供该车辆的初始钥匙")
        val options=linkedMapOf(
            VehicleProtocol.STANDARD to VehicleCredentials(VehicleProtocol.STANDARD,k0=k0),
            VehicleProtocol.STANDARD_2_1 to VehicleCredentials(VehicleProtocol.STANDARD_2_1,k0=k0))
        return CloudVehicleGrant(id,address,name,options[existingProtocol(address)] ?: options.getValue(VehicleProtocol.STANDARD),protocolOptions=options)
    }
    private fun request(path: String, body: JSONObject? = null, session: JSONObject? = null, extra: Map<String,String> = emptyMap(), retry: Boolean = true): Any? {
        val headers=linkedMapOf("brandType" to "0","deviceType" to "ANDROID","platformId" to "android",
            "currentVersion" to "5.9.6","model" to Build.MODEL,"manufacturer" to Build.MANUFACTURER,"sysVersion" to Build.VERSION.RELEASE,
            "UUID" to "","User-Agent" to "OpenRide/0.7.0")
        session?.cloudString("accessToken")?.let { headers["Authorization"]="Bearer $it" }
        headers.putAll(extra)
        val reply=http.exchange(CloudRequest("https://app.aimaiot.cn"+path,headers=headers,json=AimaCloudSigning.body(path,body)))
        val code=reply.body.cloudString("code")?.toIntOrNull()
        if(retry && session != null && path != "/user/appUser/refreshToken" &&
            (reply.status == 401 || code == 401) && session.cloudString("refreshToken") != null) {
            refreshSession(session)
            return request(path,body,session,extra,false)
        }
        val success=if(reply.body.has("result")) reply.body.optBoolean("result") else code in listOf(0,200)
        if(reply.status !in 200..299 || !success) {
            throw CloudFailure(reply.body.cloudString("message")?.take(200) ?: "爱玛服务暂时不可用（HTTP ${reply.status}）",
                reply.status in listOf(401,403) || code in listOf(401,403))
        }
        return reply.body.opt("data")?.takeIf { it != JSONObject.NULL }
    }
    private fun refreshSession(session: JSONObject) {
        val refresh=session.cloudString("refreshToken") ?: throw CloudFailure("登录已过期，请重新登录",true)
        val data=request("/user/appUser/refreshToken",JSONObject().put("refreshToken",refresh),session,retry=false) as? JSONObject
            ?: throw CloudFailure("登录已过期，请重新登录",true)
        val token=data.cloudString("accessToken") ?: throw CloudFailure("登录已过期，请重新登录",true)
        session.put("accessToken",token)
        listOf("refreshToken","uuid","userId").forEach { name -> data.cloudString(name)?.let { session.put(name,it) } }
    }
}
