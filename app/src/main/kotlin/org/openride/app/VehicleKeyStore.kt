package org.openride.app

import android.content.Context
import org.json.JSONObject
import org.openride.core.AimaProtocol
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol

internal class VehicleKeyStore(context: Context) {
    private val preferences = context.getSharedPreferences("vehicle_keys",Context.MODE_PRIVATE)
    private val cipher=BackupCompatibleCipher(context,"vehicle_keys","org.openride.vehicle.keys")
    fun has(address: String): Boolean = preferences.contains(address.uppercase())
    fun read(address: String): VehicleCredentials? {
        val encoded = preferences.getString(address.uppercase(),null) ?: return null
        val credentials=parse(cipher.decrypt(encoded,address.uppercase()),address)
        if(!encoded.startsWith("v2:")) save(address,credentials)
        return credentials
    }
    fun import(address: String, json: String) {
        val credentials = parse(json,address)
        val clean = JSONObject().put("protocol",credentials.protocol.name).put("userId",credentials.userId)
            .put("bluetoothKey",credentials.bluetoothKey).put("bluetoothMac",address.uppercase())
            .put("k0",credentials.k0).put("k1",credentials.k1).put("bindingType",credentials.bindingType).toString()
        val encrypted=cipher.encrypt(clean,address.uppercase())
        check(preferences.edit().putString(address.uppercase(),encrypted).commit()) { "无法保存车辆钥匙" }
    }
    private fun parse(json: String, address: String): VehicleCredentials {
        require(json.length in 1..8192) { "车辆钥匙文件过大" }
        val value = JSONObject(json)
        require(value.getString("bluetoothMac").equals(address,true)) { "钥匙文件中的蓝牙地址与当前车辆不同" }
        val protocol = when(value.optString("protocol",value.optString("type"))) {
            "1", "V1" -> AimaProtocol.V1
            "2", "V2" -> AimaProtocol.V2
            "3", "V3_BIND" -> AimaProtocol.V3_BIND
            "STANDARD" -> AimaProtocol.STANDARD
            "STANDARD_2_1" -> AimaProtocol.STANDARD_2_1
            "YADEA_TTP" -> VehicleProtocol.YADEA_TTP
            "YADEA_CLASSIC" -> VehicleProtocol.YADEA_CLASSIC
            "YADEA_SCOOTER" -> VehicleProtocol.YADEA_SCOOTER
            "YADEA_SCOOTER_TTP" -> VehicleProtocol.YADEA_SCOOTER_TTP
            else -> error("无法识别车辆协议类型")
        }
        val user = value.optString("userId",value.optString("uuid")).replace("-","")
        val binding = if(value.has("bindingType")) value.get("bindingType").let {
            require(it is Int && it in 0..7) { "无法识别雅迪绑定类型" }; it
        } else 1
        return VehicleCredentials(protocol,user,value.optString("bluetoothKey",value.optString("ownerToken")),
            value.optString("k0").takeIf { it.isNotBlank() && it != "null" },value.optString("k1").takeIf { it.isNotBlank() && it != "null" },binding)
    }
    fun save(address: String, credentials: VehicleCredentials) {
        import(address,JSONObject().put("protocol",credentials.protocol.name).put("bluetoothMac",address)
            .put("userId",credentials.userId).put("bluetoothKey",credentials.bluetoothKey).put("k0",credentials.k0).put("k1",credentials.k1)
            .put("bindingType",credentials.bindingType).toString())
    }
    fun export(address: String, name: String): String {
        val credentials=read(address) ?: error("当前车辆尚未保存钥匙")
        return JSONObject().put("formatVersion",1).put("vehicleName",name)
            .put("bluetoothMac",address.uppercase()).put("protocol",credentials.protocol.name)
            .put("userId",credentials.userId).put("bluetoothKey",credentials.bluetoothKey)
            .put("k0",credentials.k0).put("k1",credentials.k1).put("bindingType",credentials.bindingType).toString(2)
    }
    fun addresses(): List<String> = preferences.all.keys.filter { cloudMac(it) == it }.sorted()
    fun migrateLegacy(): Int {
        val saved=preferences.all
        return addresses().filter { (saved[it] as? String)?.startsWith("v2:") != true }
            .count { runCatching { read(it) }.isFailure }
    }
    fun remove(address: String) { check(preferences.edit().remove(address.uppercase()).remove("attempted_${address.uppercase()}").remove("last_${address.uppercase()}").commit()) }
    fun attempted(address: String) = preferences.getBoolean("attempted_${address.uppercase()}",false)
    fun resetAutomaticAttempt(address: String) {
        check(preferences.edit().putBoolean("attempted_${address.uppercase()}",false).remove("last_${address.uppercase()}").commit())
    }
    fun setAttempted(address: String, value: Boolean) {
        check(preferences.edit().putBoolean("attempted_${address.uppercase()}",value).commit())
    }
    fun lastAttempt(address: String) = preferences.getLong("last_${address.uppercase()}",0)
    fun recordAttempt(address: String) { check(preferences.edit().putLong("last_${address.uppercase()}",System.currentTimeMillis()).commit()) }
}
