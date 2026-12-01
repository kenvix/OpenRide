package org.openride.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleProtocol

@RunWith(AndroidJUnit4::class)
class AimaCloudClientTest {
    @Test
    fun phoneAndSmsCodeBoundariesUseTheOfficialLoginFlow() {
        val http = RecordingCloudHttp { request ->
            when (request.url.substringAfterLast('/')) {
                "ssoLoginBySms" -> ok(
                    JSONObject()
                        .put("accessToken", "token-for-boundary-test")
                        .put("uuid", "device-uuid-for-boundary-test"),
                )
                else -> ok(JSONObject())
            }
        }
        val client = AimaCloudClient(http)
        val validPhone = "12000000000"

        expectFailure<IllegalArgumentException> { client.sendCode("1200000000") }
        expectFailure<IllegalArgumentException> { client.sendCode("22000000000") }
        assertTrue(http.requests.isEmpty())

        client.sendCode(validPhone)
        assertEquals("/user/appUser/sendSmsCode", path(http.requests.single()))
        assertEquals(validPhone, objectBody(http.requests.single()).getString("mobile"))
        assertSignedBody(http.requests.single(), "/user/appUser/sendSmsCode", setOf("mobile", "type"))

        expectFailure<IllegalArgumentException> { client.login(validPhone, "   ") }
        expectFailure<IllegalArgumentException> { client.login(validPhone, "7".repeat(33)) }
        assertEquals(1, http.requests.size)

        client.login(validPhone, "7")
        client.login(validPhone, "A")
        client.login(validPhone, "8".repeat(32))
        val loginRequests = http.requests.drop(1)
        assertEquals(3, loginRequests.size)
        assertEquals("7", objectBody(loginRequests[0]).getString("smsCode"))
        assertEquals("A", objectBody(loginRequests[1]).getString("smsCode"))
        assertEquals("8".repeat(32), objectBody(loginRequests[2]).getString("smsCode"))
    }

    @Test
    fun sendCodePostsOfficialBodyAndSurfacesInternalLockFailure() {
        val http = RecordingCloudHttp(
            ok(JSONObject().put("result", true).put("buttonLockedRemainingSeconds", 47)),
            ok(JSONObject().put("result", false).put("buttonLockedRemainingSeconds", 73).put("message", "wait")),
        )
        val client = AimaCloudClient(http)
        val phone = "13800138000"

        client.sendCode(phone)
        assertEquals(47, client.smsRetrySeconds)
        val first = http.requests[0]
        assertEquals("POST", first.method)
        assertEquals("/user/appUser/sendSmsCode", path(first))
        assertSignedBody(first, "/user/appUser/sendSmsCode", setOf("mobile", "type"))
        assertEquals(phone, objectBody(first).getString("mobile"))
        assertEquals("2", objectBody(first).getString("type"))

        val failure = expectFailure<CloudFailure> { client.sendCode(phone) }
        assertEquals("wait", failure.message)
        assertEquals(73, failure.retryAfterSeconds)
        assertEquals(2, http.requests.size)
    }

    @Test
    fun registrationSmsUsesTypeOneAndLoginSmsKeepsTypeTwo() {
        val phone = "13800138000"
        val http = RecordingCloudHttp(ok(JSONObject()), ok(JSONObject()))
        val client = AimaCloudClient(http)

        client.sendRegistrationCode(phone)
        client.sendCode(phone)

        assertEquals(2, http.requests.size)
        assertEquals("/user/appUser/sendSmsCode", path(http.requests[0]))
        assertEquals("/user/appUser/sendSmsCode", path(http.requests[1]))
        assertEquals(phone, objectBody(http.requests[0]).getString("mobile"))
        assertEquals("1", objectBody(http.requests[0]).getString("type"))
        assertEquals(phone, objectBody(http.requests[1]).getString("mobile"))
        assertEquals("2", objectBody(http.requests[1]).getString("type"))
        http.requests.forEach { assertSignedBody(it, "/user/appUser/sendSmsCode", setOf("mobile", "type")) }
    }

