package org.openride.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.openride.core.VehicleBrand
import org.openride.core.VehicleProtocol

internal val VehicleBrand.cloudTitle: String get()=when(this) { VehicleBrand.AIMA -> "爱玛出行"; VehicleBrand.YADEA -> "雅迪智行" }

@Composable
internal fun CloudAccountPanel(accounts: Map<VehicleBrand,CloudAccountView>, associated: Set<String>, enabled: Boolean,
    onSendCode: (VehicleBrand,String) -> Unit, onLogin: (VehicleBrand,String,String) -> Unit,
    onRefresh: (VehicleBrand) -> Unit, onLogout: (VehicleBrand) -> Unit, onAssociate: (String) -> Unit,
    onChooseProtocol: (VehicleBrand,String,VehicleProtocol) -> Unit = { _,_,_ -> },
    onCaptchaReply: (VehicleBrand,CloudCaptchaReply,(Boolean) -> Unit) -> Unit = { _,_,done -> done(false) },
    onCancelCaptcha: (VehicleBrand) -> Unit = {}, selectedAddress: String = "",
    onPrepareBinding: (VehicleBrand,String) -> Unit = { _,_ -> }, onBind: (VehicleBrand) -> Unit = {},
    onCancelBinding: (VehicleBrand) -> Unit = {}, onBindingProtocol: (VehicleBrand,VehicleProtocol) -> Unit = { _,_ -> },
    onSendRegistrationCode: (VehicleBrand,String) -> Unit = { _,_ -> },
    onRegister: (VehicleBrand,String,String,String) -> Unit = { _,_,_,_ -> }) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var brandName by rememberSaveable { mutableStateOf(VehicleBrand.AIMA.name) }
    var loginDialog by remember { mutableStateOf(false) }
    var bindingDialog by remember { mutableStateOf(false) }
    val brand=VehicleBrand.valueOf(brandName)
    val account=accounts[brand] ?: CloudAccountView()
    LaunchedEffect(account.loggedIn) { if(account.loggedIn) loginDialog=false }
    OutlinedCard(modifier=Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            TextButton(onClick={expanded=!expanded},modifier=Modifier.fillMaxWidth().testTag("cloudAccounts")) { Text("账号登录与车辆同步") }
            if(expanded) {
                ChoiceMenu("官方账号",brand.cloudTitle,VehicleBrand.entries.map { it.cloudTitle },enabled && !account.busy) { title ->
                    brandName=VehicleBrand.entries.first { it.cloudTitle == title }.name
                }
                Text("登录后自动获取已绑定车辆和蓝牙钥匙。",style=MaterialTheme.typography.bodyMedium)
                if(account.loggedIn) {
                    Text("已登录：${account.account}")
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick={onRefresh(brand)},enabled=enabled && !account.busy,modifier=Modifier.testTag("cloudRefresh")) { Text("同步车辆") }
                        TextButton(onClick={onLogout(brand)},enabled=enabled && !account.busy) { Text("退出账号") }
                    }
                    OutlinedButton(onClick={onCancelBinding(brand);bindingDialog=true},enabled=enabled && !account.busy) { Text("首次绑定新车辆") }
                    Text("退出账号后，已保存的车辆钥匙仍可离线使用。移除车辆可同时移除本机钥匙。",style=MaterialTheme.typography.bodySmall)
                } else Button(onClick={loginDialog=true},enabled=enabled && !account.busy,modifier=Modifier.testTag("cloudLogin")) { Text("登录${brand.cloudTitle}") }
                if(account.busy) LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
                account.error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                account.message?.let { Text(it,style=MaterialTheme.typography.bodyMedium) }
                account.vehicles.forEach { vehicle ->
                    HorizontalDivider()
                    Text(vehicle.name,style=MaterialTheme.typography.titleSmall)
                    if(vehicle.address.isNotEmpty()) Text(vehicle.address,style=MaterialTheme.typography.bodySmall)
                    Text(if(vehicle.saved) "钥匙已加密保存在本机" else vehicle.error ?: "尚未取得钥匙",style=MaterialTheme.typography.bodySmall)
                    if(vehicle.protocols.isNotEmpty()) {
                        var choosing by remember(brand,vehicle.id) { mutableStateOf(false) }
                        Row(Modifier.fillMaxWidth(),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                            Text("蓝牙协议：${vehicle.selectedProtocol?.cloudProtocolTitle ?: "未选择"}",modifier=Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                            if(vehicle.protocols.size > 1 || vehicle.selectedProtocol == null) Box {
                                TextButton(onClick={choosing=true},enabled=enabled && !account.busy) { Text(if(vehicle.selectedProtocol == null) "选择协议" else "更改协议") }
                                DropdownMenu(expanded=choosing,onDismissRequest={choosing=false}) {
                                    vehicle.protocols.forEach { protocol ->
                                        DropdownMenuItem(text={Text(protocol.cloudProtocolTitle)},enabled=enabled && !account.busy && protocol != vehicle.selectedProtocol,
                                            onClick={choosing=false;onChooseProtocol(brand,vehicle.id,protocol)})
                                    }
                                }
                            }
                        }
                    }
                    if(vehicle.saved) {
                        if(vehicle.address.equals(selectedAddress,true) && associated.any { it.equals(vehicle.address,true) }) {
                            Text("当前车辆",style=MaterialTheme.typography.labelLarge,color=MaterialTheme.colorScheme.primary,
                                modifier=Modifier.testTag("cloudCurrentVehicle_${vehicle.address}"))
                        } else OutlinedButton(onClick={onAssociate(vehicle.address)},enabled=enabled && !account.busy,
                            modifier=Modifier.testTag("cloudVehicle_${vehicle.address}")) {
                            Text(if(associated.any { it.equals(vehicle.address,true) }) "切换到此车辆" else "关联蓝牙车辆")
                        }
                    }
                }
            }
        }
    }
    if(loginDialog && !account.loggedIn) {
        CloudLoginDialog(brand,account,enabled,onDismiss={onCancelCaptcha(brand);loginDialog=false},
            onSendCode={onSendCode(brand,it)},onLogin={phone,code -> onLogin(brand,phone,code)},
            onSendRegistrationCode={onSendRegistrationCode(brand,it)},onRegister={phone,code,password -> onRegister(brand,phone,code,password)})
    }
    if(bindingDialog && account.loggedIn) {
        var code by remember(brand) { mutableStateOf("") }
        AlertDialog(onDismissRequest={if(!account.busy) {bindingDialog=false;onCancelBinding(brand)}},
            title={Text("绑定新车辆到${brand.cloudTitle}")},text={
                Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text("当前账号：${account.account}")
                    if(account.binding == null) OutlinedTextField(value=code,onValueChange={code=it},
                        label={Text(if(brand == VehicleBrand.YADEA) "车辆蓝牙地址" else "车辆激活码")},enabled=!account.busy)
                    else {
                        Text(account.binding.name)
                        if(account.binding.address.isNotEmpty()) Text(account.binding.address)
                        account.binding.credentials?.takeIf { it.k0 != null }?.let { credentials ->
                            val protocols=listOf(VehicleProtocol.STANDARD,VehicleProtocol.STANDARD_2_1)
                            ChoiceMenu("蓝牙协议",credentials.protocol.cloudProtocolTitle,protocols.map { it.cloudProtocolTitle },!account.busy) { title ->
                                onBindingProtocol(brand,protocols.first { it.cloudProtocolTitle == title })
                            }
                        }
                        Text(if(brand == VehicleBrand.YADEA && account.binding.data.optBoolean("verifyAdvertisement"))
                            "确认绑定后，请在 20 秒内开启车辆电源。"
                            else "请在车辆旁操作，开启车辆电源，并按车型要求完成现场验证。")
                    }
                    account.error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
                    if(account.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },confirmButton={TextButton(onClick={
                if(account.binding == null) onPrepareBinding(brand,code)
                else { bindingDialog=false;onBind(brand) }
            },enabled=!account.busy && (account.binding != null || code.isNotBlank())) { Text(if(account.binding == null) "查询车辆" else "绑定到当前账号") }},
            dismissButton={TextButton(onClick={bindingDialog=false;onCancelBinding(brand)},enabled=!account.busy) { Text("取消") }})
    }
    account.captcha?.let { challenge ->
        key(challenge.id) { CloudCaptchaDialog(challenge,account.busy,account.error,
            onReply={ reply,done -> onCaptchaReply(brand,reply,done) },onDismiss={onCancelCaptcha(brand)}) }
    }
}

