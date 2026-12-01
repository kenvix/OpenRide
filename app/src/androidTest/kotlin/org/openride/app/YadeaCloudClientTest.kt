package org.openride.app

import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleProtocol
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

@RunWith(AndroidJUnit4::class)
class YadeaCloudClientTest {
    @Test
    fun smsLoginUsesEncryptedOfficialFieldsAndReturnsSession() {
        val phone = "13800138000"
        val token = "synthetic-yadea-session-token"
        val userId = "42"
        val deviceId = "synthetic-installation-id"
        val http = RecordingYadeaCloudHttp { request ->
            when (cloudPath(request)) {
                "user/sendCode" -> success(JSONObject().put("sent", true))
                "user/loginBySms" -> success(
                    JSONObject().put("token", token).put("id", 42).put("tokenExpire", "2099-01-01T00:00:00Z"),
                )
                else -> error("Unexpected fake request: ${cloudPath(request)}")
            }
        }
        val client = YadeaCloudClient(deviceId, http)

        client.sendCode(phone)

        val sendCode = http.requests.single()
        assertEquals(YadeaCloudConfiguration.baseUrl + "user/sendCode", sendCode.url)
        assertEquals("POST", sendCode.method)
        assertNull(sendCode.json)
        assertTrue(sendCode.query.isEmpty())
        val sendBody = decryptGatewayFields(sendCode)
        assertEquals(setOf("mobile", "sendCode", "_gateway"), sendBody.fieldNames())
        assertEquals(phone, sendBody.getString("mobile"))
        assertEquals(1, sendBody.getInt("sendCode"))
        assertCommonHeaders(sendCode, deviceId, null)

        val session = client.login(phone, "482913")

        assertEquals(token, session.getString("token"))
        assertEquals(userId, session.getString("userId"))
        assertEquals("2099-01-01T00:00:00Z", session.getString("tokenExpire"))
        assertEquals(2, http.requests.size)
        val login = http.requests[1]
        assertEquals(YadeaCloudConfiguration.baseUrl + "user/loginBySms", login.url)
        val loginBody = decryptGatewayFields(login)
        assertEquals(
            setOf("mobile", "code", "loginAppType", "password", "registrationId", "oppoPushId", "_gateway"),
            loginBody.fieldNames(),
        )
        assertEquals(phone, loginBody.getString("mobile"))
        assertEquals("482913", loginBody.getString("code"))
        assertEquals(1, loginBody.getInt("loginAppType"))
        assertTrue(loginBody.has("password") && loginBody.isNull("password"))
        assertEquals("", loginBody.getString("registrationId"))
        assertEquals("", loginBody.getString("oppoPushId"))
        assertCommonHeaders(login, deviceId, null)
    }

    @Test
    fun registrationSendsPasswordWhileLoginSendsNullAndBothCacheUserId() {
        val phone = "13800138000"
        val code = "482913"
        val password = "Synthetic-Registration-Password"
        var responseIndex = 0
        val replies = listOf(
            JSONObject().put("token", "synthetic-register-token").put("id", 42),
            JSONObject().put("token", "synthetic-login-token").put("id", 42),
        )
        val http = RecordingYadeaCloudHttp { request ->
            assertEquals("user/loginBySms", cloudPath(request))
            success(replies[responseIndex++])
        }
        val client = YadeaCloudClient("synthetic-registration-device", http)

        val registered = client.register(phone, code, password)
        val loggedIn = client.login(phone, code)

        assertEquals("synthetic-register-token", registered.getString("token"))
        assertEquals("42", registered.getString("userId"))
        assertFalse(registered.has("password"))
        assertEquals("synthetic-login-token", loggedIn.getString("token"))
        assertEquals("42", loggedIn.getString("userId"))
        assertFalse(loggedIn.has("password"))
        assertEquals(2, http.requests.size)

        val registrationBody = decryptGatewayFields(http.requests[0])
        val loginBody = decryptGatewayFields(http.requests[1])
        val expectedFields = setOf("mobile", "code", "loginAppType", "password", "registrationId", "oppoPushId", "_gateway")
        assertEquals(expectedFields, registrationBody.fieldNames())
        assertEquals(expectedFields, loginBody.fieldNames())
        assertEquals(phone, registrationBody.getString("mobile"))
        assertEquals(code, registrationBody.getString("code"))
        assertEquals(password, registrationBody.getString("password"))
        assertTrue(loginBody.has("password") && loginBody.isNull("password"))
        listOf(registrationBody, loginBody).forEach { body ->
            assertEquals(1, body.getInt("loginAppType"))
            assertEquals("", body.getString("registrationId"))
            assertEquals("", body.getString("oppoPushId"))
        }
    }

