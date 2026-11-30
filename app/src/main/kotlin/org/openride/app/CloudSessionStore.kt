package org.openride.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import org.openride.core.VehicleBrand
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class CloudSessionStore(context: Context) {
    private val preferences=context.getSharedPreferences("cloud_accounts",Context.MODE_PRIVATE)
    private val alias="org.openride.cloud.accounts"
    private fun key(): SecretKey = synchronized(keyLock) {
        val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias,null) as? SecretKey)?.let { return@synchronized it }
        KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    fun read(brand: VehicleBrand): JSONObject? {
        val encoded=preferences.getString(brand.name,null) ?: return null
        val bytes=Base64.decode(encoded,Base64.NO_WRAP)
        require(bytes.size > 28)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key(),GCMParameterSpec(128,bytes.copyOf(12)))
        cipher.updateAAD(brand.name.toByteArray(Charsets.UTF_8))
        return JSONObject(cipher.doFinal(bytes.copyOfRange(12,bytes.size)).toString(Charsets.UTF_8))
    }
    fun save(brand: VehicleBrand, session: JSONObject) {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key())
        cipher.updateAAD(brand.name.toByteArray(Charsets.UTF_8))
        val encrypted=cipher.iv+cipher.doFinal(session.toString().toByteArray(Charsets.UTF_8))
        check(preferences.edit().putString(brand.name,Base64.encodeToString(encrypted,Base64.NO_WRAP)).commit()) { "无法保存登录状态" }
    }
    fun remove(brand: VehicleBrand) { check(preferences.edit().remove(brand.name).commit()) { "无法退出账号" } }

    private companion object { val keyLock=Any() }
}
