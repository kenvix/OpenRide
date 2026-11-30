package org.openride.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.AimaProtocol
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol
import java.util.UUID
import javax.crypto.AEADBadTagException

@RunWith(AndroidJUnit4::class)
class VehicleKeyStoreTest {
    private lateinit var store: VehicleKeyStore
    private lateinit var preferences: android.content.SharedPreferences
    private val testAddresses = linkedSetOf<String>()

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        store = VehicleKeyStore(context)
        preferences = context.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE)
    }

    @After
    fun removeTestRecords() {
        testAddresses.forEach(store::remove)
    }

    @Test
    fun importsAndDecryptsCredentialsForTheMatchingVehicle() {
        val address = newTestAddress()
        val userId = "0123456789ABCDEF0123456789ABCDEF"
        val bluetoothKey = "synthetic-test-secret-0123456789"

        store.import(address.lowercase(), keyJson(address, userId, bluetoothKey))

        assertTrue(store.has(address))
        val credentials = store.read(address.lowercase())
        assertTrue(credentials != null)
        assertEquals(AimaProtocol.V2, credentials?.protocol)
        assertEquals(userId, credentials?.userId)
        assertEquals(bluetoothKey, credentials?.bluetoothKey)
    }

    @Test
    fun rejectsMismatchedAddressWithoutReplacingStoredKey() {
        val address = newTestAddress()
        val otherAddress = newTestAddress()
        val originalKey = "synthetic-original-key-0123456789"
        store.import(address, keyJson(address, "11111111111111111111111111111111", originalKey))

        assertThrows(IllegalArgumentException::class.java) {
            store.import(address, keyJson(otherAddress, "22222222222222222222222222222222", "synthetic-replacement-key-0123456"))
        }

        assertEquals(originalKey, store.read(address)?.bluetoothKey)
        assertFalse(store.has(otherAddress))
    }

    @Test
    fun rejectsUnsupportedProtocolWithoutReplacingStoredKey() {
        val address = newTestAddress()
        val originalKey = "synthetic-original-key-0123456789"
        store.import(address, keyJson(address, "11111111111111111111111111111111", originalKey))

        assertThrows(IllegalStateException::class.java) {
            store.import(address, keyJson(address, "22222222222222222222222222222222", "synthetic-replacement-key-0123456", "V99"))
        }

        assertEquals(originalKey, store.read(address)?.bluetoothKey)
    }

    @Test
    fun storedPreferenceValueDoesNotExposeRawUserIdOrBluetoothKey() {
        val address = newTestAddress()
        val userId = "0123456789ABCDEF0123456789ABCDEF"
        val bluetoothKey = "synthetic-test-secret-0123456789"
        store.import(address, keyJson(address, userId, bluetoothKey))

        val storedValue = preferences.getString(address, null)
        assertTrue("encrypted vehicle entry should exist", !storedValue.isNullOrEmpty())
        assertFalse(storedValue.orEmpty().contains(userId))
        assertFalse(storedValue.orEmpty().contains(bluetoothKey))
    }

    @Test
    fun standardCredentialsRoundTripWithK1Only() {
        val address = newTestAddress()
        val k1 = "00112233445566778899AABBCCDDEEFF"

        store.import(address, standardKeyJson(address, AimaProtocol.STANDARD, k1 = k1))

        val credentials = requireNotNull(store.read(address))
        assertEquals(AimaProtocol.STANDARD, credentials.protocol)
        assertNull(credentials.k0)
        assertEquals(k1, credentials.k1)
    }

    @Test
    fun standard21CredentialsRoundTripWithK0AndK1() {
        val address = newTestAddress()
        val k0 = "00112233445566778899AABBCCDDEEFF"
        val k1 = "FFEEDDCCBBAA99887766554433221100"

        store.import(address, standardKeyJson(address, AimaProtocol.STANDARD_2_1, k0 = k0, k1 = k1))

        val credentials = requireNotNull(store.read(address))
        assertEquals(AimaProtocol.STANDARD_2_1, credentials.protocol)
        assertEquals(k0, credentials.k0)
        assertEquals(k1, credentials.k1)
    }

    @Test
    fun saveKeepsDerivedCredentialsBoundToTheirVehicleAddress() {
        val address = newTestAddress()
        val otherAddress = newTestAddress()
        val k0 = "00112233445566778899AABBCCDDEEFF"
        val k1 = "FFEEDDCCBBAA99887766554433221100"
        val credentials = VehicleCredentials(AimaProtocol.STANDARD_2_1, k0 = k0, k1 = k1)

        store.save(address, credentials)

        val restored = requireNotNull(store.read(address))
        assertEquals(AimaProtocol.STANDARD_2_1, restored.protocol)
        assertEquals(k0, restored.k0)
        assertEquals(k1, restored.k1)
        val storedEnvelope = requireNotNull(preferences.getString(address, null))
        assertTrue(preferences.edit().putString(otherAddress, storedEnvelope).commit())
        assertThrows(AEADBadTagException::class.java) { store.read(otherAddress) }
    }

    @Test
    fun invalidStandardKeyHexAndLengthDoNotReplaceExistingKey() {
        val address = newTestAddress()
        val originalK1 = "FFEEDDCCBBAA99887766554433221100"
        store.import(address, standardKeyJson(address, AimaProtocol.STANDARD, k1 = originalK1))

        assertThrows(NumberFormatException::class.java) {
            store.import(address, standardKeyJson(address, AimaProtocol.STANDARD, k1 = "00112233445566778899AABBCCDDEEFG"))
        }
        assertEquals(originalK1, store.read(address)?.k1)

        assertThrows(IllegalArgumentException::class.java) {
            store.import(address, standardKeyJson(address, AimaProtocol.STANDARD, k1 = "00112233445566778899AABBCCDDEE"))
        }
        assertEquals(originalK1, store.read(address)?.k1)
    }

    @Test
    fun vehicleRecordsAreIndependentAndRemovingOneKeepsTheOther() {
        val firstAddress = newTestAddress()
        val secondAddress = newTestAddress()
        val firstKey = "synthetic-first-key-0123456789"
        val secondKey = "synthetic-second-key-0123456789"
        store.import(firstAddress, keyJson(firstAddress, "11111111111111111111111111111111", firstKey))
        store.import(secondAddress, keyJson(secondAddress, "22222222222222222222222222222222", secondKey))
        store.setAttempted(firstAddress, true)
        store.setAttempted(secondAddress, true)

        store.remove(firstAddress)

        assertFalse(store.has(firstAddress))
        assertNull(store.read(firstAddress))
        assertFalse(store.attempted(firstAddress))
        assertTrue(store.has(secondAddress))
        assertEquals(secondKey, store.read(secondAddress)?.bluetoothKey)
        assertTrue(store.attempted(secondAddress))
    }

    @Test
    fun yadeaOwnerTokenAliasRoundTripsWithNonDefaultBindingType() {
        val address = newTestAddress()
        val ownerToken = "0123456789ABCDEF0123456789ABCDEF"

        store.import(address, yadeaKeyJson(address, ownerToken, bindingType = 6))

        assertTrue(store.has(address))
        assertYadeaCredentials(address, ownerToken, bindingType = 6)
    }

    @Test
    fun yadeaClassicAndCrcScooterImportWithOnlyVehicleAddress() {
        listOf(VehicleProtocol.YADEA_CLASSIC, VehicleProtocol.YADEA_SCOOTER).forEach { protocol ->
            val address = newTestAddress()
            val json = JSONObject()
                .put("protocol", protocol.name)
                .put("bluetoothMac", address)

            store.import(address, json.toString())

            val credentials = requireNotNull(store.read(address))
            assertEquals(protocol, credentials.protocol)
            assertEquals("", credentials.userId)
            assertEquals("", credentials.bluetoothKey)
        }
    }

    @Test
    fun yadeaScooterTtpRequiresA16ByteOwnerToken() {
        val validAddress = newTestAddress()
        val ownerToken = "0123456789ABCDEF0123456789ABCDEF"
        store.import(
            validAddress,
            JSONObject()
                .put("protocol", VehicleProtocol.YADEA_SCOOTER_TTP.name)
                .put("bluetoothMac", validAddress)
                .put("ownerToken", ownerToken)
                .toString(),
        )

        val credentials = requireNotNull(store.read(validAddress))
        assertEquals(VehicleProtocol.YADEA_SCOOTER_TTP, credentials.protocol)
        assertEquals(ownerToken, credentials.bluetoothKey)

        val invalidAddress = newTestAddress()
        assertThrows(IllegalArgumentException::class.java) {
            store.import(
                invalidAddress,
                JSONObject()
                    .put("protocol", VehicleProtocol.YADEA_SCOOTER_TTP.name)
                    .put("bluetoothMac", invalidAddress)
                    .put("ownerToken", "0123456789ABCDEF0123456789ABCD")
                    .toString(),
            )
        }
        assertFalse(store.has(invalidAddress))
    }

    @Test
    fun invalidYadeaTokenOrBindingTypeDoesNotReplaceStoredKey() {
        val address = newTestAddress()
        val originalToken = "0123456789ABCDEF0123456789ABCDEF"
        store.import(address, yadeaKeyJson(address, originalToken, bindingType = 6))

        assertThrows(IllegalArgumentException::class.java) {
            store.import(address, yadeaKeyJson(address, "00112233445566778899AABBCCDDEE", bindingType = 4))
        }
        assertYadeaCredentials(address, originalToken, bindingType = 6)

        assertThrows(NumberFormatException::class.java) {
            store.import(address, yadeaKeyJson(address, "0123456789ABCDEG0123456789ABCDEF", bindingType = 4))
        }
        assertYadeaCredentials(address, originalToken, bindingType = 6)

        assertThrows(IllegalArgumentException::class.java) {
            store.import(address, yadeaKeyJson(address, "00112233445566778899AABBCCDDEEFF", bindingType = 3.5))
        }
        assertYadeaCredentials(address, originalToken, bindingType = 6)
    }

    private fun newTestAddress(): String {
        val address = "02:" + UUID.randomUUID().toString().replace("-", "").take(10)
            .chunked(2).joinToString(":").uppercase()
        testAddresses += address
        return address
    }

    private fun keyJson(address: String, userId: String, bluetoothKey: String, protocol: String = "2"): String =
        JSONObject()
            .put("protocol", protocol)
            .put("userId", userId)
            .put("bluetoothKey", bluetoothKey)
            .put("bluetoothMac", address)
            .toString()

    private fun standardKeyJson(
        address: String,
        protocol: AimaProtocol,
        k0: String? = null,
        k1: String? = null,
    ): String = JSONObject()
        .put("protocol", protocol.name)
        .put("bluetoothMac", address)
        .apply {
            if (k0 != null) put("k0", k0)
            if (k1 != null) put("k1", k1)
        }
        .toString()

    private fun yadeaKeyJson(address: String, ownerToken: String, bindingType: Any = 1): String =
        JSONObject()
            .put("protocol", VehicleProtocol.YADEA_TTP.name)
            .put("bluetoothMac", address)
            .put("ownerToken", ownerToken)
            .put("bindingType", bindingType)
            .toString()

    private fun assertYadeaCredentials(address: String, ownerToken: String, bindingType: Int) {
        val credentials = requireNotNull(store.read(address))
        assertEquals(VehicleProtocol.YADEA_TTP, credentials.protocol)
        assertTrue("ownerToken alias should be restored as the credential key", credentials.bluetoothKey == ownerToken)
        assertEquals(bindingType, credentials.bindingType)
    }
}
