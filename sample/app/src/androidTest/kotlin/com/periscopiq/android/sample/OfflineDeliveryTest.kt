package com.periscopiq.android.sample

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.periscopiq.android.IngestResponse
import com.periscopiq.android.IngestTransport
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineDeliveryTest {
    @Test
    fun mockDeliveryAndRejection() = runBlocking {
        for (status in listOf(202, 401)) {
            val requests = CopyOnWriteArrayList<JSONObject>()
            val testThread = Thread.currentThread()
            val sdk = offlineClient(object : IngestTransport {
                override suspend fun send(
                    endpoint: String,
                    ingestKey: String,
                    idempotencyKey: String,
                    body: String,
                ): IngestResponse {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        assertTrue(Thread.currentThread() !== testThread)
                        requests.add(JSONObject(body))
                    }
                    return IngestResponse(status)
                }
            })
            try {
                sdk.onProcessForeground()
                steps.forEach { sdk.event(it) }
                sdk.onProcessBackground()
                val body = requests.single()
                assertEquals("android", body.getJSONObject("context").getString("platform"))
                assertEquals("zero_id", body.getString("privacyMode"))
                assertEquals("debug", body.getString("env"))
                assertTrue(body.getBoolean("test"))
                val events = body.getJSONArray("events")
                assertEquals(4, events.length())
                for (index in steps.indices) {
                    val event = events.getJSONObject(index)
                    assertEquals(steps[index], event.getString("name"))
                    assertFalse(event.has("cohortHash") || event.has("sessionSeq"))
                }
                assertEquals("session", events.getJSONObject(3).getString("type"))
                if (status == 202 && InstrumentationRegistry.getArguments().getString("fixture") == "true") {
                    InstrumentationRegistry.getInstrumentation().sendStatus(0, Bundle().apply {
                        putString("stream", "ONBOARDING_FIXTURE $body\n")
                    })
                }
                sdk.optOut()
                sdk.event("ignored")
                sdk.flush()
                assertEquals(1, requests.size)
                sdk.optIn()
                sdk.event(steps.first())
                sdk.flush()
                assertEquals(if (status == 401) 1 else 2, requests.size)
            } finally {
                sdk.close()
            }
        }
    }
}
