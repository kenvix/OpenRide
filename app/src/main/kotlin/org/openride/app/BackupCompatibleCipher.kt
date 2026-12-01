package org.openride.app

import android.content.Context
import android.system.Os
import android.util.AtomicFile
import android.util.Base64
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal class BackupCompatibleCipher(private val context: Context, private val namespace: String,
    private val legacyAlias: String) {
    fun encrypt(plain: String, identity: String): String {
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,storageKey(context,true))
        cipher.updateAAD("$namespace:$identity".toByteArray(Charsets.UTF_8))
        return "v2:"+Base64.encodeToString(cipher.iv+cipher.doFinal(plain.toByteArray(Charsets.UTF_8)),Base64.NO_WRAP)
    }

    fun decrypt(encoded: String, identity: String): String {
        val modern=encoded.startsWith("v2:")
        val bytes=Base64.decode(if(modern) encoded.removePrefix("v2:") else encoded,Base64.NO_WRAP)
        require(bytes.size > 28) { "保存的加密数据格式无效" }
        val key=if(modern) storageKey(context,false) else {
            val store=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            store.getKey(legacyAlias,null) as? SecretKey ?: throw IOException("缺少原设备的加密密钥")
        }
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,key,GCMParameterSpec(128,bytes.copyOf(12)))
        cipher.updateAAD((if(modern) "$namespace:$identity" else identity).toByteArray(Charsets.UTF_8))
        return cipher.doFinal(bytes.copyOfRange(12,bytes.size)).toString(Charsets.UTF_8)
    }

    companion object {
        const val KEY_PATH="credentials/storage.key"
        @Synchronized private fun storageKey(context: Context, create: Boolean): SecretKey {
            val file=File(context.filesDir,KEY_PATH)
            val atomic=AtomicFile(file)
            val bytes=if(file.exists() || File(file.path+".bak").exists()) atomic.readFully() else {
                if(!create) throw IOException("备份中缺少应用加密密钥，请恢复完整应用数据")
                check(file.parentFile!!.mkdirs() || file.parentFile!!.isDirectory)
                Os.chmod(file.parentFile!!.absolutePath,448)
                val generated=ByteArray(32).also { SecureRandom().nextBytes(it) }
                val stream=atomic.startWrite()
                try { stream.write(generated); atomic.finishWrite(stream) }
                catch(error: Exception) { atomic.failWrite(stream); throw error }
                generated
            }
            require(bytes.size == 32) { "应用加密密钥格式无效" }
            Os.chmod(file.absolutePath,384)
            return SecretKeySpec(bytes,"AES").also { bytes.fill(0) }
        }
    }
}