    @Test
    fun captchaGateRejectsInvalidChallengesAndOnlyAllowsOneSmsAfterSuccess() {
        val phone = "13800138000"
        var verifyCalls = 0
        val http = RecordingYadeaCloudHttp { request ->
            when (cloudPath(request)) {
                "user/sendCode" -> success(JSONObject().put("sent", true))
                "tools/captcha/verify" -> {
                    verifyCalls++
                    success(JSONObject().put("verifyResult", verifyCalls == 2))
                }
                else -> error("Unexpected fake request: ${cloudPath(request)}")
            }
        }
        val client = YadeaCloudClient("synthetic-captcha-device", http)
        val reply = captchaReply()
        expectCloudFailure { client.verifyCaptcha(CloudCaptchaChallenge("captcha/yadea.html", "foreign"), reply) }
        assertTrue(http.requests.isEmpty())

        client.sendCode(phone)
        val challenge = expectCaptchaRequired { client.sendCode(phone) }.challenge
        assertEquals("captcha/yadea.html", challenge.asset)
        assertEquals(1, http.requests.size)

        assertFalse(client.verifyCaptcha(challenge, reply))
        assertEquals(2, http.requests.size)
        assertEquals(1, http.requests.count { cloudPath(it) == "user/sendCode" })
        val verification = http.requests.last()
        assertEquals("tools/captcha/verify", cloudPath(verification))
        val verifyBody = decryptGatewayFields(verification)
        assertEquals(setOf("captchaVerifyParam", "_gateway"), verifyBody.fieldNames())
        assertEquals("synthetic-captcha-validation", verifyBody.getJSONObject("captchaVerifyParam").getString("validate"))

        assertTrue(client.verifyCaptcha(challenge, reply))
        assertEquals(3, http.requests.size)
        expectCloudFailure { client.verifyCaptcha(challenge, reply) }
        assertEquals(3, http.requests.size)

        client.sendCode(phone)
        assertEquals(4, http.requests.size)
        assertEquals(2, http.requests.count { cloudPath(it) == "user/sendCode" })
        expectCaptchaRequired { client.sendCode(phone) }
        assertEquals(4, http.requests.size)
    }

    @Test
    fun acceptedCaptchaIsConsumedEvenWhenTheSmsRequestFails() {
        var smsCalls = 0
        val http = RecordingYadeaCloudHttp { request ->
            when (cloudPath(request)) {
                "user/sendCode" -> {
                    smsCalls++
                    if (smsCalls == 2) throw CloudFailure("synthetic network failure")
                    success(JSONObject().put("sent", true))
                }
                "tools/captcha/verify" -> success(JSONObject().put("verifyResult", true))
                else -> error("Unexpected fake request: ${cloudPath(request)}")
            }
        }
        val client = YadeaCloudClient("synthetic-retry-device", http)

        client.sendCode("13800138000")
        val challenge = expectCaptchaRequired { client.sendCode("13800138000") }.challenge
        assertTrue(client.verifyCaptcha(challenge, captchaReply()))
        expectCloudFailure { client.sendCode("13800138000") }
        assertEquals(3, http.requests.size)
        assertEquals(2, http.requests.count { cloudPath(it) == "user/sendCode" })

        expectCaptchaRequired { client.sendCode("13800138000") }
        assertEquals(3, http.requests.size)
        assertEquals(2, http.requests.count { cloudPath(it) == "user/sendCode" })
    }

