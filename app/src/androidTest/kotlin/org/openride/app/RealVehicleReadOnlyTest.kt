package org.openride.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.AuthenticatedVehicleDriver
import org.openride.core.vehicleDriver

@RunWith(AndroidJUnit4::class)
class RealVehicleReadOnlyTest {
    @Test
    fun authenticateAndReadSelectedVehicleOnlyWithExplicitArgument() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        assumeTrue(
            "Set openride.realVehicleReadOnly=true to run the real-vehicle read-only check",
            InstrumentationRegistry.getArguments().getString("openride.realVehicleReadOnly") == "true",
        )

        val context = instrumentation.targetContext.applicationContext
        val selected = runBlocking { context.rideRepository.freshSettings().selected }
        assumeTrue("No vehicle is selected", selected.isNotBlank())

        val credentials = try {
            VehicleKeyStore(context).read(selected)
        } catch (error: Exception) {
            org.junit.Assert.fail("Unable to read selected vehicle credentials (${error.javaClass.simpleName})")
            return
        }
        assumeTrue("No key is stored for the selected vehicle", credentials != null)
        val selectedCredentials = requireNotNull(credentials)

        var driver: AuthenticatedVehicleDriver? = null
        try {
            val activeDriver = vehicleDriver(
                selectedCredentials,
                GattVehicleTransport(context, selected, selectedCredentials.protocol),
                allowEnrollment = false,
            )
            driver = activeDriver
            activeDriver.authenticate()
            activeDriver.queryState()
            assertTrue("Vehicle authentication was not confirmed", activeDriver.isAuthorized)
            assertNotNull("Vehicle lock state was not returned", activeDriver.isLocked)
            Log.i(
                "OpenRideReadOnly",
                "locked=${activeDriver.isLocked}, powered=${activeDriver.isPowered}, protocol=${selectedCredentials.protocol.name}",
            )
        } catch (error: Exception) {
            org.junit.Assert.fail("Read-only vehicle query failed (${error.javaClass.simpleName})")
        } finally {
            runCatching { driver?.close() }
        }
    }
}
