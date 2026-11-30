package org.openride.app

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RideScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Before fun reset() {
        compose.runOnIdle { compose.activity.rideRepository.endDemo() }
    }
    @After fun cleanup() {
        compose.runOnIdle { compose.activity.rideRepository.endDemo() }
    }
    private fun enterDemo() {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("startDemo").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("startDemo").performScrollTo().performClick()
        compose.onNodeWithTag("lockState").assertTextEquals("已锁车")
    }
    @Test fun manualLockAndUnlock() {
        enterDemo()
        compose.onNodeWithTag("manualLock").performScrollTo().performClick()
        compose.onNodeWithTag("lockState").assertTextEquals("已解锁")
        compose.onNodeWithTag("manualLock").performClick()
        compose.onNodeWithTag("lockState").assertTextEquals("已锁车")
        compose.onNodeWithText("退出演示").performScrollTo().performClick()
        compose.onNodeWithTag("startDemo").assertExists()
    }
    @Test fun automaticUnlockOnlyWhenEnabled() {
        enterDemo()
        compose.onNodeWithTag("demoAutoUnlock").performScrollTo().assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("approachDemo").performScrollTo().performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithText("已解锁").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("lockState").performScrollTo().assertTextEquals("已解锁")
        compose.onNodeWithText("活动",ignoreCase=false).performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("感应解锁成功").fetchSemanticsNodes().isNotEmpty() }
    }
    @Test fun settingsCanBeOpenedAndDemoStarted() {
        compose.onNodeWithText("设置",ignoreCase=false).performClick()
        compose.onNodeWithText("感应设置").assertExists()
        compose.onNodeWithText("试用感应设置").performScrollTo().performClick()
        compose.onNodeWithTag("lockState").assertTextEquals("已锁车")
    }
    @Test fun noAutomaticUnlockWithoutOptIn() {
        enterDemo()
        compose.onNodeWithTag("demoAutoUnlock").performScrollTo().assertIsOff()
        compose.onNodeWithTag("approachDemo").performScrollTo().performClick()
        compose.waitUntil(12_000) { compose.onAllNodesWithText("车辆就在附近").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("lockState").performScrollTo().assertTextEquals("已锁车")
    }
}
