package org.openride.app

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.AuthenticatedVehicleDriver
import org.openride.core.AimaProtocol
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleDriver
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RealVehicleControlTest {
    private lateinit var context: Context
    private lateinit var repository: RideRepository
    private lateinit var keyStore: VehicleKeyStore
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var address: String
    private lateinit var originalSettings: RideSettings
    private lateinit var control: RealVehicleControl
    private var originalEvents: String? = null
    private var addressStored = false
    @Volatile private var nextDriver: FakeDriver? = null
    private val factoryCalls = mutableListOf<FactoryCall>()

    @Before
    fun setUp() = runBlocking {
        context = ApplicationProvider.getApplicationContext<Context>().applicationContext
        repository = context.rideRepository
        keyStore = VehicleKeyStore(context)
        dataStore = rideDataStore(context)
        originalSettings = repository.freshSettings()
        originalEvents = dataStore.data.first()[eventsKey]
        address = newTestAddress()
        keyStore.save(
            address,
            VehicleCredentials(
                protocol = AimaProtocol.V2,
                userId = testUserId,
                bluetoothKey = testBluetoothKey,
            ),
        )
        addressStored = true
        repository.change { it.copy(selected = address) }
        withTimeout(waitMs) { repository.settings.first { it.selected == address } }
        control = RealVehicleControl(context) { credentials, vehicleAddress, allowEnrollment, _ ->
            synchronized(factoryCalls) {
                factoryCalls += FactoryCall(vehicleAddress, credentials.protocol, allowEnrollment)
            }
            requireNotNull(nextDriver) { "A synthetic driver must be assigned before dispatch" }
        }
        control.selected(address)
        assertTrue(control.state.value.hasKey)
    }

    @After
    fun restoreOnlyTestOwnedRecords() = runBlocking {
        if (!::dataStore.isInitialized) return@runBlocking
        dataStore.edit { preferences ->
            if (originalEvents == null) preferences.remove(eventsKey) else preferences[eventsKey] = originalEvents!!
        }
        if (::repository.isInitialized && ::originalSettings.isInitialized) {
            repository.change { originalSettings }
            repository.forgetCalibration(address)
        }
        if (addressStored && ::keyStore.isInitialized) keyStore.remove(address)
    }

    @Test
    fun sentUnlockShowsPendingStatusAndNeverRecordsUnlockAsConfirmed() = runBlocking {
        val driver = FakeDriver(unlockResult = VehicleDriver.Result.SENT)
        nextDriver = driver

        val (notification, state) = performUnlock()
        val recordedTitle = latestRecordedTitle("解锁指令已发送，暂未确认车辆状态")

        assertEquals("解锁指令已发送，暂未确认车辆状态", notification)
        assertEquals("指令已发送，暂未确认车辆状态，可点击“读取状态”更新。", state.message)
        assertNull(state.error)
        assertEquals(true, state.locked)
        assertEquals("解锁指令已发送，暂未确认车辆状态", recordedTitle)
        assertFalse(recordedTitle == "车辆已解锁")
        assertEquals(1, driver.authenticateCalls)
        assertEquals(1, driver.unlockCalls)
        assertEquals(1, driver.closeCalls)
        assertFactoryWasManualV2()
    }

    @Test
    fun confirmedUnlockRetainsConfirmedStateAndPublishesCorrectTitle() = runBlocking {
        val driver = FakeDriver(unlockResult = VehicleDriver.Result.CONFIRMED)
        nextDriver = driver

        val (notification, state) = performUnlock()
        val recordedTitle = latestRecordedTitle("车辆已解锁")

        assertEquals("车辆已解锁", notification)
        assertEquals("车辆已解锁", recordedTitle)
        assertEquals(false, state.locked)
        assertNull(state.message)
        assertNull(state.error)
        assertFalse(state.busy)
        assertEquals(1, driver.unlockCalls)
        assertFactoryWasManualV2()
    }

    @Test
    fun authenticationFailureIsReportedBeforeAnyUnlockCommand() = runBlocking {
        val driver = FakeDriver(authenticationFailure = IllegalStateException("synthetic authentication failure"))
        nextDriver = driver
        val message = async(start = CoroutineStart.UNDISPATCHED) { repository.message.first() }

        control.action(VehicleAction.UNLOCK)

        assertEquals("无法完成车辆认证", withTimeout(waitMs) { message.await() })
        val state = withTimeout(waitMs) {
            control.state.first { !it.busy && it.error != null }
        }
        assertEquals("无法完成车辆认证，请检查蓝牙连接、车辆钥匙和协议类型", state.error)
        assertNull(state.locked)
        assertEquals(1, driver.authenticateCalls)
        assertEquals(0, driver.unlockCalls)
        assertEquals(1, driver.closeCalls)
        assertFactoryWasManualV2()
    }

    @Test
    fun unlockFailureAfterAuthenticationUsesOperationFailureMessage() = runBlocking {
        val driver = FakeDriver(unlockResult = VehicleDriver.Result.FAILED)
        nextDriver = driver
        val message = async(start = CoroutineStart.UNDISPATCHED) { repository.message.first() }

        control.action(VehicleAction.UNLOCK)

        assertEquals("暂未确认车辆操作结果", withTimeout(waitMs) { message.await() })
        val state = withTimeout(waitMs) {
            control.state.first { !it.busy && it.error != null }
        }
        assertEquals("暂未确认车辆操作结果，请读取状态或检查蓝牙连接", state.error)
        assertEquals(true, state.locked)
        assertTrue(driver.isAuthorized)
        assertEquals(1, driver.unlockCalls)
        assertEquals(1, driver.closeCalls)
        assertFactoryWasManualV2()
    }

    private suspend fun performUnlock(): Pair<String, ControlSnapshot> = coroutineScope {
        val message = async(start = CoroutineStart.UNDISPATCHED) { repository.message.first() }
        control.action(VehicleAction.UNLOCK)
        val notification = withTimeout(waitMs) { message.await() }
        val state = withTimeout(waitMs) {
            control.state.first { !it.busy && (it.message != null || it.locked == false || it.error != null) }
        }
        notification to state
    }

    private suspend fun latestRecordedTitle(expected: String): String {
        val preferences = withTimeout(waitMs) {
            dataStore.data.first { snapshot ->
                JSONArray(snapshot[eventsKey] ?: "[]").optJSONObject(0)?.optString("title") == expected
            }
        }
        return requireNotNull(JSONArray(preferences[eventsKey]).optJSONObject(0)).getString("title")
    }

    private fun assertFactoryWasManualV2() {
        synchronized(factoryCalls) {
            assertEquals(listOf(FactoryCall(address, AimaProtocol.V2, true)), factoryCalls)
        }
    }

    private fun newTestAddress(): String {
        repeat(30) {
            val suffix = UUID.randomUUID().toString().replace("-", "").takeLast(6)
            val candidate = "02:7A:${suffix.substring(0, 2)}:${suffix.substring(2, 4)}:${suffix.substring(4, 6)}:01".uppercase()
            if (!keyStore.has(candidate)) return candidate
        }
        error("Unable to create a unique synthetic vehicle address")
    }

    private fun rideDataStore(context: Context): DataStore<Preferences> {
        val owner = Class.forName("org.openride.app.RideRepositoryKt")
        val getter = owner.getDeclaredMethod("getRideData", Context::class.java).apply { isAccessible = true }
        return getter.invoke(null, context) as DataStore<Preferences>
    }

    private data class FactoryCall(val address: String, val protocol: AimaProtocol, val allowEnrollment: Boolean)

    private class FakeDriver(
        private val unlockResult: VehicleDriver.Result = VehicleDriver.Result.CONFIRMED,
        private val authenticationFailure: RuntimeException? = null,
    ) : AuthenticatedVehicleDriver {
        override val supportsUnlock: Boolean = true
        override var isAuthorized: Boolean = false
            private set
        override var isLocked: Boolean? = true
            private set
        override var isPowered: Boolean? = false
            private set
        var authenticateCalls = 0
            private set
        var unlockCalls = 0
            private set
        var closeCalls = 0
            private set

        override fun authenticate() {
            authenticateCalls++
            authenticationFailure?.let { throw it }
            isAuthorized = true
        }

        override fun queryState() = Unit

        override fun unlock(): VehicleDriver.Result {
            unlockCalls++
            if (unlockResult == VehicleDriver.Result.CONFIRMED) isLocked = false
            return unlockResult
        }

        override fun lock(): VehicleDriver.Result {
            isLocked = true
            return VehicleDriver.Result.CONFIRMED
        }

        override fun power(enabled: Boolean): VehicleDriver.Result {
            isPowered = enabled
            return VehicleDriver.Result.CONFIRMED
        }

        override fun find(): VehicleDriver.Result = VehicleDriver.Result.CONFIRMED

        override fun close() {
            closeCalls++
        }
    }

    private companion object {
        val eventsKey = stringPreferencesKey("events")
        const val waitMs = 5_000L
        const val testUserId = "0123456789ABCDEF0123456789ABCDEF"
        const val testBluetoothKey = "synthetic-test-key-0123456789"
    }
}
