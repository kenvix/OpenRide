package org.openride.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.openride.core.VehicleBrand
import org.openride.core.VehicleCredentials
import org.openride.core.VehicleProtocol
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class CloudAccountControllerTest {
    private lateinit var isolatedContext: Context
    private lateinit var cloudPreferences: SharedPreferences
    private lateinit var vehiclePreferences: SharedPreferences
    private lateinit var sessions: CloudSessionStore
    private lateinit var vehicleKeys: VehicleKeyStore

    @Before
    fun setUp() {
        val appContext = ApplicationProvider.getApplicationContext<Context>()
        cloudPreferences = appContext.getSharedPreferences(CLOUD_PREFERENCES, Context.MODE_PRIVATE)
        vehiclePreferences = appContext.getSharedPreferences(VEHICLE_PREFERENCES, Context.MODE_PRIVATE)
        VehicleBrand.entries.forEach { cloudPreferences.edit().remove(it.name).commit() }
        listOf(ADDRESS, "attempted_${ADDRESS.uppercase()}", "last_${ADDRESS.uppercase()}")
            .forEach { vehiclePreferences.edit().remove(it).commit() }
        isolatedContext = object : ContextWrapper(appContext) {
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = when (name) {
                "cloud_accounts" -> cloudPreferences
                "vehicle_keys" -> vehiclePreferences
                else -> super.getSharedPreferences(name, mode)
            }
        }
        sessions = CloudSessionStore(isolatedContext)
        vehicleKeys = VehicleKeyStore(isolatedContext)
    }

    @After
    fun cleanTestRecordsOnly() {
        VehicleBrand.entries.forEach { assertTrue(cloudPreferences.edit().remove(it.name).commit()) }
        listOf(ADDRESS, "attempted_${ADDRESS.uppercase()}", "last_${ADDRESS.uppercase()}")
            .forEach { assertTrue(vehiclePreferences.edit().remove(it).commit()) }
    }

    @Test
    fun initializationWithoutSavedSessionDoesNotCallCloudClient() = runBlocking {
        val client = FakeVehicleCloudClient()
        val controller = controller(client)

        val initial = awaitView(controller) { !it.busy }

        assertEquals(0, client.sendCodeCalls.get())
        assertEquals(0, client.loginCalls.get())
        assertEquals(0, client.vehicleCalls.get())
        assertFalse(initial.loggedIn)
        assertNull(sessions.read(VehicleBrand.AIMA))
    }

    @Test
    fun loginPersistsSessionSynchronizesAndSavesReturnedVehicleKey() = runBlocking {
        val credentials = standardCredentials()
        val client = FakeVehicleCloudClient(
            grants = listOf(CloudVehicleGrant("grant-1", ADDRESS, "测试车辆", credentials)),
        )
        val saved = mutableListOf<Pair<String, VehicleCredentials>>()
        val controller = controller(client) { address, key ->
            saved += address to key
            vehicleKeys.save(address, key)
        }
        awaitView(controller) { !it.busy }

        controller.login(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE)
        val view = awaitView(controller) { it.loggedIn && !it.busy && it.vehicles.size == 1 }

        assertEquals(1, client.loginCalls.get())
        assertEquals(1, client.vehicleCalls.get())
        assertEquals(TEST_PHONE, client.lastLoginPhone)
        assertEquals(TEST_CODE, client.lastLoginCode)
        assertEquals(TEST_PHONE, sessions.read(VehicleBrand.AIMA)?.getString("phone"))
        assertEquals(1, saved.size)
        assertEquals(ADDRESS, saved.single().first)
        assertEquals(credentials.protocol, saved.single().second.protocol)
        assertTrue(view.vehicles.single().saved)
        assertEquals(credentials.k0, vehicleKeys.read(ADDRESS)?.k0)
        assertEquals(credentials.k1, vehicleKeys.read(ADDRESS)?.k1)
    }

    @Test
    fun registrationSessionIsAcceptedAndStoredWithoutThePassword() = runBlocking {
        val password = "Synthetic-Registration-Password-12"
        val client = FakeVehicleCloudClient().apply {
            registrationResult = JSONObject()
                .put("accessToken", "synthetic-registration-session-token")
                .put("userId", "synthetic-registration-user")
        }
        val controller = controller(client)
        awaitView(controller) { !it.busy }

        controller.register(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE, password)
        val loggedIn = awaitView(controller) { it.loggedIn && !it.busy }

        assertTrue(loggedIn.loggedIn)
        assertEquals(1, client.registerCalls.get())
        assertEquals(TEST_PHONE, client.lastRegisterPhone)
        assertEquals(TEST_CODE, client.lastRegisterCode)
        assertEquals(password, client.lastRegisterPassword)
        assertEquals(1, client.vehicleCalls.get())
        val storedSession = requireNotNull(sessions.read(VehicleBrand.AIMA))
        assertEquals(TEST_PHONE, storedSession.getString("phone"))
        assertEquals("synthetic-registration-session-token", storedSession.getString("accessToken"))
        assertFalse(storedSession.has("password"))
        assertTrue(cloudPreferences.all.values.filterIsInstance<String>().none { it.contains(password) })
    }

    @Test
    fun registrationWithoutSessionShowsLoginPromptAndSavesNothing() = runBlocking {
        val password = "Synthetic-Registration-Password-13"
        val client = FakeVehicleCloudClient().apply { registrationResult = null }
        val controller = controller(client)
        awaitView(controller) { !it.busy }

        controller.register(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE, password)
        val completed = awaitView(controller) { it.registrationCompleted && !it.busy }

        assertFalse(completed.loggedIn)
        assertEquals("注册成功，请获取登录验证码后登录", completed.message)
        assertEquals(1, client.registerCalls.get())
        assertEquals(0, client.vehicleCalls.get())
        assertNull(sessions.read(VehicleBrand.AIMA))
        assertTrue(cloudPreferences.all.values.filterIsInstance<String>().none { it.contains(password) })
    }

    @Test
    fun registrationCaptchaCanBeRejectedAndThenContinueWithSamePassword() = runBlocking {
        val password = "Synthetic-Registration-Password-14"
        val challenge = CloudCaptchaChallenge("captcha/register.html", id = "synthetic-register-challenge")
        val client = FakeVehicleCloudClient().apply {
            challengeOnRegister = challenge
            registrationResult = JSONObject().put("accessToken", "synthetic-register-after-captcha")
        }
        val controller = controller(client)
        awaitView(controller) { !it.busy }

        controller.register(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE, password)
        val pending = awaitView(controller) { !it.busy && it.captcha?.id == challenge.id }
        assertFalse(pending.loggedIn)
        assertEquals(1, client.registerCalls.get())

        val rejectedCompletion = mutableListOf<Boolean>()
        client.acceptCaptcha = false
        controller.submitCaptcha(VehicleBrand.AIMA, captchaReply("synthetic-register-proof")) {
            rejectedCompletion += it
        }
        val rejected = awaitView(controller) { !it.busy && it.error == "验证未通过，请重试" }
        assertEquals(challenge.id, rejected.captcha?.id)
        assertEquals(listOf(false), rejectedCompletion)
        assertEquals(1, client.registerCalls.get())

        val acceptedCompletion = mutableListOf<Boolean>()
        client.acceptCaptcha = true
        controller.submitCaptcha(VehicleBrand.AIMA, captchaReply("synthetic-register-proof")) {
            acceptedCompletion += it
        }
        val loggedIn = awaitView(controller) { it.loggedIn && !it.busy && it.captcha == null }

        assertTrue(loggedIn.loggedIn)
        assertEquals(listOf(true), acceptedCompletion)
        assertEquals(2, client.registerCalls.get())
        assertEquals(TEST_PHONE, client.lastRegisterPhone)
        assertEquals(TEST_CODE, client.lastRegisterCode)
        assertEquals(password, client.lastRegisterPassword)
        assertEquals(TEST_PHONE, sessions.read(VehicleBrand.AIMA)?.getString("phone"))
        assertFalse(requireNotNull(sessions.read(VehicleBrand.AIMA)).has("password"))
    }

    @Test
    fun failedRegistrationDoesNotPersistThePasswordOrSession() = runBlocking {
        val password = "Synthetic-Registration-Password-15"
        val client = FakeVehicleCloudClient().apply {
            registerFailure = CloudFailure("测试注册失败")
        }
        val controller = controller(client)
        awaitView(controller) { !it.busy }

        controller.register(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE, password)
        val failed = awaitView(controller) { !it.busy && it.error == "测试注册失败" }

        assertFalse(failed.loggedIn)
        assertEquals(1, client.registerCalls.get())
        assertEquals(0, client.vehicleCalls.get())
        assertNull(sessions.read(VehicleBrand.AIMA))
        assertTrue(cloudPreferences.all.values.filterIsInstance<String>().none { it.contains(password) })
    }

    @Test
    fun refreshUpdatesVehicleListAndLogoutRemovesSessionButKeepsSavedVehicleKey() = runBlocking {
        val credentials = standardCredentials()
        val client = FakeVehicleCloudClient(
            grants = listOf(CloudVehicleGrant("grant-1", ADDRESS, "初始车辆", credentials)),
        )
        val controller = controller(client) { address, key -> vehicleKeys.save(address, key) }
        awaitView(controller) { !it.busy }
        controller.login(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE)
        awaitView(controller) { it.loggedIn && !it.busy && it.vehicles.size == 1 }
        assertTrue(vehicleKeys.has(ADDRESS))

        client.grants = listOf(
            CloudVehicleGrant("grant-1", ADDRESS, "刷新后的车辆", credentials),
            CloudVehicleGrant("grant-2", "02:11:22:33:44:72", "未取得授权的车辆", unavailableReason = "该车辆没有可用的蓝牙授权数据"),
        )
        controller.refresh(VehicleBrand.AIMA)
        val refreshed = awaitView(controller) { !it.busy && it.vehicles.size == 2 && it.vehicles.first().name == "刷新后的车辆" }

        assertEquals(2, client.vehicleCalls.get())
        assertEquals("该车辆没有可用的蓝牙授权数据", refreshed.vehicles[1].error)
        assertFalse(refreshed.vehicles[1].saved)

        controller.logout(VehicleBrand.AIMA)
        val loggedOut = awaitView(controller) { !it.busy && !it.loggedIn && it.vehicles.isEmpty() }

        assertEquals("已退出账号", loggedOut.message)
        assertNull(sessions.read(VehicleBrand.AIMA))
        assertTrue(vehicleKeys.has(ADDRESS))
        assertEquals(credentials.k0, vehicleKeys.read(ADDRESS)?.k0)
    }

    @Test
    fun cloudFailureIsShownAndDoesNotSaveSessionOrVehicleKey() = runBlocking {
        val client = FakeVehicleCloudClient().apply {
            loginFailure = CloudFailure("测试登录失败")
        }
        val saves = AtomicInteger()
        val controller = controller(client) { _, _ -> saves.incrementAndGet() }
        awaitView(controller) { !it.busy }

        controller.login(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE)
        val failed = awaitView(controller) { !it.busy && it.error == "测试登录失败" }

        assertFalse(failed.loggedIn)
        assertEquals(1, client.loginCalls.get())
        assertEquals(0, client.vehicleCalls.get())
        assertEquals(0, saves.get())
        assertNull(sessions.read(VehicleBrand.AIMA))
        assertNull(vehicleKeys.read(ADDRESS))
    }

    @Test
    fun refreshFailureKeepsLoggedInSessionAndReportsError() = runBlocking {
        val client = FakeVehicleCloudClient()
        val controller = controller(client)
        awaitView(controller) { !it.busy }
        controller.login(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE)
        awaitView(controller) { it.loggedIn && !it.busy }
        client.vehicleFailure = CloudFailure("测试同步失败")

        controller.refresh(VehicleBrand.AIMA)
        val failed = awaitView(controller) { !it.busy && it.error == "测试同步失败" }

        assertTrue(failed.loggedIn)
        assertNotNull(sessions.read(VehicleBrand.AIMA))
        assertEquals(2, client.vehicleCalls.get())
    }

    @Test
    fun captchaFalseDoesNotSendSmsTrueContinuesAndChallengeIsConsumedOnce() = runBlocking {
        val challenge = CloudCaptchaChallenge("captcha/test.html", id = "synthetic-send-challenge")
        val client = FakeVehicleCloudClient().apply { challengeOnSend = challenge }
        val controller = controller(client)
        awaitView(controller) { !it.busy }

        controller.sendCode(VehicleBrand.AIMA, TEST_PHONE)
        val pendingCaptcha = awaitView(controller) { !it.busy && it.captcha?.id == challenge.id }
        assertEquals(1, client.sendCodeCalls.get())
        assertEquals(0, client.smsDeliveryCalls.get())
        assertEquals(0, client.captchaVerifyCalls.get())

        val reply = captchaReply("synthetic-captcha-proof")
        val firstCompletion = mutableListOf<Boolean>()
        client.acceptCaptcha = false
        controller.submitCaptcha(VehicleBrand.AIMA, reply) { firstCompletion += it }
        val rejected = awaitView(controller) { !it.busy && it.error == "验证未通过，请重试" }

        assertEquals(challenge.id, pendingCaptcha.captcha?.id)
        assertEquals(challenge.id, rejected.captcha?.id)
        assertEquals(listOf(false), firstCompletion)
        assertEquals(0, client.smsDeliveryCalls.get())

        val secondCompletion = mutableListOf<Boolean>()
        client.acceptCaptcha = true
        controller.submitCaptcha(VehicleBrand.AIMA, reply) { secondCompletion += it }
        val sent = awaitView(controller) { !it.busy && it.codeSentAt > 0 && it.captcha == null }

        assertTrue(sent.codeSentAt > 0)
        assertEquals(listOf(true), secondCompletion)
        assertEquals(2, client.sendCodeCalls.get())
        assertEquals(1, client.smsDeliveryCalls.get())
        assertEquals(2, client.captchaVerifyCalls.get())

        val replayCompletion = mutableListOf<Boolean>()
        controller.submitCaptcha(VehicleBrand.AIMA, reply) { replayCompletion += it }
        awaitView(controller) { !it.busy && it.error == "验证已过期，请重新获取验证码" }
        assertEquals(listOf(false), replayCompletion)
        assertEquals(2, client.captchaVerifyCalls.get())
        assertEquals(1, client.smsDeliveryCalls.get())
    }

    @Test
    fun loginCaptchaFalseKeepsChallengeAndAcceptedReplyContinuesLogin() = runBlocking {
        val challenge = CloudCaptchaChallenge("captcha/test.html", id = "synthetic-login-challenge")
        val client = FakeVehicleCloudClient().apply { challengeOnLogin = challenge }
        val controller = controller(client)
        awaitView(controller) { !it.busy }

        controller.login(VehicleBrand.AIMA, TEST_PHONE, TEST_CODE)
        val pending = awaitView(controller) { !it.busy && it.captcha?.id == challenge.id }
        assertFalse(pending.loggedIn)
        assertEquals(0, client.vehicleCalls.get())

        val rejectedCompletion = mutableListOf<Boolean>()
        client.acceptCaptcha = false
        controller.submitCaptcha(VehicleBrand.AIMA, captchaReply("synthetic-login-proof")) { rejectedCompletion += it }
        val rejected = awaitView(controller) { !it.busy && it.error == "验证未通过，请重试" }
        assertEquals(challenge.id, rejected.captcha?.id)
        assertEquals(listOf(false), rejectedCompletion)
        assertEquals(0, client.vehicleCalls.get())

        val acceptedCompletion = mutableListOf<Boolean>()
        client.acceptCaptcha = true
        controller.submitCaptcha(VehicleBrand.AIMA, captchaReply("synthetic-login-proof")) { acceptedCompletion += it }
        val loggedIn = awaitView(controller) { it.loggedIn && !it.busy && it.captcha == null }

        assertEquals(listOf(true), acceptedCompletion)
        assertEquals(2, client.loginCalls.get())
        assertEquals(1, client.vehicleCalls.get())
        assertTrue(loggedIn.loggedIn)
        assertNotNull(sessions.read(VehicleBrand.AIMA))
    }

    @Test
    fun cancelledCaptchaCannotContinueSmsRequest() = runBlocking {
        val challenge = CloudCaptchaChallenge("captcha/test.html", id = "synthetic-cancel-challenge")
        val client = FakeVehicleCloudClient().apply { challengeOnSend = challenge }
        val controller = controller(client)
        awaitView(controller) { !it.busy }

        controller.sendCode(VehicleBrand.AIMA, TEST_PHONE)
        awaitView(controller) { !it.busy && it.captcha?.id == challenge.id }
        controller.cancelCaptcha(VehicleBrand.AIMA)
        assertNull(controller.state.value.getValue(VehicleBrand.AIMA).captcha)

        val completion = mutableListOf<Boolean>()
        controller.submitCaptcha(VehicleBrand.AIMA, captchaReply("synthetic-cancel-proof")) { completion += it }
        awaitView(controller) { !it.busy && it.error == "验证已过期，请重新获取验证码" }

        assertEquals(listOf(false), completion)
        assertEquals(0, client.captchaVerifyCalls.get())
        assertEquals(0, client.smsDeliveryCalls.get())
    }

    @Test
    fun expiredCaptchaCannotContinueSmsRequest() = runBlocking {
        val challenge = CloudCaptchaChallenge(
            "captcha/test.html",
            id = "synthetic-expired-challenge",
            createdAt = System.currentTimeMillis() - 300_001,
        )
        val client = FakeVehicleCloudClient().apply { challengeOnSend = challenge }
        val controller = controller(client)
        awaitView(controller) { !it.busy }

        controller.sendCode(VehicleBrand.AIMA, TEST_PHONE)
        awaitView(controller) { !it.busy && it.captcha?.id == challenge.id }

        val completion = mutableListOf<Boolean>()
        controller.submitCaptcha(VehicleBrand.AIMA, captchaReply("synthetic-expired-proof")) { completion += it }
        val expired = awaitView(controller) { !it.busy && it.error == "验证已过期，请重新获取验证码" }

        assertEquals(listOf(false), completion)
        assertNull(expired.captcha)
        assertEquals(0, client.captchaVerifyCalls.get())
        assertEquals(0, client.smsDeliveryCalls.get())
    }

    @Test
    fun captchaPendingStateAndSmsContinuationAreIsolatedByBrand() = runBlocking {
        val aimaChallenge = CloudCaptchaChallenge("captcha/test.html", id = "synthetic-aima-challenge")
        val aima = FakeVehicleCloudClient().apply { challengeOnSend = aimaChallenge }
        val yadea = FakeVehicleCloudClient(brand = VehicleBrand.YADEA)
        val controller = CloudAccountController(
            isolatedContext,
            mapOf(VehicleBrand.AIMA to aima, VehicleBrand.YADEA to yadea),
            saveCredentials = { _, _ -> },
        )
        awaitAllBrandsIdle(controller)

        controller.sendCode(VehicleBrand.AIMA, TEST_PHONE)
        awaitView(controller, VehicleBrand.AIMA) { !it.busy && it.captcha?.id == aimaChallenge.id }
        controller.sendCode(VehicleBrand.YADEA, TEST_PHONE)
        val yadeaSent = awaitView(controller, VehicleBrand.YADEA) { !it.busy && it.codeSentAt > 0 }

        assertNull(yadeaSent.captcha)
        assertEquals(0, aima.smsDeliveryCalls.get())
        assertEquals(1, yadea.smsDeliveryCalls.get())

        val wrongBrandCompletion = mutableListOf<Boolean>()
        controller.submitCaptcha(VehicleBrand.YADEA, captchaReply("synthetic-wrong-brand-proof")) { wrongBrandCompletion += it }
        awaitView(controller, VehicleBrand.YADEA) { !it.busy && it.error == "验证已过期，请重新获取验证码" }
        assertEquals(listOf(false), wrongBrandCompletion)
        assertEquals(aimaChallenge.id, controller.state.value.getValue(VehicleBrand.AIMA).captcha?.id)
        assertEquals(0, yadea.captchaVerifyCalls.get())

        val aimaCompletion = mutableListOf<Boolean>()
        controller.submitCaptcha(VehicleBrand.AIMA, captchaReply("synthetic-aima-proof")) { aimaCompletion += it }
        awaitView(controller, VehicleBrand.AIMA) { !it.busy && it.codeSentAt > 0 && it.captcha == null }
        assertEquals(listOf(true), aimaCompletion)
        assertEquals(1, aima.smsDeliveryCalls.get())
        assertEquals(1, yadea.smsDeliveryCalls.get())
    }

    private fun controller(
        client: FakeVehicleCloudClient,
        save: suspend (String, VehicleCredentials) -> Unit = { _, _ -> },
    ) = CloudAccountController(isolatedContext, mapOf(VehicleBrand.AIMA to client), save)

    private suspend fun awaitView(
        controller: CloudAccountController,
        brand: VehicleBrand = VehicleBrand.AIMA,
        predicate: (CloudAccountView) -> Boolean,
    ): CloudAccountView = withTimeout(5_000) {
        controller.state.first { predicate(it.getValue(brand)) }
            .getValue(brand)
    }

    private suspend fun awaitAllBrandsIdle(controller: CloudAccountController) = withTimeout(5_000) {
        controller.state.first { state -> VehicleBrand.entries.all { !state.getValue(it).busy } }
    }

    private fun captchaReply(value: String) = CloudCaptchaReply(value, "synthetic-test-callback")

    private fun standardCredentials() = VehicleCredentials(
        protocol = VehicleProtocol.STANDARD,
        k0 = "00112233445566778899aabbccddeeff",
        k1 = "ffeeddccbbaa99887766554433221100",
    )

    private class FakeVehicleCloudClient(
        override val brand: VehicleBrand = VehicleBrand.AIMA,
        @Volatile var grants: List<CloudVehicleGrant> = emptyList(),
    ) : VehicleCloudClient {
        val sendCodeCalls = AtomicInteger()
        val registrationCodeCalls = AtomicInteger()
        val loginCalls = AtomicInteger()
        val registerCalls = AtomicInteger()
        val vehicleCalls = AtomicInteger()
        val smsDeliveryCalls = AtomicInteger()
        val captchaVerifyCalls = AtomicInteger()
        @Volatile var challengeOnSend: CloudCaptchaChallenge? = null
        @Volatile var challengeOnLogin: CloudCaptchaChallenge? = null
        @Volatile var challengeOnRegister: CloudCaptchaChallenge? = null
        @Volatile var acceptCaptcha = true
        @Volatile var lastVerifiedChallenge: CloudCaptchaChallenge? = null
        @Volatile var lastVerifiedReply: CloudCaptchaReply? = null
        @Volatile var loginFailure: CloudFailure? = null
        @Volatile var registerFailure: CloudFailure? = null
        @Volatile var vehicleFailure: CloudFailure? = null
        @Volatile var lastLoginPhone: String? = null
        @Volatile var lastLoginCode: String? = null
        @Volatile var lastRegisterPhone: String? = null
        @Volatile var lastRegisterCode: String? = null
        @Volatile var lastRegisterPassword: String? = null
        @Volatile var registrationResult: JSONObject? = JSONObject()

        override fun sendCode(phone: String) {
            sendCodeCalls.incrementAndGet()
            val challenge = challengeOnSend
            if (challenge != null && !captchaAccepted) throw CloudCaptchaRequired(challenge)
            smsDeliveryCalls.incrementAndGet()
            captchaAccepted = false
        }

        private var captchaAccepted = false

        override fun verifyCaptcha(challenge: CloudCaptchaChallenge, reply: CloudCaptchaReply): Boolean {
            captchaVerifyCalls.incrementAndGet()
            lastVerifiedChallenge = challenge
            lastVerifiedReply = reply
            if (acceptCaptcha) captchaAccepted = true
            return acceptCaptcha
        }

        override fun register(phone: String, code: String, password: String): JSONObject? {
            registerCalls.incrementAndGet()
            lastRegisterPhone = phone
            lastRegisterCode = code
            lastRegisterPassword = password
            registerFailure?.let { throw it }
            val challenge = challengeOnRegister
            if (challenge != null && !captchaAccepted) throw CloudCaptchaRequired(challenge)
            captchaAccepted = false
            return registrationResult?.let { JSONObject(it.toString()) }
        }

        override fun login(phone: String, code: String): JSONObject {
            loginCalls.incrementAndGet()
            lastLoginPhone = phone
            lastLoginCode = code
            loginFailure?.let { throw it }
            val challenge = challengeOnLogin
            if (challenge != null && !captchaAccepted) throw CloudCaptchaRequired(challenge)
            captchaAccepted = false
            return JSONObject()
                .put("access_token", "synthetic-controller-access-token")
                .put("refresh_token", "synthetic-controller-refresh-token")
                .put("account_id", "synthetic-account-for-instrumentation")
        }

        override fun vehicles(session: JSONObject): List<CloudVehicleGrant> {
            vehicleCalls.incrementAndGet()
            vehicleFailure?.let { throw it }
            return grants
        }
    }

    private companion object {
        const val CLOUD_PREFERENCES = "cloud_account_controller_android_test_records"
        const val VEHICLE_PREFERENCES = "cloud_account_controller_vehicle_test_records"
        const val ADDRESS = "02:11:22:33:44:71"
        const val TEST_PHONE = "13800138000"
        const val TEST_CODE = "246810"
    }
}