    @Test
    fun expiredBusinessCodesRequireLoginWhileOrdinaryBusinessErrorsDoNot() {
        for (code in listOf(101000, 100995, 100996)) {
            val http = RecordingYadeaCloudHttp {
                CloudHttpReply(200, JSONObject().put("code", code).put("success", false).put("msg", "synthetic expired session"))
            }
            val error = expectCloudFailure { YadeaCloudClient("synthetic-expiry-device", http).sendCode("13800138000") }
            assertTrue(error.requiresLogin)
            assertEquals(1, http.requests.size)
            val body = decryptGatewayFields(http.requests.single())
            assertEquals(1, body.getInt("sendCode"))
        }

        val ordinaryHttp = RecordingYadeaCloudHttp {
            CloudHttpReply(200, JSONObject().put("code", 503).put("success", false).put("msg", "synthetic service failure"))
        }
        val ordinary = expectCloudFailure { YadeaCloudClient("synthetic-business-device", ordinaryHttp).sendCode("13800138000") }
        assertFalse(ordinary.requiresLogin)
    }

    @Test
    fun vehiclePagesAreEncryptedGetsAndUseCurrentOneSizeTen() {
        val all = JSONArray().apply { repeat(12) { put(bike(it + 1)) } }
        val sessionToken = "synthetic-page-session"
        val session = JSONObject().put("token", sessionToken)
        var expectedPage = 0
        val http = RecordingYadeaCloudHttp { request ->
            check(cloudPath(request) == "userBike/queryBindingBikePage")
            val body = decryptGatewayFields(request)
            val page = body.getInt("current")
            expectedPage++
            assertEquals(expectedPage, page)
            assertEquals(10, body.getInt("size"))
            val start = (page - 1) * 10
            val end = minOf(start + 10, all.length())
            val records = JSONArray()
            for (index in start until end) records.put(all.getJSONObject(index))
            success(JSONObject().put("records", records).put("pages", 2))
        }
        val client = YadeaCloudClient("synthetic-page-device", http) { VehicleProtocol.YADEA_CLASSIC }

        val grants = client.vehicles(session)

        assertEquals(12, grants.size)
        assertEquals(VehicleProtocol.YADEA_CLASSIC, grants.first().credentials?.protocol)
        assertEquals(2, http.requests.size)
        http.requests.forEachIndexed { index, request ->
            assertPageRequest(request, index + 1, sessionToken, "synthetic-page-device")
        }
    }

    @Test
    fun vehiclePaginationStopsAtTwentyPagesAndTwoHundredRecords() {
        val fullPage = JSONArray().apply { repeat(10) { put(bike(it + 1)) } }
        var expectedPage = 0
        val pageHttp = RecordingYadeaCloudHttp { request ->
            val body = decryptGatewayFields(request)
            expectedPage++
            assertEquals(expectedPage, body.getInt("current"))
            assertEquals(10, body.getInt("size"))
            success(JSONObject().put("records", fullPage).put("pages", 21))
        }
        val pageFailure = expectCloudFailure {
            YadeaCloudClient("synthetic-page-limit-device", pageHttp).vehicles(JSONObject().put("token", "synthetic-token"))
        }
        assertTrue(pageFailure.message?.contains("处理上限") == true)
        assertEquals(20, pageHttp.requests.size)
        pageHttp.requests.forEachIndexed { index, request ->
            assertPageRequest(request, index + 1, "synthetic-token", "synthetic-page-limit-device")
        }

        val tooMany = JSONArray().apply { repeat(201) { put(bike(it + 1)) } }
        val recordHttp = RecordingYadeaCloudHttp { success(JSONObject().put("records", tooMany).put("pages", 1)) }
        val recordFailure = expectCloudFailure {
            YadeaCloudClient("synthetic-record-limit-device", recordHttp).vehicles(JSONObject())
        }
        assertTrue(recordFailure.message?.contains("处理上限") == true)
        assertEquals(1, recordHttp.requests.size)
    }

