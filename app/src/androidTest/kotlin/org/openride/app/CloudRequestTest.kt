package org.openride.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CloudRequestTest {
    @Test
    fun toStringDoesNotExposeUrlHeadersJsonFormOrQueryValues() {
        val accessToken = "synthetic-access-token-never-real"
        val refreshToken = "synthetic-refresh-token-never-real"
        val cookie = "synthetic-session-cookie-never-real"
        val password = "synthetic-form-secret-never-real"
        val queryValue = "synthetic-query-code-never-real"
        val jsonRequest = CloudRequest(
            url = "https://example.invalid/sync?access_token=$accessToken",
            method = "POST",
            headers = mapOf(
                "Authorization" to "Bearer $accessToken",
                "Cookie" to cookie,
            ),
            json = JSONObject()
                .put("access_token", accessToken)
                .put("refresh_token", refreshToken),
            query = mapOf("code" to queryValue),
        )
        val formRequest = CloudRequest(
            url = "https://example.invalid/login?password=$password",
            method = "POST",
            headers = mapOf("Cookie" to cookie),
            form = mapOf("password" to password, "access_token" to accessToken),
            query = mapOf("verification_code" to queryValue),
        )

        val rendered = listOf(jsonRequest.toString(), formRequest.toString())

        assertEquals("CloudRequest(method=POST)", rendered[0])
        assertEquals("CloudRequest(method=POST)", rendered[1])
        listOf(accessToken, refreshToken, cookie, password, queryValue).forEach { secret ->
            assertFalse(rendered.any { it.contains(secret) })
        }
        listOf("Authorization", "Cookie", "access_token", "refresh_token", "password", "verification_code").forEach { field ->
            assertFalse(rendered.any { it.contains(field, ignoreCase = true) })
        }
    }
}
