package org.openride.app

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleBrand
import org.openride.core.VehicleProtocol

@RunWith(AndroidJUnit4::class)
class CloudAccountPanelTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun phoneAndCodeValidationGateSendAndLoginCallbacks() {
        val sentPhones = mutableListOf<String>()
        val logins = mutableListOf<Pair<String, String>>()
        setLoginDialog(
            onSendCode = { sentPhones += it },
            onLogin = { phone, code -> logins += phone to code },
        )

        compose.onNodeWithTag("cloudSendCode").assertIsNotEnabled()
        compose.onNodeWithTag("cloudSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("cloudPhone").performTextInput("123")
        compose.onNodeWithTag("cloudSendCode").assertIsNotEnabled()
        compose.onNodeWithTag("cloudPhone").performTextClearance()
        compose.onNodeWithTag("cloudPhone").performTextInput(testPhone)
        compose.onNodeWithTag("cloudSendCode").assertIsEnabled().performClick()

        compose.onNodeWithTag("cloudCode").performTextInput(" ")
        compose.onNodeWithTag("cloudSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("cloudCode").performTextClearance()
        compose.onNodeWithTag("cloudCode").performTextInput("A".repeat(33))
        compose.onNodeWithTag("cloudSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("cloudCode").performTextClearance()
        compose.onNodeWithTag("cloudCode").performTextInput(testCode)
        compose.onNodeWithTag("cloudSubmit").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(listOf(testPhone), sentPhones)
            assertEquals(listOf(testPhone to testCode), logins)
        }
    }

    @Test
    fun registrationToggleShowsPasswordClearsInputsAndDispatchesSeparateCallbacks() {
        val sends = mutableListOf<String>()
        val logins = mutableListOf<Pair<String, String>>()
        val registrations = mutableListOf<Triple<String, String, String>>()
        setLoginDialog(
            onSendCode = { sends += "login:$it" },
            onLogin = { phone, code -> logins += phone to code },
            onSendRegistrationCode = { sends += "register:$it" },
            onRegister = { phone, code, password -> registrations += Triple(phone, code, password) },
        )

        compose.onNodeWithTag("cloudPhone").performTextInput(testPhone)
        compose.onNodeWithTag("cloudCode").performTextInput("135790")
        compose.onNodeWithTag("cloudSendCode").performClick()

        compose.onNodeWithTag("cloudRegister").performClick()
        compose.onNodeWithTag("cloudPassword").assertExists()
        compose.onNodeWithTag("cloudSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("cloudPassword").performTextInput("Synthetic-Cloud-Password-12")
        compose.onNodeWithTag("cloudSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("cloudCode").performTextInput("246810")
        compose.onNodeWithTag("cloudSendCode").performClick()
        compose.onNodeWithTag("cloudSubmit").assertIsEnabled().performClick()

        compose.onNodeWithTag("cloudRegister").performClick()
        compose.onNodeWithTag("cloudPassword").assertDoesNotExist()
        compose.onNodeWithTag("cloudSubmit").assertIsNotEnabled()
        compose.onNodeWithTag("cloudCode").performTextInput("987654")
        compose.onNodeWithTag("cloudSubmit").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(listOf("login:$testPhone", "register:$testPhone"), sends)
            assertEquals(
                listOf(Triple(testPhone, "246810", "Synthetic-Cloud-Password-12")),
                registrations,
            )
            assertEquals(listOf(testPhone to "987654"), logins)
        }
    }

    @Test
    fun sentCodeDisablesResendForSixtySeconds() {
        val account = mutableStateOf(CloudAccountView(codeSentAt = System.currentTimeMillis()))
        compose.setContent {
            MaterialTheme {
                CloudLoginDialog(
                    brand = VehicleBrand.AIMA,
                    account = account.value,
                    enabled = true,
                    onDismiss = {},
                    onSendCode = {},
                    onLogin = { _, _ -> },
                )
            }
        }

        compose.onNodeWithTag("cloudPhone").performTextInput(testPhone)
        compose.onNodeWithTag("cloudSendCode").assertIsNotEnabled()
        compose.onNodeWithText("秒后重新获取", substring = true).assertExists()

        compose.runOnIdle {
            account.value = CloudAccountView(codeSentAt = System.currentTimeMillis() - 60_001)
        }

        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithTag("cloudSendCode").assertIsEnabled() }.isSuccess
        }
        compose.onNodeWithTag("cloudSendCode").assertIsEnabled()
        compose.onNodeWithText("获取验证码").assertExists()
    }

