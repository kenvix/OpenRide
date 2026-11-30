package org.openride.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DistanceSettingsTest {
    @get:Rule val compose = createComposeRule()
    @Test fun calibrationRequiresLiveMonitoring() {
        compose.setContent { OpenRideTheme(RideSettings()) { RideScreen() } }
        compose.onNodeWithText("设置").performClick()
        compose.onNodeWithTag("calibrateDistance").performScrollTo().assertIsNotEnabled()
    }
    @Test fun calibratedVehicleUsesDistanceSlider() {
        val settings = RideSettings(selected="00:11:22:33:44:55", monitoring=true, calibrationRssi=-60)
        compose.setContent {
            OpenRideTheme(settings) { RideScreen(settings=settings,vehicles=listOf(AssociatedVehicle(settings.selected,"测试车辆")),monitor=MonitorSnapshot(running=true,signal=-60)) }
        }
        compose.onNodeWithText("设置").performClick()
        compose.onNodeWithContentDescription("距离").performScrollTo().assertExists()
        compose.onNodeWithText("当前阈值：-66 dBm").assertExists()
        compose.onNodeWithTag("calibrateDistance").performScrollTo().assertIsEnabled()
    }
}