    @Test
    fun tokenListMatchesMacAndVinWithoutAssigningOneVehiclesKeyToAnother() {
        val tokenA = "00112233445566778899AABBCCDDEEFF"
        val tokenB = "FFEEDDCCBBAA99887766554433221100"
        val wrongToken = "11112222333344445555666677778888"
        val macA = "AA:BB:CC:DD:EE:01"
        val macB = "AA:BB:CC:DD:EE:02"
        val macC = "AA:BB:CC:DD:EE:03"
        val vinA = "SYNTHETIC-VIN-A"
        val vinB = "SYNTHETIC-VIN-B"
        val vinC = "SYNTHETIC-VIN-C"
        val records = JSONArray()
            .put(bike(1, vinA, macA))
            .put(bike(2, vinB, macB))
            .put(bike(3, vinC, macC))
        val tokenRows = JSONArray()
            .put(JSONObject().put("mac", macB).put("vin", vinB).put("dkInfo", tokenB))
            .put(JSONObject().put("mac", macA).put("vin", "SYNTHETIC-WRONG-VIN").put("dkInfo", wrongToken))
            .put(JSONObject().put("mac", "AA:BB:CC:DD:EE:99").put("vin", vinA).put("dkInfo", wrongToken))
            .put(JSONObject().put("mac", macA).put("vin", vinA).put("dkInfo", tokenA))
        val sessionToken = "synthetic-token-list-session"
        val http = RecordingYadeaCloudHttp { request ->
            when {
                request.url == YadeaCloudConfiguration.tokenListUrl -> success(tokenRows)
                cloudPath(request) == "userBike/queryBindingBikePage" ->
                    success(JSONObject().put("records", records).put("pages", 1))
                cloudPath(request) == "iot-auth/ble/token" -> {
                    val body = decryptGatewayFields(request)
                    assertEquals(macC, body.getString("mac"))
                    assertEquals(vinC, body.getString("vin"))
                    assertEquals("1", body.getString("version"))
                    assertEquals("0", body.getString("refreshToken"))
                    CloudHttpReply(200, JSONObject().put("code", 503).put("success", false).put("msg", "synthetic missing token"))
                }
                else -> error("Unexpected fake request: ${cloudPath(request)}")
            }
        }
        val client = YadeaCloudClient("synthetic-token-list-device", http)

        val grants = client.vehicles(JSONObject().put("token", sessionToken))

        val grantA = grants.single { it.id == vinA }
        val grantB = grants.single { it.id == vinB }
        val grantC = grants.single { it.id == vinC }
        assertEquals(macA, grantA.address)
        assertEquals(macB, grantB.address)
        assertEquals(tokenA, grantA.credentials?.bluetoothKey)
        assertEquals(tokenB, grantB.credentials?.bluetoothKey)
        assertEquals(VehicleProtocol.YADEA_TTP, grantA.credentials?.protocol)
        assertEquals(VehicleProtocol.YADEA_TTP, grantB.credentials?.protocol)
        assertNull(grantC.credentials)
        assertEquals(setOf(VehicleProtocol.YADEA_CLASSIC, VehicleProtocol.YADEA_SCOOTER), grantC.protocolOptions.keys)
        assertTrue(grantC.protocolOptions.containsKey(VehicleProtocol.YADEA_CLASSIC))
        assertTrue(grantC.protocolOptions.containsKey(VehicleProtocol.YADEA_SCOOTER))

        assertEquals(3, http.requests.size)
        assertPageRequest(http.requests[0], 1, sessionToken, "synthetic-token-list-device")
        val batch = http.requests[1]
        assertEquals(YadeaCloudConfiguration.tokenListUrl, batch.url)
        assertEquals("POST", batch.method)
        assertNull(batch.form)
        assertTrue(batch.json is JSONArray)
        assertEquals("Bearer $sessionToken", batch.headers["Authorization"])
        val batchItems = batch.json as JSONArray
        assertEquals(3, batchItems.length())
        val expected = listOf(macA to vinA, macB to vinB, macC to vinC)
        expected.forEachIndexed { index, (mac, vin) ->
            val item = batchItems.getJSONObject(index)
            assertEquals(setOf("version", "vin", "mac", "refreshToken"), item.fieldNames())
            assertEquals("1", item.getString("version"))
            assertEquals(vin, item.getString("vin"))
            assertEquals(mac, item.getString("mac"))
            assertEquals("0", item.getString("refreshToken"))
        }
        val fallback = http.requests[2]
        assertEquals(YadeaCloudConfiguration.baseUrl + "iot-auth/ble/token", fallback.url)
        assertEquals("Bearer $sessionToken", fallback.headers["Authorization"])
    }

