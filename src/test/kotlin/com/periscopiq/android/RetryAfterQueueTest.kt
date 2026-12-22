package com.periscopiq.android

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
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

class RetryAfterQueueTest {
    private data class Request(val key: String, val body: String, val at: Long)

    private class Fixture(
        private val reply: suspend (Int) -> IngestResponse,
        private val onDelay: suspend (Long) -> Unit = {},
        val origin: Long = 0L,
        privacyMode: PrivacyMode = PrivacyMode.ZERO_ID,
    ) : IngestTransport, AutoCloseable {
        val history = CopyOnWriteArrayList<Request>()
        val delays = mutableListOf<Long>()
        var ms = 0L
        var utc = Instant.parse("2098-12-30T00:00:00Z").toEpochMilli()
        val sdk = PeriscopIQ(
            AndroidSdkConfig(
                "app_fixture01", "fixture", "1.0.0", endpoint = "https://example.invalid/v1/ingest",
                privacyMode = privacyMode, batchSize = 3, flushIntervalSeconds = 600, osMajor = 15,
                locale = "en-US", deviceClass = DeviceClass.PHONE, debugBuild = false,
            ), this,
            wait = { delays += it; onDelay(it); ms += it },
            jitter = { 7L },
        )

        init {
            // Same clock-injection technique as ConsentLifecycleTest.
            PeriscopIQ::class.java.getDeclaredField("retryClockNanos").apply {
                isAccessible = true
                set(sdk, { origin + ms * 1_000_000L })
            }
            PeriscopIQ::class.java.getDeclaredField("retryWallMs").apply {
                isAccessible = true
                set(sdk, { utc })
            }
        }

        fun assertCleared() {
            for (field in listOf("rateLimit", "events")) {
                val value = PeriscopIQ::class.java.getDeclaredField(field).apply {
                    isAccessible = true
                }.get(sdk)
                if (field == "rateLimit") assertNull(value) else assertTrue((value as List<*>).isEmpty())
            }
        }

        override suspend fun send(
            endpoint: String, ingestKey: String, idempotencyKey: String, body: String,
        ): IngestResponse {
            history.add(Request(idempotencyKey, body, ms))
            return reply(history.size)
        }

        override fun close() = sdk.close()
    }

    private suspend fun verifyRetriedWindow(header: String, duration: Long, attempt: Int, origin: Long = 0L) {
        Fixture(
            reply = { n ->
                when {
                    n < attempt -> IngestResponse(500)
                    n == attempt -> IngestResponse(429, header)
                    else -> IngestResponse(202)
                }
            },
            origin = origin,
        ).use { f ->
            val start = 7L * (attempt - 1)
            assertTrue(f.sdk.tryEvent("first"))
            f.sdk.flush()
            assertEquals(attempt, f.history.size)
            assertEquals(start, f.ms)
            assertTrue(f.sdk.tryEvent("second"))
            f.utc += 5 * 86_400_000L
            f.sdk.flush()
            f.ms = start + duration - 1
            f.sdk.flush()
            assertEquals(attempt, f.history.size, "No request before deadline")
            f.ms++
            f.sdk.flush()
            f.sdk.flush()
            assertEquals(attempt + 2, f.history.size)
            val first = f.history.first()
            assertTrue(first.body.contains("\"name\":\"first\""))
            assertTrue(f.history.take(attempt + 1).all { it.key == first.key && it.body == first.body })
            assertTrue(f.history.takeLast(2).all { it.at == start + duration })
            val second = f.history.last()
            assertNotEquals(first.key, second.key)
            assertTrue(second.body.contains("\"name\":\"second\""))
            assertFalse(second.body.contains("\"name\":\"first\""))
            f.assertCleared()
        }
    }

