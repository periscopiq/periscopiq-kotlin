package com.periscopiq.android

import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private class ScriptedTransport(
    private val responses: MutableList<Any> = mutableListOf(),
) : IngestTransport {
    data class Request(val endpoint: String, val key: String, val body: String)

    val requests = CopyOnWriteArrayList<Request>()

    override suspend fun send(
        endpoint: String,
        ingestKey: String,
        idempotencyKey: String,
        body: String,
    ): IngestResponse {
        requests.add(Request(endpoint, idempotencyKey, body))
        val result = if (responses.isEmpty()) IngestResponse(202) else responses.removeAt(0)
        if (result is Exception) throw result
        return result as IngestResponse
    }
}

class ConformanceTest {
    private val appId = "app_test000000000000000000000000"
    private val fixture by lazy {
        File(System.getProperty("conformance.scenarios")!!).readText()
    }

    private fun scenario(id: String): String {
        val start = fixture.indexOf(""""id": "$id"""")
        require(start >= 0) { "Missing conformance scenario: $id" }
        val end = fixture.indexOf("\n    },", start)
        return fixture.substring(start, if (end < 0) fixture.length else end)
    }

    private fun scenarioInt(id: String, key: String): Int =
        Regex(""""$key"\s*:\s*(\d+)""")
            .find(scenario(id))
            ?.groupValues
            ?.get(1)
            ?.toInt()
            ?: error("Missing $key in $id scenario")

    private fun config(
        batchSize: Int = 25,
        privacyMode: PrivacyMode = PrivacyMode.ZERO_ID,
        debug: Boolean = false,
        debugBuild: Boolean = false,
        instrumentationTest: Boolean = false,
    ) = AndroidSdkConfig(
        appId = appId,
        ingestKey = "pq_ing_production_123456789012345678901234",
        appVersion = "1.2.3",
        endpoint = "https://ingest.example.test/v1/ingest",
        batchSize = batchSize,
        privacyMode = privacyMode,
        locale = "en-US",
        osMajor = 14,
        deviceClass = DeviceClass.PHONE,
        debug = debug,
        debugBuild = debugBuild,
        instrumentationTest = instrumentationTest,
        testMode = false,
    )

    @Test
    fun `uses shared conformance scenarios`() {
        val ids = Regex(""""id"\s*:\s*"([^"]+)"""")
            .findAll(fixture)
            .map { it.groupValues[1] }
            .toList()
        assertEquals(
            listOf(
                "batching",
                "retry-429",
                "retry-5xx",
                "retry-timeout",
                "retry-limit",
                "opt-out",
                "privacy-mode",
                "payload-validity",
            ),
            ids,
        )
    }

    @Test
    fun `device locales reduce to language and optional alpha region`() {
        assertEquals("en-US", normalizeDeviceLocale(Locale.forLanguageTag("en-US-u-mu-celsius")))
        assertEquals("es", normalizeDeviceLocale(Locale.forLanguageTag("es-419")))
        assertEquals("und", normalizeDeviceLocale(Locale.ROOT))
    }

    @Test
    fun `background flush reports unexpected transport failures without escaping`() = runBlocking {
        val reported = CompletableDeferred<String>()
        val transport = object : IngestTransport {
            override suspend fun send(
                endpoint: String,
                ingestKey: String,
                idempotencyKey: String,
                body: String,
            ): IngestResponse = throw SecurityException("transport unavailable")
        }
        val sdk = PeriscopIQ(
            config(batchSize = 1).copy(
                diagnostic = { message -> reported.complete(message) },
            ),
            transport,
        )
        try {
            sdk.event("background_failure")
            assertEquals(
                "background flush failed",
                withTimeout(1_000) { reported.await() },
            )
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `batches events and sends authenticated batch v1 requests`() = runBlocking {
        val scenario = scenario("batching")
        val inputEvents = scenarioInt("batching", "events")
        val batchSize = scenarioInt("batching", "batchSize")
        val expectedBatches = Regex(""""expectedBatchSizes"\s*:\s*\[([^\]]+)""")
            .find(scenario)
            ?.groupValues
            ?.get(1)
            ?.split(",")
            ?.map(String::trim)
            ?.map(String::toInt)
            ?: error("Missing expected batch sizes")
        val transport = ScriptedTransport()
        val sdk = PeriscopIQ(config(batchSize = batchSize), transport)
        try {
            repeat(inputEvents) { sdk.event("event_$it") }
            sdk.flush()

            assertEquals(expectedBatches, transport.requests.map { eventCount(it.body) })
            assertTrue(
                transport.requests.all {
                    it.endpoint == "https://ingest.example.test/v1/ingest" &&
                        it.key.matches(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")) &&
                        it.body.contains("\"v\":1") &&
                        it.body.contains("\"privacyMode\":\"zero_id\"") &&
                        it.body.contains("\"platform\":\"android\"")
                },
            )
            assertFalse(transport.requests.any { it.body.contains("cohortHash") })
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `retries rate limit after Retry After with same batch and identity`() = runBlocking {
        val retryAfterMs = scenarioInt("retry-429", "expectedRetryAfterMs")
        val transport = ScriptedTransport(
            mutableListOf<Any>(
                IngestResponse(429, (retryAfterMs / 1_000).toString()),
                IngestResponse(202),
            ),
        )
        val waits = mutableListOf<Long>()
        val sdk = PeriscopIQ(config(), transport, wait = { waits.add(it) })
        try {
            sdk.event("rate_limited")
            sdk.flush()

            assertEquals(2, transport.requests.size)
            assertEquals(listOf(retryAfterMs.toLong()), waits)
            assertEquals(transport.requests[0].body, transport.requests[1].body)
            assertEquals(transport.requests[0].key, transport.requests[1].key)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `retries server errors and transport timeouts but stops after five attempts`() = runBlocking {
        val expectedRetryAttempts = scenarioInt("retry-5xx", "expectedAttempts")
        val serverErrors = ScriptedTransport(
            mutableListOf<Any>(IngestResponse(503), IngestResponse(202)),
        )
        val sdk = PeriscopIQ(config(), serverErrors, wait = {})
        try {
            sdk.event("retry_server")
            sdk.flush()
            assertEquals(expectedRetryAttempts, serverErrors.requests.size)
            assertEquals(serverErrors.requests[0].body, serverErrors.requests[1].body)
            assertEquals(serverErrors.requests[0].key, serverErrors.requests[1].key)
        } finally {
            sdk.close()
        }

        val timeout = ScriptedTransport(
            mutableListOf<Any>(IOException("timeout"), IngestResponse(202)),
        )
        val timeoutSdk = PeriscopIQ(config(), timeout, wait = {})
        try {
            timeoutSdk.event("retry_timeout")
            timeoutSdk.flush()
            assertEquals(scenarioInt("retry-timeout", "expectedAttempts"), timeout.requests.size)
            assertEquals(timeout.requests[0].body, timeout.requests[1].body)
            assertEquals(timeout.requests[0].key, timeout.requests[1].key)
        } finally {
            timeoutSdk.close()
        }

        val maxAttempts = scenarioInt("retry-limit", "expectedAttempts")
        val exhausted = ScriptedTransport(MutableList<Any>(maxAttempts) { IngestResponse(503) })
        val exhaustedSdk = PeriscopIQ(config(), exhausted, wait = {})
        try {
            exhaustedSdk.event("retry_limit")
            exhaustedSdk.flush()
            assertEquals(maxAttempts, exhausted.requests.size)
            assertEquals(1, exhausted.requests.map { it.key }.distinct().size)
        } finally {
            exhaustedSdk.close()
        }
    }

    @Test
    fun `opt out drops buffered events and prevents sends`() = runBlocking {
        val transport = ScriptedTransport()
        val sdk = PeriscopIQ(config(), transport)
        try {
            sdk.event("before_opt_out")
            sdk.optOut()
            sdk.flush()
            sdk.event("after_opt_out")
            sdk.flush()
            assertTrue(transport.requests.isEmpty())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `debug and instrumentation configurations suppress transport`() = runBlocking {
        for (
            suppressed in listOf(
                config(debug = true),
                config(debugBuild = true),
                config(instrumentationTest = true),
            )
        ) {
            val transport = ScriptedTransport()
            val sdk = PeriscopIQ(suppressed, transport)
            try {
                sdk.event("captured_only")
                sdk.flush()
                assertTrue(transport.requests.isEmpty())
            } finally {
                sdk.close()
            }
        }
    }

    @Test
    fun `process background closes a volatile session and flushes it`() = runBlocking {
        val transport = ScriptedTransport()
        val sdk = PeriscopIQ(config(), transport, wait = {})
        try {
            sdk.onProcessForeground()
            sdk.view("page.home")
            sdk.feature("checkout")
            sdk.onProcessBackground()

            val payload = transport.requests.single().body
            assertTrue(payload.contains("\"type\":\"session\""))
            assertTrue(payload.contains("\"viewsBucket\":\"1\""))
            assertTrue(payload.contains("\"features\":[\"checkout\"]"))
            assertFalse(payload.contains("sessionId"))
            assertFalse(payload.contains("cohortHash"))
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `info events are deduplicated in the active in-memory session`() = runBlocking {
        val transport = ScriptedTransport()
        val sdk = PeriscopIQ(config(), transport, wait = {})
        try {
            sdk.onProcessForeground()
            sdk.info("settings.theme", "dark")
            sdk.info("settings.theme", "light")
            sdk.onProcessBackground()
            sdk.flush()

            val body = transport.requests.single().body
            assertEquals(1, Regex(""""type":"info"""").findAll(body).count())
            assertEquals(1, Regex(""""type":"session"""").findAll(body).count())
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `cohort mode hashes only the app supplied identifier`() = runBlocking {
        val transport = ScriptedTransport()
        val sdk = PeriscopIQ(config(privacyMode = PrivacyMode.COHORT), transport)
        try {
            sdk.setUserIdentifier("000102030405060708090a0b0c0d0e0f")
            sdk.event("cohort_event")
            sdk.flush()
            assertTrue(
                transport.requests.single().body.contains(
                    "\"cohortHash\":\"d65df89f702eec58ca3c7bf2001c9ffc7cd80553ae01d42a799ba26756142d96\"",
                ),
            )
            assertFalse(transport.requests.single().body.contains("000102030405060708090a0b0c0d0e0f"))
        } finally {
            sdk.close()
        }
    }

    private fun eventCount(body: String): Int =
        Regex(""""type":"(?:view|feature|event|value|info|session)"""")
            .findAll(body)
            .count()
}
