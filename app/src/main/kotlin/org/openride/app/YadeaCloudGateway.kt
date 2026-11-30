package org.openride.app

import android.util.Base64
import org.json.JSONObject
import java.net.URLDecoder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

internal object YadeaCloudGateway {
    fun parameters(parameters: JSONObject, now: Long = System.currentTimeMillis()): Map<String,String> {
        require(now > 0)
        val data=JSONObject(parameters.toString()).put("_gateway","True")
        val plaintext="gatewayTimestamp=$now&json=$data"
        val cipher=Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(YadeaCloudConfiguration.gatewayKey.toByteArray(Charsets.UTF_8),"AES"))
        val encrypted=Base64.encodeToString(cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)),Base64.NO_WRAP)
        return linkedMapOf("gatewaySign" to encrypted,"gatewayTimestamp" to now.toString())
    }
    fun response(reply: CloudHttpReply): JSONObject {
        if(reply.status in listOf(401,403)) throw CloudFailure("登录已过期，请重新登录",true)
        val raw=reply.rawBody ?: return reply.body
        return try {
            val encoded=if('%' in raw) URLDecoder.decode(raw.trim(),"UTF-8") else raw.trim()
            require(encoded.length <= 2*1024*1024)
            val cipher=Cipher.getInstance("AES/ECB/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(YadeaCloudConfiguration.gatewayKey.toByteArray(Charsets.UTF_8),"AES"))
            JSONObject(cipher.doFinal(Base64.decode(encoded,Base64.DEFAULT)).toString(Charsets.UTF_8))
        } catch(_: Exception) { throw CloudFailure("雅迪服务返回的数据无法读取，请稍后重试") }
    }
}
