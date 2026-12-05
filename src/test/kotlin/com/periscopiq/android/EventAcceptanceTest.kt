package com.periscopiq.android

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private class AcceptanceTransport(
    private val response: IngestResponse = IngestResponse(202),
) : IngestTransport {
    val bodies = CopyOnWriteArrayList<String>()

    override suspend fun send(
        endpoint: String,
        ingestKey: String,
        idempotencyKey: String,
        body: String,
    ): IngestResponse {
        bodies.add(body)
        return response
    }
}

class EventAcceptanceTest {
    private fun config(debugBuild: Boolean = false) = AndroidSdkConfig(
        appId = "app_test000000000000000000000000",
        ingestKey = "pq_ing_production_123456789012345678901234",
        appVersion = "1.2.3",
        endpoint = "https://ingest.example.test/v1/ingest",
        batchSize = 25,
        flushIntervalSeconds = 600,
        locale = "en-US",
        osMajor = 14,
        deviceClass = DeviceClass.PHONE,
        debugBuild = debugBuild,
    )

    @Test
    fun `valid event is accepted and legacy event still records`() = runBlocking {
        val transport = AcceptanceTransport()
        val sdk = PeriscopIQ(config(), transport)
        try {
            assertTrue(sdk.tryEvent("accepted_event", ts = 120, params = mapOf("kind" to "first")))
            sdk.event("legacy_event")
            assertTrue(transport.bodies.isEmpty())
            sdk.flush()

            val body = transport.bodies.single()
            assertTrue(body.contains("\"name\":\"accepted_event\""))
            assertTrue(body.contains("\"params\":{\"kind\":\"first\"}"))
            assertTrue(body.contains("\"name\":\"legacy_event\""))
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `opted out and closed SDKs reject events`() = runBlocking {
        val transport = AcceptanceTransport()
        val sdk = PeriscopIQ(config(), transport)
        try {
            sdk.optOut()
            assertFalse(sdk.tryEvent("while_opted_out"))
            sdk.optIn()
            assertTrue(sdk.tryEvent("after_opt_in"))
            sdk.flush()

            val body = transport.bodies.single()
            assertTrue(body.contains("\"name\":\"after_opt_in\""))
            assertFalse(body.contains("while_opted_out"))

            sdk.close()
            assertFalse(sdk.tryEvent("after_close"))
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `HTTP 401 stops later event acceptance even after opting in`() = runBlocking {
        val transport = AcceptanceTransport(IngestResponse(401))
        val sdk = PeriscopIQ(config(), transport)
        try {
            assertTrue(sdk.tryEvent("before_rejection"))
            sdk.flush()
            assertFalse(sdk.tryEvent("after_rejection"))
            sdk.optOut()
            sdk.optIn()
            assertFalse(sdk.tryEvent("after_reenable"))
            sdk.flush()

            assertEquals(1, transport.bodies.size)
            assertTrue(transport.bodies.single().contains("\"name\":\"before_rejection\""))
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `invalid events are rejected without entering the queue`() = runBlocking {
        val transport = AcceptanceTransport()
        val sdk = PeriscopIQ(config(), transport)
        try {
            assertFalse(sdk.tryEvent("Invalid name"))
            assertFalse(sdk.tryEvent("app.reserved"))
            assertFalse(sdk.tryEvent("invalid_timestamp", ts = 61))
            assertFalse(sdk.tryEvent("invalid_params", params = mapOf("bad key" to "value")))
            assertFalse(sdk.tryEvent("invalid_value", params = mapOf("number" to Double.NaN)))
            assertTrue(sdk.tryEvent("valid_event"))
            sdk.flush()

            val body = transport.bodies.single()
            assertEquals(1, Regex(""""type":"event"""").findAll(body).count())
            assertTrue(body.contains("\"name\":\"valid_event\""))
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `acceptance does not imply delivery in capture only mode`() = runBlocking {
        val transport = AcceptanceTransport()
        val sdk = PeriscopIQ(config(debugBuild = true), transport)
        try {
            assertTrue(sdk.tryEvent("captured_event"))
            sdk.flush()
            assertTrue(transport.bodies.isEmpty())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `consent change during validation reports rejection`() = runBlocking {
        val copyStarted = CountDownLatch(1)
        val releaseCopy = CountDownLatch(1)
        val copyTimedOut = AtomicBoolean()
        val params = object : AbstractMap<String, Any>() {
            override val entries: Set<Map.Entry<String, Any>>
                get() {
                    copyStarted.countDown()
                    if (!releaseCopy.await(5, TimeUnit.SECONDS)) {
                        copyTimedOut.set(true)
                        error("parameter copy was not released")
                    }
                    return mapOf<String, Any>("kind" to "before").entries
                }
        }
        val transport = AcceptanceTransport()
        val sdk = PeriscopIQ(config(), transport)
        val stale = async(Dispatchers.IO) { sdk.tryEvent("before_validation", params = params) }
        try {
            assertTrue(withContext(Dispatchers.IO) { copyStarted.await(5, TimeUnit.SECONDS) })
            sdk.optOut()
            sdk.optIn()
            releaseCopy.countDown()
            assertFalse(withTimeout(5_000) { stale.await() })
            assertFalse(copyTimedOut.get(), "parameter copy timed out")
            assertTrue(sdk.tryEvent("after_opt_in"))
            sdk.flush()

            val body = transport.bodies.single()
            assertTrue(body.contains("\"name\":\"after_opt_in\""))
            assertFalse(body.contains("before_validation"))
        } finally {
            releaseCopy.countDown()
            sdk.close()
        }
    }
}
