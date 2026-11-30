package org.openride.app

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleBrand
import org.openride.core.VehicleProtocol
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class CloudAccountScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun capturesExpandedAccountPanelAndLoginDialog() {
        compose.setContent {
            MaterialTheme {
                Surface {
                    Column {
                        CloudAccountPanel(
                            accounts = emptyMap(),
                            associated = emptySet(),
                            enabled = true,
                            onSendCode = { _, _ -> },
                            onLogin = { _, _, _ -> },
                            onRefresh = {},
                            onLogout = {},
                            onAssociate = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("cloudAccounts").performClick()
        compose.onNodeWithText("官方账号：爱玛出行").assertExists()
        capture("cloud-account-expanded.png")

        compose.onNodeWithTag("cloudLogin").performClick()
        compose.onNodeWithTag("cloudPhone").assertExists()
        compose.onNodeWithTag("cloudCode").assertExists()
        capture("cloud-account-login.png")
    }

    @Test
    fun capturesCurrentVehicleProtocolAndAccountPanelPositionAboveKeyInfo() {
        val address = "02:00:00:00:07:01"
        val account = CloudAccountView(
            loggedIn = true,
            account = "138****8000",
            vehicles = listOf(
                CloudVehicleView(
                    "synthetic-cloud-vehicle",
                    address,
                    "合成云同步车辆",
                    saved = true,
                    protocols = listOf(VehicleProtocol.STANDARD, VehicleProtocol.STANDARD_2_1),
                    selectedProtocol = VehicleProtocol.STANDARD_2_1,
                ),
            ),
        )
        compose.setContent {
            MaterialTheme {
                RideScreen(
                    settings = RideSettings(selected = address),
                    vehicles = listOf(AssociatedVehicle(address, "合成蓝牙车辆")),
                    control = ControlSnapshot(address = address),
                    cloudContent = {
                        CloudAccountPanel(
                            accounts = mapOf(VehicleBrand.AIMA to account),
                            associated = setOf(address),
                            enabled = true,
                            onSendCode = { _, _ -> },
                            onLogin = { _, _, _ -> },
                            onRefresh = {},
                            onLogout = {},
                            onAssociate = {},
                            selectedAddress = address,
                        )
                    },
                )
            }
        }

        compose.onNodeWithTag("cloudAccounts").performScrollTo().performClick()
        compose.onNodeWithTag("cloudCurrentVehicle_$address").performScrollTo().assertTextEquals("当前车辆")
        compose.onNodeWithText("蓝牙协议：爱玛标准协议 2.1").assertExists()
        compose.onNodeWithTag("cloudVehicle_$address").assertDoesNotExist()
        val accountPanelTop = compose.onNodeWithTag("cloudCurrentVehicle_$address").getUnclippedBoundsInRoot().top.value
        val keyInfoTop = compose.onNodeWithText("车辆钥匙").getUnclippedBoundsInRoot().top.value
        assertTrue("The account panel should appear above the vehicle key information", accountPanelTop < keyInfoTop)
        capture("cloud-vehicle-current-protocol-position.png")
    }

    @Test
    fun capturesCaptchaPanelWithoutSubmittingVerification() {
        compose.setContent {
            MaterialTheme {
                CloudCaptchaDialog(
                    challenge = CloudCaptchaChallenge("captcha/yadea.html", id = "synthetic-screenshot-challenge"),
                    busy = false,
                    error = null,
                    onReply = { _, complete -> complete(false) },
                    onDismiss = {},
                )
            }
        }

        compose.onNodeWithText("安全验证").assertExists()
        compose.onNodeWithTag("cloudCaptcha").assertExists()
        Thread.sleep(4_000)
        capture("cloud-captcha-preview.png")
    }

    private fun capture(name: String) {
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(requireNotNull(context.getExternalFilesDir(null)), "cloud-account-test-screenshots")
        check(directory.isDirectory || directory.mkdirs())
        val destination = File(directory, name)
        FileOutputStream(destination).use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
        bitmap.recycle()
        assertTrue(destination.isFile && destination.length() > 0)
    }
}
