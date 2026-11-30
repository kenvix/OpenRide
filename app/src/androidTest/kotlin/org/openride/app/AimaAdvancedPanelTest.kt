package org.openride.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.AimaNfcSettings
import org.openride.core.AimaSettingAction
import org.openride.core.AimaSoundSettings
import org.openride.core.VehicleProtocol
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class AimaAdvancedPanelTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun nfcReadAndAddUsesNextAvailableLearningSlot() {
        val actions = mutableListOf<FeatureRequest>()
        setVehicleScreen(
            ControlSnapshot(
                address = testAddress,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                nfc = AimaNfcSettings(listOf(nfcId), 0),
            ),
            onAction = { actions += it },
        )
        expandVehicleFeatures()

        compose.onNodeWithTag("nfcRead").performScrollTo().performClick()
        compose.onNodeWithTag("nfcAdd").performScrollTo().performClick()
        compose.onNodeWithTag("nfcLearn").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(
                    FeatureRequest(advanced = AimaSettingAction.ReadNfc),
                    FeatureRequest(advanced = AimaSettingAction.LearnNfc(2)),
                ),
                actions.toList(),
            )
        }
    }

    @Test
    fun addingIsDisabledWhenThreeNfcKeysAreRegistered() {
        setVehicleScreen(
            ControlSnapshot(
                address = testAddress,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                nfc = AimaNfcSettings(listOf(nfcId, secondNfcId, thirdNfcId), 0),
            ),
        )
        expandVehicleFeatures()

        compose.onNodeWithTag("nfcAdd").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("nfcLearn").assertDoesNotExist()
    }

    @Test
    fun busyNfcLearningCanBeStopped() {
        val actions = mutableListOf<FeatureRequest>()
        setVehicleScreen(
            ControlSnapshot(
                address = testAddress,
                hasKey = true,
                busy = true,
                protocol = VehicleProtocol.STANDARD,
                learningNfc = true,
            ),
            busy = true,
            onAction = { actions += it },
        )
        expandVehicleFeatures()

        compose.onNodeWithTag("nfcCancel").performScrollTo().assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(advanced = AimaSettingAction.StopNfc)), actions.toList())
        }
    }

    @Test
    fun deletingNfcKeyRequiresConfirmation() {
        val actions = mutableListOf<FeatureRequest>()
        setVehicleScreen(
            ControlSnapshot(
                address = testAddress,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                nfc = AimaNfcSettings(listOf(nfcId, secondNfcId), 1),
            ),
            onAction = { actions += it },
        )
        expandVehicleFeatures()

        compose.onAllNodesWithText("删除").assertCountEquals(2).get(1).performScrollTo().performClick()
        compose.onNodeWithText("删除 NFC 钥匙").assertExists()
        compose.runOnIdle { assertEquals(emptyList<FeatureRequest>(), actions.toList()) }
        compose.onAllNodesWithText("删除").assertCountEquals(3).get(2).performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(advanced = AimaSettingAction.DeleteNfc(secondNfcId))),
                actions.toList(),
            )
        }
    }

    @Test
    fun soundReadButtonDispatchesReadRequest() {
        val actions = mutableListOf<FeatureRequest>()
        setVehicleScreen(
            ControlSnapshot(address = testAddress, hasKey = true, protocol = VehicleProtocol.STANDARD),
            onAction = { actions += it },
        )
        expandVehicleFeatures()

        compose.onNodeWithTag("soundRead").performScrollTo().performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(advanced = AimaSettingAction.ReadSound)), actions.toList())
        }
    }

    @Test
    fun soundEditorMapsDisplayedVolumeAndOnlyChangesSupportedEventBits() {
        val actions = mutableListOf<FeatureRequest>()
        val original = AimaSoundSettings(
            effectId = 3,
            volume = 2,
            eggEnabled = false,
            supportedEvents = 0b0101,
            enabledEvents = 0b0001,
        )
        setVehicleScreen(
            ControlSnapshot(
                address = testAddress,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                sound = original,
            ),
            onAction = { actions += it },
        )
        expandVehicleFeatures()
        compose.onNodeWithTag("soundEdit").performScrollTo().performClick()

        compose.onNodeWithTag("soundEffect").performTextClearance()
        compose.onNodeWithTag("soundEffect").performTextInput("12")
        compose.onNodeWithTag("soundVolume").assertTextContains("3")
        compose.onNodeWithTag("soundVolume").performTextClearance()
        compose.onNodeWithTag("soundVolume").performTextInput("5")
        compose.onNodeWithText("关机音效").assertDoesNotExist()
        compose.onNodeWithText("快捷按键音效").assertDoesNotExist()
        clickSwitchNear("报警音效")
        compose.onNodeWithTag("soundSave").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(
                    FeatureRequest(
                        advanced = AimaSettingAction.WriteSound(
                            AimaSoundSettings(
                                effectId = 12,
                                volume = 4,
                                eggEnabled = false,
                                supportedEvents = 0b0101,
                                enabledEvents = 0b0101,
                            ),
                        ),
                    ),
                ),
                actions.toList(),
            )
        }
    }

    @Test
    fun soundVolumeOutsideOneThroughFiveDisablesSave() {
        setVehicleScreen(
            ControlSnapshot(
                address = testAddress,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                sound = AimaSoundSettings(effectId = 3, volume = 2, eggEnabled = false),
            ),
        )
        expandVehicleFeatures()
        compose.onNodeWithTag("soundEdit").performScrollTo().performClick()

        compose.onNodeWithTag("soundVolume").performTextClearance()
        compose.onNodeWithTag("soundVolume").performTextInput("0")
        compose.onNodeWithTag("soundSave").assertIsNotEnabled()
        compose.onNodeWithTag("soundVolume").performTextClearance()
        compose.onNodeWithTag("soundVolume").performTextInput("6")
        compose.onNodeWithTag("soundSave").assertIsNotEnabled()
    }

    @Test
    fun soundEditorCanPreviewChangedEffect() {
        val actions = mutableListOf<FeatureRequest>()
        setVehicleScreen(
            ControlSnapshot(
                address = testAddress,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                sound = AimaSoundSettings(effectId = 3, volume = 2, eggEnabled = false),
            ),
            onAction = { actions += it },
        )
        expandVehicleFeatures()
        compose.onNodeWithTag("soundEdit").performScrollTo().performClick()
        compose.onNodeWithTag("soundEffect").performTextClearance()
        compose.onNodeWithTag("soundEffect").performTextInput("12")

        compose.onNodeWithText("试听音效").performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(advanced = AimaSettingAction.PlaySound(12))), actions.toList())
        }
    }

    @Test
    fun olderSoundReplyShowsPreviewWithoutEditableVolumeSettings() {
        val actions = mutableListOf<FeatureRequest>()
        setVehicleScreen(
            ControlSnapshot(
                address = testAddress,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                sound = AimaSoundSettings(effectId = 7, volume = null, eggEnabled = false),
            ),
            onAction = { actions += it },
        )
        expandVehicleFeatures()
        compose.onNodeWithText("音效 7 · 车辆未提供音量设置").performScrollTo().assertExists()
        compose.onNodeWithTag("soundEdit").performScrollTo().performClick()

        compose.onNodeWithText("该车辆仅返回音效编号，可试听对应音效。").assertExists()
        compose.onNodeWithTag("soundVolume").assertDoesNotExist()
        compose.onNodeWithTag("soundSave").assertIsNotEnabled()
        compose.onNodeWithText("试听音效").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(advanced = AimaSettingAction.PlaySound(7))), actions.toList())
        }
    }

    private fun clickSwitchNear(label: String) {
        compose.waitForIdle()
        val labelY = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.center.y
        val matcher = isToggleable()
        val nodes = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()
        val index = nodes.indices.minByOrNull { position ->
            abs(nodes[position].boundsInRoot.center.y - labelY)
        } ?: error("No toggle was found near $label")
        compose.onAllNodes(matcher, useUnmergedTree = true).get(index).performClick()
    }

    private fun setVehicleScreen(
        control: ControlSnapshot,
        busy: Boolean = false,
        onAction: (FeatureRequest) -> Unit = {},
    ) {
        val settings = RideSettings(selected = testAddress)
        compose.setContent {
            OpenRideTheme(settings.copy(dynamicColor = false)) {
                RideScreen(
                    settings = settings,
                    vehicles = listOf(AssociatedVehicle(testAddress, "测试车辆")),
                    busy = busy,
                    control = control,
                    onFeatureAction = onAction,
                )
            }
        }
    }

    private fun expandVehicleFeatures() {
        compose.onNodeWithTag("vehicleFeatures").performScrollTo().performClick()
    }

    private companion object {
        const val testAddress = "02:11:22:33:44:55"
        const val nfcId = "01020304"
        const val secondNfcId = "AABBCCDD"
        const val thirdNfcId = "11223344"
    }
}
