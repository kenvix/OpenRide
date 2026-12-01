package org.openride.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol

@Composable
internal fun OfflineBindingDialog(vehicle: AssociatedVehicle, onDismiss: () -> Unit,
    onBind: (VehicleCredentials) -> Unit) {
    var protocol by remember { mutableStateOf(VehicleProtocol.STANDARD) }
    var secret by remember { mutableStateOf("") }
    var userId by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val standard=protocol in listOf(VehicleProtocol.STANDARD,VehicleProtocol.STANDARD_2_1)
    val local=protocol in listOf(VehicleProtocol.YADEA_CLASSIC,VehicleProtocol.YADEA_SCOOTER)
    val legacy=protocol in listOf(VehicleProtocol.V1,VehicleProtocol.V2,VehicleProtocol.V3_BIND)
    AlertDialog(onDismissRequest=onDismiss,title={Text("离线配对")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("${vehicle.name}\n${vehicle.address}")
            ChoiceMenu("车辆协议",protocol.cloudProtocolTitle,VehicleProtocol.entries.map { it.cloudProtocolTitle },true) { title ->
                protocol=VehicleProtocol.entries.first { it.cloudProtocolTitle == title }; secret=""; userId=""; error=null
            }
            Text(when {
                standard -> "请输入该车辆的出厂密钥 K0，并在配对时开启车辆电源、按住刹车完成验证。配对成功后，车主钥匙 K1 将加密保存在本机。"
                local -> "将按所选协议连接车辆并读取状态，成功后保存连接配置。"
                legacy -> "请输入该车辆的用户标识和蓝牙钥匙。"
                else -> "请输入该车辆有效的车主令牌。"
            })
            if(legacy) OutlinedTextField(value=userId,onValueChange={userId=it.trim()},label={Text("用户标识 UUID")},singleLine=true)
            if(!local) OutlinedTextField(value=secret,onValueChange={secret=it.trim()},
                label={Text(if(standard) "出厂密钥 K0" else if(legacy) "蓝牙钥匙" else "车主令牌")},
                visualTransformation=PasswordVisualTransformation(),singleLine=true)
            error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
        }
    },confirmButton={TextButton(onClick={
        val credentials=runCatching {
            if(standard) VehicleCredentials(protocol,k0=secret)
            else VehicleCredentials(protocol,userId.replace("-",""),secret)
        }.getOrNull()
        if(credentials == null) error="请输入与所选协议对应的完整密钥和用户标识"
        else onBind(credentials)
    },enabled=local || secret.isNotBlank()) { Text("配对并保存") }},
        dismissButton={TextButton(onClick=onDismiss) { Text("取消") }})
}
