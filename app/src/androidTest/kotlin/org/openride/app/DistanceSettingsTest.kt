package org.openride.app

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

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

    @Test fun manualSensitivitySliderCanSelectMinus100Dbm() {
        val settings = mutableStateOf(RideSettings(enterRssi = -45))
        compose.setContent {
            OpenRideTheme(settings.value) {
                RideScreen(
                    settings = settings.value,
                    onSettings = { transform -> settings.value = transform(settings.value) },
                )
            }
        }

        compose.onNodeWithText("设置").performClick()
        compose.onNodeWithContentDescription("灵敏度").performScrollTo()
            .performSemanticsAction(SemanticsActions.SetProgress) { setProgress -> setProgress(100f) }

        compose.onNodeWithText("-100 dBm").assertExists()
        compose.runOnIdle { assertEquals(-100, settings.value.enterRssi) }
    }

    @Test fun manualSensitivityMinus100PersistsAndReadsBack() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>().applicationContext
        val repository = context.rideRepository
        val original = repository.freshSettings()
        val address = newTestAddress()
        try {
            repository.change { it.copy(selected = address, calibrationRssi = null) }
            withTimeout(5_000) { repository.settings.first { it.selected == address } }
            repository.change { it.copy(enterRssi = -100, calibrationRssi = null) }

            val saved = withTimeout(5_000) {
                repository.settings.first { it.selected == address && it.enterRssi == -100 }
            }
            assertEquals(-100, saved.enterRssi)
            assertEquals(-100, repository.freshSettings().enterRssi)
            assertEquals(-100, repository.freshSettings().proximity().enterRssi)
            assertNull(saved.calibrationRssi)
        } finally {
            repository.change { original }
            repository.forgetCalibration(address)
        }
    }

    private fun newTestAddress(): String {
        val suffix = UUID.randomUUID().toString().replace("-", "").takeLast(6).uppercase()
        return "02:7B:${suffix.substring(0, 2)}:${suffix.substring(2, 4)}:${suffix.substring(4, 6)}:01"
    }
}
