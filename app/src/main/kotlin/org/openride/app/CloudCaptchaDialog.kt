package org.openride.app

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

internal class CloudCaptchaBridge(private val submit: (CloudCaptchaReply,(Boolean) -> Unit) -> Unit,
    private val result: (String,Boolean) -> Unit, private val failed: () -> Unit) {
    private val main=Handler(Looper.getMainLooper())
    @JavascriptInterface fun postMessage(message: String) {
        val reply=runCatching { CloudCaptchaReply.parse(message) }.getOrNull()
        main.post {
            if(reply == null) failed()
            else submit(reply) { accepted -> main.post { result(reply.callback,accepted) } }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun CloudCaptchaDialog(challenge: CloudCaptchaChallenge, busy: Boolean, error: String?,
    onReply: (CloudCaptchaReply,(Boolean) -> Unit) -> Unit, onDismiss: () -> Unit) {
    val web=remember(challenge.id) { AtomicReference<WebView?>(null) }
    var failure by remember(challenge.id) { mutableStateOf<String?>(null) }
    var loading by remember(challenge.id) { mutableStateOf(true) }
    val currentReply by rememberUpdatedState(onReply)
    DisposableEffect(challenge.id) { onDispose {
        web.getAndSet(null)?.let { view -> view.stopLoading(); view.removeJavascriptInterface("getVerifyResult"); view.destroy() }
    } }
    Dialog(onDismissRequest={if(!busy) onDismiss()},properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(shape=MaterialTheme.shapes.extraLarge,modifier=Modifier.fillMaxWidth().widthIn(max=560.dp).padding(16.dp)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text("安全验证",style=MaterialTheme.typography.titleLarge)
                Text("请按提示完成验证，验证通过后继续获取短信验证码。")
                AndroidView(modifier=Modifier.fillMaxWidth().heightIn(min=260.dp,max=440.dp).height(340.dp).testTag("cloudCaptcha"),factory={ context ->
                    WebView(context).apply {
                        web.set(this)
                        settings.javaScriptEnabled=true
                        settings.domStorageEnabled=true
                        settings.allowFileAccess=false
                        settings.allowContentAccess=false
                        settings.mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        settings.setSupportMultipleWindows(false)
                        settings.useWideViewPort=true
                        settings.loadWithOverviewMode=true
                        addJavascriptInterface(CloudCaptchaBridge({ reply, done -> currentReply(reply,done) },{ callback,accepted ->
                            val name=JSONObject.quote(callback)
                            web.get()?.evaluateJavascript("if(typeof window[$name]==='function'){window[$name]($accepted);delete window[$name];}",null)
                        },{ failure="验证组件返回了无效数据，请重新加载" }),"getVerifyResult")
                        webViewClient=object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String?) { loading=false }
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = request.isForMainFrame
                            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                if(request.isForMainFrame) { failure="无法加载安全验证，请检查网络后重试"; loading=false }
                            }
                            override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                if(request.isForMainFrame) { failure="安全验证服务暂时不可用"; loading=false }
                            }
                        }
                        require(challenge.asset.matches(Regex("[a-zA-Z0-9_/-]+\\.html")) && !challenge.asset.contains(".."))
                        loadUrl("file:///android_asset/${challenge.asset}")
                    }
                })
                if(loading || busy) LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
                (failure ?: error)?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                    TextButton(onClick={failure=null;loading=true;web.get()?.reload()},enabled=!busy) { Text("重新加载") }
                    TextButton(onClick=onDismiss,enabled=!busy) { Text("取消") }
                }
            }
        }
    }
}
