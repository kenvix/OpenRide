package org.openride.app

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleProtocol
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class RealVehicleControlsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun keyImportIsAvailableAndVehicleActionsAreDisabledWithoutKey() {
        val importCount = AtomicInteger()
        setVehicleScreen(
            hasKey = false,
            onImportKey = { importCount.incrementAndGet() },
        )

        compose.onNodeWithTag("importVehicleKey").performScrollTo().assertIsEnabled().performClick()
        assertEquals(1, importCount.get())
        compose.onNodeWithTag("realAutoUnlock").performScrollTo().assertIsNotEnabled()
        actionLabels.forEach { (label, _) ->
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled()
        }
    }

    @Test
    fun keyedVehicleActionsInvokeTheirMatchingCallbacks() {
        val actions = mutableListOf<VehicleAction>()
        val importCount = AtomicInteger()
        setVehicleScreen(
            hasKey = true,
            onVehicleAction = { actions += it },
            onImportKey = { importCount.incrementAndGet() },
        )

        compose.onNodeWithTag("importVehicleKey").performScrollTo()
            .assertIsEnabled()
        compose.onNodeWithTag("realAutoUnlock").performScrollTo().assertIsEnabled()
        actionLabels.forEach { (label, action) ->
            compose.onNodeWithText(label).performScrollTo().assertIsEnabled().performClick()
            compose.runOnIdle {
                assertEquals(actionLabels.takeWhile { it.first != label }.map { it.second } + action, actions)
            }
        }
        compose.onNodeWithTag("importVehicleKey").performScrollTo().performClick()
        assertEquals(1, importCount.get())
    }

    @Test
    fun automaticUnlockSwitchUpdatesSettingsCallback() {
        val settings = mutableStateOf(RideSettings(selected = testAddress))
        compose.setContent {
            val currentSettings = settings.value
            OpenRideTheme(currentSettings.copy(dynamicColor = false)) {
                RideScreen(
                    settings = currentSettings,
                    vehicles = listOf(AssociatedVehicle(testAddress, "测试车辆")),
                    control = ControlSnapshot(address = testAddress, hasKey = true),
                    onSettings = { transform -> settings.value = transform(settings.value) },
                )
            }
        }

        val toggle = compose.onNodeWithTag("realAutoUnlock").performScrollTo()
        toggle.assertIsOff().performClick().assertIsOn()
        compose.runOnIdle { assertEquals(true, settings.value.automaticUnlock) }
        toggle.performClick().assertIsOff()
        compose.runOnIdle { assertEquals(false, settings.value.automaticUnlock) }
    }

    @Test
    fun yadeaScooterDisablesFindAndPowerButtons() {
        setVehicleScreen(
            hasKey = true,
            protocol = VehicleProtocol.YADEA_SCOOTER,
        )

        listOf("鸣笛寻车", "上电", "下电").forEach { label ->
            compose.onNodeWithText(label).performScrollTo().assertIsNotEnabled()
        }
        listOf("解锁", "锁车", "读取状态").forEach { label ->
            compose.onNodeWithText(label).performScrollTo().assertIsEnabled()
        }
    }

    private fun setVehicleScreen(
        hasKey: Boolean,
        protocol: VehicleProtocol? = null,
        onVehicleAction: (VehicleAction) -> Unit = {},
        onImportKey: () -> Unit = {},
    ) {
        val settings = RideSettings(selected = testAddress)
        compose.setContent {
            OpenRideTheme(settings.copy(dynamicColor = false)) {
                RideScreen(
                    settings = settings,
                    vehicles = listOf(AssociatedVehicle(testAddress, "测试车辆")),
                    control = ControlSnapshot(address = testAddress, hasKey = hasKey, protocol = protocol),
                    onVehicleAction = onVehicleAction,
                    onImportKey = onImportKey,
                )
            }
        }
    }

    private companion object {
        const val testAddress = "02:11:22:33:44:55"
        val actionLabels = listOf(
            "解锁" to VehicleAction.UNLOCK,
            "锁车" to VehicleAction.LOCK,
            "鸣笛寻车" to VehicleAction.FIND,
            "读取状态" to VehicleAction.REFRESH,
            "上电" to VehicleAction.POWER_ON,
            "下电" to VehicleAction.POWER_OFF,
        )
    }
}