    @Test
    fun registrationPostsUppercaseUtf8Md5AndReturnsNoSessionOnSuccess() {
        val http = RecordingCloudHttp(ok(JSONObject()))
        val client = AimaCloudClient(http)

        val session = client.register("13800138000", "246810", "123456789")

        assertNull(session)
        val request = http.requests.single()
        assertEquals("/user/appUser/registration", path(request))
        assertSignedBody(request, "/user/appUser/registration", setOf("mobile", "smsCode", "password"))
        val body = objectBody(request)
        assertEquals("13800138000", body.getString("mobile"))
        assertEquals("246810", body.getString("smsCode"))
        assertEquals("25F9E794323B453885F5181F1B624D0B", body.getString("password"))
        assertTrue(body.getString("password").matches(Regex("[0-9A-F]{32}")))
        assertFalse(body.toString().contains("123456789"))
    }

    @Test
    fun registrationRejectsBusinessFailureAndExplicitFalseResult() {
        val falseResponse = AimaCloudClient(RecordingCloudHttp(ok(false)))
        val falseFailure = expectFailure<CloudFailure> {
            falseResponse.register("13800138000", "246810", "Synthetic-Password-12")
        }
        assertEquals("注册未完成，请检查验证码后重试", falseFailure.message)

        val serviceResponse = AimaCloudClient(
            RecordingCloudHttp(
                CloudHttpReply(200, JSONObject().put("code", 422).put("message", "registration rejected")),
            ),
        )
        val serviceFailure = expectFailure<CloudFailure> {
            serviceResponse.register("13800138000", "246810", "Synthetic-Password-12")
        }
        assertEquals("registration rejected", serviceFailure.message)
    }