    @Test
    fun busyLoginDisablesPhoneCodeSendSubmitAndDismissControls() {
        setLoginDialog(account = CloudAccountView(busy = true))

        compose.onNodeWithTag("cloudPhone").assertIsNotEnabled()
        compose.onNodeWithTag("cloudCode").assertIsNotEnabled()
        compose.onNodeWithTag("cloudSendCode").assertIsNotEnabled()
        compose.onNodeWithTag("cloudSubmit").assertIsNotEnabled()
        compose.onNodeWithText("取消").assertIsNotEnabled()
    }

    @Test
    fun brandSelectionDispatchesSendAndLoginForSelectedBrand() {
        val sent = mutableListOf<Pair<VehicleBrand, String>>()
        val logins = mutableListOf<Triple<VehicleBrand, String, String>>()
        setPanel(
            onSendCode = { brand, phone -> sent += brand to phone },
            onLogin = { brand, phone, code -> logins += Triple(brand, phone, code) },
        )

        compose.onNodeWithTag("cloudAccounts").performClick()
        compose.onNodeWithText("官方账号：爱玛出行").performClick()
        compose.onNodeWithText("雅迪智行").performClick()
        compose.onNodeWithTag("cloudLogin").assertIsEnabled().performClick()
        compose.onNodeWithTag("cloudPhone").performTextInput(testPhone)
        compose.onNodeWithTag("cloudCode").performTextInput(testCode)
        compose.onNodeWithTag("cloudSendCode").performClick()
        compose.onNodeWithTag("cloudSubmit").performClick()

        compose.runOnIdle {
            assertEquals(listOf(VehicleBrand.YADEA to testPhone), sent)
            assertEquals(listOf(Triple(VehicleBrand.YADEA, testPhone, testCode)), logins)
        }
    }

    @Test
    fun syncLogoutAndSavedVehicleSelectionDispatchCallbacks() {
        val firstAddress = "02:11:22:33:44:51"
        val secondAddress = "02:11:22:33:44:52"
        val unsupportedAddress = "02:11:22:33:44:53"
        val account = CloudAccountView(
            loggedIn = true,
            account = "138****8000",
            error = "测试同步错误",
            vehicles = listOf(
                CloudVehicleView("vehicle-one", firstAddress, "已关联车辆", saved = true),
                CloudVehicleView("vehicle-two", secondAddress, "可关联车辆", saved = true),
                CloudVehicleView("vehicle-three", unsupportedAddress, "暂不支持的车辆", saved = false, error = "该车型暂不支持云端钥匙"),
            ),
        )
        val refreshes = mutableListOf<VehicleBrand>()
        val logouts = mutableListOf<VehicleBrand>()
        val associations = mutableListOf<String>()
        setPanel(
            accounts = mapOf(VehicleBrand.AIMA to account),
            associated = setOf(firstAddress),
            onRefresh = { refreshes += it },
            onLogout = { logouts += it },
            onAssociate = { associations += it },
        )

        compose.onNodeWithTag("cloudAccounts").performClick()
        compose.onNodeWithText("测试同步错误").assertExists()
        compose.onNodeWithText("该车型暂不支持云端钥匙").assertExists()
        compose.onAllNodesWithText("钥匙已加密保存在本机").assertCountEquals(2)
        compose.onNodeWithTag("cloudVehicle_$firstAddress").assertTextContains("切换到此车辆").performClick()
        compose.onNodeWithTag("cloudVehicle_$secondAddress").assertTextContains("关联蓝牙车辆").performClick()
        compose.onNodeWithTag("cloudVehicle_$unsupportedAddress").assertDoesNotExist()
        compose.onNodeWithTag("cloudRefresh").performClick()
        compose.onNodeWithText("退出账号").performClick()

        compose.runOnIdle {
            assertEquals(listOf(firstAddress, secondAddress), associations)
            assertEquals(listOf(VehicleBrand.AIMA), refreshes)
            assertEquals(listOf(VehicleBrand.AIMA), logouts)
        }
    }

