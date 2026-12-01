package org.openride.app

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ServiceInfo as PackageServiceInfo
import android.service.notification.StatusBarNotification
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.AimaProtocol
import org.openride.core.AuthenticatedVehicleDriver
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleDriver
import java.util.UUID
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey

@RunWith(AndroidJUnit4::class)
class VehicleShortcutTest {
    private lateinit var context: Context
    private lateinit var repository: RideRepository
    private lateinit var keyStore: VehicleKeyStore
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var currentAddress: String
    private lateinit var targetAddress: String
    private lateinit var originalSettings: RideSettings
    private lateinit var originalVehicles: List<AssociatedVehicle>
    private var originalEvents: String? = null
    private var originalEventsCaptured = false
    private var testKeySaved = false
    private var fakeDriver: FakeDriver? = null
    private val factoryCalls = mutableListOf<FactoryCall>()
    private val establishmentCallbacks = mutableListOf<(VehicleCredentials) -> Unit>()
    private lateinit var control: RealVehicleControl

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext<Context>().applicationContext
        repository = context.rideRepository
        keyStore = VehicleKeyStore(context)
        dataStore = rideDataStore(context)
        originalSettings = repository.freshSettings()
        originalVehicles = repository.vehicles.value
        originalEvents = dataStore.data.first()[eventsKey]
        originalEventsCaptured = true
        val shortcutPreferences = context.getSharedPreferences("vehicle_shortcuts", Context.MODE_PRIVATE)
        currentAddress = newTestAddress(shortcutPreferences)
        targetAddress = newTestAddress(shortcutPreferences, currentAddress)
        keyStore.save(
            targetAddress,
            VehicleCredentials(
                AimaProtocol.STANDARD_2_1,
                k0 = "00112233445566778899AABBCCDDEEFF",
            ),
        )
        testKeySaved = true
        repository.vehicles.value = listOf(
            AssociatedVehicle(currentAddress, "Synthetic current vehicle"),
            AssociatedVehicle(targetAddress, "Synthetic shortcut vehicle"),
        )
        repository.change { it.copy(selected = currentAddress) }
        withTimeout(waitMs) { repository.settings.first { it.selected == currentAddress } }
        control = RealVehicleControl(context) { credentials, address, allowEnrollment, onEstablished ->
            synchronized(factoryCalls) {
                factoryCalls += FactoryCall(address, credentials.protocol, credentials.k0, credentials.k1, allowEnrollment)
                establishmentCallbacks += onEstablished
            }
            requireNotNull(fakeDriver) { "Only a synthetic fake driver may be used in this test" }
        }
        control.selected(currentAddress)
    }

    @After
    fun restoreTestOwnedState() = runBlocking {
        if (!::repository.isInitialized) return@runBlocking
        if (::dataStore.isInitialized && originalEventsCaptured) {
            dataStore.edit { preferences ->
                if (originalEvents == null) preferences.remove(eventsKey) else preferences[eventsKey] = originalEvents!!
            }
        }
        if (::originalSettings.isInitialized) repository.change { originalSettings }
        if (::originalVehicles.isInitialized) repository.vehicles.value = originalVehicles
        if (testKeySaved) keyStore.remove(targetAddress)
    }

    @Test
    fun shortcutIdentityTokenAndLaunchTargetAreBoundToEachVehicle() {
        val isolatedContext = IsolatedShortcutContext(context)
        try {
            val first = AssociatedVehicle("02:73:00:00:00:11", "Synthetic A")
            val second = AssociatedVehicle("02:73:00:00:00:22", "Synthetic B")
            val firstInfo = VehicleShortcut.info(isolatedContext, first)
            val secondInfo = VehicleShortcut.info(isolatedContext, second)
            val firstIntent = requireNotNull(firstInfo.intent)
            val secondIntent = requireNotNull(secondInfo.intent)
            val firstToken = requireNotNull(firstIntent.getStringExtra("shortcutToken"))
            val secondToken = requireNotNull(secondIntent.getStringExtra("shortcutToken"))

            assertEquals("unlock_${first.address}", firstInfo.id)
            assertEquals("unlock_${second.address}", secondInfo.id)
            assertTrue(firstInfo.id != secondInfo.id)
            assertTrue(firstToken != secondToken)
            UUID.fromString(firstToken)
            UUID.fromString(secondToken)
            assertEquals(VehicleShortcut.ACTION, firstIntent.action)
            assertEquals(first.address, firstIntent.getStringExtra("vehicleAddress"))
            assertEquals("openride://unlock/${first.address}", firstIntent.dataString)
            assertEquals(VehicleUnlockActivity::class.java.name, firstIntent.component?.className)
            assertTrue(firstIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
            assertTrue(firstIntent.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0)
            assertTrue(firstIntent.flags and Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS != 0)
            assertTrue(VehicleShortcut.valid(isolatedContext, firstIntent))
            assertTrue(VehicleShortcut.valid(isolatedContext, secondIntent))

            val invalidToken = Intent(firstIntent).putExtra("shortcutToken", "invalid-synthetic-token")
            val invalidAction = Intent(firstIntent).setAction("org.openride.app.INVALID")
            assertFalse(VehicleShortcut.valid(isolatedContext, invalidToken))
            assertFalse(VehicleShortcut.valid(isolatedContext, invalidAction))
            assertEquals(firstToken, requireNotNull(VehicleShortcut.info(isolatedContext, first).intent)
                .getStringExtra("shortcutToken"))
        } finally {
            isolatedContext.preferences.edit().clear().commit()
        }
    }

    @Test
    fun manifestUsesTransparentDedicatedActivityAndPrivateConnectedDeviceService() {
        val activity = context.packageManager.getActivityInfo(
            ComponentName(context, VehicleUnlockActivity::class.java),
            PackageManager.GET_META_DATA,
        )
        val service = context.packageManager.getServiceInfo(
            ComponentName(context, VehicleUnlockService::class.java),
            PackageManager.GET_META_DATA,
        )
        val shortcutTheme = context.resources.newTheme().apply { applyStyle(activity.theme, true) }
        val themeValues = shortcutTheme.obtainStyledAttributes(
            intArrayOf(android.R.attr.windowIsTranslucent, android.R.attr.windowDisablePreview, android.R.attr.windowBackground),
        )
        try {
            assertEquals("", activity.taskAffinity)
            assertTrue(activity.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS != 0)
            assertTrue(activity.flags and ActivityInfo.FLAG_NO_HISTORY != 0)
            assertEquals(R.style.ShortcutTheme, activity.theme)
            assertTrue(themeValues.getBoolean(0, false))
            assertTrue(themeValues.getBoolean(1, false))
            assertEquals(android.R.color.transparent, themeValues.getResourceId(2, 0))
            assertFalse(service.exported)
            assertEquals(PackageServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
            assertEquals(MainActivity::class.java.name, context.packageManager.getActivityInfo(
                ComponentName(context, MainActivity::class.java), 0,
            ).name)
        } finally {
            themeValues.recycle()
        }
    }

    @Test
    fun shortcutPowerOnTargetsAssociatedNonSelectedVehicleWithoutK0Enrollment() = runBlocking {
        val driver = FakeDriver()
        fakeDriver = driver
        val originalControlState = control.state.value
        val before = repository.freshSettings()

        val result = control.powerOnFromShortcut(targetAddress)

        assertEquals("车辆已上电", result)
        assertEquals(currentAddress, repository.freshSettings().selected)
        assertEquals(originalControlState, control.state.value)
        assertEquals(
            listOf(FactoryCall(targetAddress, AimaProtocol.STANDARD_2_1, "00112233445566778899AABBCCDDEEFF", null, false)),
            factoryCalls,
        )
        assertEquals(1, driver.authenticateCalls)
        assertEquals(0, driver.unlockCalls)
        assertEquals(1, driver.powerCalls)
        assertTrue(driver.isPowered == true)
        assertEquals(1, driver.closeCalls)
        assertTrue(establishmentCallbacks.isNotEmpty())
        assertEquals(before.selected, repository.settings.value.selected)
        awaitRecordedTitle("车辆已上电")
    }

    @Test
    fun shortcutPowerOnRejectsRemovedVehicleBeforeCreatingDriver() = runBlocking {
        val selectedBefore = repository.freshSettings().selected
        val stateBefore = control.state.value
        repository.vehicles.value = listOf(AssociatedVehicle(currentAddress, "Synthetic current vehicle"))

        val result = control.powerOnFromShortcut(targetAddress)

        assertEquals("车辆已移除，请重新关联", result)
        assertTrue(factoryCalls.isEmpty())
        assertEquals(selectedBefore, repository.freshSettings().selected)
        assertEquals(stateBefore, control.state.value)
    }

    @Test
    fun shortcutServiceReportsPowerOnProgressAndFourSecondTransientResultWithoutAssociatedTarget() = runBlocking {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val grantedHere = mutableListOf<String>()
        val notificationManager = context.getSystemService(NotificationManager::class.java)
        val ids = setOf(7301, 7302)
        val originalToken = context.getSharedPreferences("vehicle_shortcuts", Context.MODE_PRIVATE).getString(targetAddress, null)
        try {
            assumeNoShortcutTargetInEmulatorAssociations()
            assumeNoPreexistingShortcutNotifications(notificationManager, ids)
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS).forEach { permission ->
                if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                    automation.grantRuntimePermission(context.packageName, permission)
                    grantedHere += permission
                }
            }
            assumeTrue("Notifications must be enabled for this isolated emulator test", VehicleShortcut.canNotify(context))

            val info = VehicleShortcut.info(context, AssociatedVehicle(targetAddress, "Synthetic unassociated shortcut"))
            context.startActivity(info.intent)

            val progress = awaitNotification(notificationManager, ids.first()) { notification ->
                val title = notification.extras.getString(Notification.EXTRA_TITLE)
                (title == "正在连接车辆并上电" || title?.startsWith("正在上电") == true) &&
                    notification.flags and Notification.FLAG_ONGOING_EVENT != 0
            }
            assertNotNull("The shortcut service should publish an ongoing progress notification", progress)
            val progressNotification = requireNotNull(progress).notification
            assertTrue(progressNotification.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))

            val result = awaitNotification(notificationManager, ids.first()) { notification ->
                notification.extras.getString(Notification.EXTRA_TITLE) == "车辆已移除或尚未关联" &&
                    notification.flags and Notification.FLAG_ONGOING_EVENT == 0
            }
            assertNotNull("An unassociated synthetic vehicle should receive a transient result", result)
            assertEquals(4_000L, requireNotNull(result).notification.timeoutAfter)
            assertTrue(factoryCalls.isEmpty())

            val duplicateInfo = VehicleShortcut.info(context, AssociatedVehicle(targetAddress, "Synthetic unassociated shortcut"))
            context.startActivity(duplicateInfo.intent)
            val duplicate = awaitNotification(notificationManager, ids.last()) { notification ->
                notification.extras.getString(Notification.EXTRA_TITLE) == "已有解锁任务，请稍后重试"
            }
            assertNotNull(duplicate)
            assertEquals(4_000L, requireNotNull(duplicate).notification.timeoutAfter)
            assertTrue(factoryCalls.isEmpty())
        } finally {
            context.stopService(Intent(context, VehicleUnlockService::class.java))
            ids.forEach(notificationManager::cancel)
            val preferences = context.getSharedPreferences("vehicle_shortcuts", Context.MODE_PRIVATE)
            if (originalToken == null) preferences.edit().remove(targetAddress).commit()
            else preferences.edit().putString(targetAddress, originalToken).commit()
            grantedHere.forEach { permission -> runCatching { automation.revokeRuntimePermission(context.packageName, permission) } }
        }
    }

    private suspend fun awaitRecordedTitle(title: String) {
        withTimeout(waitMs) {
            dataStore.data.first { snapshot -> JSONArray(snapshot[eventsKey] ?: "[]").optJSONObject(0)?.optString("title") == title }
        }
    }

    private suspend fun awaitNotification(
        manager: NotificationManager,
        id: Int,
        predicate: (Notification) -> Boolean,
    ): StatusBarNotification? = withTimeout(waitMs) {
        while (true) {
            manager.activeNotifications.firstOrNull { it.id == id && predicate(it.notification) }?.let { return@withTimeout it }
            delay(10)
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private fun assumeNoShortcutTargetInEmulatorAssociations() {
        assertFalse(BluetoothVehicles(context).list().any { it.address.equals(targetAddress, true) })
    }

    private fun assumeNoPreexistingShortcutNotifications(manager: NotificationManager, ids: Set<Int>) {
        assertFalse(manager.activeNotifications.any { it.id in ids })
    }

    private fun newTestAddress(preferences: android.content.SharedPreferences, other: String? = null): String {
        repeat(100) {
            val suffix = UUID.randomUUID().toString().replace("-", "").takeLast(6).uppercase()
            val address = "02:7B:${suffix.substring(0, 2)}:${suffix.substring(2, 4)}:${suffix.substring(4, 6)}:01"
            if (address != other && !keyStore.has(address) && !preferences.contains(address)) return address
        }
        error("Could not allocate a synthetic vehicle address")
    }

    private fun rideDataStore(context: Context): DataStore<Preferences> {
        val owner = Class.forName("org.openride.app.RideRepositoryKt")
        val getter = owner.getDeclaredMethod("getRideData", Context::class.java).apply { isAccessible = true }
        return getter.invoke(null, context) as DataStore<Preferences>
    }

    private data class FactoryCall(
        val address: String,
        val protocol: AimaProtocol,
        val k0: String?,
        val k1: String?,
        val allowEnrollment: Boolean,
    )

    private class FakeDriver : AuthenticatedVehicleDriver {
        override val supportsUnlock = true
        override var isAuthorized = false
            private set
        override var isLocked: Boolean? = true
            private set
        override var isPowered: Boolean? = false
            private set
        var authenticateCalls = 0
            private set
        var unlockCalls = 0
            private set
        var powerCalls = 0
            private set
        var closeCalls = 0
            private set

        override fun authenticate() { authenticateCalls++; isAuthorized = true }
        override fun queryState() = Unit
        override fun unlock(): VehicleDriver.Result { unlockCalls++; isLocked = false; return VehicleDriver.Result.CONFIRMED }
        override fun lock(): VehicleDriver.Result { isLocked = true; return VehicleDriver.Result.CONFIRMED }
        override fun power(enabled: Boolean): VehicleDriver.Result { powerCalls++; isPowered = enabled; return VehicleDriver.Result.CONFIRMED }
        override fun find() = VehicleDriver.Result.CONFIRMED
        override fun close() { closeCalls++ }
    }

    private class IsolatedShortcutContext(base: Context) : ContextWrapper(base) {
        private val name = "vehicle-shortcut-test-${UUID.randomUUID()}"
        val preferences get() = baseContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        override fun getSharedPreferences(name: String, mode: Int) = this.name.let { baseContext.getSharedPreferences(it, mode) }
    }

    private companion object {
        val eventsKey = stringPreferencesKey("events")
        const val waitMs = 5_000L
    }
}
