package org.openride.app

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class RideScreenLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun selectedSyntheticVehiclePlacesActionsAboveMonitoringAndKeepsVehicleListBelow() {
        val firstAddress = "02:00:00:00:00:01"
        val secondAddress = "02:00:00:00:00:02"
        val actions = mutableListOf<VehicleAction>()
        compose.setContent {
            MaterialTheme {
                RideScreen(
                    settings = RideSettings(selected = firstAddress, monitoring = true),
                    vehicles = listOf(
                        AssociatedVehicle(firstAddress, "合成雅迪车辆"),
                        AssociatedVehicle(secondAddress, "合成备用车辆"),
                    ),
                    control = ControlSnapshot(address = firstAddress),
                    onVehicleAction = actions::add,
                )
            }
        }

        listOf("解锁", "锁车", "鸣笛寻车", "读取状态", "上电", "下电").forEach { label ->
            compose.onNodeWithText(label).assertExists().assertIsNotEnabled()
        }
        compose.onNodeWithText("后台感应监测").assertExists()
        compose.onNodeWithText("体验演示").assertDoesNotExist()
        compose.onNodeWithText("体验感应解锁演示").assertDoesNotExist()
        compose.onNodeWithTag("startDemo").assertDoesNotExist()

        fun centerY(label: String): Float = compose.onNodeWithText(label).getUnclippedBoundsInRoot().let { (it.top.value + it.bottom.value) / 2f }
        val lowerActionY = centerY("下电")
        val monitorY = centerY("后台感应监测")
        val vehiclesY = centerY("我的车辆")
        assertTrue("Vehicle action buttons should be above the monitoring control", lowerActionY < monitorY)
        assertTrue("The associated vehicle list should follow the responsive hero/control pair", monitorY < vehiclesY)
        assertTrue("Disabled synthetic vehicle actions must not dispatch", actions.isEmpty())

        compose.onNodeWithText("后台感应监测").performScrollTo()
        capture("synthetic-vehicle-controls.png")
        compose.onNodeWithText("我的车辆").performScrollTo().assertExists()
        compose.onNodeWithContentDescription("移除 合成雅迪车辆").performScrollTo().assertExists()
        compose.onNodeWithText("合成备用车辆").assertExists()
        capture("synthetic-vehicle-list.png")
    }

    private fun capture(name: String) {
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = File(requireNotNull(context.getExternalFilesDir(null)), "ride-screen-test-screenshots")
        check(directory.isDirectory || directory.mkdirs())
        val destination = File(directory, name)
        FileOutputStream(destination).use { output ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
        bitmap.recycle()
        assertTrue(destination.isFile && destination.length() > 0)
    }
}
