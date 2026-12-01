package org.openride.app

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

@RunWith(AndroidJUnit4::class)
class AimaBindingAndKeyExportTest {
    @Test
    fun prepareBindingUsesCdKeyHeaderAndReturnsK0MacPlan() {
        val code = "synthetic-binding-code"
        val address = "AA:BB:CC:DD:EE:21"
        val k0 = "00112233445566778899AABBCCDDEEFF"
        val http = FakeCloudHttp { request ->
            assertEquals("POST", request.method)
            assertEquals("/veh/vehicle/checkVehicleCode", path(request))
            assertEquals(code, request.headers["cdKey"])
            assertEquals(code, jsonBody(request).getString("vehicleCode"))
            reply(bindingData(address, k0))
        }
        val client = AimaCloudClient(http) { VehicleProtocol.STANDARD_2_1 }

        val plan = client.prepareBinding(session(), code)

        assertEquals(code, plan.code)
        assertEquals(address, plan.address)
        assertEquals("Synthetic AIMA", plan.name)
        assertEquals(VehicleProtocol.STANDARD_2_1, plan.credentials?.protocol)
        assertEquals(k0, plan.credentials?.k0)
        assertEquals(1, http.requests.size)
        assertSignedBody(http.requests.single(), "/veh/vehicle/checkVehicleCode", setOf("vehicleCode"))
    }

