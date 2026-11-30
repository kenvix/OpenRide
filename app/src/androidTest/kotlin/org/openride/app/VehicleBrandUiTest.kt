package org.openride.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleProtocol

@RunWith(AndroidJUnit4::class)
class VehicleBrandUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun yadeaVehicleShowsYadeaOfficialAppButton() {
        val address = "02:AA:BB:CC:DD:01"
        val settings = RideSettings(selected = address)
        compose.setContent {
            OpenRideTheme(settings.copy(dynamicColor = false)) {
                RideScreen(
                    settings = settings,
                    vehicles = listOf(AssociatedVehicle(address, "测试雅迪车辆")),
                    control = ControlSnapshot(address = address, protocol = VehicleProtocol.YADEA_TTP),
                )
            }
        }

        compose.onNodeWithText("打开雅迪智行").performScrollTo().assertExists()
    }
}