    @Test
    fun existingYadeaProtocolsRemainSelectedWhenTokensAreAvailable() {
        val classicMac = "AA:BB:CC:DD:EE:11"
        val nusMac = "AA:BB:CC:DD:EE:12"
        val ttpMac = "AA:BB:CC:DD:EE:13"
        val scooterTtpMac = "AA:BB:CC:DD:EE:14"
        val classicVin = "SYNTHETIC-CLASSIC"
        val nusVin = "SYNTHETIC-NUS"
        val ttpVin = "SYNTHETIC-TTP"
        val scooterTtpVin = "SYNTHETIC-SCOOTER-TTP"
        val records = JSONArray()
            .put(bike(11, classicVin, classicMac))
            .put(bike(12, nusVin, nusMac))
            .put(bike(13, ttpVin, ttpMac))
            .put(bike(14, scooterTtpVin, scooterTtpMac))
        val tokens = JSONArray()
            .put(JSONObject().put("mac", ttpMac).put("vin", ttpVin).put("dkInfo", "0123456789ABCDEF0123456789ABCDEF"))
            .put(JSONObject().put("mac", scooterTtpMac).put("vin", scooterTtpVin).put("dkInfo", "FEDCBA9876543210FEDCBA9876543210"))
        val known = mapOf(
            classicMac to VehicleProtocol.YADEA_CLASSIC,
            nusMac to VehicleProtocol.YADEA_SCOOTER,
            ttpMac to VehicleProtocol.YADEA_TTP,
            scooterTtpMac to VehicleProtocol.YADEA_SCOOTER_TTP,
        )
        val http = RecordingYadeaCloudHttp { request ->
            when {
                request.url == YadeaCloudConfiguration.tokenListUrl -> success(tokens)
                cloudPath(request) == "userBike/queryBindingBikePage" ->
                    success(JSONObject().put("records", records).put("pages", 1))
                else -> error("Unexpected fake request: ${cloudPath(request)}")
            }
        }

        val grants = YadeaCloudClient("synthetic-known-protocol-device", http, existingProtocol = { known[it] })
            .vehicles(JSONObject().put("token", "synthetic-known-protocol-session"))

        assertEquals(VehicleProtocol.YADEA_CLASSIC, grants.single { it.id == classicVin }.credentials?.protocol)
        assertEquals(VehicleProtocol.YADEA_SCOOTER, grants.single { it.id == nusVin }.credentials?.protocol)
        assertEquals(VehicleProtocol.YADEA_TTP, grants.single { it.id == ttpVin }.credentials?.protocol)
        assertEquals(VehicleProtocol.YADEA_SCOOTER_TTP, grants.single { it.id == scooterTtpVin }.credentials?.protocol)
        assertEquals(2, http.requests.size)
        assertTrue(http.requests.none { cloudPath(it) == "iot-auth/ble/token" })
    }

