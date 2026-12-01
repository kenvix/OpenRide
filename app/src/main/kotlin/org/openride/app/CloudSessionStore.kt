package org.openride.app

import android.content.Context
import org.json.JSONObject
import org.openride.core.VehicleBrand

internal class CloudSessionStore(context: Context) {
    private val preferences=context.getSharedPreferences("cloud_accounts",Context.MODE_PRIVATE)
    private val cipher=BackupCompatibleCipher(context,"cloud_accounts","org.openride.cloud.accounts")
    fun read(brand: VehicleBrand): JSONObject? {
        val encoded=preferences.getString(brand.name,null) ?: return null
        val session=JSONObject(cipher.decrypt(encoded,brand.name))
        if(!encoded.startsWith("v2:")) save(brand,session)
        return session
    }
    fun save(brand: VehicleBrand, session: JSONObject) {
        val encrypted=cipher.encrypt(session.toString(),brand.name)
        check(preferences.edit().putString(brand.name,encrypted).commit()) { "无法保存登录状态" }
    }
    fun remove(brand: VehicleBrand) { check(preferences.edit().remove(brand.name).commit()) { "无法退出账号" } }

    fun migrateLegacy(): Int {
        val saved=preferences.all
        return VehicleBrand.entries.filter { saved.containsKey(it.name) && (saved[it.name] as? String)?.startsWith("v2:") != true }
            .count { runCatching { read(it) }.isFailure }
    }
}
