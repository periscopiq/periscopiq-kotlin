package com.periscopiq.android

import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private class ConsentTestTransport(
    private val response: suspend (Int) -> IngestResponse = { IngestResponse(202) },
) : IngestTransport {
    data class Request(val idempotencyKey: String, val body: String)

    val requests = CopyOnWriteArrayList<Request>()
    private val requestCount = AtomicInteger()

    override suspend fun send(
        endpoint: String,
        ingestKey: String,
        idempotencyKey: String,
        body: String,
    ): IngestResponse {
        val number = requestCount.incrementAndGet()
        requests.add(Request(idempotencyKey, body))
        return response(number)
    }
}

private class SessionTestClock {
    var nanos = 0L

    fun advance(seconds: Long) {
        nanos += seconds * 1_000_000_000L
    }
}

class ConsentLifecycleTest {
    private fun config(batchSize: Int = 25) = AndroidSdkConfig(
        appId = "app_test000000000000000000000000",
        ingestKey = "pq_ing_production_123456789012345678901234",
        appVersion = "1.2.3",
        endpoint = "https://ingest.example.test/v1/ingest",
        batchSize = batchSize,
        flushIntervalSeconds = 600,
        locale = "en-US",
        osMajor = 14,
        deviceClass = DeviceClass.PHONE,
        debugBuild = false,
    )

    private fun sdkWithClock(transport: IngestTransport, clock: SessionTestClock): PeriscopIQ =
        PeriscopIQ(config(), transport).also { sdk ->
            val field = PeriscopIQ::class.java.getDeclaredField("sessionClockNanos")
            field.isAccessible = true
            val now: () -> Long = { clock.nanos }
            field.set(sdk, now)
        }

    @Test
    fun `opt out invalidates retrying and queued batches after opt in`() = runBlocking {
        for (firstResult in listOf(IngestResponse(429, "30"), IngestResponse(503), IOException("timeout"))) {
            val retryStarted = CompletableDeferred<Unit>()
            val releaseRetry = CompletableDeferred<Unit>()
            val transport = ConsentTestTransport { number ->
                if (number == 1) {
                    if (firstResult is IOException) throw firstResult
                    firstResult as IngestResponse
                } else {
                    IngestResponse(202)
                }
            }
            val sdk = PeriscopIQ(
                config(),
                transport,
                wait = {
                    retryStarted.complete(Unit)
                    withContext(NonCancellable) { releaseRetry.await() }
                },
            )
            sdk.event("before_in_flight")
            val originalFlush = async(Dispatchers.Default) { sdk.flush() }
            try {
                withTimeout(5_000) { retryStarted.await() }
                sdk.event("before_queued")
                sdk.optOut()
                sdk.event("during_opt_out")
                sdk.optIn()
                sdk.event("after_opt_in")
                releaseRetry.complete(Unit)
                withTimeout(5_000) { originalFlush.await() }
                sdk.flush()

                assertEquals(2, transport.requests.size, "first result: $firstResult")
                assertTrue(transport.requests[0].body.contains("\"name\":\"before_in_flight\""))
                assertTrue(transport.requests[1].body.contains("\"name\":\"after_opt_in\""))
                assertFalse(transport.requests[1].body.contains("before_"))
                assertFalse(transport.requests[1].body.contains("during_opt_out"))
                assertTrue(transport.requests[0].idempotencyKey != transport.requests[1].idempotencyKey)
            } finally {
                releaseRetry.complete(Unit)
                sdk.close()
            }
        }
    }

    @Test
    fun `opt out cancels retry delay so new events do not wait for it`() = runBlocking {
        val retryStarted = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Unit>()
        val transport = ConsentTestTransport { number ->
            if (number == 1) IngestResponse(429, "30") else IngestResponse(202)
        }
        val sdk = PeriscopIQ(
            config(),
            transport,
            wait = {
                retryStarted.complete(Unit)
                releaseRetry.await()
            },
        )
        sdk.event("before_in_flight")
        val originalFlush = async(Dispatchers.Default) { sdk.flush() }
        try {
            withTimeout(5_000) { retryStarted.await() }
            sdk.optOut()
            sdk.optIn()
            sdk.event("after_opt_in")
            withTimeout(5_000) { sdk.flush() }
            withTimeout(5_000) { originalFlush.await() }

            assertEquals(2, transport.requests.size)
            assertTrue(transport.requests[1].body.contains("\"name\":\"after_opt_in\""))
            assertFalse(transport.requests[1].body.contains("before_in_flight"))
        } finally {
            releaseRetry.complete(Unit)
            sdk.close()
        }
    }

