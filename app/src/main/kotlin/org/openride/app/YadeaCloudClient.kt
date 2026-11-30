package org.openride.app

import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import org.openride.core.VehicleBrand
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol
import java.util.UUID

internal class YadeaCloudClient(private val deviceId: String, private val http: CloudHttp = AndroidCloudHttp(),
    private val existingProtocol: (String) -> VehicleProtocol? = { null }) : VehicleCloudClient {
    override val brand=VehicleBrand.YADEA
    private var needsCaptcha=false
    private var captchaAccepted=false
    private var activeCaptcha: CloudCaptchaChallenge? = null

    override fun sendCode(phone: String) {
        requireCloudPhone(phone)
        if(needsCaptcha && !captchaAccepted) {
            val challenge=CloudCaptchaChallenge("captcha/yadea.html")
            activeCaptcha=challenge
            throw CloudCaptchaRequired(challenge)
        }
        captchaAccepted=false
        request("user/sendCode",JSONObject().put("mobile",phone).put("sendCode",1))
        needsCaptcha=true
    }
    override fun verifyCaptcha(challenge: CloudCaptchaChallenge, reply: CloudCaptchaReply): Boolean {
        if(challenge.id != activeCaptcha?.id) throw CloudFailure("验证已过期，请重新获取验证码")
        val data=request("tools/captcha/verify",JSONObject().put("captchaVerifyParam",reply.data)) as? JSONObject
            ?: throw CloudFailure("安全验证响应不完整")
        val accepted=data.optBoolean("verifyResult")
        if(accepted) { captchaAccepted=true; activeCaptcha=null }
        return accepted
    }
    override fun login(phone: String, code: String): JSONObject {
        requireCloudPhone(phone); requireCloudCode(code)
        val data=request("user/loginBySms",JSONObject().put("mobile",phone).put("code",code).put("loginAppType",1)
            .put("registrationId",JSONObject.NULL).put("vendorPushId","")) as? JSONObject
            ?: throw CloudFailure("登录响应不完整，请重试")
        val token=data.cloudString("token") ?: throw CloudFailure("登录响应缺少授权信息")
        return JSONObject().put("token",token).also { session ->
            listOf("userId","tokenExpire").forEach { name -> data.cloudString(name)?.let { session.put(name,it) } }
        }
    }
    override fun vehicles(session: JSONObject)=loadVehicles(session,false)
    override fun refreshVehicles(session: JSONObject)=loadVehicles(session,true)

    private fun loadVehicles(session: JSONObject, refresh: Boolean): List<CloudVehicleGrant> {
        val vehicles=ArrayList<JSONObject>()
        var page=1
        while(true) {
            if(page > 20) throw CloudFailure("账号下的车辆数量超过处理上限")
            val data=request("userBike/queryBindingBikePage",JSONObject().put("current",page).put("size",10),session,"GET") as? JSONObject
                ?: throw CloudFailure("车辆列表响应不完整")
            val records=data.optJSONArray("records") ?: throw CloudFailure("车辆列表格式无效")
            for(index in 0 until records.length()) vehicles.add(records.optJSONObject(index) ?: throw CloudFailure("车辆信息格式无效"))
            if(vehicles.size > 200) throw CloudFailure("账号下的车辆数量超过处理上限")
            if(records.length() < 10 || (data.has("pages") && page >= data.optInt("pages"))) break
            page++
        }
        val tokens=if(refresh) emptyMap() else fetchTokens(vehicles,session)
        return vehicles.mapIndexed { index, vehicle ->
            val address=cloudMac(vehicle.optString("mac"))
            val vin=vehicle.cloudString("vin").orEmpty()
            val id=vin.ifEmpty { address ?: "vehicle-$index" }
            val name=vehicle.cloudString("bikeNickName") ?: vehicle.cloudString("modelName") ?: vehicle.cloudString("bluetoothName") ?: "雅迪车辆"
            if(address == null) return@mapIndexed CloudVehicleGrant(id,"",name,unavailableReason="该车辆未提供有效的蓝牙地址")
            val known=existingProtocol(address)
            val options=linkedMapOf(
                VehicleProtocol.YADEA_CLASSIC to VehicleCredentials(VehicleProtocol.YADEA_CLASSIC),
                VehicleProtocol.YADEA_SCOOTER to VehicleCredentials(VehicleProtocol.YADEA_SCOOTER))
            var unavailable: String? = null
            if(refresh || known !in options) {
                try {
                    val token=tokens[address] ?: individualToken(session,vin,address,refresh)
                    if(token == null || !token.matches(Regex("(?i)[0-9a-f]{32}"))) throw CloudFailure("云端未提供当前协议可用的车主令牌")
                    options[VehicleProtocol.YADEA_TTP]=VehicleCredentials(VehicleProtocol.YADEA_TTP,bluetoothKey=token)
                    options[VehicleProtocol.YADEA_SCOOTER_TTP]=VehicleCredentials(VehicleProtocol.YADEA_SCOOTER_TTP,bluetoothKey=token)
                } catch(error: CloudFailure) {
                    if(error.requiresLogin) throw error
                    unavailable=error.message
                }
            }
            val selected=options[known] ?: options[VehicleProtocol.YADEA_TTP]
            CloudVehicleGrant(id,address,name,selected,if(selected == null) unavailable ?: "请选择车辆使用的蓝牙协议" else null,options)
        }.distinctBy { it.id }
    }
    private fun individualToken(session: JSONObject, vin: String, address: String, refresh: Boolean): String? {
        val data=request("iot-auth/ble/token",JSONObject().put("vin",vin).put("mac",address)
            .put("version","1").put("refreshToken",if(refresh) "1" else "0"),session) as? JSONObject
            ?: throw CloudFailure("车辆授权响应不完整")
        val returnedMac=data.cloudString("mac")
        val returnedVin=data.cloudString("vin")
        if((returnedMac != null && cloudMac(returnedMac) != address) ||
            (returnedVin != null && vin.isNotEmpty() && returnedVin != vin)) {
            throw CloudFailure("云端返回的车辆授权与所选车辆不一致")
        }
        return data.cloudString("dkInfo")
    }
    private fun fetchTokens(vehicles: List<JSONObject>, session: JSONObject): Map<String,String> {
        val requested=vehicles.mapNotNull { vehicle ->
            val address=cloudMac(vehicle.optString("mac")) ?: return@mapNotNull null
            if(existingProtocol(address) in listOf(VehicleProtocol.YADEA_CLASSIC,VehicleProtocol.YADEA_SCOOTER)) return@mapNotNull null
            address to vehicle.cloudString("vin").orEmpty()
        }.distinctBy { it.first }
        if(requested.isEmpty()) return emptyMap()
        return try {
            val body=JSONArray().also { array -> requested.forEach { (mac,vin) ->
                array.put(JSONObject().put("version","1").put("vin",vin).put("mac",mac).put("refreshToken","0"))
            } }
            val reply=http.exchange(CloudRequest(YadeaCloudConfiguration.tokenListUrl,headers=headers(session),json=body,encryptedResponse=true))
            val values=checked(reply) as? JSONArray ?: throw CloudFailure("车主令牌列表格式无效")
            val tokens=linkedMapOf<String,String>()
            for(index in 0 until values.length()) {
                val item=values.optJSONObject(index) ?: continue
                val mac=cloudMac(item.optString("mac")) ?: continue
                val expected=requested.firstOrNull { it.first == mac } ?: continue
                val vin=item.cloudString("vin")
                if(vin != null && expected.second.isNotEmpty() && vin != expected.second) continue
                val token=item.cloudString("dkInfo") ?: continue
                if(tokens[mac] != null && tokens[mac] != token) throw CloudFailure("云端返回了重复的车辆授权信息")
                tokens[mac]=token
            }
            tokens
        } catch(error: CloudFailure) {
            if(error.requiresLogin) throw error
            emptyMap()
        }
    }
    private fun request(path: String, parameters: JSONObject, session: JSONObject? = null, method: String = "POST"): Any? {
        val encrypted=YadeaCloudGateway.parameters(parameters)
        val request=CloudRequest(YadeaCloudConfiguration.baseUrl+path,method,headers(session),
            form=if(method == "POST") encrypted else null,query=if(method == "GET") encrypted else emptyMap(),encryptedResponse=true)
        return checked(http.exchange(request))
    }
    private fun headers(session: JSONObject?): Map<String,String> = linkedMapOf(
        "req-id" to UUID.randomUUID().toString(),"gatewayAppId" to YadeaCloudConfiguration.appId,
        "request-agent" to "2","loginId" to deviceId,"deviceId" to deviceId,"os" to "android","app-version" to "8.8.14",
        "device-brand" to Build.MANUFACTURER,"User-Agent" to "OpenRide/0.7.0"
    ).also { values -> session?.cloudString("token")?.let { values["Authorization"]="Bearer $it" } }
    private fun checked(reply: CloudHttpReply): Any? {
        val body=YadeaCloudGateway.response(reply)
        val code=body.cloudString("code")
        val success=if(body.has("success")) body.optBoolean("success") else code in listOf("0","200","000000")
        if(reply.status !in 200..299 || !success) throw CloudFailure(body.cloudString("msg")?.take(200) ?: "雅迪服务暂时不可用（HTTP ${reply.status}）",
            reply.status in listOf(401,403) || code in listOf("401","403","101000","100995","100996"))
        return body.opt("data")?.takeIf { it != JSONObject.NULL }
    }
}