    @Test
    fun manualRefreshUsesSingleTokenEndpointAndAcceptsOmittedIdentityFields() {
        val macA = "AA:BB:CC:DD:EE:21"
        val macB = "AA:BB:CC:DD:EE:22"
        val vinA = "SYNTHETIC-REFRESH-VIN-A"
        val vinB = "SYNTHETIC-REFRESH-VIN-B"
        val tokenA = "AABBCCDDEEFF00112233445566778899"
        val tokenB = "99887766554433221100FFEEDDCCBBAA"
        val http = RecordingYadeaCloudHttp { request ->
            when (cloudPath(request)) {
                "userBike/queryBindingBikePage" ->
                    success(
                        JSONObject().put(
                            "records",
                            JSONArray().put(bike(21, vinA, macA)).put(bike(22, vinB, macB)),
                        ).put("pages", 1),
                    )
                "iot-auth/ble/token" -> {
                    val body = decryptGatewayFields(request)
                    when (body.getString("mac")) {
                        macA -> success(JSONObject().put("mac", macA).put("dkInfo", tokenA))
                        macB -> success(JSONObject().put("vin", vinB).put("dkInfo", tokenB))
                        else -> error("Unexpected selected vehicle")
                    }
                }
                else -> error("Unexpected fake request: ${cloudPath(request)}")
            }
        }
        val sessionToken = "synthetic-refresh-session"

        val grants = YadeaCloudClient("synthetic-refresh-device", http).refreshVehicles(JSONObject().put("token", sessionToken))

        assertEquals(2, grants.size)
        assertEquals(VehicleProtocol.YADEA_TTP, grants.single { it.id == vinA }.credentials?.protocol)
        assertEquals(tokenA, grants.single { it.id == vinA }.credentials?.bluetoothKey)
        assertEquals(VehicleProtocol.YADEA_TTP, grants.single { it.id == vinB }.credentials?.protocol)
        assertEquals(tokenB, grants.single { it.id == vinB }.credentials?.bluetoothKey)
        assertEquals(3, http.requests.size)
        assertTrue(http.requests.none { it.url == YadeaCloudConfiguration.tokenListUrl })
        http.requests.drop(1).forEach { refresh ->
            assertEquals(YadeaCloudConfiguration.baseUrl + "iot-auth/ble/token", refresh.url)
            val body = decryptGatewayFields(refresh)
            assertEquals(setOf("vin", "mac", "version", "refreshToken", "_gateway"), body.fieldNames())
            assertEquals("1", body.getString("version"))
            assertEquals("1", body.getString("refreshToken"))
            assertEquals("Bearer $sessionToken", refresh.headers["Authorization"])
        }
    }

    @Test
    fun individualTokenWithMismatchedMacOrVinIsNotSavedForVehicle() {
        val firstMac = "AA:BB:CC:DD:EE:31"
        val secondMac = "AA:BB:CC:DD:EE:32"
        val firstVin = "SYNTHETIC-MISMATCH-MAC"
        val secondVin = "SYNTHETIC-MISMATCH-VIN"
        val rows = JSONArray()
            .put(bike(31, firstVin, firstMac))
            .put(bike(32, secondVin, secondMac))
        val fakeToken = "0123456789ABCDEF0123456789ABCDEF"
        val http = RecordingYadeaCloudHttp { request ->
            when (cloudPath(request)) {
                "userBike/queryBindingBikePage" -> success(JSONObject().put("records", rows).put("pages", 1))
                "iot-auth/ble/token" -> {
                    val body = decryptGatewayFields(request)
                    assertEquals("1", body.getString("refreshToken"))
                    when (body.getString("mac")) {
                        firstMac -> success(
                            JSONObject().put("mac", secondMac).put("vin", firstVin).put("dkInfo", fakeToken),
                        )
                        secondMac -> success(
                            JSONObject().put("mac", secondMac).put("vin", "SYNTHETIC-OTHER-VIN").put("dkInfo", fakeToken),
                        )
                        else -> error("Unexpected selected vehicle")
                    }
                }
                else -> error("Unexpected fake request: ${cloudPath(request)}")
            }
        }

        val grants = YadeaCloudClient("synthetic-mismatch-device", http)
            .refreshVehicles(JSONObject().put("token", "synthetic-mismatch-session"))

        assertEquals(2, grants.size)
        grants.forEach { grant ->
            assertNull(grant.credentials)
            assertEquals(setOf(VehicleProtocol.YADEA_CLASSIC, VehicleProtocol.YADEA_SCOOTER), grant.protocolOptions.keys)
            assertFalse(grant.unavailableReason.isNullOrBlank())
        }
        assertEquals(3, http.requests.size)
        assertTrue(http.requests.none { it.url == YadeaCloudConfiguration.tokenListUrl })
    }