    private suspend fun verifyFinalAttemptWindow(header: String, duration: Long, origin: Long = 0L) {
        Fixture(
            reply = { n ->
                when {
                    n < 5 -> IngestResponse(500)
                    n == 5 -> IngestResponse(429, header)
                    else -> IngestResponse(202)
                }
            },
            origin = origin,
        ).use { f ->
            val start = 7L * 4
            assertTrue(f.sdk.tryEvent("first"))
            f.sdk.flush()
            assertEquals(5, f.history.size)
            assertEquals(start, f.ms)
            assertTrue(f.sdk.tryEvent("second"))
            f.utc += 5 * 86_400_000L
            f.sdk.flush()
            f.ms = start + duration - 1
            f.sdk.flush()
            assertEquals(5, f.history.size, "No request before deadline")
            f.ms++
            f.sdk.flush()
            assertEquals(6, f.history.size)
            val first = f.history.first()
            assertTrue(first.body.contains("\"name\":\"first\""))
            assertTrue(f.history.take(5).all { it.key == first.key && it.body == first.body })
            val second = f.history.last()
            assertEquals(start + duration, second.at)
            assertNotEquals(first.key, second.key)
            assertTrue(second.body.contains("\"name\":\"second\""))
            assertFalse(second.body.contains("\"name\":\"first\""))
            f.assertCleared()
        }
    }

    @Test
    fun `delta seconds and HTTP dates preserve parked batches before the attempt cap`() = runBlocking {
        for (attempt in listOf(1, 4)) {
            verifyRetriedWindow(" 3600 ", 3_600_000L, attempt)
            verifyRetriedWindow("Tue, 30 Dec 2098 01:00:00 GMT", 3_600_000L, attempt)
            verifyRetriedWindow("172800", 86_400_000L, attempt)
            verifyRetriedWindow("Thu, 01 Jan 2099 00:00:00 GMT", 86_400_000L, attempt)
        }
    }

    @Test
    fun `final attempt 429 drops the exhausted batch but still blocks later batches until deadline`() = runBlocking {
        verifyFinalAttemptWindow(" 3600 ", 3_600_000L)
        verifyFinalAttemptWindow("Tue, 30 Dec 2098 01:00:00 GMT", 3_600_000L)
        verifyFinalAttemptWindow("172800", 86_400_000L)
        verifyFinalAttemptWindow("Thu, 01 Jan 2099 00:00:00 GMT", 86_400_000L)
        verifyFinalAttemptWindow("2", 2_000L)
    }

    @Test
    fun `repeated long rate limits cap total attempts at five then advance after final window`() = runBlocking {
        Fixture(
            reply = { n -> if (n <= 5) IngestResponse(429, "3600") else IngestResponse(202) },
        ).use { f ->
            assertTrue(f.sdk.tryEvent("first"))
            f.sdk.flush()
            assertTrue(f.sdk.tryEvent("second"))
            for (step in 1..4) {
                f.ms = step * 3_600_000L
                f.sdk.flush()
            }
            assertEquals(5, f.history.size)
            assertEquals(1, f.history.map { it.key }.distinct().size)
            assertTrue(f.history.all { it.body.contains("\"name\":\"first\"") })
            f.ms = 5 * 3_600_000L - 1
            f.sdk.flush()
            assertEquals(5, f.history.size, "No request before final window expires")
            f.ms++
            f.sdk.flush()
            assertEquals(6, f.history.size)
            val second = f.history.last()
            assertEquals(5 * 3_600_000L, second.at)
            assertNotEquals(f.history.first().key, second.key)
            assertTrue(second.body.contains("\"name\":\"second\""))
            assertFalse(second.body.contains("\"name\":\"first\""))
            f.assertCleared()
        }
    }

    @Test
    fun `repeated zero second rate limits drop after five attempts without stalling the next batch`() = runBlocking {
        Fixture(
            reply = { n -> if (n <= 5) IngestResponse(429, "0") else IngestResponse(202) },
        ).use { f ->
            assertTrue(f.sdk.tryEvent("first"))
            f.sdk.flush()
            assertEquals(5, f.history.size)
            assertEquals(1, f.history.map { it.key }.distinct().size)
            assertTrue(f.sdk.tryEvent("second"))
            f.sdk.flush()
            assertEquals(6, f.history.size)
            assertTrue(f.history.last().body.contains("\"name\":\"second\""))
            f.assertCleared()
        }
    }

