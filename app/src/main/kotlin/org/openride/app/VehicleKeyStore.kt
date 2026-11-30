package org.openride.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import org.openride.core.AimaProtocol
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class VehicleKeyStore(context: Context) {
    private val preferences = context.getSharedPreferences("vehicle_keys",Context.MODE_PRIVATE)
    private val alias = "org.openride.vehicle.keys"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias,null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun has(address: String): Boolean = preferences.contains(address.uppercase())
    fun read(address: String): VehicleCredentials? {
        val encoded = preferences.getString(address.uppercase(),null) ?: return null
        val bytes = Base64.decode(encoded,Base64.NO_WRAP)
        require(bytes.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOf(12)))
        cipher.updateAAD(address.uppercase().toByteArray())
        return parse(cipher.doFinal(bytes.copyOfRange(12,bytes.size)).toString(Charsets.UTF_8),address)
    }
    fun import(address: String, json: String) {
        val credentials = parse(json,address)
        val clean = JSONObject().put("protocol",credentials.protocol.name).put("userId",credentials.userId)
            .put("bluetoothKey",credentials.bluetoothKey).put("bluetoothMac",address.uppercase())
            .put("k0",credentials.k0).put("k1",credentials.k1).put("bindingType",credentials.bindingType).toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key()); cipher.updateAAD(address.uppercase().toByteArray())
        val bytes = cipher.iv + cipher.doFinal(clean.toByteArray())
        check(preferences.edit().putString(address.uppercase(),Base64.encodeToString(bytes,Base64.NO_WRAP)).commit()) { "无法保存车辆钥匙" }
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
    fun remove(address: String) { check(preferences.edit().remove(address.uppercase()).remove("attempted_${address.uppercase()}").remove("last_${address.uppercase()}").commit()) }
    fun attempted(address: String) = preferences.getBoolean("attempted_${address.uppercase()}",false)
    fun setAttempted(address: String, value: Boolean) {
        check(preferences.edit().putBoolean("attempted_${address.uppercase()}",value).commit())
    }
    fun lastAttempt(address: String) = preferences.getLong("last_${address.uppercase()}",0)
    fun recordAttempt(address: String) { check(preferences.edit().putLong("last_${address.uppercase()}",System.currentTimeMillis()).commit()) }
}