    @Test
    fun `late in flight responses cannot retry or mutate a new consent generation`() = runBlocking {
        for (status in listOf(401, 413, 429, 503)) {
            val requestStarted = CompletableDeferred<Unit>()
            val releaseResponse = CompletableDeferred<Unit>()
            val transport = ConsentTestTransport { number ->
                if (number == 1) {
                    requestStarted.complete(Unit)
                    withContext(NonCancellable) { releaseResponse.await() }
                    IngestResponse(status, "0")
                } else {
                    IngestResponse(202)
                }
            }
            val sdk = PeriscopIQ(config(batchSize = 2), transport, wait = {})
            sdk.event("before_in_flight")
            val originalFlush = async(Dispatchers.Default) { sdk.flush() }
            try {
                withTimeout(5_000) { requestStarted.await() }
                sdk.optOut()
                sdk.optIn()
                sdk.event("after_opt_in_a")
                sdk.event("after_opt_in_b")
                releaseResponse.complete(Unit)
                withTimeout(5_000) { originalFlush.await() }
                sdk.flush()

                assertEquals(2, transport.requests.size, "late HTTP $status")
                val newBody = transport.requests[1].body
                assertTrue(newBody.contains("\"name\":\"after_opt_in_a\""), "late HTTP $status")
                assertTrue(newBody.contains("\"name\":\"after_opt_in_b\""), "late HTTP $status")
                assertFalse(newBody.contains("before_in_flight"), "late HTTP $status")
            } finally {
                releaseResponse.complete(Unit)
                sdk.close()
            }
        }
    }

    @Test
    fun `opt out does not wait for blocking in flight IO or allow its retry`() = runBlocking {
        val requestStarted = CompletableDeferred<Unit>()
        val releaseRequest = CountDownLatch(1)
        val requestTimedOut = AtomicBoolean()
        val transport = ConsentTestTransport { number ->
            if (number == 1) {
                withContext(Dispatchers.IO) {
                    requestStarted.complete(Unit)
                    if (!releaseRequest.await(5, TimeUnit.SECONDS)) {
                        requestTimedOut.set(true)
                        error("blocking request was not released")
                    }
                    IngestResponse(503)
                }
            } else {
                IngestResponse(202)
            }
        }
        val sdk = PeriscopIQ(config(), transport, wait = {})
        sdk.event("before_in_flight")
        val originalFlush = async(Dispatchers.Default) { sdk.flush() }
        try {
            withTimeout(5_000) { requestStarted.await() }
            withTimeout(2_000) { withContext(Dispatchers.Default) { sdk.optOut() } }
            sdk.optIn()
            sdk.event("after_opt_in")
            releaseRequest.countDown()
            withTimeout(5_000) { originalFlush.await() }
            sdk.flush()

            assertFalse(requestTimedOut.get(), "blocking request timed out")
            assertEquals(2, transport.requests.size)
            assertTrue(transport.requests[1].body.contains("\"name\":\"after_opt_in\""))
            assertFalse(transport.requests[1].body.contains("before_in_flight"))
        } finally {
            releaseRequest.countDown()
            sdk.close()
        }
    }

