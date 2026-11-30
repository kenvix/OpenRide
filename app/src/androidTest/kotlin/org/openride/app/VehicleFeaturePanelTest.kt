package org.openride.app

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.AimaProtocol
import org.openride.core.FeatureValue
import org.openride.core.VehicleFeature
import org.openride.core.VehicleProtocol

@RunWith(AndroidJUnit4::class)
class VehicleFeaturePanelTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun standardProtocolExpandsAndCollapsesSupportedGroups() {
        setVehicleScreen(AimaProtocol.STANDARD)

        compose.onNodeWithText("防盗与电源").assertDoesNotExist()
        expandVehicleFeatures()

        listOf("防盗与电源", "灯光", "骑行辅助", "便捷功能").forEach { group ->
            compose.onNodeWithText(group).assertExists()
        }
        compose.onNodeWithTag("vehicleFeatures").performScrollTo().performClick()
        compose.onNodeWithText("防盗与电源").assertDoesNotExist()
    }

    @Test
    fun legacyProtocolShowsOnlyNativeFeatures() {
        setVehicleScreen(AimaProtocol.V2)
        expandVehicleFeatures()

        val nativeFeatures = setOf(
            VehicleFeature.SEAT_LOCK,
            VehicleFeature.BOOT_LOCK,
            VehicleFeature.NATIVE_SENSING,
            VehicleFeature.AUTO_POWER_OFF,
        )
        nativeFeatures.forEach { feature ->
            compose.onNodeWithTag("feature_${feature.name}").assertExists()
        }
        VehicleFeature.entries.filterNot { it in nativeFeatures }.forEach { feature ->
            compose.onNodeWithTag("feature_${feature.name}").assertDoesNotExist()
        }
        compose.onNodeWithText("便捷功能").assertExists()
        compose.onNodeWithText("防盗与电源").assertExists()
        compose.onNodeWithText("灯光").assertDoesNotExist()
        compose.onNodeWithText("骑行辅助").assertDoesNotExist()

        compose.onNodeWithTag("feature_AUTO_POWER_OFF").performScrollTo().performClick()
        compose.onNodeWithText("5分钟").assertExists()
        compose.onNodeWithTag("featureRead").assertDoesNotExist()
    }

    @Test
    fun yadeaProtocolShowsOnlySeatLockFeature() {
        setVehicleScreen(VehicleProtocol.YADEA_TTP)
        expandVehicleFeatures()

        compose.onNodeWithTag("feature_SEAT_LOCK").assertExists()
        VehicleFeature.entries.filter { it != VehicleFeature.SEAT_LOCK }.forEach { feature ->
            compose.onNodeWithTag("feature_${feature.name}").assertDoesNotExist()
        }
        compose.onNodeWithText("便捷功能").assertExists()
        compose.onNodeWithText("防盗与电源").assertDoesNotExist()
        compose.onNodeWithText("灯光").assertDoesNotExist()
        compose.onNodeWithText("骑行辅助").assertDoesNotExist()
    }

    @Test
    fun yadeaClassicShowsOnlySeatLockFeature() {
        setVehicleScreen(VehicleProtocol.YADEA_CLASSIC)
        expandVehicleFeatures()

        compose.onNodeWithTag("feature_SEAT_LOCK").assertExists()
        VehicleFeature.entries.filter { it != VehicleFeature.SEAT_LOCK }.forEach { feature ->
            compose.onNodeWithTag("feature_${feature.name}").assertDoesNotExist()
        }
    }

    @Test
    fun yadeaNusScooterShowsAllScooterFeaturesAndFactoryReset() {
        setVehicleScreen(VehicleProtocol.YADEA_SCOOTER)
        expandVehicleFeatures()

        val expected = scooterFeatures + VehicleFeature.FACTORY_RESET
        expected.forEach { feature -> compose.onNodeWithTag("feature_${feature.name}").assertExists() }
        VehicleFeature.entries.filterNot { it in expected }.forEach { feature ->
            compose.onNodeWithTag("feature_${feature.name}").assertDoesNotExist()
        }
    }

    @Test
    fun yadeaScooterTtpOmitsFactoryResetAndProvidesScooterChoices() {
        val requests = mutableListOf<FeatureRequest>()
        setVehicleScreen(VehicleProtocol.YADEA_SCOOTER_TTP, onFeatureAction = { requests += it })
        expandVehicleFeatures()

        scooterFeatures.forEach { feature -> compose.onNodeWithTag("feature_${feature.name}").assertExists() }
        compose.onNodeWithTag("feature_${VehicleFeature.FACTORY_RESET.name}").assertDoesNotExist()
        VehicleFeature.entries.filterNot { it in scooterFeatures }.forEach { feature ->
            compose.onNodeWithTag("feature_${feature.name}").assertDoesNotExist()
        }

        listOf("弱", "中", "强").forEach { label ->
            compose.onNodeWithTag("feature_ENERGY_RECOVERY").performScrollTo().performClick()
            compose.onNodeWithText(label).performClick()
        }
        listOf("1挡", "2挡", "3挡").forEach { label ->
            compose.onNodeWithTag("feature_SCOOTER_GEAR").performScrollTo().performClick()
            compose.onNodeWithText(label).performClick()
        }

        compose.onNodeWithTag("feature_SCOOTER_DISTANCE_UNIT").performScrollTo().performClick()
        compose.onNodeWithTag("featureEnable").assertTextEquals("英里").performClick()
        compose.onNodeWithTag("feature_SCOOTER_DISTANCE_UNIT").performScrollTo().performClick()
        compose.onNodeWithTag("featureDisable").assertTextEquals("公里").performClick()

        compose.runOnIdle {
            assertEquals(
                listOf(
                    FeatureRequest(VehicleFeature.ENERGY_RECOVERY, 1),
                    FeatureRequest(VehicleFeature.ENERGY_RECOVERY, 2),
                    FeatureRequest(VehicleFeature.ENERGY_RECOVERY, 3),
                    FeatureRequest(VehicleFeature.SCOOTER_GEAR, 1),
                    FeatureRequest(VehicleFeature.SCOOTER_GEAR, 2),
                    FeatureRequest(VehicleFeature.SCOOTER_GEAR, 3),
                    FeatureRequest(VehicleFeature.SCOOTER_DISTANCE_UNIT, 1),
                    FeatureRequest(VehicleFeature.SCOOTER_DISTANCE_UNIT, 0),
                ),
                requests.toList(),
            )
        }
    }

    @Test
    fun standardFeatureDialogDispatchesEnableDisableAndReadRequests() {
        val requests = mutableListOf<FeatureRequest>()
        setVehicleScreen(AimaProtocol.STANDARD, onFeatureAction = { requests += it })
        expandVehicleFeatures()

        val tagsAndRequests = listOf(
            "featureEnable" to FeatureRequest(VehicleFeature.AUTO_DEFENSE, 1),
            "featureDisable" to FeatureRequest(VehicleFeature.AUTO_DEFENSE, 0),
            "featureRead" to FeatureRequest(VehicleFeature.AUTO_DEFENSE),
        )
        tagsAndRequests.forEachIndexed { index, (tag, request) ->
            compose.onNodeWithTag("feature_AUTO_DEFENSE").performScrollTo().performClick()
            compose.onNodeWithTag(tag).performClick()
            compose.runOnIdle {
                assertEquals(tagsAndRequests.take(index + 1).map { it.second }, requests.toList())
            }
        }
    }

    @Test
    fun numericFeatureOptionsDispatchWireValuesAndDisplayReadBackLabels() {
        val requests = mutableListOf<FeatureRequest>()
        setVehicleScreen(
            AimaProtocol.STANDARD,
            features = mapOf(
                VehicleFeature.ENERGY_RECOVERY to FeatureValue(2, readBack = true),
                VehicleFeature.ALARM_SENSITIVITY to FeatureValue(4, readBack = true),
            ),
            onFeatureAction = { requests += it },
        )
        expandVehicleFeatures()

        compose.onNodeWithText("中 · 车辆返回").assertExists()
        compose.onNodeWithText("5级 · 车辆返回").assertExists()

        val numericOptions = listOf(
            VehicleFeature.ENERGY_RECOVERY to listOf("关闭", "弱", "中", "强"),
            VehicleFeature.ALARM_SENSITIVITY to listOf("1级", "2级", "3级", "4级", "5级"),
        )
        val expectedRequests = mutableListOf<FeatureRequest>()
        numericOptions.forEach { (feature, labels) ->
            labels.forEachIndexed { wireValue, label ->
                compose.onNodeWithTag("feature_${feature.name}").performScrollTo().performClick()
                compose.onNodeWithText(label).performClick()
                expectedRequests += FeatureRequest(feature, wireValue)
                compose.runOnIdle { assertEquals(expectedRequests.toList(), requests.toList()) }
            }
        }
    }

    @Test
    fun autoPowerOffTimerDispatchesSecondsAndDisplaysReadBackLabel() {
        val requests = mutableListOf<FeatureRequest>()
        setVehicleScreen(
            AimaProtocol.STANDARD,
            features = mapOf(VehicleFeature.AUTO_POWER_OFF to FeatureValue(300, readBack = true)),
            onFeatureAction = { requests += it },
        )
        expandVehicleFeatures()

        compose.onNodeWithText("5分钟 · 车辆返回").assertExists()
        compose.onNodeWithTag("feature_AUTO_POWER_OFF").performScrollTo().performClick()
        compose.onNodeWithTag("featureRead").assertExists()
        compose.onNodeWithText("5分钟").performClick()

        compose.runOnIdle {
            assertEquals(listOf(FeatureRequest(VehicleFeature.AUTO_POWER_OFF, 300)), requests.toList())
        }
    }

    @Test
    fun unknownFeatureStateAddsNoDefaultSwitch() {
        setVehicleScreen(AimaProtocol.STANDARD, features = emptyMap())
        val togglesBeforeExpansion = compose.onAllNodes(isToggleable()).fetchSemanticsNodes().size
        val unknownStatusCount = VehicleFeature.entries.count {
            it.supports(AimaProtocol.STANDARD) && !it.momentary
        }

        expandVehicleFeatures()

        compose.onNodeWithTag("feature_AUTO_DEFENSE").performScrollTo().assertExists()
        compose.onAllNodesWithText("未读取").assertCountEquals(unknownStatusCount)
        assertEquals(
            togglesBeforeExpansion,
            compose.onAllNodes(isToggleable()).fetchSemanticsNodes().size,
        )
    }

    @Test
    fun busyStateDisablesOpenFeatureDialogActions() {
        val actions = mutableListOf<FeatureRequest>()
        val control = mutableStateOf(
            ControlSnapshot(address = firstAddress, hasKey = true, protocol = AimaProtocol.STANDARD),
        )
        val screenBusy = mutableStateOf(false)
        compose.setContent {
            val settings = RideSettings(selected = firstAddress)
            OpenRideTheme(settings.copy(dynamicColor = false)) {
                RideScreen(
                    settings = settings,
                    vehicles = testVehicles,
                    busy = screenBusy.value,
                    control = control.value,
                    onFeatureAction = { actions += it },
                )
            }
        }
        expandVehicleFeatures()
        compose.onNodeWithTag("feature_AUTO_DEFENSE").performScrollTo().performClick()

        compose.runOnIdle { screenBusy.value = true }
        assertFeatureActionsDisabled()
        compose.runOnIdle {
            screenBusy.value = false
            control.value = control.value.copy(busy = true)
        }
        assertFeatureActionsDisabled()
        compose.runOnIdle { assertEquals(emptyList<FeatureRequest>(), actions.toList()) }
    }

    @Test
    fun changingSelectedVehicleDismissesFeatureEditorAndCollapsesPanel() {
        val selectedAddress = mutableStateOf(firstAddress)
        val control = mutableStateOf(
            ControlSnapshot(address = firstAddress, hasKey = true, protocol = AimaProtocol.STANDARD),
        )
        compose.setContent {
            val currentAddress = selectedAddress.value
            val settings = RideSettings(selected = currentAddress)
            OpenRideTheme(settings.copy(dynamicColor = false)) {
                RideScreen(
                    settings = settings,
                    vehicles = testVehicles,
                    control = control.value,
                    onSelect = { vehicle ->
                        selectedAddress.value = vehicle.address
                        control.value = ControlSnapshot(
                            address = vehicle.address,
                            hasKey = true,
                            protocol = AimaProtocol.STANDARD,
                        )
                    },
                )
            }
        }
        expandVehicleFeatures()
        compose.onNodeWithTag("feature_AUTO_DEFENSE").performScrollTo().performClick()
        compose.onNodeWithTag("featureEnable").assertExists()

        compose.runOnIdle {
            selectedAddress.value = secondAddress
            control.value = ControlSnapshot(
                address = secondAddress,
                hasKey = true,
                protocol = AimaProtocol.STANDARD,
            )
        }

        compose.onNodeWithTag("vehicleFeatures").performScrollTo().assertTextEquals("查看车辆功能")
        compose.onNodeWithText("自动设防").assertDoesNotExist()
        compose.onNodeWithTag("featureEnable").assertDoesNotExist()
        compose.runOnIdle { assertEquals(secondAddress, selectedAddress.value) }
    }

    private fun setVehicleScreen(
        protocol: AimaProtocol,
        hasKey: Boolean = true,
        controlBusy: Boolean = false,
        busy: Boolean = false,
        features: Map<VehicleFeature, FeatureValue> = emptyMap(),
        onFeatureAction: (FeatureRequest) -> Unit = {},
    ) {
        val settings = RideSettings(selected = firstAddress)
        val control = ControlSnapshot(
            address = firstAddress,
            hasKey = hasKey,
            busy = controlBusy,
            protocol = protocol,
            features = features,
        )
        compose.setContent {
            OpenRideTheme(settings.copy(dynamicColor = false)) {
                RideScreen(
                    settings = settings,
                    vehicles = testVehicles,
                    busy = busy,
                    control = control,
                    onFeatureAction = onFeatureAction,
                )
            }
        }
    }

    private fun expandVehicleFeatures() {
        compose.onNodeWithTag("vehicleFeatures").performScrollTo().performClick()
    }

    private fun assertFeatureActionsDisabled() {
        compose.onNodeWithTag("featureEnable").assertIsNotEnabled()
        compose.onNodeWithTag("featureDisable").assertIsNotEnabled()
        compose.onNodeWithTag("featureRead").assertIsNotEnabled()
    }

    private companion object {
        const val firstAddress = "02:11:22:33:44:55"
        const val secondAddress = "02:66:77:88:99:AA"
        val scooterFeatures = setOf(
            VehicleFeature.SCOOTER_GEAR,
            VehicleFeature.SCOOTER_DISTANCE_UNIT,
            VehicleFeature.SCOOTER_HEADLIGHT,
            VehicleFeature.CRUISE_CONTROL,
            VehicleFeature.ENERGY_RECOVERY,
            VehicleFeature.TRACTION_CONTROL,
        )
        val testVehicles = listOf(
            AssociatedVehicle(firstAddress, "测试车辆甲"),
            AssociatedVehicle(secondAddress, "测试车辆乙"),
        )
    }
}
