package org.openride.app

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class CloudCaptchaBridgeTest {
    @Test
    fun validMessagePassesCallbackAsOpaqueData() {
        val callback = "cb');window.__cloudTestInjected=true;//"
        val receivedReply = AtomicReference<CloudCaptchaReply?>()
        val completion = AtomicReference<Pair<String, Boolean>?>()
        val submissions = AtomicInteger()
        val failures = AtomicInteger()
        val finished = CountDownLatch(1)
        val bridge = CloudCaptchaBridge(
            submit = { reply, done ->
                submissions.incrementAndGet()
                receivedReply.set(reply)
                done(true)
            },
            result = { name, accepted ->
                completion.set(name to accepted)
                finished.countDown()
            },
            failed = { failures.incrementAndGet() },
        )
        val data = JSONObject().put("proof", "synthetic-captcha-proof")
        bridge.postMessage(JSONObject().put("data", data).put("callback", callback).toString())

        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(1, submissions.get())
        assertEquals(0, failures.get())
        assertEquals(data.toString(), receivedReply.get()?.data.toString())
        assertEquals(callback, receivedReply.get()?.callback)
        assertEquals(callback to true, completion.get())
        assertEquals("CloudCaptchaReply()", receivedReply.get().toString())

        val quotedCallback = JSONObject.quote(callback)
        assertTrue(quotedCallback.startsWith('"'))
        assertEquals(callback, JSONTokener(quotedCallback).nextValue())
    }

    @Test
    fun malformedMessagesOnlyReportFailure() {
        val messages = listOf(
            "not-json",
            JSONObject().put("callback", "cb").toString(),
            JSONObject().put("data", "proof").toString(),
            JSONObject().put("data", JSONObject.NULL).put("callback", "cb").toString(),
            JSONObject().put("data", "proof").put("callback", "").toString(),
            JSONObject().put("data", "proof").put("callback", "c".repeat(129)).toString(),
        )
        val submissions = AtomicInteger()
        val failures = AtomicInteger()
        val finished = CountDownLatch(messages.size)
        val bridge = CloudCaptchaBridge(
            submit = { _, _ -> submissions.incrementAndGet() },
            result = { _, _ -> },
            failed = {
                failures.incrementAndGet()
                finished.countDown()
            },
        )

        messages.forEach(bridge::postMessage)

        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(messages.size, failures.get())
        assertEquals(0, submissions.get())
    }
}