    @Test
    fun `numeric overflow saturates and monotonic deadline wrap is safe`() = runBlocking {
        verifyRetriedWindow("9".repeat(90), 86_400_000L, 1)
        verifyRetriedWindow("31", 31_000L, 1, Long.MAX_VALUE - 1000L)
        verifyFinalAttemptWindow("31", 31_000L, Long.MAX_VALUE - 1000L)
    }

    @Test
    fun `missing invalid or expired headers keep ordinary bounded retry behavior`() = runBlocking {
        for ((header, expected) in listOf(
            null to 7L, "" to 7L, "nonsense" to 7L, "-1" to 7L, "0" to 0L,
            "Tue, 30 Dec 2098 01:00:00 GMT extra" to 7L,
            "Mon, 29 Dec 2098 01:00:00 GMT" to 0L,
        )) {
            Fixture(reply = { if (it == 1) IngestResponse(429, header) else IngestResponse(202) }).use { f ->
                f.sdk.event("first")
                f.sdk.flush()
                assertEquals(listOf(expected), f.delays)
                assertEquals(2, f.history.size)
                f.assertCleared()
            }
        }
    }

    @Test
    fun `a second long limit renews only the front batch`() = runBlocking {
        Fixture(reply = { when (it) {
            1 -> IngestResponse(429, "3600")
            2 -> IngestResponse(429, "120")
            else -> IngestResponse(202)
        } }).use { f ->
            f.sdk.event("first")
            f.sdk.flush()
            f.sdk.event("second")
            for (t in listOf(3_600_000L, 3_719_999L, 3_720_000L)) {
                f.ms = t
                f.sdk.flush()
            }
            assertEquals(listOf(0L, 3_600_000L, 3_720_000L, 3_720_000L), f.history.map { it.at })
            assertEquals(1, f.history.take(3).map { it.key }.distinct().size)
            assertNotEquals(f.history.first().key, f.history.last().key)
            f.assertCleared()
        }
    }

    @Test
    fun `consent withdrawal or close forgets the parked payload deadline and successor`() = runBlocking {
        for (terminal in listOf(false, true)) {
            Fixture(reply = { if (it == 1) IngestResponse(429, "3600") else IngestResponse(202) }).use { f ->
                f.sdk.event("first")
                f.sdk.flush()
                f.sdk.event("second")
                if (terminal) f.sdk.close() else f.sdk.optOut()
                f.assertCleared()
                assertFalse(f.sdk.tryEvent("while_disabled"))
                f.sdk.optIn()
                assertEquals(!terminal, f.sdk.tryEvent("fresh"))
                f.sdk.flush()
                assertEquals(if (terminal) 1 else 2, f.history.size)
                if (!terminal) {
                    assertTrue(f.history.last().body.contains("\"name\":\"fresh\""))
                    assertFalse(f.history.last().body.contains("\"name\":\"second\""))
                    assertNotEquals(f.history.first().key, f.history.last().key)
                }
                f.ms = 3_600_000L
                f.sdk.flush()
                assertEquals(if (terminal) 1 else 2, f.history.size)
                f.assertCleared()
            }
        }
    }

    @Test
    fun `consent withdrawal clears a deadline-only rate limit after an exhausted batch`() = runBlocking {
        Fixture(
            reply = { n ->
                when {
                    n < 5 -> IngestResponse(500)
                    n == 5 -> IngestResponse(429, "3600")
                    else -> IngestResponse(202)
                }
            },
        ).use { f ->
            f.sdk.event("exhausted")
            f.sdk.flush()
            assertEquals(5, f.history.size)
            f.sdk.event("blocked_old")
            f.sdk.optOut()
            f.assertCleared()
            f.sdk.optIn()
            assertTrue(f.sdk.tryEvent("fresh"))
            f.sdk.flush()
            assertEquals(6, f.history.size)
            assertTrue(f.history.last().body.contains("\"name\":\"fresh\""))
            assertFalse(f.history.last().body.contains("blocked_old"))
            f.assertCleared()
        }
    }

