package org.openride.app

import org.json.JSONObject
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

internal data class CloudRequest(
    val url: String,
    val method: String = "POST",
    val headers: Map<String,String> = emptyMap(),
    val json: Any? = null,
    val form: Map<String,String>? = null,
    val query: Map<String,String> = emptyMap(),
    val encryptedResponse: Boolean = false,
) {
    override fun toString()="CloudRequest(method=$method)"
}

internal class CloudHttpReply(val status: Int, val body: JSONObject, val rawBody: String? = null)
internal fun interface CloudHttp { fun exchange(request: CloudRequest): CloudHttpReply }
internal class CloudFailure(message: String, val requiresLogin: Boolean = false, val retryAfterSeconds: Int? = null) : Exception(message)

internal class AndroidCloudHttp : CloudHttp {
    override fun exchange(request: CloudRequest): CloudHttpReply {
        require(request.method in listOf("GET","POST") && (request.json == null || request.form == null))
        require(request.json == null || request.json is JSONObject || request.json is JSONArray)
        val uri=URI(request.url)
        require(uri.scheme == "https" && uri.userInfo == null && uri.fragment == null && uri.host != null)
        val query=encode(request.query)
        val url=URI(request.url+if(query.isEmpty()) "" else (if(uri.rawQuery == null) "?" else "&")+query).toURL()
        val connection=url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=15_000
            connection.readTimeout=20_000
            connection.requestMethod=request.method
            connection.setRequestProperty("Accept","application/json")
            request.headers.forEach { (name,value) ->
                require(!name.contains('\r') && !name.contains('\n') && !value.contains('\r') && !value.contains('\n'))
                connection.setRequestProperty(name,value)
            }
            val content=request.json?.toString() ?: request.form?.let(::encode)
            if(content != null) {
                require(request.method == "POST")
                connection.doOutput=true
                connection.setRequestProperty("Content-Type",if(request.json != null) "application/json; charset=UTF-8" else "application/x-www-form-urlencoded; charset=UTF-8")
                val bytes=content.toByteArray(StandardCharsets.UTF_8)
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            val status=connection.responseCode
            if(status in 300..399) throw CloudFailure("服务器要求重新登录",true)
            val stream=if(status in 200..299) connection.inputStream else connection.errorStream
            val bytes=stream?.use { input ->
                val output=ByteArrayOutputStream()
                val buffer=ByteArray(8192)
                while(true) {
                    val count=input.read(buffer)
                    if(count < 0) break
                    if(count == 0) continue
                    if(output.size()+count > 2*1024*1024) throw CloudFailure("服务器返回的数据过大")
                    output.write(buffer,0,count)
                }
                output.toByteArray()
            } ?: byteArrayOf()
            val text=bytes.toString(StandardCharsets.UTF_8)
            val body=runCatching { JSONObject(text) }.getOrNull()
            if(body == null && request.encryptedResponse && text.isNotBlank()) return CloudHttpReply(status,JSONObject(),text)
            if(body == null) throw CloudFailure("服务器暂时无法处理请求（HTTP $status）",status in listOf(401,403))
            return CloudHttpReply(status,body)
        } catch(error: CloudFailure) { throw error }
        catch(_: java.net.SocketTimeoutException) { throw CloudFailure("连接超时，请稍后重试") }
        catch(_: javax.net.ssl.SSLException) { throw CloudFailure("无法建立安全连接，请检查网络与手机时间") }
        catch(_: java.io.IOException) { throw CloudFailure("无法连接服务器，请检查网络") }
        finally { connection.disconnect() }
    }

    companion object {
        fun encode(values: Map<String,String>): String = values.entries.joinToString("&") {
            URLEncoder.encode(it.key,"UTF-8")+"="+URLEncoder.encode(it.value,"UTF-8")
        }
    }
}