    @Test
    fun currentVehicleHasNoSelectionButtonAndProtocolChangesDispatch() {
        val currentAddress = "02:11:22:33:44:71"
        val otherAddress = "02:11:22:33:44:72"
        val unassociatedAddress = "02:11:22:33:44:73"
        val choices = mutableListOf<Triple<VehicleBrand, String, VehicleProtocol>>()
        val account = CloudAccountView(
            loggedIn = true,
            account = "138****8000",
            vehicles = listOf(
                CloudVehicleView(
                    "vehicle-current",
                    currentAddress,
                    "当前合成车辆",
                    saved = true,
                    protocols = listOf(VehicleProtocol.STANDARD, VehicleProtocol.STANDARD_2_1),
                    selectedProtocol = VehicleProtocol.STANDARD,
                ),
                CloudVehicleView("vehicle-other", otherAddress, "其他已关联车辆", saved = true),
                CloudVehicleView("vehicle-new", unassociatedAddress, "待关联车辆", saved = true),
            ),
        )
        setPanel(
            accounts = mapOf(VehicleBrand.AIMA to account),
            associated = setOf(currentAddress, otherAddress),
            selectedAddress = currentAddress,
            onChooseProtocol = { brand, id, protocol -> choices += Triple(brand, id, protocol) },
        )

        compose.onNodeWithTag("cloudAccounts").performClick()
        compose.onNodeWithTag("cloudCurrentVehicle_$currentAddress").assertTextEquals("当前车辆")
        compose.onNodeWithTag("cloudVehicle_$currentAddress").assertDoesNotExist()
        compose.onNodeWithTag("cloudVehicle_$otherAddress").assertTextContains("切换到此车辆")
        compose.onNodeWithTag("cloudVehicle_$unassociatedAddress").assertTextContains("关联蓝牙车辆")
        compose.onNodeWithText("蓝牙协议：爱玛标准协议").assertExists()
        compose.onNodeWithText("更改协议").performClick()
        compose.onNodeWithText("爱玛标准协议 2.1").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(Triple(VehicleBrand.AIMA, "vehicle-current", VehicleProtocol.STANDARD_2_1)),
                choices,
            )
        }
    }

    @Test
    fun busyAccountDisablesRefreshLogoutVehicleSelectionAndBrandMenu() {
        val address = "02:11:22:33:44:61"
        val account = CloudAccountView(
            loggedIn = true,
            account = "138****8000",
            busy = true,
            vehicles = listOf(CloudVehicleView("vehicle-busy", address, "忙碌车辆", saved = true)),
        )
        setPanel(accounts = mapOf(VehicleBrand.AIMA to account))

        compose.onNodeWithTag("cloudAccounts").performClick()
        compose.onNodeWithText("官方账号：爱玛出行").assertIsNotEnabled()
        compose.onNodeWithTag("cloudRefresh").assertIsNotEnabled()
        compose.onNodeWithTag("cloudVehicle_$address").assertIsNotEnabled()
        compose.onNodeWithText("退出账号").assertIsNotEnabled()
    }

    private fun setLoginDialog(
        account: CloudAccountView = CloudAccountView(),
        enabled: Boolean = true,
        onSendCode: (String) -> Unit = {},
        onLogin: (String, String) -> Unit = { _, _ -> },
        onSendRegistrationCode: (String) -> Unit = {},
        onRegister: (String, String, String) -> Unit = { _, _, _ -> },
    ) {
        compose.setContent {
            MaterialTheme {
                CloudLoginDialog(
                    brand = VehicleBrand.AIMA,
                    account = account,
                    enabled = enabled,
                    onDismiss = {},
                    onSendCode = onSendCode,
                    onLogin = onLogin,
                    onSendRegistrationCode = onSendRegistrationCode,
                    onRegister = onRegister,
                )
            }
        }
    }

    private fun setPanel(
        accounts: Map<VehicleBrand, CloudAccountView> = emptyMap(),
        associated: Set<String> = emptySet(),
        onSendCode: (VehicleBrand, String) -> Unit = { _, _ -> },
        onLogin: (VehicleBrand, String, String) -> Unit = { _, _, _ -> },
        onRefresh: (VehicleBrand) -> Unit = {},
        onLogout: (VehicleBrand) -> Unit = {},
        onAssociate: (String) -> Unit = {},
        onChooseProtocol: (VehicleBrand, String, VehicleProtocol) -> Unit = { _, _, _ -> },
        selectedAddress: String = "",
    ) {
        compose.setContent {
            MaterialTheme {
                Surface {
                    Column {
                        CloudAccountPanel(
                            accounts = accounts,
                            associated = associated,
                            enabled = true,
                            onSendCode = onSendCode,
                            onLogin = onLogin,
                            onRefresh = onRefresh,
                            onLogout = onLogout,
                            onAssociate = onAssociate,
                            onChooseProtocol = onChooseProtocol,
                            selectedAddress = selectedAddress,
                        )
                    }
                }
            }
        }
    }

    private companion object {
        const val testPhone = "13800138000"
        val testCode = "A".repeat(32)
    }
}
