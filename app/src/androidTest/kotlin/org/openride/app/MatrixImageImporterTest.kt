package org.openride.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.AimaMatrixPattern
import org.openride.core.AimaSettingAction
import org.openride.core.AimaPeripheralRead
import org.openride.core.AimaPeripheralQuery
import org.openride.core.AimaPeripheralStatus

@RunWith(AndroidJUnit4::class)
class MatrixImageImporterTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun staticPngIsQuantizedAndLetterboxedToTheSelectedMatrixSize() {
        val encoded = png(width = 4, height = 2, color = Color.rgb(40, 120, 200))

        val image = decodeMatrixImage(encoded, 19, 13)

        assertEquals(19, image.width)
        assertEquals(13, image.height)
        assertEquals(1, image.frames.size)
        assertEquals(1000, image.frames.single().durationMs)
        assertEquals(19 * 13, image.frames.single().colors.size)
        assertEquals(AimaMatrixPattern.colorIndex(40, 120, 200), image.frames.single().colors[6 * 19 + 9].toInt() and 255)
        assertEquals(Color.rgb(51, 102, 204), image.preview.getPixel(9, 6))
        assertEquals(Color.BLACK, image.preview.getPixel(0, 0))
    }

    @Test
    fun staticPngCanTargetTheSquareMatrixSize() {
        val image = decodeMatrixImage(png(width = 3, height = 2, color = Color.WHITE), 32, 32)

        assertEquals(32, image.width)
        assertEquals(32, image.height)
        assertEquals(32 * 32, image.frames.single().colors.size)
        assertEquals(215, image.frames.single().colors[16 * 32 + 16].toInt() and 255)
    }

    @Test
    fun importerRejectsUnsupportedOutputSizeAndImagesAbovePixelLimit() {
        assertThrows(IllegalArgumentException::class.java) {
            decodeMatrixImage(png(2, 2, Color.WHITE), 20, 13)
        }

        val oversized = png(width = 2049, height = 2049, color = Color.BLACK)
        val failure = assertThrows(IllegalArgumentException::class.java) {
            decodeMatrixImage(oversized, 19, 13)
        }
        assertTrue(failure.message.orEmpty().contains("419"))
    }

    @Test
    fun gifImporterPreservesFrameDelaysAndEnforcesThe127FrameLimit() {
        val decoded = decodeMatrixImage(gif(4, 11), 19, 13)

        assertEquals(2, decoded.frames.size)
        assertEquals(listOf(40, 110), decoded.frames.map { it.durationMs })
        assertEquals(127, gifFrameTimes(gif(*IntArray(127) { 1 }))?.size)
        assertThrows(IllegalArgumentException::class.java) {
            gifFrameTimes(gif(*IntArray(128) { 1 }))
        }
    }

    @Test
    fun gifParserRejectsTruncatedBlocks() {
        val complete = gif(4)
        val truncated = complete.copyOfRange(0, complete.size - 3)

        assertThrows(IllegalArgumentException::class.java) { gifFrameTimes(truncated) }
    }

    @Test
    fun patternPanelImportsImageValidatesIdAndDispatchesUpload() {
        val actions = mutableListOf<FeatureRequest>()
        val registry = TestResultRegistry()
        val owner = TestRegistryOwner(registry)
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                MaterialTheme {
                    Surface {
                        Column {
                            AimaPatternPanel(
                                control = ControlSnapshot(address = testAddress, hasKey = true),
                                enabled = true,
                                onAction = { actions += it },
                            )
                        }
                    }
                }
            }
        }

        compose.onNodeWithText("面板尺寸：19 × 13").assertExists()
        compose.onNodeWithTag("patternImport").assertIsEnabled().performClick()
        val testContext = InstrumentationRegistry.getInstrumentation().context
        val sampleId = testContext.resources.getIdentifier("matrix_sample", "drawable", testContext.packageName)
        assertTrue("androidTest matrix image resource must exist", sampleId != 0)
        compose.runOnIdle {
            registry.deliver(Uri.parse("android.resource://${testContext.packageName}/$sampleId"))
        }

        compose.waitUntil(timeoutMillis = 10_000) {
            compose.onAllNodesWithText("19 × 13 · 1 帧").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("patternId").performTextClearance()
        compose.onNodeWithTag("patternId").performTextInput("36863")
        compose.onNodeWithText("发送至车辆").assertIsNotEnabled()
        compose.onNodeWithTag("patternId").performTextClearance()
        compose.onNodeWithTag("patternId").performTextInput("45055")
        compose.onNodeWithText("用途：常态图案").performClick()
        compose.onNodeWithText("开机图案").performClick()
        compose.onNodeWithText("发送至车辆").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(1, actions.size)
            val action = actions.single().advanced as AimaSettingAction.UploadPattern
            assertEquals(0xAFFF, action.pattern.id)
            assertEquals(19, action.pattern.width)
            assertEquals(13, action.pattern.height)
            assertEquals(1, action.pattern.frames.size)
            assertEquals(1, action.pattern.gallery)
        }
    }

    @Test
    fun patternPanelShowsMatrixChoiceAndStopsAnActiveTransfer() {
        val actions = mutableListOf<FeatureRequest>()
        compose.setContent {
            MaterialTheme {
                Surface {
                    Column {
                        AimaPatternPanel(
                            control = ControlSnapshot(
                                address = testAddress,
                                hasKey = true,
                                uploadingPattern = true,
                                patternProgress = 37,
                            ),
                            enabled = true,
                            onAction = { actions += it },
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("正在发送图案：37%").assertExists()
        compose.onNodeWithTag("patternImport").assertDoesNotExist()
        compose.onNodeWithTag("patternCancel").assertIsEnabled().performClick()
        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(advanced = AimaSettingAction.StopPattern)), actions.toList())
        }
    }

    @Test
    fun patternPanelCanSelectSquareMatrixAndDisablesImportWithoutControlAccess() {
        compose.setContent {
            MaterialTheme {
                Surface {
                    Column {
                        AimaPatternPanel(
                            control = ControlSnapshot(address = testAddress, hasKey = true),
                            enabled = true,
                            onAction = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithText("面板尺寸：19 × 13").assertIsEnabled().performClick()
        compose.onNodeWithText("32 × 32").assertExists()
        compose.onNodeWithText("32 × 32").performClick()
        compose.onNodeWithText("面板尺寸：32 × 32").assertExists()
        compose.onNodeWithTag("patternImport").assertIsEnabled()
    }

    @Test
    fun patternImportIsDisabledWithoutVehicleControlAccess() {
        compose.setContent {
            MaterialTheme {
                Surface {
                    Column {
                        AimaPatternPanel(
                            control = ControlSnapshot(address = testAddress),
                            enabled = false,
                            onAction = {},
                        )
                    }
                }
            }
        }

        compose.onNodeWithTag("patternImport").assertIsNotEnabled()
    }

    private fun png(width: Int, height: Int, color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            return java.io.ByteArrayOutputStream().use { output ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun gif(vararg delayCentiseconds: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        output.write("GIF89a".toByteArray(Charsets.US_ASCII))
        output.write(byteArrayOf(1, 0, 1, 0, 0x80.toByte(), 0, 0))
        output.write(byteArrayOf(0, 0, 0, 255.toByte(), 0, 0))
        delayCentiseconds.forEachIndexed { index, delay ->
            output.write(byteArrayOf(0x21, 0xF9.toByte(), 4, 0, delay.toByte(), (delay ushr 8).toByte(), 0, 0))
            output.write(byteArrayOf(0x2C, 0, 0, 0, 0, 1, 0, 1, 0, 0))
            output.write(byteArrayOf(2, 2, (if (index % 2 == 0) 0x44 else 0x4C).toByte(), 1, 0))
        }
        output.write(0x3B)
        return output.toByteArray()
    }

    private class TestResultRegistry : ActivityResultRegistry() {
        private var activeRequestCode: Int? = null

        override fun <I, O> onLaunch(
            requestCode: Int,
            contract: ActivityResultContract<I, O>,
            input: I,
            options: ActivityOptionsCompat?,
        ) {
            activeRequestCode = requestCode
        }

        fun deliver(uri: Uri) {
            val requestCode = requireNotNull(activeRequestCode)
            dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
        }
    }

    private class TestRegistryOwner(
        override val activityResultRegistry: ActivityResultRegistry,
    ) : ActivityResultRegistryOwner

    private companion object {
        const val testAddress = "02:11:22:33:44:55"
    }
}
