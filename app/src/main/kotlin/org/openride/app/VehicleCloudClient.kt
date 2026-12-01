package org.openride.app

import org.json.JSONObject
import org.openride.core.VehicleBrand
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol

internal class CloudVehicleGrant(val id: String, val address: String, val name: String,
    val credentials: VehicleCredentials? = null, val unavailableReason: String? = null,
    val protocolOptions: Map<VehicleProtocol,VehicleCredentials> = emptyMap()) {
    init { require(address.isEmpty() || address.matches(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}"))) }
    override fun toString()="CloudVehicleGrant(name=$name)"
}

internal interface VehicleCloudClient {
    val brand: VehicleBrand
    val smsRetrySeconds: Int get()=60
    fun sendCode(phone: String)
    fun login(phone: String, code: String): JSONObject
    fun sendRegistrationCode(phone: String) = sendCode(phone)
    fun register(phone: String, code: String, password: String): JSONObject? = throw CloudFailure("该品牌暂不支持账号注册")
    fun vehicles(session: JSONObject): List<CloudVehicleGrant>
    fun refreshVehicles(session: JSONObject): List<CloudVehicleGrant> = vehicles(session)
    fun verifyCaptcha(challenge: CloudCaptchaChallenge, reply: CloudCaptchaReply): Boolean = false
    fun prepareBinding(session: JSONObject, code: String): CloudBindingPlan = throw CloudFailure("该品牌的首次账号绑定暂不可用")
    fun completeBinding(session: JSONObject, plan: CloudBindingPlan, credentials: VehicleCredentials?) {
        throw CloudFailure("该品牌的首次账号绑定暂不可用")
    }
}

internal class CloudBindingPlan(val code: String, val address: String, val name: String,
    val credentials: VehicleCredentials?, val data: JSONObject) {
    val requiresNearby: Boolean get()=credentials != null || data.optBoolean("verifyAdvertisement")
    override fun toString()="CloudBindingPlan(name=$name)"
}

internal fun requireCloudPhone(phone: String) { require(phone.matches(Regex("1[0-9]{10}"))) { "请输入正确的中国大陆手机号码" } }
internal fun requireCloudCode(code: String) { require(code.isNotBlank() && code.length <= 32) { "请输入短信验证码" } }
internal fun requireCloudPassword(password: String) { require(password.isNotBlank() && password.length <= 128) { "请输入有效的密码" } }
internal fun maskedPhone(phone: String)=if(phone.matches(Regex("[0-9]{11}"))) phone.take(3)+"****"+phone.takeLast(4) else "已登录账号"
internal fun cloudMac(value: String): String? {
    val compact=value.trim().replace(":","").replace("-","")
    return compact.takeIf { it.matches(Regex("(?i)[0-9a-f]{12}")) && !it.all { digit -> digit == '0' } && !it.all { digit -> digit == 'f' || digit == 'F' } }
        ?.chunked(2)?.joinToString(":")?.uppercase()
}
internal fun JSONObject.cloudString(name: String): String? = opt(name)?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotBlank() }