    @Test
    fun officialGatewayRequestAndResponseVectorsMatchIndependentJce() {
        val asset = InstrumentationRegistry.getInstrumentation().context.assets
            .open("yadea_gateway_vectors.json").bufferedReader().use { it.readText() }
        val vectors = JSONArray(asset)
        assertEquals(2, vectors.length())
        val requestVector = vectors.getJSONObject(0)
        assertEquals(setOf("plain", "cipher"), requestVector.fieldNames())
        val requestPlain = requestVector.getString("plain")
        val divider = "&json="
        val dividerIndex = requestPlain.indexOf(divider)
        assertTrue(requestPlain.startsWith("gatewayTimestamp=") && dividerIndex > 0)
        val timestamp = requestPlain.substring("gatewayTimestamp=".length, dividerIndex)
        val originalParameters = JSONObject(requestPlain.substring(dividerIndex + divider.length))
        assertEquals("True", originalParameters.getString("_gateway"))
        assertEquals(1, originalParameters.getInt("loginAppType"))
        val input = JSONObject()
        val parameterNames = originalParameters.keys()
        while (parameterNames.hasNext()) {
            val name = parameterNames.next()
            if (name != "_gateway") input.put(name, originalParameters.get(name))
        }
        val generated = YadeaCloudGateway.parameters(input, timestamp.toLong())
        val expectedCipher = requestVector.getString("cipher")
        assertTrue("Request vector did not match the gateway encoder", generated["gatewaySign"] == expectedCipher)
        assertTrue("Independent JCE decryption did not reproduce the request vector", decryptGatewaySign(expectedCipher) == requestPlain)

        val responseVector = vectors.getJSONObject(1)
        assertEquals(setOf("plain", "cipher"), responseVector.fieldNames())
        val responsePlain = responseVector.getString("plain")
        val responseCipher = responseVector.getString("cipher")
        assertTrue("Independent JCE decryption did not reproduce the response vector", decryptGatewaySign(responseCipher) == responsePlain)
        val decoded = YadeaCloudGateway.response(CloudHttpReply(200, JSONObject(), responseCipher))
        val expectedResponse = JSONObject(responsePlain)
        assertTrue(decoded.optBoolean("success") == expectedResponse.optBoolean("success"))
        assertTrue(decoded.optString("code") == expectedResponse.optString("code"))
        val decodedData = decoded.optJSONObject("data")
        val expectedData = expectedResponse.optJSONObject("data")
        assertTrue(decodedData != null && expectedData != null)
        assertTrue(decodedData!!.optString("token") == expectedData!!.optString("token"))
        assertTrue(decodedData.optString("userId") == expectedData.optString("userId"))
    }

    private fun assertPageRequest(request: CloudRequest, page: Int, sessionToken: String, deviceId: String) {
        assertEquals(YadeaCloudConfiguration.baseUrl + "userBike/queryBindingBikePage", request.url)
        assertEquals("GET", request.method)
        assertNull(request.form)
        assertTrue(request.json == null)
        val body = decryptGatewayFields(request)
        assertEquals(setOf("current", "size", "_gateway"), body.fieldNames())
        assertEquals(page, body.getInt("current"))
        assertEquals(10, body.getInt("size"))
        assertCommonHeaders(request, deviceId, sessionToken)
    }