internal val VehicleProtocol.cloudProtocolTitle: String get()=when(this) {
    VehicleProtocol.STANDARD -> "爱玛标准协议"
    VehicleProtocol.STANDARD_2_1 -> "爱玛标准协议 2.1"
    VehicleProtocol.V1 -> "爱玛 V1"
    VehicleProtocol.V2 -> "爱玛 V2"
    VehicleProtocol.V3_BIND -> "爱玛 V3Bind"
    VehicleProtocol.YADEA_TTP -> "雅迪 TTP"
    VehicleProtocol.YADEA_CLASSIC -> "雅迪 Classic"
    VehicleProtocol.YADEA_SCOOTER -> "雅迪踏板车 UART"
    VehicleProtocol.YADEA_SCOOTER_TTP -> "雅迪踏板车 TTP"
}

@Composable
internal fun CloudLoginDialog(brand: VehicleBrand, account: CloudAccountView, enabled: Boolean,
    onDismiss: () -> Unit, onSendCode: (String) -> Unit, onLogin: (String,String) -> Unit,
    onSendRegistrationCode: (String) -> Unit = {}, onRegister: (String,String,String) -> Unit = { _,_,_ -> }) {
    var phone by remember(brand) { mutableStateOf("") }
    var code by remember(brand) { mutableStateOf("") }
    var registration by remember(brand) { mutableStateOf(false) }
    var password by remember(brand) { mutableStateOf("") }
    LaunchedEffect(account.registrationCompleted) {
        if(account.registrationCompleted) { registration=false;password="";code="" }
    }
    var remaining by remember(account.codeSentAt,account.codeRetryAt) { mutableLongStateOf(0) }
    LaunchedEffect(account.codeSentAt,account.codeRetryAt) {
        do {
            val retryAt=if(account.codeRetryAt > 0) account.codeRetryAt else account.codeSentAt+60_000
            remaining=((retryAt-System.currentTimeMillis()+999)/1000).coerceIn(0,3600)
            if(remaining > 0) delay(1000)
        } while(remaining > 0)
    }
    val validPhone=runCatching { requireCloudPhone(phone) }.isSuccess
    val validCode=runCatching { requireCloudCode(code) }.isSuccess
    AlertDialog(onDismissRequest={if(!account.busy) onDismiss()},title={Text((if(registration) "注册" else "登录")+brand.cloudTitle)},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(if(registration) "创建${brand.cloudTitle}账号，密码仅用于本次注册请求。" else "使用该官方应用的账号登录，同步账号下已绑定的车辆。")
            Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked=registration,onCheckedChange={registration=it;code="";password=""},
                    enabled=enabled && !account.busy,modifier=Modifier.testTag("cloudRegister"))
                Text("注册新账号")
            }
            if(registration) OutlinedTextField(value=password,onValueChange={password=it},label={Text("设置密码")},singleLine=true,
                visualTransformation=androidx.compose.ui.text.input.PasswordVisualTransformation(),enabled=enabled && !account.busy,
                keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Password),modifier=Modifier.testTag("cloudPassword"))
            OutlinedTextField(value=phone,onValueChange={phone=it.trim()},label={Text("手机号码")},singleLine=true,
                enabled=enabled && !account.busy,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Phone),modifier=Modifier.testTag("cloudPhone"))
            OutlinedTextField(value=code,onValueChange={code=it.trim()},label={Text("短信验证码")},singleLine=true,
                enabled=enabled && !account.busy,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.NumberPassword),modifier=Modifier.testTag("cloudCode"))
            OutlinedButton(onClick={if(registration) onSendRegistrationCode(phone) else onSendCode(phone)},enabled=enabled && !account.busy && validPhone && remaining == 0L,
                modifier=Modifier.testTag("cloudSendCode")) { Text(if(remaining > 0) "$remaining 秒后重新获取" else "获取验证码") }
            account.error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
            account.message?.let { Text(it) }
            if(account.busy) LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
        }
    },confirmButton={TextButton(onClick={if(registration) onRegister(phone,code,password) else onLogin(phone,code)},
        enabled=enabled && !account.busy && validPhone && validCode && (!registration || runCatching { requireCloudPassword(password) }.isSuccess),
        modifier=Modifier.testTag("cloudSubmit")) { Text(if(registration) "注册账号" else "登录并同步车辆") }},dismissButton={TextButton(onClick=onDismiss,enabled=!account.busy) { Text("取消") }})
}
