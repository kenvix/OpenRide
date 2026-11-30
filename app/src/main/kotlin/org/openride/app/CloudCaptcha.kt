package org.openride.app

import org.json.JSONObject
import java.util.UUID

internal data class CloudCaptchaChallenge(val asset: String, val id: String = UUID.randomUUID().toString(),
    val createdAt: Long = System.currentTimeMillis())
internal class CloudCaptchaRequired(val challenge: CloudCaptchaChallenge) : Exception("请完成安全验证")

internal class CloudCaptchaReply(val data: Any, val callback: String) {
    companion object {
        fun parse(message: String): CloudCaptchaReply {
            require(message.length in 1..65536)
            val json=JSONObject(message)
            val data=json.get("data")
            require(data != JSONObject.NULL)
            val callback=json.getString("callback")
            require(callback.length in 1..128)
            return CloudCaptchaReply(data,callback)
        }
    }
    override fun toString()="CloudCaptchaReply()"
}