    @Test
    fun `recording begun under old consent cannot enqueue after a later opt in`() = runBlocking {
        for (kind in listOf("event", "value")) {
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
                        return mapOf<String, Any>("kind" to "original").entries
                    }
            }
            val transport = ConsentTestTransport()
            val sdk = PeriscopIQ(config(), transport)
            val oldRecord = async(Dispatchers.IO) {
                if (kind == "event") {
                    sdk.event("before_validation", params = params)
                } else {
                    sdk.value("before_validation", 1.0, params = params)
                }
            }
            try {
                assertTrue(withContext(Dispatchers.IO) { copyStarted.await(5, TimeUnit.SECONDS) })
                sdk.optOut()
                sdk.optIn()
                releaseCopy.countDown()
                withTimeout(5_000) { oldRecord.await() }
                sdk.event("after_opt_in")
                sdk.flush()

                assertFalse(copyTimedOut.get(), "parameter copy timed out")
                val body = transport.requests.single().body
                assertTrue(body.contains("\"name\":\"after_opt_in\""), kind)
                assertFalse(body.contains("before_validation"), kind)
            } finally {
                releaseCopy.countDown()
                sdk.close()
            }
        }
    }

    @Test
    fun `current generation HTTP rejections retain their existing effects`() = runBlocking {
        val unauthorized = ConsentTestTransport { IngestResponse(401) }
        val rejectedSdk = PeriscopIQ(config(), unauthorized)
        try {
            rejectedSdk.event("rejected")
            rejectedSdk.flush()
            rejectedSdk.optOut()
            rejectedSdk.optIn()
            rejectedSdk.event("after_rejection")
            rejectedSdk.flush()
            assertEquals(1, unauthorized.requests.size)
        } finally {
            rejectedSdk.close()
        }

        val tooLarge = ConsentTestTransport { number ->
            if (number == 1) IngestResponse(413) else IngestResponse(202)
        }
        val resizedSdk = PeriscopIQ(config(batchSize = 4), tooLarge)
        try {
            resizedSdk.event("oversized")
            resizedSdk.flush()
            repeat(3) { resizedSdk.event("accepted_$it") }
            resizedSdk.flush()
            assertEquals(
                listOf(1, 2, 1),
                tooLarge.requests.map { Regex(""""type":"event"""").findAll(it.body).count() },
            )
        } finally {
            resizedSdk.close()
        }
    }

    @Test
    fun `cancelling the caller still cancels an active transport`() = runBlocking {
        val requestStarted = CompletableDeferred<Unit>()
        val requestCancelled = CompletableDeferred<Unit>()
        val transport = ConsentTestTransport {
            requestStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                requestCancelled.complete(Unit)
            }
        }
        val sdk = PeriscopIQ(config(), transport)
        sdk.event("cancelled_by_caller")
        val flush = async(Dispatchers.Default) { sdk.flush() }
        try {
            withTimeout(5_000) { requestStarted.await() }
            withTimeout(5_000) { flush.cancelAndJoin() }
            withTimeout(5_000) { requestCancelled.await() }
            assertTrue(flush.isCancelled)
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `opting back in while foreground starts a fresh session`() = runBlocking {
        val clock = SessionTestClock()
        val transport = ConsentTestTransport()
        val sdk = sdkWithClock(transport, clock)
        try {
            sdk.onProcessForeground()
            sdk.view("before_view")
            sdk.feature("before_feature")
            clock.advance(15)
            sdk.optOut()
            clock.advance(120)
            sdk.optIn()
            sdk.view("after_view")
            sdk.feature("after_feature")
            clock.advance(5)
            sdk.onProcessBackground()

            val body = transport.requests.single().body
            assertTrue(body.contains("\"type\":\"session\""))
            assertTrue(body.contains("\"durationBucket\":\"lt10s\""))
            assertTrue(body.contains("\"viewsBucket\":\"1\""))
            assertTrue(body.contains("\"features\":[\"after_feature\"]"))
            assertFalse(body.contains("before_"))
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `foreground while opted out does not count towards the next session`() = runBlocking {
        val clock = SessionTestClock()
        val transport = ConsentTestTransport()
        val sdk = sdkWithClock(transport, clock)
        try {
            sdk.optOut()
            sdk.onProcessForeground()
            clock.advance(120)
            sdk.optIn()
            clock.advance(5)
            sdk.onProcessBackground()

            val body = transport.requests.single().body
            assertTrue(body.contains("\"type\":\"session\""))
            assertTrue(body.contains("\"durationBucket\":\"lt10s\""))
            assertFalse(body.contains("\"durationBucket\":\"1-3m\""))
        } finally {
            sdk.close()
        }
    }

    @Test
    fun `background opt in and repeated opt in do not start or reset sessions`() = runBlocking {
        val clock = SessionTestClock()
        val transport = ConsentTestTransport()
        val sdk = sdkWithClock(transport, clock)
        try {
            sdk.onProcessForeground()
            sdk.optOut()
            sdk.onProcessBackground()
            sdk.optIn()
            clock.advance(30)
            sdk.onProcessBackground()
            assertTrue(transport.requests.isEmpty())

            sdk.onProcessForeground()
            clock.advance(8)
            sdk.optIn()
            clock.advance(4)
            sdk.onProcessBackground()

            val body = transport.requests.single().body
            assertTrue(body.contains("\"durationBucket\":\"10-30s\""))
            assertEquals(1, Regex(""""type":"session"""").findAll(body).count())
        } finally {
            sdk.close()
        }
    }
}
