package org.openride.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleBrand
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

@RunWith(AndroidJUnit4::class)
class BackupRestoreTest {
    @Test
    fun copiedPreferencesAndStorageKeyRestoreEveryCredentialAndBothBrandSessions() {
        val source = isolatedContext()
        val restored = isolatedContext()
        assertNotEquals(source.filesDir.absolutePath, restored.filesDir.absolutePath)
        assertNotSame(
            source.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE),
            restored.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE),
        )

        val sourceKeys = VehicleKeyStore(source)
        val expectedCredentials = linkedMapOf<String, VehicleCredentials>()
        VehicleProtocol.entries.forEachIndexed { index, protocol ->
            val address = testAddress(index)
            val credentials = credentials(protocol)
            sourceKeys.save(address, credentials)
            expectedCredentials[address] = credentials
        }

        val sourceSessions = CloudSessionStore(source)
        val expectedSessions = mapOf(
            VehicleBrand.AIMA to session("aima"),
            VehicleBrand.YADEA to session("yadea"),
        )
        expectedSessions.forEach(sourceSessions::save)

        copyPreferences(source, restored, "vehicle_keys")
        copyPreferences(source, restored, "cloud_accounts")
        copyStorageKey(source, restored)

        val restoredKeys = VehicleKeyStore(restored)
        expectedCredentials.forEach { (address, expected) ->
            assertCredentialsEqual(expected, requireNotNull(restoredKeys.read(address)))
        }
        val restoredSessions = CloudSessionStore(restored)
        expectedSessions.forEach { (brand, expected) ->
            assertJsonEquals(expected, requireNotNull(restoredSessions.read(brand)))
        }
    }

    @Test
    fun encryptedRecordsRemainBoundToVehicleAddressAndCloudBrand() {
        val source = isolatedContext()
        val restored = isolatedContext()
        val address = testAddress(30)
        val otherAddress = testAddress(31)
        VehicleKeyStore(source).save(address, credentials(VehicleProtocol.V2))
        val sourceVehiclePreferences = source.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE)
        val vehicleEnvelope = requireNotNull(sourceVehiclePreferences.getString(address, null))

        val sessions = CloudSessionStore(source)
        sessions.save(VehicleBrand.AIMA, session("source-aima"))
        sessions.save(VehicleBrand.YADEA, session("source-yadea"))
        val sourceCloudPreferences = source.getSharedPreferences("cloud_accounts", Context.MODE_PRIVATE)
        val aimaEnvelope = requireNotNull(sourceCloudPreferences.getString(VehicleBrand.AIMA.name, null))

        copyPreferences(source, restored, "vehicle_keys")
        copyPreferences(source, restored, "cloud_accounts")
        copyStorageKey(source, restored)
        val restoredVehiclePreferences = restored.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE)
        assertTrue(restoredVehiclePreferences.edit().putString(otherAddress, vehicleEnvelope).commit())
        val restoredCloudPreferences = restored.getSharedPreferences("cloud_accounts", Context.MODE_PRIVATE)
        assertTrue(restoredCloudPreferences.edit().putString(VehicleBrand.YADEA.name, aimaEnvelope).commit())

        assertThrows(AEADBadTagException::class.java) { VehicleKeyStore(restored).read(otherAddress) }
        assertThrows(AEADBadTagException::class.java) { CloudSessionStore(restored).read(VehicleBrand.YADEA) }
    }

    @Test
    fun missingOrCorruptStorageKeyFailsWithoutCreatingOrReplacingTheKeyFile() {
        val source = isolatedContext()
        val address = testAddress(40)
        VehicleKeyStore(source).save(address, credentials(VehicleProtocol.V2))
        val storedVehicle = requireNotNull(
            source.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE).getString(address, null),
        )

        val missingKeyContext = isolatedContext()
        copyPreferences(source, missingKeyContext, "vehicle_keys")
        val missingKeyFile = storageKeyFile(missingKeyContext)
        assertFalse(missingKeyFile.exists())
        assertThrows(IOException::class.java) { VehicleKeyStore(missingKeyContext).read(address) }
        assertFalse(missingKeyFile.exists())
        assertEquals(
            storedVehicle,
            missingKeyContext.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE).getString(address, null),
        )

        val corruptKeyContext = isolatedContext()
        copyPreferences(source, corruptKeyContext, "vehicle_keys")
        val corruptKey = byteArrayOf(3, 7, 11, 19, 23)
        val corruptKeyFile = storageKeyFile(corruptKeyContext)
        assertTrue(corruptKeyFile.parentFile!!.mkdirs())
        corruptKeyFile.writeBytes(corruptKey)

        assertThrows(IllegalArgumentException::class.java) { VehicleKeyStore(corruptKeyContext).read(address) }
        assertArrayEquals(corruptKey, corruptKeyFile.readBytes())
        assertEquals(
            storedVehicle,
            corruptKeyContext.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE).getString(address, null),
        )
    }

    @Test
    fun legacyAndroidKeyStoreRecordsMigrateAndRestoreWithoutChangingAliases() {
        val source = isolatedContext()
        val address = testAddress(50)
        val expectedCredentials = credentials(VehicleProtocol.V2)
        val credentialJson = JSONObject()
            .put("protocol", expectedCredentials.protocol.name)
            .put("bluetoothMac", address)
            .put("userId", expectedCredentials.userId)
            .put("bluetoothKey", expectedCredentials.bluetoothKey)
            .toString()
        val vehicleAlias = "org.openride.vehicle.keys"
        val cloudAlias = "org.openride.cloud.accounts"
        val vehicleAliasSentinel = legacyEnvelope(vehicleAlias, "vehicle-alias-sentinel", "vehicle-sentinel")
        val cloudAliasSentinel = legacyEnvelope(cloudAlias, "cloud-alias-sentinel", "cloud-sentinel")
        val legacyVehicle = legacyEnvelope(vehicleAlias, credentialJson, address)
        val expectedSession = session("legacy-yadea")
        val legacySession = legacyEnvelope(cloudAlias, expectedSession.toString(), VehicleBrand.YADEA.name)

        assertTrue(
            source.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE).edit()
                .putString(address, legacyVehicle).commit(),
        )
        assertTrue(
            source.getSharedPreferences("cloud_accounts", Context.MODE_PRIVATE).edit()
                .putString(VehicleBrand.YADEA.name, legacySession).commit(),
        )

        assertFalse(legacyVehicle.startsWith("v2:"))
        assertFalse(legacySession.startsWith("v2:"))
        assertCredentialsEqual(expectedCredentials, requireNotNull(VehicleKeyStore(source).read(address)))
        assertJsonEquals(expectedSession, requireNotNull(CloudSessionStore(source).read(VehicleBrand.YADEA)))

        val migratedVehicle = requireNotNull(
            source.getSharedPreferences("vehicle_keys", Context.MODE_PRIVATE).getString(address, null),
        )
        val migratedSession = requireNotNull(
            source.getSharedPreferences("cloud_accounts", Context.MODE_PRIVATE).getString(VehicleBrand.YADEA.name, null),
        )
        assertTrue(migratedVehicle.startsWith("v2:"))
        assertTrue(migratedSession.startsWith("v2:"))
        assertEquals("vehicle-alias-sentinel", decryptLegacy(vehicleAliasSentinel, vehicleAlias, "vehicle-sentinel"))
        assertEquals("cloud-alias-sentinel", decryptLegacy(cloudAliasSentinel, cloudAlias, "cloud-sentinel"))

        val restored = isolatedContext()
        copyPreferences(source, restored, "vehicle_keys")
        copyPreferences(source, restored, "cloud_accounts")
        copyStorageKey(source, restored)
        assertCredentialsEqual(expectedCredentials, requireNotNull(VehicleKeyStore(restored).read(address)))
        assertJsonEquals(expectedSession, requireNotNull(CloudSessionStore(restored).read(VehicleBrand.YADEA)))
    }

    private fun isolatedContext(): IsolatedBackupContext {
        val base = ApplicationProvider.getApplicationContext<Context>()
        val id = UUID.randomUUID().toString().replace("-", "")
        return IsolatedBackupContext(
            base,
            File(base.cacheDir, "backup-restore-tests/$id/files"),
            "backup_restore_$id",
        )
    }

    private fun copyPreferences(source: Context, destination: Context, name: String) {
        val values = source.getSharedPreferences(name, Context.MODE_PRIVATE).all
        val editor = destination.getSharedPreferences(name, Context.MODE_PRIVATE).edit()
        values.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> error("Unsupported SharedPreferences value type: ${value?.javaClass?.name}")
            }
        }
        assertTrue(editor.commit())
    }

    private fun copyStorageKey(source: Context, destination: Context) {
        val sourceFile = storageKeyFile(source)
        assertTrue(sourceFile.isFile)
        val destinationFile = storageKeyFile(destination)
        assertFalse(destinationFile.exists())
        assertTrue(destinationFile.parentFile!!.mkdirs())
        sourceFile.copyTo(destinationFile, overwrite = false)
        assertArrayEquals(sourceFile.readBytes(), destinationFile.readBytes())
    }

    private fun storageKeyFile(context: Context) = File(context.filesDir, BackupCompatibleCipher.KEY_PATH)

    private fun credentials(protocol: VehicleProtocol): VehicleCredentials = when (protocol) {
        VehicleProtocol.V1, VehicleProtocol.V2, VehicleProtocol.V3_BIND -> VehicleCredentials(
            protocol,
            userId = "0123456789abcdef0123456789abcdef",
            bluetoothKey = "SyntheticNativeKeyForBackupTest",
        )
        VehicleProtocol.STANDARD -> VehicleCredentials(
            protocol,
            k1 = "00112233445566778899AABBCCDDEEFF",
        )
        VehicleProtocol.STANDARD_2_1 -> VehicleCredentials(
            protocol,
            k0 = "00112233445566778899AABBCCDDEEFF",
            k1 = "FFEEDDCCBBAA99887766554433221100",
        )
        VehicleProtocol.YADEA_TTP, VehicleProtocol.YADEA_SCOOTER_TTP -> VehicleCredentials(
            protocol,
            bluetoothKey = "00112233445566778899AABBCCDDEEFF",
            bindingType = 6,
        )
        VehicleProtocol.YADEA_CLASSIC, VehicleProtocol.YADEA_SCOOTER -> VehicleCredentials(protocol)
    }

    private fun session(label: String) = JSONObject()
        .put("accessToken", "synthetic-$label-access-token")
        .put("refreshToken", "synthetic-$label-refresh-token")
        .put("userId", "synthetic-$label-user-42")

    private fun testAddress(index: Int) = "02:11:22:33:44:${(0x10 + index).toString(16).padStart(2, '0')}".uppercase()

    private fun assertCredentialsEqual(expected: VehicleCredentials, actual: VehicleCredentials) {
        assertEquals(expected.protocol, actual.protocol)
        assertEquals(expected.userId, actual.userId)
        assertEquals(expected.bluetoothKey, actual.bluetoothKey)
        assertEquals(expected.k0, actual.k0)
        assertEquals(expected.k1, actual.k1)
        assertEquals(expected.bindingType, actual.bindingType)
    }

    private fun assertJsonEquals(expected: JSONObject, actual: JSONObject) {
        expected.keys().forEach { key -> assertEquals(expected.get(key), actual.get(key)) }
        assertEquals(expected.length(), actual.length())
    }

    private fun legacyEnvelope(alias: String, plaintext: String, identity: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, legacyKey(alias))
        cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
        val bytes = cipher.iv + cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(bytes, Base64.NO_WRAP)
    }

    private fun decryptLegacy(encoded: String, alias: String, identity: String): String {
        val bytes = Base64.decode(encoded, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, legacyKey(alias), GCMParameterSpec(128, bytes.copyOf(12)))
        cipher.updateAAD(identity.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(bytes.copyOfRange(12, bytes.size)).toString(Charsets.UTF_8)
    }

    private fun legacyKey(alias: String): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return generator.generateKey()
    }

    private class IsolatedBackupContext(
        base: Context,
        private val isolatedFilesDir: File,
        private val preferencePrefix: String,
    ) : ContextWrapper(base) {
        private val backingContext = base

        override fun getFilesDir(): File = isolatedFilesDir

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
            backingContext.getSharedPreferences("$preferencePrefix-$name", mode)
    }
}