    @Test
    fun completeBindingSubmitsK1AndRejectsMissingK1BeforePosting() {
        val code = "synthetic-binding-code-k1"
        val address = "AA:BB:CC:DD:EE:22"
        val k0 = "102132435465768798A9BACBDCEDFE0F"
        val k1 = "FFEEDDCCBBAA99887766554433221100"
        val http = FakeCloudHttp { request ->
            when (path(request)) {
                "/veh/vehicle/checkVehicleCode" -> reply(bindingData(address, k0))
                "/veh/vehicle/bindVehicle" -> reply(true)
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }
        val client = AimaCloudClient(http)
        val session = session()
        val plan = client.prepareBinding(session, code)
        val completedCredentials = VehicleCredentials(VehicleProtocol.STANDARD_2_1, k0 = k0, k1 = k1)

        client.completeBinding(session, plan, completedCredentials)

        assertEquals(2, http.requests.size)
        val bind = http.requests[1]
        assertEquals("POST", bind.method)
        assertEquals("/veh/vehicle/bindVehicle", path(bind))
        assertEquals(code, bind.headers["cdKey"])
        val bindBody = jsonBody(bind)
        assertEquals(code, bindBody.getString("vehicleCode"))
        assertEquals(k1, bindBody.getString("bluetoothSecretK1"))
        assertEquals(JSONObject.NULL, bindBody.get("lat"))
        assertEquals(JSONObject.NULL, bindBody.get("lng"))
        assertEquals("", bindBody.getString("country"))
        assertEquals("", bindBody.getString("province"))
        assertEquals("", bindBody.getString("city"))
        assertSignedBody(bind, "/veh/vehicle/bindVehicle", setOf("vehicleCode", "bluetoothSecretK1", "lat", "lng", "country", "province", "city"))

        val noK1Http = FakeCloudHttp { request ->
            assertEquals("/veh/vehicle/checkVehicleCode", path(request))
            reply(bindingData(address, k0))
        }
        val noK1Client = AimaCloudClient(noK1Http)
        val noK1Plan = noK1Client.prepareBinding(session, code)
        val error = assertThrows(CloudFailure::class.java) {
            noK1Client.completeBinding(session, noK1Plan, VehicleCredentials(VehicleProtocol.STANDARD, k0 = k0))
        }
        assertTrue(error.message.orEmpty().contains("钥匙配对"))
        assertEquals(1, noK1Http.requests.size)
    }

    @Test
    fun completeBindingRejectsExplicitFalseBindResponse() {
        val code = "synthetic-binding-false"
        val address = "AA:BB:CC:DD:EE:23"
        val k0 = "00112233445566778899AABBCCDDEEFF"
        val k1 = "FFEEDDCCBBAA99887766554433221100"
        val http = FakeCloudHttp { request ->
            when (path(request)) {
                "/veh/vehicle/checkVehicleCode" -> reply(bindingData(address, k0))
                "/veh/vehicle/bindVehicle" -> reply(false)
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }
        val client = AimaCloudClient(http)
        val session = session()
        val plan = client.prepareBinding(session, code)

        val error = assertThrows(CloudFailure::class.java) {
            client.completeBinding(session, plan, VehicleCredentials(VehicleProtocol.STANDARD, k0 = k0, k1 = k1))
        }

        assertTrue(error.message.orEmpty().contains("绑定未完成"))
        assertEquals(listOf("/veh/vehicle/checkVehicleCode", "/veh/vehicle/bindVehicle"), http.requests.map(::path))
    }

    @Test
    fun vinBindingFetchesBluetoothSecretBeforeBind2AndRejectsFalse() {
        val code = "synthetic-2g-binding-code"
        val vin = "SYNTHETIC-VIN-0001"
        val http = FakeCloudHttp { request ->
            when (path(request)) {
                "/veh/vehicle/checkVehicleCode" -> reply(bindingData(address = null, k0 = null, vinCode = vin))
                "/veh/vehicle/getBluetoothSecretkey" -> reply(JSONObject().put("bluetoothSecretK0", "synthetic-fetched-secret"))
                "/veh/vehicle/bind2" -> reply(false)
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }
        val client = AimaCloudClient(http)
        val session = session()
        val plan = client.prepareBinding(session, code)

        assertEquals("", plan.address)
        assertNull(plan.credentials)
        val error = assertThrows(CloudFailure::class.java) { client.completeBinding(session, plan, null) }

        assertTrue(error.message.orEmpty().contains("绑定未完成"))
        assertEquals(
            listOf(
                "/veh/vehicle/checkVehicleCode",
                "/veh/vehicle/getBluetoothSecretkey",
                "/veh/vehicle/bind2",
            ),
            http.requests.map(::path),
        )
        assertEquals(vin, jsonBody(http.requests[1]).getString("vinCode"))
        assertEquals(code, jsonBody(http.requests[2]).getString("vehicleCode"))
        assertEquals(code, http.requests[0].headers["cdKey"])
        assertSignedBody(http.requests[1], "/veh/vehicle/getBluetoothSecretkey", setOf("vinCode"))
        assertSignedBody(http.requests[2], "/veh/vehicle/bind2", setOf("vehicleCode"))
    }

    @Test
    fun prepareBindingRejectsK0PlanWhenMacIsInvalid() {
        val invalidMac = "not-a-valid-mac"
        val http = FakeCloudHttp { request ->
            assertEquals("/veh/vehicle/checkVehicleCode", path(request))
            reply(bindingData(invalidMac, "00112233445566778899AABBCCDDEEFF"))
        }
        val client = AimaCloudClient(http)

        assertThrows(CloudFailure::class.java) { client.prepareBinding(session(), "synthetic-invalid-mac-code") }
        assertEquals(1, http.requests.size)
    }

    @Test
    fun aimaBindingAdvertisementUsesFlagsAndHardwareVersionForPhysicalVerification() {
        assertTrue(AimaBindingAdvertisement.parse(aimaAdvertisement(flags = 0x80, version = 0))!!
            .skipPhysicalVerification)
        assertTrue(AimaBindingAdvertisement.parse(aimaAdvertisement(flags = 0, version = 1))!!
            .skipPhysicalVerification)

        val allZero = AimaBindingAdvertisement.parse(aimaAdvertisement())!!
        assertFalse(allZero.skipPhysicalVerification)
        assertFalse(allZero.isEbike)
        assertEquals(0, allZero.supplier)
    }

    @Test
    fun aimaBindingAdvertisementRequiresCompanyPayloadAndKeepsSupplierSeparate() {
        val ebike = AimaBindingAdvertisement.parse(
            aimaAdvertisement(firstDataByte = 0xD3, supplier = 3),
        )!!
        assertTrue(ebike.isEbike)
        assertEquals(3, ebike.supplier)
        assertFalse(ebike.skipPhysicalVerification)

        val wrongCompany = aimaAdvertisement().also { it[2] = 0xA9.toByte() }
        assertNull(AimaBindingAdvertisement.parse(wrongCompany))
        assertNull(AimaBindingAdvertisement.parse(aimaAdvertisement().copyOf(27)))
    }

    private fun aimaAdvertisement(
        flags: Int = 0,
        version: Int = 0,
        firstDataByte: Int = 0,
        supplier: Int = 0,
    ): ByteArray = ByteArray(28).also {
        it[0] = 27
        it[1] = 0xFF.toByte()
        it[2] = 0xA8.toByte()
        it[3] = 1
        it[4] = firstDataByte.toByte()
        it[5] = flags.toByte()
        it[23] = version.toByte()
        it[25] = supplier.toByte()
    }

    private class FakeCloudHttp(private val responder: (CloudRequest) -> CloudHttpReply) : CloudHttp {
        val requests = mutableListOf<CloudRequest>()

        override fun exchange(request: CloudRequest): CloudHttpReply {
            requests += request
            return responder(request)
        }
    }

    private fun bindingData(address: String?, k0: String?, vinCode: String? = null): JSONObject {
        val vehicle = JSONObject().put("vehicleType", "Synthetic AIMA")
        if (address != null) vehicle.put("bluetoothMac", address)
        if (vinCode != null) vehicle.put("vinCode", vinCode)
        val bluetooth = JSONObject().put("bluetoothName", "Synthetic AIMA")
        if (address != null) bluetooth.put("bluetoothBle", address)
        if (k0 != null) bluetooth.put("bluetoothSecretK0", k0)
        return JSONObject().put("vehicleInfo", vehicle).put("bluetoothInfo", bluetooth)
    }

    private fun session() = JSONObject()
        .put("accessToken", "synthetic-binding-session-token")
        .put("refreshToken", "synthetic-binding-refresh-token")

    private fun reply(data: Any) = CloudHttpReply(200, JSONObject().put("code", 0).put("data", data))

    private fun path(request: CloudRequest) = request.url.removePrefix("https://app.aimaiot.cn")

    private fun jsonBody(request: CloudRequest): JSONObject = request.json as? JSONObject
        ?: throw AssertionError("Expected JSON object body for ${path(request)}")

    private fun assertSignedBody(request: CloudRequest, signedPath: String, businessFields: Set<String>) {
        val body = jsonBody(request)
        val bodyKeys = mutableSetOf<String>()
        val names = body.keys()
        while (names.hasNext()) bodyKeys += names.next()
        assertEquals(businessFields + setOf("timestamp", "nonce", "url", "sign"), bodyKeys)
        assertEquals(signedPath.substring(signedPath.indexOf('/', 1)), body.getString("url"))
        assertEquals(20, body.getString("nonce").length)
    }
}

@RunWith(AndroidJUnit4::class)
class VehicleKeyExportRoundTripTest {
    private lateinit var store: VehicleKeyStore
    private val testAddresses = linkedSetOf<String>()

    @Before
    fun setUp() {
        store = VehicleKeyStore(ApplicationProvider.getApplicationContext<Context>())
    }

    @After
    fun removeTestRecords() {
        testAddresses.forEach(store::remove)
    }

    @Test
    fun exportAndSameAddressImportRestoreCredentialsForEverySupportedProtocol() {
        VehicleProtocol.entries.forEach { protocol ->
            val address = newTestAddress()
            val otherAddress = newTestAddress()
            val original = credentials(protocol)

            store.save(address, original)
            val exported = store.export(address, "Synthetic ${protocol.name}")
            val json = JSONObject(exported)

            assertEquals(address, json.getString("bluetoothMac"))
            assertEquals(protocol.name, json.getString("protocol"))
            assertFalse(json.has("accessToken"))
            assertFalse(json.has("refreshToken"))
            assertFalse(json.has("token"))
            assertFalse(json.has("tokenExpire"))
            assertFalse(json.has("phone"))
            assertFalse(json.has("loginSession"))
            assertFalse(json.toString().contains("synthetic-login-access-token"))
            assertFalse(json.toString().contains("synthetic-login-refresh-token"))

            assertThrows(IllegalArgumentException::class.java) { store.import(otherAddress, exported) }
            assertFalse(store.has(otherAddress))

            store.import(address.lowercase(), exported)
            assertCredentialsEqual(original, requireNotNull(store.read(address)))
        }
    }

    private fun credentials(protocol: VehicleProtocol): VehicleCredentials = when (protocol) {
        VehicleProtocol.V1, VehicleProtocol.V2, VehicleProtocol.V3_BIND -> VehicleCredentials(
            protocol,
            userId = "0123456789abcdef0123456789abcdef",
            bluetoothKey = "SyntheticNativeKeyForTesting",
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

    private fun assertCredentialsEqual(expected: VehicleCredentials, actual: VehicleCredentials) {
        assertEquals(expected.protocol, actual.protocol)
        assertEquals(expected.userId, actual.userId)
        assertEquals(expected.bluetoothKey, actual.bluetoothKey)
        assertEquals(expected.k0, actual.k0)
        assertEquals(expected.k1, actual.k1)
        assertEquals(expected.bindingType, actual.bindingType)
    }

    private fun newTestAddress(): String {
        val address = "02:" + UUID.randomUUID().toString().replace("-", "").take(10)
            .chunked(2).joinToString(":").uppercase()
        testAddresses += address
        return address
    }
}

@RunWith(AndroidJUnit4::class)
class YadeaBindingTest {
    @Test
    fun advertisementVerificationRecognizesReadyStatusInManufacturerData() {
        assertTrue(isReadyAdvertisement(advertisement(status = 2)))
        assertTrue(isReadyAdvertisement(advertisement(status = 3)))

        listOf(0, 1, 4).forEach { status ->
            assertFalse(isReadyAdvertisement(advertisement(status)))
        }

        val flags = byteArrayOf(2, 1, 6)
        assertTrue(isReadyAdvertisement(flags + advertisement(status = 2)))
    }

    @Test
    fun advertisementVerificationRejectsTruncatedOrMismatchedManufacturerData() {
        assertFalse(isReadyAdvertisement(advertisement(status = 2).copyOf(26)))
        assertFalse(isReadyAdvertisement(advertisement(status = 2, length = 25)))
        assertFalse(isReadyAdvertisement(advertisement(status = 2, type = 0xFE)))
    }

    @Test
    fun prepareBindingQueriesOneMacAndComputesNearbyRequirementFromCategoryAndType() {
        val address = "AA:BB:CC:DD:EE:31"
        val responses = listOf(
            vehicleRow(address, category = 2, type = "Scooter"),
            vehicleRow(address, category = 1, type = "Scooter"),
            vehicleRow(address, category = 2, type = "Ebike"),
        )
        var responseIndex = 0
        val http = FakeYadeaHttp { request ->
            assertEquals(YadeaCloudConfiguration.baseUrl + "userBike/queryBikeInfoByMac", request.url)
            assertEquals("POST", request.method)
            assertEquals("synthetic-yadea-token", request.headers["Authorization"]?.removePrefix("Bearer "))
            val body = decryptGatewayFields(request)
            assertEquals(setOf("macs", "_gateway"), fieldNames(body))
            val macs = body.getJSONArray("macs")
            assertEquals(1, macs.length())
            assertEquals(address, macs.getString(0))
            success(JSONArray().put(responses[responseIndex++]))
        }
        val client = YadeaCloudClient("synthetic-yadea-device", http)
        val session = JSONObject().put("token", "synthetic-yadea-token").put("userId", "42")

        val nearbyRequired = client.prepareBinding(session, address)
        val categoryOne = client.prepareBinding(session, address)
        val ebike = client.prepareBinding(session, address)

        assertTrue(nearbyRequired.requiresNearby)
        assertFalse(categoryOne.requiresNearby)
        assertFalse(ebike.requiresNearby)
        assertEquals(address, nearbyRequired.address)
        assertEquals("SYNTHETIC-VIN", nearbyRequired.data.getString("vin"))
        assertEquals(3, http.requests.size)
    }

    @Test
    fun prepareBindingRejectsAlreadyBoundOrMismatchedMac() {
        val address = "AA:BB:CC:DD:EE:32"
        val boundHttp = FakeYadeaHttp { success(JSONArray().put(vehicleRow(address, category = 1, type = "Ebike", bindFlag = 1))) }
        val boundError = assertThrows(CloudFailure::class.java) {
            YadeaCloudClient("synthetic-yadea-device", boundHttp).prepareBinding(session(), address)
        }
        assertTrue(boundError.message.orEmpty().contains("暂不可绑定"))

        val mismatchedHttp = FakeYadeaHttp { success(JSONArray().put(vehicleRow("AA:BB:CC:DD:EE:99", category = 1, type = "Ebike"))) }
        val mismatch = assertThrows(CloudFailure::class.java) {
            YadeaCloudClient("synthetic-yadea-device", mismatchedHttp).prepareBinding(session(), address)
        }
        assertTrue(mismatch.message.orEmpty().contains("唯一匹配"))
    }

    @Test
    fun prepareBindingRequiresCachedUserIdBeforeNetworkRequest() {
        val http = FakeYadeaHttp { error("Binding lookup must not run without a user ID") }
        val client = YadeaCloudClient("synthetic-yadea-device", http)

        val failure = assertThrows(CloudFailure::class.java) {
            client.prepareBinding(JSONObject().put("token", "synthetic-yadea-token"), "AA:BB:CC:DD:EE:35")
        }

        assertTrue(failure.requiresLogin)
        assertEquals(0, http.requests.size)
    }

    @Test
    fun completeBindingSendsNumericUserIdAndVinAndAcceptsOnlyDataOne() {
        val address = "AA:BB:CC:DD:EE:33"
        val session = JSONObject().put("token", "synthetic-yadea-token").put("userId", "42")
        val http = FakeYadeaHttp { request ->
            when (path(request)) {
                "userBike/queryBikeInfoByMac" -> success(JSONArray().put(vehicleRow(address, category = 1, type = "Ebike")))
                "userBike/bluetoothBindVehicle" -> {
                    assertEquals("POST", request.method)
                    assertEquals("Bearer synthetic-yadea-token", request.headers["Authorization"])
                    val body = decryptGatewayFields(request)
                    assertEquals(setOf("userId", "vin", "_gateway"), fieldNames(body))
                    assertEquals(42L, body.getLong("userId"))
                    assertEquals("SYNTHETIC-VIN", body.getString("vin"))
                    success(1)
                }
                else -> error("Unexpected fake Yadea request: ${path(request)}")
            }
        }
        val client = YadeaCloudClient("synthetic-yadea-device", http)
        val plan = client.prepareBinding(session, address)

        client.completeBinding(session, plan, null)

        assertEquals(listOf("userBike/queryBikeInfoByMac", "userBike/bluetoothBindVehicle"), http.requests.map(::path))
    }

    @Test
    fun completeBindingRejectsBooleanStringAndOtherNumbers() {
        val address = "AA:BB:CC:DD:EE:34"
        listOf<Any>(true, "1", 2, 1.9).forEach { result ->
            val session = JSONObject().put("token", "synthetic-yadea-token").put("userId", "7")
            val http = FakeYadeaHttp { request ->
                when (path(request)) {
                    "userBike/queryBikeInfoByMac" -> success(JSONArray().put(vehicleRow(address, category = 1, type = "Ebike")))
                    "userBike/bluetoothBindVehicle" -> success(result)
                    else -> error("Unexpected fake Yadea request: ${path(request)}")
                }
            }
            val client = YadeaCloudClient("synthetic-yadea-device", http)
            val plan = client.prepareBinding(session, address)

            assertThrows(CloudFailure::class.java) { client.completeBinding(session, plan, null) }
            assertEquals(2, http.requests.size)
        }
    }

    private class FakeYadeaHttp(private val responder: (CloudRequest) -> CloudHttpReply) : CloudHttp {
        val requests = mutableListOf<CloudRequest>()

        override fun exchange(request: CloudRequest): CloudHttpReply {
            requests += request
            return responder(request)
        }
    }

    private fun vehicleRow(
        mac: String,
        category: Int,
        type: String,
        bindFlag: Int = 0,
    ) = JSONObject()
        .put("mac", mac)
        .put("bindFlag", bindFlag)
        .put("vin", "SYNTHETIC-VIN")
        .put("vehicleCategory", category)
        .put("typeCode", type)
        .put("modelName", "Synthetic Yadea")

    private fun session() = JSONObject().put("token", "synthetic-yadea-token").put("userId", "42")

    private fun success(data: Any) = CloudHttpReply(200, JSONObject().put("success", true).put("code", 0).put("data", data))

    private fun advertisement(status: Int, length: Int = 26, type: Int = 0xFF): ByteArray =
        ByteArray(27).also {
            it[0] = length.toByte()
            it[1] = type.toByte()
            it[25] = status.toByte()
        }

    private fun isReadyAdvertisement(record: ByteArray): Boolean {
        val method = YadeaBindingVerification::class.java.getDeclaredMethod("ready", ByteArray::class.java)
        method.isAccessible = true
        return method.invoke(YadeaBindingVerification, record) as Boolean
    }

    private fun path(request: CloudRequest) = request.url.removePrefix(YadeaCloudConfiguration.baseUrl)

    private fun decryptGatewayFields(request: CloudRequest): JSONObject {
        val fields = request.form ?: request.query
        assertEquals(setOf("gatewaySign", "gatewayTimestamp"), fields.keys)
        val timestamp = fields["gatewayTimestamp"] ?: throw AssertionError("Missing gateway timestamp")
        val encrypted = fields["gatewaySign"] ?: throw AssertionError("Missing gateway sign")
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(YadeaCloudConfiguration.gatewayKey.toByteArray(StandardCharsets.UTF_8), "AES"),
        )
        val plaintext = String(cipher.doFinal(Base64.decode(encrypted, Base64.DEFAULT)), StandardCharsets.UTF_8)
        val prefix = "gatewayTimestamp=$timestamp&json="
        assertTrue(plaintext.startsWith(prefix))
        val body = JSONObject(plaintext.removePrefix(prefix))
        assertEquals("True", body.optString("_gateway"))
        return body
    }

    private fun fieldNames(json: JSONObject): Set<String> {
        val result = mutableSetOf<String>()
        val iterator = json.keys()
        while (iterator.hasNext()) result += iterator.next()
        return result
    }
}
