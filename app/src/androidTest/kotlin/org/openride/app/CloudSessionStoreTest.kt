package org.openride.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleBrand
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class CloudSessionStoreTest {
    private lateinit var store: CloudSessionStore
    private lateinit var testPreferences: SharedPreferences

    @Before
    fun setUp() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        testPreferences = appContext.getSharedPreferences(TEST_PREFERENCES, Context.MODE_PRIVATE)
        listOf(VehicleBrand.AIMA, VehicleBrand.YADEA).forEach { brand ->
            testPreferences.edit().remove(brand.name).commit()
        }
        val isolatedContext = object : ContextWrapper(appContext) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
                if (name == "cloud_accounts") testPreferences else super.getSharedPreferences(name, mode)
        }
        store = CloudSessionStore(isolatedContext)
    }

    @After
    fun cleanTestRecordsOnly() {
        listOf(VehicleBrand.AIMA, VehicleBrand.YADEA).forEach { brand ->
            assertTrue(testPreferences.edit().remove(brand.name).commit())
        }
    }

    @Test
    fun sessionTokenRoundTripsWithoutPlaintextInPreferences() {
        val session = JSONObject()
            .put("access_token", "synthetic-access-token-for-test-only")
            .put("refresh_token", "synthetic-refresh-token-for-test-only")
            .put("account_id", "synthetic-account-731")
        store.save(VehicleBrand.AIMA, session)

        val restored = requireNotNull(store.read(VehicleBrand.AIMA))
        assertEquals(session.getString("access_token"), restored.getString("access_token"))
        assertEquals(session.getString("refresh_token"), restored.getString("refresh_token"))
        assertEquals(session.getString("account_id"), restored.getString("account_id"))

        val storedValue = requireNotNull(testPreferences.getString(VehicleBrand.AIMA.name, null))
        assertFalse(storedValue.contains(session.getString("access_token")))
        assertFalse(storedValue.contains(session.getString("refresh_token")))
        assertFalse(storedValue.contains(session.getString("account_id")))
    }

    @Test
    fun brandSessionsAreReadIndependently() {
        val aimaSession = JSONObject()
            .put("access_token", "synthetic-aima-token")
            .put("account_id", "aima-test-account")
        val yadeaSession = JSONObject()
            .put("access_token", "synthetic-yadea-token")
            .put("account_id", "yadea-test-account")

        store.save(VehicleBrand.AIMA, aimaSession)
        store.save(VehicleBrand.YADEA, yadeaSession)

        assertEquals("synthetic-aima-token", store.read(VehicleBrand.AIMA)?.getString("access_token"))
        assertEquals("aima-test-account", store.read(VehicleBrand.AIMA)?.getString("account_id"))
        assertEquals("synthetic-yadea-token", store.read(VehicleBrand.YADEA)?.getString("access_token"))
        assertEquals("yadea-test-account", store.read(VehicleBrand.YADEA)?.getString("account_id"))
    }

    @Test
    fun logoutRemovesOnlyTheSelectedBrandSession() {
        store.save(VehicleBrand.AIMA, JSONObject().put("access_token", "synthetic-aima-token"))
        store.save(VehicleBrand.YADEA, JSONObject().put("access_token", "synthetic-yadea-token"))

        store.remove(VehicleBrand.AIMA)

        assertNull(store.read(VehicleBrand.AIMA))
        assertNull(testPreferences.getString(VehicleBrand.AIMA.name, null))
        assertEquals("synthetic-yadea-token", store.read(VehicleBrand.YADEA)?.getString("access_token"))
    }

    @Test
    fun concurrentFirstSavesForDifferentBrandsCanBothBeReadBack() {
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val sessions = mapOf(
            VehicleBrand.AIMA to JSONObject().put("access_token", "synthetic-concurrent-aima-token"),
            VehicleBrand.YADEA to JSONObject().put("access_token", "synthetic-concurrent-yadea-token"),
        )

        try {
            val writes = sessions.map { (brand, session) ->
                executor.submit(Callable {
                    assertTrue(start.await(5, TimeUnit.SECONDS))
                    store.save(brand, session)
                })
            }
            start.countDown()
            writes.forEach { it.get(10, TimeUnit.SECONDS) }

            assertEquals("synthetic-concurrent-aima-token", store.read(VehicleBrand.AIMA)?.getString("access_token"))
            assertEquals("synthetic-concurrent-yadea-token", store.read(VehicleBrand.YADEA)?.getString("access_token"))
        } finally {
            executor.shutdownNow()
        }
    }

    private companion object {
        const val TEST_PREFERENCES = "cloud_session_store_android_test_records"
    }
}
