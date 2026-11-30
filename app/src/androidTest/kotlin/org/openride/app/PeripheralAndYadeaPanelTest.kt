package org.openride.app

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.*

@RunWith(AndroidJUnit4::class)
class PeripheralAndYadeaPanelTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun aimaPeripheralDeviceMenuNavigatesBetweenGroups() {
        setPeripheralPanel()

        compose.onNodeWithTag("peripheral_RGB 灯_单色灯颜色").assertExists()
        var selectedGroup = "RGB 灯"
        listOf(
            "矩阵灯" to "peripheral_矩阵灯_亮度",
            "仪表" to "peripheral_仪表_电压显示",
            "语音助手" to "peripheral_语音助手_工作模式",
            "雷达" to "peripheral_雷达_后方碰撞预警监测距离",
            "行车记录仪" to "peripheral_行车记录仪_前行车记录",
            "控制器" to "peripheral_控制器_母线电流上限",
        ).forEach { (group, formTag) ->
            compose.onNodeWithText("设备：$selectedGroup").performClick()
            compose.onNodeWithText(group).performClick()
            compose.onNodeWithTag(formTag).assertExists()
            compose.onNodeWithText("设备：$group").assertExists()
            selectedGroup = group
        }
    }

    @Test
    fun rgbColorEditorValidatesByteRangeAndDispatchesColors() {
        val requests = mutableListOf<FeatureRequest>()
        setPeripheralPanel(onAction = { requests += it })

        compose.onNodeWithTag("peripheral_RGB 灯_单色灯颜色").performClick()
        compose.onNodeWithTag("peripheralValue_0").performTextClearance()
        compose.onNodeWithTag("peripheralValue_0").performTextInput("256")
        compose.onNodeWithText("保存").assertIsNotEnabled()

        compose.onNodeWithTag("peripheralValue_0").performTextClearance()
        compose.onNodeWithTag("peripheralValue_0").performTextInput("255")
        compose.onNodeWithTag("peripheralValue_1").performTextClearance()
        compose.onNodeWithTag("peripheralValue_1").performTextInput("64")
        compose.onNodeWithTag("peripheralValue_2").performTextClearance()
        compose.onNodeWithTag("peripheralValue_2").performTextInput("12")
        compose.onNodeWithText("保存").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(advanced = AimaSettingAction.WritePeripheral(
                    AimaPeripheralSetting.Rgb(1, 1, listOf(255, 64, 12)),
                ))),
                requests.toList(),
            )
        }
    }

    @Test
    fun dvrShowsStoredValuesAndReadsSettingsOnRequest() {
        val requests = mutableListOf<FeatureRequest>()
        setPeripheralPanel(
            control = ControlSnapshot(
                address = address,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                dvr = AimaDvrSettings(mapOf(0 to 1, 32 to 2)),
            ),
            onAction = { requests += it },
        )
        choosePeripheralGroup("行车记录仪")

        compose.onNodeWithText("前行车记录：开启").assertExists()
        compose.onNodeWithText("前向碰撞预警：灵敏").assertExists()
        compose.onNodeWithText("读取设置").performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(advanced = AimaSettingAction.ReadDvr)), requests.toList())
        }
    }

    @Test
    fun controllerEditorIsDisabledUntilLimitsAreReadAndValidatesTheRange() {
        val requests = mutableListOf<FeatureRequest>()
        val control = mutableStateOf(
            ControlSnapshot(address = address, hasKey = true, protocol = VehicleProtocol.STANDARD),
        )
        compose.setContent {
            MaterialTheme {
                Surface {
                    Column {
                        AimaPeripheralPanel(control.value, enabled = true, onAction = { requests += it })
                    }
                }
            }
        }
        choosePeripheralGroup("控制器")

        compose.onNodeWithTag("peripheral_控制器_母线电流上限").assertIsNotEnabled()
        compose.onNodeWithText("读取参数范围").performClick()
        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(advanced = AimaSettingAction.ReadControllerLimits)), requests.toList())
        }

        compose.runOnIdle {
            control.value = control.value.copy(
                controllerLimits = AimaControllerLimits(listOf(10..20, 0..255, 0..255, 0..255)),
            )
            requests.clear()
        }
        compose.onNodeWithTag("peripheral_控制器_母线电流上限").assertIsEnabled().performClick()
        compose.onNodeWithText("10–20").assertExists()
        compose.onNodeWithTag("peripheralValue_0").performTextClearance()
        compose.onNodeWithTag("peripheralValue_0").performTextInput("21")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithTag("peripheralValue_0").performTextClearance()
        compose.onNodeWithTag("peripheralValue_0").performTextInput("20")
        compose.onNodeWithText("保存").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(advanced = AimaSettingAction.WritePeripheral(AimaPeripheralSetting.Controller(0, 20)))),
                requests.toList(),
            )
        }
    }

    @Test
    fun yadeaTtpScalarSettingUsesSelectedCommandAndValue() {
        val requests = mutableListOf<FeatureRequest>()
        setYadeaPanel(VehicleProtocol.YADEA_TTP, onAction = { requests += it })

        compose.onNodeWithText("功能：打开尾箱").assertExists()
        compose.onNodeWithTag("yadeaSettingEdit").performClick()
        compose.onNodeWithText("连接车辆并发送打开尾箱指令。").assertExists()
        compose.onNodeWithText("发送设置").assertExists()
        compose.onNodeWithText("发送设置").performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(yadea = YadeaSettingAction.Scalar(7, 0))), requests.toList())
        }
    }

    @Test
    fun yadeaClassicRgbAndDiagnosisDispatchTheirSpecificActions() {
        val requests = mutableListOf<FeatureRequest>()
        setYadeaPanel(VehicleProtocol.YADEA_CLASSIC, onAction = { requests += it })

        compose.onAllNodesWithText("氛围灯颜色").onFirst().performClick()
        compose.onAllNodesWithText("氛围灯颜色").assertCountEquals(2)
        compose.onNodeWithText("红色").assertExists()
        compose.onNodeWithTag("yadeaSettingValue_0").performTextClearance()
        compose.onNodeWithTag("yadeaSettingValue_0").performTextInput("25")
        compose.onNodeWithTag("yadeaSettingValue_1").performTextClearance()
        compose.onNodeWithTag("yadeaSettingValue_1").performTextInput("100")
        compose.onNodeWithTag("yadeaSettingValue_2").performTextClearance()
        compose.onNodeWithTag("yadeaSettingValue_2").performTextInput("250")
        compose.onNodeWithText("发送设置").performClick()
        compose.onNodeWithText("车辆自检").performClick()
        compose.onNodeWithText("发送设置").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(
                    FeatureRequest(yadea = YadeaSettingAction.ClassicColor(25, 100, 250)),
                    FeatureRequest(yadea = YadeaSettingAction.ClassicDiagnosis),
                ),
                requests.toList(),
            )
        }
    }

    @Test
    fun peripheralReadUsesSelectedRgbTargetAndShowsReturnedColor() {
        val requests = mutableListOf<FeatureRequest>()
        val read = AimaPeripheralRead(AimaPeripheralQuery.RGB, target = 3)
        setPeripheralPanel(
            control = ControlSnapshot(
                address = address,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                peripherals = mapOf(read to AimaPeripheralStatus.Rgb(3, red = 12, green = 34, blue = 56)),
            ),
            onAction = { requests += it },
        )

        compose.onNodeWithText("灯具：单色 RGB 灯").performClick()
        compose.onNodeWithText("Q3 RGB 灯").performClick()
        compose.onNodeWithText("颜色：R 12，G 34，B 56").assertExists()
        compose.onNodeWithText("读取当前设置").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(advanced = AimaSettingAction.ReadPeripheral(read))),
                requests.toList(),
            )
        }
    }

    @Test
    fun matrixReadSelectsStoredInformationForTheMatrixScreen() {
        val requests = mutableListOf<FeatureRequest>()
        val read = AimaPeripheralRead(AimaPeripheralQuery.MATRIX, target = 2, subtype = 2)
        setPeripheralPanel(
            control = ControlSnapshot(
                address = address,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                peripherals = mapOf(read to AimaPeripheralStatus.Matrix(storage = 1234)),
            ),
            onAction = { requests += it },
        )
        choosePeripheralGroup("矩阵灯")

        compose.onNodeWithText("灯板：矩阵屏").performClick()
        compose.onNodeWithText("读取内容：当前设置").performClick()
        compose.onNodeWithText("存储信息").performClick()
        compose.onNodeWithText("存储总容量：1234 KB").assertExists()
        compose.onNodeWithText("读取当前设置").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(advanced = AimaSettingAction.ReadPeripheral(read))),
                requests.toList(),
            )
        }
    }

    @Test
    fun radarReadShowsRangesAndDispatchesAReadRequest() {
        val requests = mutableListOf<FeatureRequest>()
        val read = AimaPeripheralRead(AimaPeripheralQuery.RADAR)
        setPeripheralPanel(
            control = ControlSnapshot(
                address = address,
                hasKey = true,
                protocol = VehicleProtocol.STANDARD,
                peripherals = mapOf(read to AimaPeripheralStatus.Radar(
                    distance = AimaPeripheralStatus.RadarRange(1.0, 8.0, 3.0, 2.5),
                    width = AimaPeripheralStatus.RadarRange(1.0, 8.0, 3.0, 4.0),
                    blindArea = AimaPeripheralStatus.RadarRange(1.0, 8.0, 3.0, 5.5),
                    sides = AimaPeripheralStatus.RadarRange(1.0, 8.0, 3.0, 6.0),
                    angle = AimaPeripheralStatus.RadarRange(10.0, 90.0, 45.0, 35.0),
                    brightness = 75,
                )),
            ),
            onAction = { requests += it },
        )
        choosePeripheralGroup("雷达")

        compose.onNodeWithText("监测距离：2.5 米（1.0–8.0 米）").assertExists()
        compose.onNodeWithText("探测角度：35.0°（10.0–90.0°）").assertExists()
        compose.onNodeWithText("后视镜亮度：75%").assertExists()
        compose.onNodeWithText("读取当前设置").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(advanced = AimaSettingAction.ReadPeripheral(read))),
                requests.toList(),
            )
        }
    }

    @Test
    fun drivingConditionsFormDispatchesSelectedWeatherAndRoad() {
        val requests = mutableListOf<FeatureRequest>()
        setPeripheralPanel(onAction = { requests += it })
        choosePeripheralGroup("自定义驾驶")

        compose.onNodeWithTag("peripheral_自定义驾驶_驾驶环境").performClick()
        compose.onNodeWithText("自动调节：关闭").performClick()
        compose.onNodeWithText("开启").performClick()
        compose.onNodeWithText("天气：关闭").performClick()
        compose.onNodeWithText("雨天").performClick()
        compose.onNodeWithText("路面：关闭").performClick()
        compose.onNodeWithText("山地路").performClick()
        compose.onNodeWithText("保存").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(advanced = AimaSettingAction.WritePeripheral(
                    AimaPeripheralSetting.DrivingConditions(automatic = true, weather = 2, road = 3),
                ))),
                requests.toList(),
            )
        }
    }

    @Test
    fun availableModesRequiresOneSelectionAndDispatchesTheChosenMode() {
        val requests = mutableListOf<FeatureRequest>()
        setPeripheralPanel(onAction = { requests += it })
        choosePeripheralGroup("自定义驾驶")
        compose.onNodeWithTag("peripheral_自定义驾驶_可用驾驶模式").performClick()

        listOf("ECO 经济", "Comfort 舒适", "Sport 运动", "X1 自定义", "X2 自定义").forEach { title ->
            compose.onNodeWithText("$title：开启").performClick()
            compose.onNodeWithText("关闭").performClick()
        }
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithText("X2 自定义：关闭").performClick()
        compose.onNodeWithText("开启").performClick()
        compose.onNodeWithText("保存").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(advanced = AimaSettingAction.WritePeripheral(
                    AimaPeripheralSetting.AvailableModes(
                        economy = false,
                        comfort = false,
                        sport = false,
                        custom1 = false,
                        custom2 = true,
                    ),
                ))),
                requests.toList(),
            )
        }
    }

    @Test
    fun yadeaAtmosphereEditorCombinesSixRgbInputsIntoTwoColors() {
        val requests = mutableListOf<FeatureRequest>()
        setYadeaPanel(VehicleProtocol.YADEA_TTP, onAction = { requests += it })

        compose.onNodeWithText("氛围灯").performClick()
        listOf("主颜色红色", "主颜色绿色", "主颜色蓝色", "副颜色红色", "副颜色绿色", "副颜色蓝色").forEach { label ->
            compose.onNodeWithText(label).assertExists()
        }
        listOf(18, 52, 86, 171, 205, 239).forEachIndexed { index, value ->
            compose.onNodeWithTag("yadeaSettingValue_${index + 1}").performScrollTo().performTextClearance()
            compose.onNodeWithTag("yadeaSettingValue_${index + 1}").performTextInput(value.toString())
        }
        compose.onNodeWithText("发送设置").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(FeatureRequest(yadea = YadeaSettingAction.Atmosphere(
                    mode = 0,
                    primary = 0x123456,
                    secondary = 0xABCDEF,
                    effect = 0,
                    operation = 0,
                ))),
                requests.toList(),
            )
        }
    }

    @Test
    fun yadeaVoltageSettingUsesTheSevenSdkValues() {
        val requests = mutableListOf<FeatureRequest>()
        setYadeaPanel(VehicleProtocol.YADEA_TTP, onAction = { requests += it })

        compose.onNodeWithText("功能：打开尾箱").performClick()
        compose.onNodeWithText("电压设置").performScrollTo().performClick()
        compose.onNodeWithText("功能：电压设置").assertExists()
        compose.onNodeWithTag("yadeaSettingEdit").performClick()
        compose.onNodeWithText("电压设置").assertExists()
        compose.onNodeWithText("设置值", substring = true).performClick()
        (0..6).forEach { compose.onNodeWithText(it.toString()).assertExists() }
        compose.onNodeWithText("6").performClick()
        compose.onNodeWithText("发送设置").performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(yadea = YadeaSettingAction.Scalar(198, 6))), requests.toList())
        }
    }

    @Test
    fun yadeaChargingPowerChoicesUseFiftyWattSteps() {
        val requests = mutableListOf<FeatureRequest>()
        setYadeaPanel(VehicleProtocol.YADEA_TTP, onAction = { requests += it })

        compose.onNodeWithText("功能：打开尾箱").performClick()
        compose.onNodeWithText("充电功率").performScrollTo().performClick()
        compose.onNodeWithTag("yadeaSettingEdit").performClick()
        compose.onNodeWithText("充电功率（W）：200").performClick()
        listOf("200", "550", "2000").forEach { compose.onNodeWithText(it).assertExists() }
        compose.onNodeWithText("237").assertDoesNotExist()
        compose.onNodeWithText("550").performClick()
        compose.onNodeWithText("发送设置").performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(yadea = YadeaSettingAction.Scalar(202, 550))), requests.toList())
        }
    }

    @Test
    fun featureRequestRequiresExactlyOneRequestKind() {
        assertEquals(FeatureRequest(feature = VehicleFeature.SEAT_LOCK, value = 1), FeatureRequest(VehicleFeature.SEAT_LOCK, 1))
        assertEquals(FeatureRequest(advanced = AimaSettingAction.ReadDvr), FeatureRequest(advanced = AimaSettingAction.ReadDvr))
        assertEquals(FeatureRequest(yadea = YadeaSettingAction.ClassicDiagnosis), FeatureRequest(yadea = YadeaSettingAction.ClassicDiagnosis))

        assertThrows(IllegalArgumentException::class.java) { FeatureRequest() }
        assertThrows(IllegalArgumentException::class.java) { FeatureRequest(value = 1) }
        assertThrows(IllegalArgumentException::class.java) {
            FeatureRequest(feature = VehicleFeature.SEAT_LOCK, value = 1, advanced = AimaSettingAction.ReadDvr)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FeatureRequest(advanced = AimaSettingAction.ReadDvr, yadea = YadeaSettingAction.ClassicDiagnosis)
        }
        assertThrows(IllegalArgumentException::class.java) {
            FeatureRequest(feature = VehicleFeature.SEAT_LOCK, yadea = YadeaSettingAction.ClassicDiagnosis)
        }
    }

    private fun setPeripheralPanel(
        control: ControlSnapshot = ControlSnapshot(
            address = address,
            hasKey = true,
            protocol = VehicleProtocol.STANDARD,
        ),
        onAction: (FeatureRequest) -> Unit = {},
    ) {
        compose.setContent {
            MaterialTheme {
                Surface {
                    Column {
                        AimaPeripheralPanel(control, enabled = true, onAction = onAction)
                    }
                }
            }
        }
    }

    private fun setYadeaPanel(protocol: VehicleProtocol, onAction: (FeatureRequest) -> Unit = {}) {
        compose.setContent {
            MaterialTheme {
                Surface {
                    Column(Modifier.padding(top = 48.dp)) {
                        YadeaAdvancedPanel(
                            control = ControlSnapshot(address = address, hasKey = true, protocol = protocol),
                            enabled = true,
                            onAction = onAction,
                        )
                    }
                }
            }
        }
    }

    private fun choosePeripheralGroup(group: String) {
        compose.onNodeWithText("设备：RGB 灯").performClick()
        compose.onNodeWithText(group).performClick()
    }

    private companion object {
        const val address = "02:11:22:33:44:55"
    }
}
