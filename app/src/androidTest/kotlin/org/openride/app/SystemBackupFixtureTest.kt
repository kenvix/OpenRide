package org.openride.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol

@RunWith(AndroidJUnit4::class)
class SystemBackupFixtureTest {
    @Before
    fun requireExplicitManualBackupFixtureRun() {
        assumeTrue(
            "Run only during the manual backup fixture flow",
            InstrumentationRegistry.getArguments().getString("manualBackupFixture") == "true",
        )
    }

    @Test
    fun seed() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        VehicleKeyStore(context).save(ADDRESS, VehicleCredentials(VehicleProtocol.STANDARD, k1 = ORIGINAL_K1))
        assertTrue(
            context.getSharedPreferences("cloud_device", Context.MODE_PRIVATE)
                .edit().putString("backup_test_marker", "seed").commit(),
        )
    }

    @Test
    fun mutate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        VehicleKeyStore(context).save(ADDRESS, VehicleCredentials(VehicleProtocol.STANDARD, k1 = MUTATED_K1))
        assertTrue(
            context.getSharedPreferences("cloud_device", Context.MODE_PRIVATE)
                .edit().putString("backup_test_marker", "changed").commit(),
        )
    }

    @Test
    fun verify() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val credentials = requireNotNull(VehicleKeyStore(context).read(ADDRESS))
        assertEquals(VehicleProtocol.STANDARD, credentials.protocol)
        assertEquals(ORIGINAL_K1, credentials.k1)
        assertEquals(
            "seed",
            context.getSharedPreferences("cloud_device", Context.MODE_PRIVATE)
                .getString("backup_test_marker", null),
        )
    }

    private companion object {
        const val ADDRESS = "02:00:00:00:BB:11"
        const val ORIGINAL_K1 = "00112233445566778899AABBCCDDEEFF"
        const val MUTATED_K1 = "FFEEDDCCBBAA99887766554433221100"
    }
}
