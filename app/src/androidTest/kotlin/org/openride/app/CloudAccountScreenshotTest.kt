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