    @Test
    fun `a late response cannot park old data after consent changes or close`() = runBlocking {
        for (terminal in listOf(false, true)) {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            Fixture(reply = { n ->
                if (n == 1) {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    IngestResponse(429, "3600")
                } else IngestResponse(202)
            }).use { f ->
                f.sdk.event("first")
                val original = async(Dispatchers.Default) { f.sdk.flush() }
                try {
                    withTimeout(5_000) { started.await() }
                    f.sdk.event("second")
                    if (terminal) f.sdk.close() else f.sdk.optOut()
                    f.sdk.optIn()
                    release.complete(Unit)
                    withTimeout(5_000) { original.await() }
                    f.assertCleared()
                    assertEquals(!terminal, f.sdk.tryEvent("fresh"))
                    f.sdk.flush()
                    assertEquals(if (terminal) 1 else 2, f.history.size)
                    f.assertCleared()
                } finally {
                    release.complete(Unit)
                }
            }
        }
    }

    @Test
    fun `caller cancellation during inline delay preserves the rate limited batch and attempt count`() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        Fixture(
            reply = { n ->
                when (n) {
                    1 -> IngestResponse(429, "2")
                    else -> IngestResponse(503)
                }
            },
            onDelay = {
                if (!waiting.isCompleted) {
                    waiting.complete(Unit)
                    awaitCancellation()
                }
            },
        ).use { f ->
            f.sdk.event("first")
            val original = async(Dispatchers.Default) { f.sdk.flush() }
            withTimeout(5_000) { waiting.await(); original.cancelAndJoin() }
            f.ms = 1_999
            f.sdk.flush()
            assertEquals(1, f.history.size)
            f.ms++
            f.sdk.flush()
            assertEquals(5, f.history.size)
            assertEquals(1, f.history.map { it.key }.distinct().size)
            f.assertCleared()
        }
    }

    @Test
    fun `changing or clearing a cohort discards parked work while repeating it preserves the deadline`() = runBlocking {
        for (change in listOf("repeat", "replace", "clear")) {
            Fixture(
                privacyMode = PrivacyMode.COHORT,
                reply = { n -> if (n == 1) IngestResponse(429, "3600") else IngestResponse(202) },
            ).use { f ->
                f.sdk.setUserIdentifier("fixture-a")
                assertTrue(f.sdk.tryEvent("old_front"))
                f.sdk.flush()
                assertEquals(1, f.history.size)
                assertTrue(f.sdk.tryEvent("old_tail"))
                f.sdk.setUserIdentifier("fixture-a")
                f.sdk.flush()
                assertEquals(1, f.history.size)
                if (change == "repeat") {
                    f.ms = 3_600_000L
                    f.sdk.flush()
                    assertEquals(3, f.history.size)
                    assertEquals(f.history.first().key, f.history[1].key)
                    assertEquals(f.history.first().body, f.history[1].body)
                    assertTrue(f.history.last().body.contains("old_tail"))
                    f.assertCleared()
                    return@use
                }
                if (change == "clear") {
                    f.sdk.setUserIdentifier(null)
                    f.assertCleared()
                    assertFalse(f.sdk.tryEvent("no_identity"))
                }
                f.sdk.setUserIdentifier("fixture-b")
                f.assertCleared()
                assertTrue(f.sdk.tryEvent("fresh"))
                f.sdk.flush()
                assertEquals(2, f.history.size)
                val sent = f.history.last()
                assertEquals(0L, sent.at)
                assertNotEquals(f.history.first().key, sent.key)
                assertTrue(sent.body.contains("\"name\":\"fresh\""))
                assertFalse(sent.body.contains("old_front"))
                assertFalse(sent.body.contains("old_tail"))
                f.ms = 3_600_000L
                f.sdk.flush()
                assertEquals(2, f.history.size)
                f.assertCleared()
            }
        }
    }
}
