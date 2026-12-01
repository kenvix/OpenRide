package org.openride.app

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.AimaProtocol
import org.openride.core.AuthenticatedVehicleDriver
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleDriver
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BackgroundVehicleConnectionTest {
    private lateinit var base: IsolatedApplicationContext
    private lateinit var app: RideApplication
    private lateinit var repository: RideRepository
    private lateinit var address: String
    private lateinit var credentials: VehicleCredentials
    private lateinit var keyStore: VehicleKeyStore
    private lateinit var control: RealVehicleControl
    private val nextDrivers = LinkedBlockingQueue<FakeDriver>()
    private val factoryCalls = CopyOnWriteArrayList<FactoryCall>()

    @Before
    fun setUp() = runBlocking {
        val originalAppContext = ApplicationProvider.getApplicationContext<Context>()
        val id = UUID.randomUUID().toString().replace("-", "")
        base = IsolatedApplicationContext(originalAppContext, id)
        app = InstrumentationRegistry.getInstrumentation()
            .newApplication(RideApplication::class.java.classLoader, RideApplication::class.java.name, base) as RideApplication
        base.application = app
        app.onCreate()

        repository = app.repository
        withTimeout(TEST_TIMEOUT_MS) { repository.ready.first { it } }
        address = newSyntheticAddress()
        credentials = VehicleCredentials(
            protocol = AimaProtocol.V2,
            userId = TEST_USER_ID,
            bluetoothKey = TEST_BLUETOOTH_KEY,
        )
        keyStore = VehicleKeyStore(app)
        keyStore.save(address, credentials)
        repository.change { it.copy(selected = address, monitoring = true, automaticUnlock = false, automaticPowerOn = false) }
        withTimeout(TEST_TIMEOUT_MS) { repository.settings.first { it.selected == address && it.monitoring } }

        control = RealVehicleControl(app) { vehicleCredentials, vehicleAddress, allowEnrollment, _ ->
            factoryCalls += FactoryCall(vehicleAddress, vehicleCredentials.protocol, allowEnrollment)
            requireNotNull(nextDrivers.poll()) { "A synthetic driver must be queued before a read or manual operation" }
        }
        control.selected(address)
    }

    @After
    fun cleanIsolatedState() = runBlocking {
        if (::control.isInitialized) cancelPrivateScope(control)
        if (::app.isInitialized) {
            runCatching { app.repository.change { it.copy(monitoring = false, selected = "") } }
            if (::keyStore.isInitialized && ::address.isInitialized) runCatching { keyStore.remove(address) }
            runCatching { cancelPrivateScope(app.repository) }
        }
    }

    @Test
    fun busyBackgroundReadSkipsPromptlyAndALaterAttemptRunsWithoutSendingControlCommands() = runBlocking {
        val manualEntered = CountDownLatch(1)
        val manualInterrupted = CountDownLatch(1)
        val releaseManual = CountDownLatch(1)
        val manualDriver = FakeDriver {
            manualEntered.countDown()
            try {
                check(releaseManual.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "Manual operation was not released" }
            } catch (error: InterruptedException) {
                manualInterrupted.countDown()
                throw error
            }
        }
        nextDrivers.put(manualDriver)

        control.action(VehicleAction.UNLOCK)
        assertTrue("Manual fake driver did not start", manualEntered.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))
        assertTrue(control.operating)

        val skipped = withTimeout(1_000L) { control.readWhenDetected(address).await() }
        assertFalse(skipped)
        assertTrue("A busy background attempt must not wait behind the manual operation", control.operating)
        assertEquals(0, manualDriver.unlockCalls)
        control.cancelBackgroundRead(address)
        assertFalse("Background cancellation must leave manual work alone", manualInterrupted.await(100, TimeUnit.MILLISECONDS))
        assertTrue(control.operating)

        releaseManual.countDown()
        withTimeout(TEST_TIMEOUT_MS) { control.state.first { !it.busy && it.locked == false } }
        assertEquals(1, manualDriver.unlockCalls)
        assertEquals(1, manualDriver.closeCalls)

        val retryDriver = FakeDriver()
        nextDrivers.put(retryDriver)
        val retryResult = withTimeout(TEST_TIMEOUT_MS) { control.readWhenDetected(address).await() }

        // A fake driver does not create a GATT connection, so readiness remains false.
        // Authentication proves that the new attempt ran after the busy skip.
        assertFalse(retryResult)
        assertEquals(1, retryDriver.authenticateCalls)
        assertEquals(0, retryDriver.unlockCalls)
        assertEquals(0, retryDriver.lockCalls)
        assertEquals(0, retryDriver.powerCalls)
        assertEquals(0, retryDriver.findCalls)
        assertEquals(
            listOf(
                FactoryCall(address, AimaProtocol.V2, true),
                FactoryCall(address, AimaProtocol.V2, false),
            ),
            factoryCalls.toList(),
        )
    }

    @Test
    fun missingKeyAndUnselectedKeyAreSkippedWithoutCreatingDrivers() = runBlocking {
        keyStore.remove(address)
        assertFalse(withTimeout(TEST_TIMEOUT_MS) { control.readWhenDetected(address).await() })
        keyStore.save(address, credentials)

        val otherAddress = newSyntheticAddress()
        keyStore.save(otherAddress, credentials)
        try {
            assertFalse(withTimeout(TEST_TIMEOUT_MS) { control.readWhenDetected(otherAddress).await() })
            repository.change { it.copy(monitoring = false) }
            withTimeout(TEST_TIMEOUT_MS) { repository.settings.first { !it.monitoring } }
            assertFalse(withTimeout(TEST_TIMEOUT_MS) { control.readWhenDetected(address).await() })
            assertTrue(factoryCalls.isEmpty())
        } finally {
            keyStore.remove(otherAddress)
        }
    }

    @Test
    fun stoppingBackgroundPreparationCancelsOnlyTheMatchingRead() = runBlocking {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val driver = FakeDriver {
            entered.countDown()
            try {
                check(release.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "Background read was not released" }
            } catch (error: InterruptedException) {
                interrupted.countDown()
                throw error
            }
        }
        nextDrivers.put(driver)

        val preparation = control.readWhenDetected(address)
        assertTrue("Background fake driver did not start", entered.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))

        control.cancelBackgroundRead(newSyntheticAddress())
        assertFalse("A different address must not cancel the active read", preparation.isCompleted)

        preparation.cancel(CancellationException("synthetic service stop"))
        control.cancelBackgroundRead(address)
        withTimeout(TEST_TIMEOUT_MS) { preparation.join() }
        assertTrue("Matching cancellation must interrupt background authentication", interrupted.await(TEST_TIMEOUT_MS, TimeUnit.MILLISECONDS))
        withTimeout(TEST_TIMEOUT_MS) { while (control.operating) kotlinx.coroutines.delay(10) }
        assertEquals(1, driver.closeCalls)
        assertEquals(0, driver.unlockCalls)
        assertEquals(0, driver.lockCalls)
        assertEquals(0, driver.powerCalls)
        assertEquals(0, driver.findCalls)
    }

    private fun newSyntheticAddress(): String {
        val suffix = UUID.randomUUID().toString().replace("-", "").takeLast(6)
        return "02:7A:${suffix.substring(0, 2)}:${suffix.substring(2, 4)}:${suffix.substring(4, 6)}:01".uppercase()
    }

    private fun cancelPrivateScope(owner: Any) {
        val scopeField = owner.javaClass.getDeclaredField("scope").apply { isAccessible = true }
        (scopeField.get(owner) as CoroutineScope).cancel()
    }

    private data class FactoryCall(val address: String, val protocol: AimaProtocol, val allowEnrollment: Boolean)

    private class FakeDriver(private val beforeAuthenticate: (() -> Unit)? = null) : AuthenticatedVehicleDriver {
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
        var lockCalls = 0
            private set
        var powerCalls = 0
            private set
        var findCalls = 0
            private set
        var closeCalls = 0
            private set

        override fun authenticate() {
            authenticateCalls++
            beforeAuthenticate?.invoke()
            isAuthorized = true
        }

        override fun queryState() = Unit

        override fun unlock(): VehicleDriver.Result {
            unlockCalls++
            isLocked = false
            return VehicleDriver.Result.CONFIRMED
        }

        override fun lock(): VehicleDriver.Result {
            lockCalls++
            isLocked = true
            return VehicleDriver.Result.CONFIRMED
        }

        override fun power(enabled: Boolean): VehicleDriver.Result {
            powerCalls++
            isPowered = enabled
            return VehicleDriver.Result.CONFIRMED
        }

        override fun find(): VehicleDriver.Result {
            findCalls++
            return VehicleDriver.Result.CONFIRMED
        }

        override fun close() {
            closeCalls++
        }
    }

    private class IsolatedApplicationContext(base: Context, private val id: String) : ContextWrapper(base) {
        private val root = File(base.cacheDir, "background-connection-tests/$id")
        lateinit var application: RideApplication

        override fun getApplicationContext(): Context = if (::application.isInitialized) application else this
        override fun getDataDir(): File = root.apply { mkdirs() }
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
        override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
        override fun getNoBackupFilesDir(): File = File(root, "no_backup").apply { mkdirs() }
        override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("background-$id-$name", mode)
    }

    private companion object {
        const val TEST_TIMEOUT_MS = 5_000L
        const val TEST_USER_ID = "0123456789ABCDEF0123456789ABCDEF"
        const val TEST_BLUETOOTH_KEY = "synthetic-test-key-0123456789"
    }
}
