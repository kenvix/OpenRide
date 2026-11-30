package org.openride.app

import android.media.MediaMetadataRetriever
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openride.core.*
import java.io.ByteArrayOutputStream

@Composable
internal fun AimaAudioPanel(control: ControlSnapshot, enabled: Boolean, onAction: (FeatureRequest) -> Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val currentAddress by rememberUpdatedState(control.address)
    var loading by remember(control.address) { mutableStateOf(false) }
    var content by remember(control.address) { mutableStateOf<ByteArray?>(null) }
    var duration by remember(control.address) { mutableIntStateOf(0) }
    var target by remember(control.address) { mutableIntStateOf(1) }
    var upgraded by remember(control.address) { mutableStateOf(false) }
    var error by remember(control.address) { mutableStateOf<String?>(null) }
    val targets=mapOf(1 to "开机音效",2 to "关机音效",3 to "报警音效",4 to "快捷按键音效")
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri != null) {
            val address=currentAddress
            loading=true
            error=null
            scope.launch {
                try {
                    val audio=withContext(Dispatchers.IO) {
                        val bytes=context.contentResolver.openInputStream(uri)?.use { input ->
                            val output=ByteArrayOutputStream()
                            val buffer=ByteArray(4096)
                            while(true) {
                                val count=input.read(buffer)
                                if(count < 0) break
                                require(output.size()+count <= 102400) { "音频文件不能超过 100 KiB" }
                                output.write(buffer,0,count)
                            }
                            output.toByteArray()
                        } ?: error("无法读取音频文件")
                        require(bytes.isNotEmpty()) { "音频文件为空" }
                        val retriever=MediaMetadataRetriever()
                        val tenths=try {
                            retriever.setDataSource(context,uri)
                            val milliseconds=retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                                ?: error("无法读取音频时长")
                            require(milliseconds in 100..25500) { "音频时长须为 0.1 至 25.5 秒" }
                            (milliseconds/100).toInt()
                        } finally { retriever.release() }
                        bytes to tenths
                    }
                    if(currentAddress == address) { content=audio.first; duration=audio.second }
                } catch(failure: Exception) {
                    if(currentAddress == address) error=when(failure) {
                        is IllegalArgumentException, is IllegalStateException -> failure.message ?: "无法读取音频文件"
                        else -> "无法读取音频文件"
                    }
                } finally { if(currentAddress == address) loading=false }
            }
        }
    }
    Text("自定义音效",style=MaterialTheme.typography.titleMedium)
    if(control.uploadingAudio) {
        Text("正在发送音效：${control.audioProgress}%")
        LinearProgressIndicator(progress={control.audioProgress/100f},modifier=Modifier.fillMaxWidth())
        OutlinedButton(onClick={onAction(FeatureRequest(advanced=AimaSettingAction.StopAudio))},modifier=Modifier.testTag("audioCancel")) { Text("停止发送") }
    } else OutlinedButton(onClick={picker.launch(arrayOf("audio/mpeg"))},enabled=enabled && !loading,modifier=Modifier.testTag("audioImport")) { Text(if(loading) "正在读取音频" else "导入 MP3 音效") }
    error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
    content?.let { bytes ->
        AlertDialog(onDismissRequest={content=null},title={Text("发送自定义音效")},text={
            Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Text("${bytes.size} 字节 · ${duration/10.0} 秒")
                ChoiceMenu("用途",targets.getValue(target),targets.values.toList(),enabled) { title -> target=targets.entries.first { it.value == title }.key }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    Text("升级版声音模块",modifier=Modifier.weight(1f))
                    Switch(checked=upgraded,onCheckedChange={upgraded=it},enabled=enabled)
                }
                Text("选择车辆使用的声音模块版本。升级版模块会在传输完成后执行写入确认。")
            }
        },confirmButton={TextButton(onClick={
            content=null
            onAction(FeatureRequest(advanced=AimaSettingAction.UploadSound(AimaAudioClip(bytes,target,duration,upgraded))))
        },enabled=enabled) { Text("发送至车辆") }},dismissButton={TextButton(onClick={content=null}) { Text("取消") }})
    }
}
