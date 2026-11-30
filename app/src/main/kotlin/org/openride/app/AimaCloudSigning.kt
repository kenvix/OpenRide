package org.openride.app

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

internal object AimaCloudSigning {
    private const val secret="doTVIzldF06eFQf0vBIinsZS3piuFEMJ"
    private const val alphabet="1234567890qwertyuiopasdfghjklzxcvbnmQWERTYUIOPASDFGHJKLZXCVBNM"
    private val random=SecureRandom()
    fun nonce()=buildString { repeat(20) { append(alphabet[random.nextInt(alphabet.length)]) } }
    fun body(path: String, data: JSONObject?, now: Long = System.currentTimeMillis(), nonce: String = nonce()): JSONObject {
        require(path.startsWith("/") && now > 0 && nonce.length == 20)
        val values=sortedMapOf<String,Any>()
        data?.keys()?.forEach { name -> values[name]=data.get(name) }
        values.remove("sign")
        values["timestamp"]=now.toString()
        values["nonce"]=nonce
        val slash=path.indexOf('/',1)
        require(slash >= 0)
        values["url"]=path.substring(slash)
        val input=buildString {
            append(secret)
            values.forEach { (key,value) ->
                if(value !is JSONObject && value !is JSONArray) { append(key); append(if(value == JSONObject.NULL) "null" else value.toString()) }
            }
            append(secret)
        }
        val signature=MessageDigest.getInstance("SHA-1").digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02X".format(Locale.ROOT,it.toInt() and 255) }
        return JSONObject().also { result -> values.forEach { (name,value) -> result.put(name,value) }; result.put("sign",signature) }
    }
}
