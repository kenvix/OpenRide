package org.openride.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openride.core.*
import java.io.ByteArrayOutputStream

@Composable
internal fun AimaPatternPanel(control: ControlSnapshot, enabled: Boolean, onAction: (FeatureRequest) -> Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val currentAddress by rememberUpdatedState(control.address)
    var small by remember(control.address) { mutableStateOf(true) }
    var loading by remember(control.address) { mutableStateOf(false) }
    var draft by remember(control.address) { mutableStateOf<MatrixImageDraft?>(null) }
    var failure by remember(control.address) { mutableStateOf<String?>(null) }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri != null) {
            val address=currentAddress
            val width=if(small) 19 else 32
            val height=if(small) 13 else 32
            loading=true
            failure=null
            scope.launch {
                try {
                    val image=withContext(Dispatchers.IO) {
                        val encoded=context.contentResolver.openInputStream(uri)?.use { input ->
                            val buffer=ByteArray(8192)
                            val output=ByteArrayOutputStream()
                            while(true) {
                                val count=input.read(buffer)
                                if(count < 0) break
                                require(output.size()+count <= 10*1024*1024) { "图片文件不能超过 10 MiB" }
                                output.write(buffer,0,count)
                            }
                            output.toByteArray()
                        } ?: error("无法读取图片")
                        decodeMatrixImage(encoded,width,height)
                    }
                    if(currentAddress == address) draft=image
                } catch(error: Exception) {
                    if(currentAddress == address) failure=error.message ?: "无法读取图片"
                } finally { if(currentAddress == address) loading=false }
            }
        }
    }
    Text("自定义图案",style=MaterialTheme.typography.titleMedium)
    if(control.uploadingPattern) {
        Text("正在发送图案：${control.patternProgress}%")
        LinearProgressIndicator(progress={control.patternProgress/100f},modifier=Modifier.fillMaxWidth())
        OutlinedButton(onClick={onAction(FeatureRequest(advanced=AimaSettingAction.StopPattern))},modifier=Modifier.testTag("patternCancel")) { Text("停止发送") }
    } else {
        ChoiceMenu("面板尺寸",if(small) "19 × 13" else "32 × 32",listOf("19 × 13","32 × 32"),enabled && !loading) { small=it == "19 × 13" }
        OutlinedButton(onClick={picker.launch(arrayOf("image/*"))},enabled=enabled && !loading,modifier=Modifier.testTag("patternImport")) { Text(if(loading) "正在读取图片" else "导入图片或 GIF") }
    }
    failure?.let { Text(it,color=MaterialTheme.colorScheme.error) }
    draft?.let { image ->
        var id by remember(image) { mutableStateOf((if(image.frames.size == 1) 0x9000 else 0xB000).toString()) }
        var gallery by remember(image) { mutableIntStateOf(0) }
        val ids=if(image.frames.size == 1) 0x9000..0xAFFF else 0xB000..0xCFFF
        val value=id.toIntOrNull()
        val names=listOf("常态图案","开机图案","关机图案")
        AlertDialog(onDismissRequest={draft=null},title={Text("发送自定义图案")},text={
            Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                Image(image.preview.asImageBitmap(),contentDescription="图案预览",modifier=Modifier.fillMaxWidth().height(160.dp))
                Text("${image.width} × ${image.height} · ${image.frames.size} 帧")
                ChoiceMenu("用途",names[gallery],names,enabled) { gallery=names.indexOf(it) }
                OutlinedTextField(value=id,onValueChange={id=it},label={Text("图案编号")},enabled=enabled,singleLine=true,
                    supportingText={Text("${ids.first}–${ids.last}；编号相同时替换原图案")},isError=value !in ids,
                    keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number),modifier=Modifier.testTag("patternId"))
            }
        },confirmButton={TextButton(onClick={
            draft=null
            onAction(FeatureRequest(advanced=AimaSettingAction.UploadPattern(AimaMatrixPattern(requireNotNull(value),image.width,image.height,image.frames,gallery))))
        },enabled=enabled && value in ids) { Text("发送至车辆") }},dismissButton={TextButton(onClick={draft=null}) { Text("取消") }})
    }
}