    private fun assertCommonHeaders(request: CloudRequest, deviceId: String, sessionToken: String?) {
        assertEquals(YadeaCloudConfiguration.appId, request.headers["gatewayAppId"])
        assertEquals("2", request.headers["request-agent"])
        assertEquals(deviceId, request.headers["loginId"])
        assertEquals(deviceId, request.headers["deviceId"])
        assertEquals("android", request.headers["os"])
        assertEquals("8.8.14", request.headers["app-version"])
        assertTrue(request.headers["req-id"].orEmpty().let { runCatching { UUID.fromString(it) }.isSuccess })
        if (sessionToken == null) assertFalse(request.headers.containsKey("Authorization"))
        else assertEquals("Bearer $sessionToken", request.headers["Authorization"])
    }

    private fun decryptGatewayFields(request: CloudRequest): JSONObject {
        val fields = request.form ?: request.query
        assertEquals(setOf("gatewaySign", "gatewayTimestamp"), fields.keys)
        val timestamp = fields["gatewayTimestamp"] ?: throw AssertionError("Missing gateway timestamp")
        val plaintext = decryptGatewaySign(fields["gatewaySign"] ?: throw AssertionError("Missing gateway sign"))
        val prefix = "gatewayTimestamp=$timestamp&json="
        assertTrue("Gateway request plaintext has an unexpected form", plaintext.startsWith(prefix))
        val payload = JSONObject(plaintext.substring(prefix.length))
        assertEquals("True", payload.optString("_gateway"))
        return payload
    }

    private fun decryptGatewaySign(value: String): String {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(YadeaCloudConfiguration.gatewayKey.toByteArray(StandardCharsets.UTF_8), "AES"),
        )
        return String(cipher.doFinal(Base64.decode(value, Base64.DEFAULT)), StandardCharsets.UTF_8)
    }

    private fun captchaReply() = CloudCaptchaReply.parse(
        JSONObject()
            .put("data", JSONObject().put("validate", "synthetic-captcha-validation").put("seccode", "synthetic-captcha-proof"))
            .put("callback", "synthetic-captcha-callback")
            .toString(),
    )

    private fun bike(index: Int, vin: String = "SYNTHETIC-VIN-$index", mac: String = macFor(index)) =
        JSONObject().put("vin", vin).put("mac", mac).put("bikeNickName", "Synthetic bike $index")

    private fun macFor(index: Int) = String.format(
        java.util.Locale.ROOT,
        "AA:BB:CC:%02X:%02X:%02X",
        (index ushr 16) and 255,
        (index ushr 8) and 255,
        index and 255,
    )

    private fun cloudPath(request: CloudRequest): String =
        if (request.url.startsWith(YadeaCloudConfiguration.baseUrl)) request.url.removePrefix(YadeaCloudConfiguration.baseUrl)
        else request.url

    private fun success(data: Any) = CloudHttpReply(200, JSONObject().put("success", true).put("code", 0).put("data", data))

    private class RecordingYadeaCloudHttp(private val responder: (CloudRequest) -> CloudHttpReply) : CloudHttp {
        val requests = mutableListOf<CloudRequest>()
        override fun exchange(request: CloudRequest): CloudHttpReply {
            requests += request
            return responder(request)
        }
    }

    private fun expectCloudFailure(block: () -> Unit): CloudFailure = expectFailure(block)

    private inline fun <reified T : Throwable> expectFailure(block: () -> Unit): T {
        try {
            block()
        } catch (error: Throwable) {
            if (error is T) return error
            throw AssertionError("Expected ${T::class.java.simpleName}, got ${error::class.java.simpleName}", error)
        }
        throw AssertionError("Expected ${T::class.java.simpleName}")
    }

    private fun expectCaptchaRequired(block: () -> Unit): CloudCaptchaRequired = expectFailure(block)

    private fun JSONObject.fieldNames(): Set<String> {
        val result = mutableSetOf<String>()
        val iterator = keys()
        while (iterator.hasNext()) result += iterator.next()
        return result
    }
}