    @Test
    fun loginExtractsSessionAndVehicleListUsesBearerAndUuidHeaders() {
        val uuid = "device-uuid-returned-by-login"
        val token = "opaque-access-token-for-test"
        val http = RecordingCloudHttp { request ->
            when (path(request)) {
                "/user/appUser/ssoLoginBySms" -> ok(
                    JSONObject()
                        .put("accessToken", token)
                        .put("refreshToken", "refresh-token-for-test")
                        .put("userId", "user-42")
                        .put("uuid", uuid),
                )
                "/veh/userVehicleRelation/myVehicleList" -> ok(JSONArray())
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }
        val client = AimaCloudClient(http)

        val session = client.login("13800138000", "123456")
        assertEquals(token, session.getString("accessToken"))
        assertEquals("refresh-token-for-test", session.getString("refreshToken"))
        assertEquals("user-42", session.getString("userId"))
        assertEquals(uuid, session.getString("uuid"))

        client.vehicles(session)
        val loginRequest = http.requests[0]
        assertEquals("POST", loginRequest.method)
        assertEquals("/user/appUser/ssoLoginBySms", path(loginRequest))
        assertSignedBody(loginRequest, "/user/appUser/ssoLoginBySms", setOf("mobile", "smsCode"))
        assertEquals("13800138000", objectBody(loginRequest).getString("mobile"))
        assertEquals("123456", objectBody(loginRequest).getString("smsCode"))

        val listRequest = http.requests[1]
        assertEquals("POST", listRequest.method)
        assertEquals("/veh/userVehicleRelation/myVehicleList", path(listRequest))
        assertEquals("Bearer $token", listRequest.headers["Authorization"])
        assertEquals("", listRequest.headers["UUID"])
        assertSignedBody(listRequest, "/veh/userVehicleRelation/myVehicleList", emptySet())
    }

    @Test
    fun vehicleListKeepsK1AndLegacyNativeProtocolOptions() {
        val k1 = "0123456789ABCDEF0123456789ABCDEF"
        val uuid = "0123456789abcdef0123456789abcdef"
        val nativeKey = "NativeVehicleKey"
        assertEquals(16, nativeKey.toByteArray(Charsets.UTF_8).size)
        val rows = JSONArray()
            .put(
                JSONObject()
                    .put("id", "standard-vehicle")
                    .put("vehicleNick", "Standard")
                    .put("bluetoothMac", "aa:bb:cc:dd:ee:01")
                    .put("bluetoothKey", k1),
            )
            .put(
                JSONObject()
                    .put("id", "native-vehicle")
                    .put("bluetoothMac", "aa:bb:cc:dd:ee:02")
                    .put("uuid", uuid)
                    .put("bluetoothKey", nativeKey),
            )
        val http = RecordingCloudHttp(ok(rows))
        val client = AimaCloudClient(http) { address ->
            when (address) {
                "AA:BB:CC:DD:EE:01" -> VehicleProtocol.STANDARD_2_1
                "AA:BB:CC:DD:EE:02" -> VehicleProtocol.V2
                else -> null
            }
        }

        val grants = client.vehicles(JSONObject().put("accessToken", "session-token"))

        assertEquals(2, grants.size)
        val standard = grants[0]
        assertEquals(VehicleProtocol.STANDARD_2_1, standard.credentials?.protocol)
        assertEquals(k1, standard.credentials?.k1)
        assertEquals(setOf(VehicleProtocol.STANDARD, VehicleProtocol.STANDARD_2_1), standard.protocolOptions.keys)
        assertEquals(k1, standard.protocolOptions[VehicleProtocol.STANDARD]?.k1)
        assertEquals(k1, standard.protocolOptions[VehicleProtocol.STANDARD_2_1]?.k1)

        val native = grants[1]
        assertEquals(VehicleProtocol.V2, native.credentials?.protocol)
        assertEquals(setOf(VehicleProtocol.V1, VehicleProtocol.V2, VehicleProtocol.V3_BIND), native.protocolOptions.keys)
        assertEquals(uuid, native.protocolOptions[VehicleProtocol.V2]?.userId)
        assertEquals(nativeKey, native.protocolOptions[VehicleProtocol.V2]?.bluetoothKey)
        assertEquals(1, http.requests.size)
        assertEquals("/veh/userVehicleRelation/myVehicleList", path(http.requests.single()))
        assertSignedBody(http.requests.single(), "/veh/userVehicleRelation/myVehicleList", emptySet())
    }

    @Test
    fun checkVehicleCodeSendsVehicleCodeAndCdKeyAndExtractsK0() {
        val address = "AA:BB:CC:DD:EE:03"
        val cdKey = "synthetic-cd-key"
        val k0 = "00112233445566778899AABBCCDDEEFF"
        val http = RecordingCloudHttp { request ->
            when (path(request)) {
                "/veh/userVehicleRelation/myVehicleList" -> ok(
                    JSONArray().put(
                        JSONObject()
                            .put("id", "coded-vehicle")
                            .put("bluetoothMac", address)
                            .put("cdKey", cdKey),
                    ),
                )
                "/veh/vehicle/checkVehicleCode" -> ok(
                    JSONObject().put(
                        "bluetoothInfo",
                        JSONObject().put("bluetoothBle", address).put("bluetoothSecretK0", k0),
                    ),
                )
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }
        val client = AimaCloudClient(http) { protocolAddress ->
            if (protocolAddress == address) VehicleProtocol.STANDARD_2_1 else null
        }
        val session = JSONObject()
            .put("accessToken", "session-token-for-check")
            .put("uuid", "device-uuid-for-check")

        val grant = client.vehicles(session).single()

        assertEquals(VehicleProtocol.STANDARD_2_1, grant.credentials?.protocol)
        assertEquals(k0, grant.credentials?.k0)
        assertEquals(setOf(VehicleProtocol.STANDARD, VehicleProtocol.STANDARD_2_1), grant.protocolOptions.keys)
        assertEquals(k0, grant.protocolOptions[VehicleProtocol.STANDARD]?.k0)
        assertEquals(k0, grant.protocolOptions[VehicleProtocol.STANDARD_2_1]?.k0)
        val check = http.requests[1]
        assertEquals("POST", check.method)
        assertEquals("/veh/vehicle/checkVehicleCode", path(check))
        assertSignedBody(check, "/veh/vehicle/checkVehicleCode", setOf("vehicleCode"))
        assertEquals(cdKey, objectBody(check).getString("vehicleCode"))
        assertEquals(cdKey, check.headers["cdKey"])
        assertEquals("Bearer session-token-for-check", check.headers["Authorization"])
        assertEquals("", check.headers["UUID"])
    }

    @Test
    fun secretKeyFallbackRetainsLegacyNativeOptions() {
        val uuid = "0123456789abcdef0123456789abcdef"
        val nativeKey = "NativeVehicleKey"
        val address = "AA:BB:CC:DD:EE:04"
        val http = RecordingCloudHttp { request ->
            when (path(request)) {
                "/veh/userVehicleRelation/myVehicleList" -> ok(
                    JSONArray().put(
                        JSONObject()
                            .put("id", "legacy-secret-vehicle")
                            .put("bluetoothMac", address)
                            .put("uuid", uuid)
                            .put("cdKey", "synthetic-code"),
                    ),
                )
                "/veh/vehicle/checkVehicleCode" -> ok(
                    JSONObject().put(
                        "bluetoothInfo",
                        JSONObject().put("bluetoothBle", address).put("secretKey", nativeKey),
                    ),
                )
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }

        val grant = AimaCloudClient(http).vehicles(JSONObject()).single()

        assertEquals(setOf(VehicleProtocol.V1, VehicleProtocol.V2, VehicleProtocol.V3_BIND), grant.protocolOptions.keys)
        assertEquals(nativeKey, grant.protocolOptions[VehicleProtocol.V2]?.bluetoothKey)
        assertEquals(uuid, grant.protocolOptions[VehicleProtocol.V2]?.userId)
    }

    @Test
    fun missingMacOrUsableKeyProducesUnavailableGrant() {
        val rows = JSONArray()
            .put(
                JSONObject()
                    .put("id", "no-mac")
                    .put("bluetoothMac", "not-an-address")
                    .put("bluetoothKey", "0123456789ABCDEF0123456789ABCDEF"),
            )
            .put(
                JSONObject()
                    .put("id", "no-key")
                    .put("bluetoothMac", "AA:BB:CC:DD:EE:05"),
            )
            .put(
                JSONObject()
                    .put("id", "bad-key")
                    .put("bluetoothMac", "AA:BB:CC:DD:EE:06")
                    .put("bluetoothKey", "too-short"),
            )
        val http = RecordingCloudHttp(ok(rows))

        val grants = AimaCloudClient(http).vehicles(JSONObject())

        assertEquals(3, grants.size)
        assertEquals("", grants[0].address)
        grants.forEach { grant ->
            assertNull(grant.credentials)
            assertFalse(grant.unavailableReason.isNullOrBlank())
        }
        assertTrue(grants[1].address.isNotEmpty())
        assertTrue(grants[2].address.isNotEmpty())
        assertTrue(http.requests.none { path(it) == "/veh/vehicle/checkVehicleCode" })
    }

    @Test
    fun mismatchedVehicleAddressIsRejectedAndMissingReturnedKeyIsUnavailable() {
        val expectedAddress = "AA:BB:CC:DD:EE:07"
        val rows = JSONArray()
            .put(
                JSONObject()
                    .put("id", "mismatched")
                    .put("bluetoothMac", expectedAddress)
                    .put("cdKey", "synthetic-code-1"),
            )
            .put(
                JSONObject()
                    .put("id", "missing-k0")
                    .put("bluetoothMac", "AA:BB:CC:DD:EE:08")
                    .put("cdKey", "synthetic-code-2"),
            )
        val http = RecordingCloudHttp { request ->
            when (path(request)) {
                "/veh/userVehicleRelation/myVehicleList" -> ok(rows)
                "/veh/vehicle/checkVehicleCode" -> {
                    val code = objectBody(request).getString("vehicleCode")
                    if (code == "synthetic-code-1") {
                        ok(JSONObject().put("bluetoothInfo", JSONObject().put("bluetoothBle", "AA:BB:CC:DD:EE:99").put("bluetoothSecretK0", "00112233445566778899AABBCCDDEEFF")))
                    } else {
                        ok(JSONObject().put("bluetoothInfo", JSONObject().put("bluetoothBle", "AA:BB:CC:DD:EE:08")))
                    }
                }
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }

        val grants = AimaCloudClient(http).vehicles(JSONObject())

        assertEquals(2, grants.size)
        grants.forEach {
            assertNull(it.credentials)
            assertFalse(it.unavailableReason.isNullOrBlank())
        }
        assertEquals(3, http.requests.size)
    }

    @Test
    fun businessAndHttpUnauthorizedFailuresAreDistinguished() {
        val businessFailure = AimaCloudClient(
            RecordingCloudHttp(CloudHttpReply(200, JSONObject().put("code", 503).put("message", "service busy"))),
        )
        val business = expectFailure<CloudFailure> { businessFailure.sendCode("13800138000") }
        assertEquals("service busy", business.message)
        assertFalse(business.requiresLogin)

        val unauthorizedBody = AimaCloudClient(
            RecordingCloudHttp(CloudHttpReply(200, JSONObject().put("code", 401).put("message", "expired"))),
        )
        val bodyError = expectFailure<CloudFailure> { unauthorizedBody.vehicles(JSONObject()) }
        assertTrue(bodyError.requiresLogin)

        val unauthorizedHttp = AimaCloudClient(
            RecordingCloudHttp(CloudHttpReply(401, JSONObject().put("code", 0).put("data", JSONArray()))),
        )
        val httpError = expectFailure<CloudFailure> { unauthorizedHttp.sendCode("13800138000") }
        assertTrue(httpError.requiresLogin)
    }

    @Test
    fun oldDataWrapperResultResponsesAreAcceptedOrRejectedByResult() {
        val acceptedHttp = RecordingCloudHttp(
            CloudHttpReply(200, JSONObject().put("result", true).put("data", JSONObject().put("accessToken", "wrapped-token").put("uuid", "ignored-uuid"))),
        )
        val session = AimaCloudClient(acceptedHttp).login("13800138000", "123456")
        assertEquals("wrapped-token", session.getString("accessToken"))
        assertEquals(1, acceptedHttp.requests.size)

        val rejectedHttp = RecordingCloudHttp(
            CloudHttpReply(200, JSONObject().put("code", 0).put("result", false).put("message", "vehicle service rejected request")),
        )
        val error = expectFailure<CloudFailure> { AimaCloudClient(rejectedHttp).login("13800138000", "123456") }
        assertEquals("vehicle service rejected request", error.message)
        assertFalse(error.requiresLogin)
        assertEquals(1, rejectedHttp.requests.size)
    }

    @Test
    fun signedBodiesMatchFixedOfficialVectorsAndKeepEmptyAndNestedValueRules() {
        val regular = AimaCloudSigning.body(
            "/user/appUser/sendSmsCode",
            JSONObject().put("mobile", "13800138000").put("type", "2"),
            1_700_000_000_123L,
            "0123456789abcdefghij",
        )
        assertEquals("1700000000123", regular.getString("timestamp"))
        assertEquals("0123456789abcdefghij", regular.getString("nonce"))
        assertEquals("/appUser/sendSmsCode", regular.getString("url"))
        assertEquals("18EB26D485F42979147865B050A205B32FB0A805", regular.getString("sign"))

        val empty = AimaCloudSigning.body(
            "/veh/userVehicleRelation/myVehicleList",
            null,
            1_700_000_000_456L,
            "ABCDEFGHIJKLMNOPQRST",
        )
        assertEquals(setOf("timestamp", "nonce", "url", "sign"), keys(empty))
        assertEquals("/userVehicleRelation/myVehicleList", empty.getString("url"))
        assertEquals("EC49F67649612197CB480E87A727025D7F161F84", empty.getString("sign"))

        val nested = AimaCloudSigning.body(
            "/veh/vehicle/checkVehicleCode",
            JSONObject()
                .put("id", "vehicle-1")
                .put("metadata", JSONObject().put("region", "CN").put("labels", JSONArray().put("one").put("two")))
                .put("profiles", JSONArray().put(JSONObject().put("name", "test"))),
            1_700_000_000_789L,
            "fedcba9876543210ABC0",
        )
        assertEquals("/vehicle/checkVehicleCode", nested.getString("url"))
        assertTrue(nested.has("metadata"))
        assertTrue(nested.has("profiles"))
        assertEquals("4A51A69885025F7F0B657197917FE5618D2B9C3D", nested.getString("sign"))
    }

    @Test
    fun expiredAccessTokenRefreshesOnceAndRetriesWithReplacementToken() {
        val oldToken = "expired-access-token"
        val newToken = "replacement-access-token"
        val oldRefresh = "old-refresh-token"
        val session = JSONObject()
            .put("accessToken", oldToken)
            .put("refreshToken", oldRefresh)
            .put("uuid", "device-uuid")
        val http = RecordingCloudHttp { request ->
            when (path(request)) {
                "/veh/userVehicleRelation/myVehicleList" -> if (request.headers["Authorization"] == "Bearer $oldToken") {
                    CloudHttpReply(401, JSONObject().put("code", 401).put("message", "expired"))
                } else {
                    ok(JSONArray())
                }
                "/user/appUser/refreshToken" -> ok(
                    JSONObject()
                        .put("accessToken", newToken)
                        .put("refreshToken", "new-refresh-token"),
                )
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }

        AimaCloudClient(http).vehicles(session)

        assertEquals(3, http.requests.size)
        assertEquals("Bearer $oldToken", http.requests[0].headers["Authorization"])
        assertEquals("/user/appUser/refreshToken", path(http.requests[1]))
        assertEquals(oldRefresh, objectBody(http.requests[1]).getString("refreshToken"))
        assertEquals("Bearer $oldToken", http.requests[1].headers["Authorization"])
        assertEquals("Bearer $newToken", http.requests[2].headers["Authorization"])
        assertSignedBody(http.requests[0], "/veh/userVehicleRelation/myVehicleList", emptySet())
        assertSignedBody(http.requests[1], "/user/appUser/refreshToken", setOf("refreshToken"))
        assertSignedBody(http.requests[2], "/veh/userVehicleRelation/myVehicleList", emptySet())
        assertFalse(http.requests[2].headers.values.any { it.contains(oldToken) })
        assertFalse(http.requests[2].json.toString().contains(oldToken))
        assertEquals(newToken, session.getString("accessToken"))
        assertEquals("new-refresh-token", session.getString("refreshToken"))
    }

    @Test
    fun failedRetriedRequestDoesNotStartASecondRefresh() {
        val oldToken = "expired-token-once"
        val newToken = "refreshed-token-once"
        val session = JSONObject()
            .put("accessToken", oldToken)
            .put("refreshToken", "refresh-token-once")
        val http = RecordingCloudHttp { request ->
            when (path(request)) {
                "/veh/userVehicleRelation/myVehicleList" -> CloudHttpReply(401, JSONObject().put("code", 401).put("message", "still unauthorized"))
                "/user/appUser/refreshToken" -> ok(JSONObject().put("accessToken", newToken))
                else -> error("Unexpected fake request: ${path(request)}")
            }
        }

        val error = expectFailure<CloudFailure> { AimaCloudClient(http).vehicles(session) }

        assertTrue(error.requiresLogin)
        assertEquals(3, http.requests.size)
        assertEquals("/veh/userVehicleRelation/myVehicleList", path(http.requests[2]))
        assertEquals("Bearer $newToken", http.requests[2].headers["Authorization"])
        assertSignedBody(http.requests[2], "/veh/userVehicleRelation/myVehicleList", emptySet())
        assertFalse(http.requests[2].headers.values.any { it.contains(oldToken) })
        assertEquals(1, http.requests.count { path(it) == "/user/appUser/refreshToken" })
    }

    @Test
    fun cloudRequestRenderingDoesNotRevealAimaCredentialsOrRequestFields() {
        val token = "synthetic-aima-token"
        val uuid = "synthetic-device-uuid"
        val cdKey = "synthetic-vehicle-code"
        val k1 = "00112233445566778899AABBCCDDEEFF"
        val signature = "synthetic-request-signature"
        val nonce = "synthetic-request-nonce"
        val request = CloudRequest(
            url = "https://app.aimaiot.cn/user/appUser/ssoLoginBySms?accessToken=$token",
            headers = mapOf("Authorization" to "Bearer $token", "UUID" to uuid, "cdKey" to cdKey, "nonce" to nonce),
            json = JSONObject()
                .put("mobile", "13800138000")
                .put("smsCode", "123456")
                .put("bluetoothKey", k1)
                .put("sign", signature)
                .put("timestamp", "1700000000000"),
        )

        val rendered = request.toString()

        assertEquals("CloudRequest(method=POST)", rendered)
        listOf(token, uuid, cdKey, k1, signature, nonce, "13800138000", "123456", "1700000000000", "accessToken", "Authorization", "bluetoothKey", "smsCode", "cdKey", "sign", "timestamp").forEach {
            assertFalse(rendered.contains(it, ignoreCase = true))
        }
        assertNotNull(request.json)
    }

    private class RecordingCloudHttp private constructor(
        private val responder: (CloudRequest) -> CloudHttpReply,
        private val queuedReplies: MutableList<CloudHttpReply>,
    ) : CloudHttp {
        constructor(responder: (CloudRequest) -> CloudHttpReply) : this(responder, mutableListOf())
        constructor(vararg replies: CloudHttpReply) : this(
            { request -> error("No fake response configured for ${request.url}") },
            replies.toMutableList(),
        )

        val requests = mutableListOf<CloudRequest>()

        override fun exchange(request: CloudRequest): CloudHttpReply {
            requests += request
            if (queuedReplies.isNotEmpty()) return queuedReplies.removeAt(0)
            return responder(request)
        }
    }

    private inline fun <reified T : Throwable> expectFailure(block: () -> Unit): T {
        try {
            block()
        } catch (error: Throwable) {
            if (error is T) return error
            throw AssertionError("Expected ${T::class.java.simpleName}, got ${error::class.java.simpleName}", error)
        }
        throw AssertionError("Expected ${T::class.java.simpleName}")
    }

    private fun ok(data: Any) = CloudHttpReply(200, JSONObject().put("code", 0).put("data", data))

    private fun path(request: CloudRequest) = request.url.removePrefix("https://app.aimaiot.cn")

    private fun assertSignedBody(request: CloudRequest, signedPath: String, businessFields: Set<String>) {
        val body = objectBody(request)
        assertEquals(businessFields + setOf("timestamp", "nonce", "url", "sign"), keys(body))
        assertTrue(body.getString("timestamp").toLong() > 0L)
        assertEquals(20, body.getString("nonce").length)
        val secondSlash = signedPath.indexOf('/', 1)
        assertTrue(secondSlash >= 0)
        assertEquals(signedPath.substring(secondSlash), body.getString("url"))
        assertTrue(body.getString("sign").isNotEmpty())
    }

    private fun objectBody(request: CloudRequest): JSONObject = request.json as? JSONObject
        ?: throw AssertionError("Expected JSON object body for ${path(request)}")

    private fun keys(json: JSONObject): Set<String> {
        val result = mutableSetOf<String>()
        val iterator = json.keys()
        while (iterator.hasNext()) result += iterator.next()
        return result
    }
}
