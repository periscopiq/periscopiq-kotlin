package com.periscopiq.android

import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.TimeZone
import java.util.Locale
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

public const val SDK_VERSION: String = "0.1.0"
private const val DEFAULT_ENDPOINT = "https://ingest.periscopiq.com/v1/ingest"
private const val MAX_BATCH_BYTES = 64 * 1024
private const val MAX_EVENTS = 100
private const val MAX_QUEUE_BATCHES = 10
private const val MAX_EVENT_BYTES_ESTIMATE = 8 * 1024
private const val MAX_ATTEMPTS = 5
private const val MAX_RETRY_AFTER_SECONDS = 86_400L
private const val MAX_RETRY_AFTER_MS = MAX_RETRY_AFTER_SECONDS * 1_000L
private const val MAX_INLINE_WAIT_MS = 30_000L
private const val MAX_SESSION_INFO_NAMES = 100
private val APP_ID = Regex("^app_[A-Za-z0-9_-]{8,64}$")
private val INGEST_KEY = Regex("^[A-Za-z0-9._~+/-]+=*$")
private val EVENT_NAME = Regex("^[a-z][a-z0-9_.]{0,63}$")
private val LOCALE_LANGUAGE = Regex("^[a-z]{2,3}$")
private val LOCALE_REGION = Regex("^[A-Z]{2}$")
private val LOCALE_SCRIPT = Regex("^[A-Z][a-z]{3}$")
private val ISO_REGIONS = Locale.getISOCountries().toSet()
private val LOCALE_TAG = Regex("^[a-z]{2,3}(?:-[A-Z][a-z]{3})?(?:-[A-Z]{2})?$")
private val SEMVER = Regex(
    "^(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)(?:-[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?$",
)

private fun parseIngestEndpoint(endpoint: String): URI {
    require(endpoint.length <= 2_048) { "invalid endpoint" }
    val uri = try {
        URI(endpoint)
    } catch (error: URISyntaxException) {
        throw IllegalArgumentException("invalid endpoint", error)
    }
    require(
        !uri.isOpaque &&
            uri.scheme?.equals("https", ignoreCase = true) == true &&
            !uri.host.isNullOrBlank() &&
            uri.userInfo == null &&
            (uri.port == -1 || uri.port in 1..65_535),
    ) {
        "endpoint must be HTTPS without embedded credentials"
    }
    require(uri.path == "/v1/ingest") { "endpoint must target /v1/ingest" }
    require(uri.rawQuery == null && uri.rawFragment == null) {
        "endpoint must not contain a query or fragment"
    }
    return uri
}

internal fun normalizeDeviceLocale(locale: Locale = Locale.getDefault()): String {
    val language = locale.language.lowercase(Locale.ROOT)
    if (!LOCALE_LANGUAGE.matches(language)) return "und"
    val script = locale.script.takeIf(LOCALE_SCRIPT::matches)
        ?.replaceFirstChar { it.uppercase(Locale.ROOT) }
    val region = locale.country.uppercase(Locale.ROOT)
        .takeIf { LOCALE_REGION.matches(it) && it in ISO_REGIONS }
    return listOfNotNull(language, script, region).joinToString("-")
}

public enum class PrivacyMode(public val wireValue: String) {
    ZERO_ID("zero_id"),
    COHORT("cohort"),
}

public enum class Environment(public val wireValue: String) {
    PRODUCTION("production"),
    TESTFLIGHT("testflight"),
    DEBUG("debug"),
}

public enum class DeviceClass(public val wireValue: String) {
    PHONE("phone"),
    TABLET("tablet"),
    DESKTOP("desktop"),
    TV("tv"),
    WATCH("watch"),
    HEADSET("headset"),
}

public data class AndroidSdkConfig(
    val appId: String,
    val ingestKey: String,
    val appVersion: String,
    val environment: Environment = Environment.PRODUCTION,
    val privacyMode: PrivacyMode = PrivacyMode.ZERO_ID,
    val endpoint: String = DEFAULT_ENDPOINT,
    val batchSize: Int = 25,
    val flushIntervalSeconds: Int = 30,
    val locale: String = normalizeDeviceLocale(),
    val osMajor: Int,
    val deviceClass: DeviceClass,
    val clientSalt: String = "",
    val debug: Boolean = false,
    val debugBuild: Boolean,
    val instrumentationTest: Boolean = false,
    val testMode: Boolean = debugBuild,
    val diagnostic: (String) -> Unit = {},
) {
    init {
        require(APP_ID.matches(appId)) { "invalid appId" }
        require(ingestKey.length <= 512 && INGEST_KEY.matches(ingestKey)) { "invalid ingestKey" }
        require(appVersion.length <= 128 && SEMVER.matches(appVersion)) { "invalid appVersion" }
        parseIngestEndpoint(endpoint)
        require(batchSize in 1..MAX_EVENTS) { "batchSize must be between 1 and $MAX_EVENTS" }
        require(flushIntervalSeconds in 1..600) { "flushIntervalSeconds must be between 1 and 600" }
        require(osMajor in 0..999) { "invalid osMajor" }
        require(LOCALE_TAG.matches(locale)) {
            "invalid locale"
        }
        val region = locale.substringAfterLast('-', "")
        require(region.length != 2 || region in ISO_REGIONS) { "invalid locale region" }
        require(clientSalt.length <= 64) { "clientSalt must be at most 64 characters" }
    }

    internal val captureOnly: Boolean
        get() = debug || debugBuild || instrumentationTest
}

public data class IngestResponse(
    val status: Int,
    val retryAfter: String? = null,
)

public interface IngestTransport {
    public suspend fun send(
        endpoint: String,
        ingestKey: String,
        idempotencyKey: String,
        body: String,
    ): IngestResponse
}

public class HttpIngestTransport : IngestTransport {
    override suspend fun send(
        endpoint: String,
        ingestKey: String,
        idempotencyKey: String,
        body: String,
    ): IngestResponse = withContext(Dispatchers.IO) {
        val connection = parseIngestEndpoint(endpoint).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 10_000
            connection.readTimeout = 10_000
            connection.instanceFollowRedirects = false
            connection.doOutput = true
            connection.setRequestProperty("Authorization", "Bearer $ingestKey")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Idempotency-Key", idempotencyKey)
            connection.outputStream.use { output ->
                output.write(body.toByteArray(Charsets.UTF_8))
            }
            IngestResponse(
                status = connection.responseCode,
                retryAfter = connection.getHeaderField("Retry-After"),
            )
        } finally {
            connection.disconnect()
        }
    }
}

private data class Event(
    val type: String,
    val name: String,
    val ts: Long,
    val params: Map<String, Any>? = null,
    val value: Any? = null,
    val unit: String? = null,
    val durationBucket: String? = null,
    val viewsBucket: String? = null,
    val features: List<String>? = null,
    val cohortHash: String? = null,
)

private data class Batch(
    val body: String,
    val idempotencyKey: String,
    val consentGeneration: Any,
    val attempts: Int = 0,
)
private data class RateLimit(val batch: Batch?, val untilNanos: Long)

/**
 * Android-compatible SDK core. It does not access Android identifiers or durable storage.
 * The host app owns persisted opt-out preferences and any Cohort identity source.
 */
public class PeriscopIQ(
    private val config: AndroidSdkConfig,
    private val transport: IngestTransport = HttpIngestTransport(),
    private val wait: suspend (Long) -> Unit = { delay(it) },
    private val jitter: (Long) -> Long = { upperBound -> kotlin.random.Random.nextLong(upperBound + 1) },
) : AutoCloseable {
    public companion object {
        @JvmStatic
        public fun configure(
            config: AndroidSdkConfig,
            transport: IngestTransport = HttpIngestTransport(),
        ): PeriscopIQ = PeriscopIQ(config, transport)
    }

    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val eventLock = Any()
    private val flushLock = Mutex()
    private val events = ArrayList<Event>()
    private var sessionClockNanos: () -> Long = System::nanoTime
    private var consentGeneration: Any = Any()
    private var activeBatch: Job? = null
    // Reuse the queue's one reserved in-flight slot. Guard with eventLock.
    private var rateLimit: RateLimit? = null
    private var retryClockNanos: () -> Long = System::nanoTime
    private var retryWallMs: () -> Long = System::currentTimeMillis
    private var processInForeground = false
    @Volatile
    private var optedOut = false
    @Volatile
    private var stopped = false
    @Volatile
    private var effectiveBatchSize = config.batchSize
    private var flushJob: Job? = null
    private var cohortIdentifier: String? = null
    private var sessionStartedAt: Long? = null
    private var sessionViewCount = 0
    private val sessionFeatures = LinkedHashSet<String>()
    private val sessionInfoNames = HashSet<String>()

    init {
        flushJob = scope.launch {
            while (isActive) {
                delay(config.flushIntervalSeconds * 1_000L)
                flushInBackground()
            }
        }
    }

    public fun view(name: String, ts: Long? = null, params: Map<String, Any>? = null) {
        record("view", name, ts, params) {
            if (sessionStartedAt != null) sessionViewCount += 1
        }
    }

    public fun feature(name: String, ts: Long? = null, params: Map<String, Any>? = null) {
        record("feature", name, ts, params) {
            if (sessionStartedAt != null && sessionFeatures.size < 20) sessionFeatures.add(name)
        }
    }

    public fun event(name: String, ts: Long? = null, params: Map<String, Any>? = null) {
        tryEvent(name, ts, params)
    }

    /** Returns whether the event was queued in memory, not whether it was persisted or delivered. */
    public fun tryEvent(name: String, ts: Long? = null, params: Map<String, Any>? = null): Boolean =
        record("event", name, ts, params)

    public fun value(
        name: String,
        value: Double,
        unit: String? = null,
        ts: Long? = null,
        params: Map<String, Any>? = null,
    ) {
        val generation = activeGeneration()
        if (!validName(name)) return invalid("bad name")
        if (!validNumber(value)) return invalid("bad value")
        if (unit != null && !Regex("^[a-z][a-z0-9_]{0,15}$").matches(unit)) {
            return invalid("bad unit")
        }
        val validatedParams = checkedParams(params)
        if (params != null && validatedParams == null) return
        val eventTs = timestamp(ts) ?: return
        synchronized(eventLock) {
            if (generation == null || !isCurrentGenerationLocked(generation)) return
            enqueue(
                Event(
                    "value",
                    name,
                    eventTs,
                    validatedParams,
                    value,
                    unit,
                    cohortHash = cohortHash(),
                ),
            )
        }
    }

    public fun info(name: String, value: Any, ts: Long? = null) {
        val generation = activeGeneration()
        val valid = when (value) {
            is Boolean -> true
            is String -> Regex("^[a-z0-9][a-z0-9_.-]{0,31}$").matches(value)
            else -> false
        }
        if (!valid) return invalid("bad info value")
        if (!validName(name)) return invalid("bad name")
        val eventTs = timestamp(ts) ?: return
        synchronized(eventLock) {
            if (generation == null || !isCurrentGenerationLocked(generation)) return
            if (sessionStartedAt != null) {
                if (name in sessionInfoNames) return
                if (sessionInfoNames.size < MAX_SESSION_INFO_NAMES) sessionInfoNames.add(name)
            }
            enqueue(Event("info", name, eventTs, value = value, cohortHash = cohortHash()))
        }
    }

    public fun setUserIdentifier(identifier: String?) {
        if (config.privacyMode != PrivacyMode.COHORT) {
            return invalid("setUserIdentifier is available only in Cohort mode")
        }
        val generation = synchronized(eventLock) {
            if (optedOut || stopped) return
            consentGeneration
        }
        if (identifier != null && (identifier.isBlank() || identifier.length > 256)) {
            return invalid("invalid user identifier")
        }
        val stale = synchronized(eventLock) {
            if (!isCurrentGenerationLocked(generation) || identifier == cohortIdentifier) return
            consentGeneration = Any()
            rateLimit = null
            events.clear()
            sessionStartedAt = null
            sessionViewCount = 0
            sessionFeatures.clear()
            sessionInfoNames.clear()
            cohortIdentifier = identifier
            if (processInForeground && identifier != null) startSessionLocked()
            activeBatch
        }
        stale?.cancel()
    }

    /** Call on the Android process foreground transition; all session state stays in memory. */
    public fun onProcessForeground() {
        synchronized(eventLock) {
            if (stopped) return
            processInForeground = true
            if (optedOut) return
            if (sessionStartedAt != null) endSessionLocked()
            startSessionLocked()
        }
    }

    /** Call on the Android process background transition to close the session and flush it. */
    public suspend fun onProcessBackground() {
        synchronized(eventLock) {
            processInForeground = false
            if (sessionStartedAt != null) endSessionLocked()
        }
        flush()
    }

    public suspend fun flush() {
        if (config.captureOnly || optedOut || stopped) return
        flushLock.withLock {
            while (true) {
                val batch = synchronized(eventLock) {
                    if (optedOut || stopped) null else takeBatch()
                } ?: return
                if (!send(batch) && synchronized(eventLock) { rateLimit != null }) return
            }
        }
    }

    public fun optOut() {
        val batchToCancel = synchronized(eventLock) {
            optedOut = true
            consentGeneration = Any()
            rateLimit = null
            events.clear()
            cohortIdentifier = null
            sessionStartedAt = null
            sessionViewCount = 0
            sessionFeatures.clear()
            sessionInfoNames.clear()
            activeBatch
        }
        batchToCancel?.cancel()
    }

    public fun optIn() {
        synchronized(eventLock) {
            if (!optedOut || stopped) return
            optedOut = false
            if (processInForeground) startSessionLocked()
        }
    }

    override fun close() {
        val batchToCancel = synchronized(eventLock) {
            stopped = true
            consentGeneration = Any()
            rateLimit = null
            events.clear()
            cohortIdentifier = null
            sessionStartedAt = null
            sessionViewCount = 0
            sessionFeatures.clear()
            sessionInfoNames.clear()
            processInForeground = false
            activeBatch
        }
        batchToCancel?.cancel()
        flushJob?.cancel()
        scope.coroutineContext[Job]?.cancel()
    }

    private fun record(
        type: String,
        name: String,
        ts: Long?,
        params: Map<String, Any>?,
        onAccepted: () -> Unit = {},
    ): Boolean {
        val generation = activeGeneration()
        if (!validName(name) || name.startsWith("app.")) {
            invalid("bad name")
            return false
        }
        val validatedParams = checkedParams(params)
        if (params != null && validatedParams == null) return false
        val eventTs = timestamp(ts) ?: return false
        synchronized(eventLock) {
            if (generation == null || !isCurrentGenerationLocked(generation)) return false
            if (!enqueue(Event(type, name, eventTs, validatedParams, cohortHash = cohortHash()))) {
                return false
            }
            onAccepted()
            return true
        }
    }

    private fun activeGeneration(): Any? = synchronized(eventLock) {
        when {
            optedOut || stopped -> null
            config.privacyMode == PrivacyMode.COHORT && cohortIdentifier == null -> {
                invalid("cohort_source_unavailable")
                null
            }
            else -> consentGeneration
        }
    }

    private fun isCurrentGenerationLocked(generation: Any): Boolean =
        !optedOut && !stopped && consentGeneration === generation

    private fun timestamp(explicit: Long?): Long? {
        val current = explicit ?: (System.currentTimeMillis() / 60_000L) * 60L
        if (current < 0 || current > 253_402_300_799L || current % 60L != 0L) {
            invalid("bad timestamp")
            return null
        }
        return current
    }

    private fun checkedParams(params: Map<String, Any>?): Map<String, Any>? {
        if (params == null) return null
        val snapshot = LinkedHashMap<String, Any>()
        try {
            for ((key, value) in params) {
                if (snapshot.size == 10) {
                    invalid("bad params")
                    return null
                }
                snapshot[key] = value
            }
        } catch (_: Exception) {
            invalid("bad params")
            return null
        }
        if (snapshot.any { (key, value) ->
                !Regex("^[A-Za-z][A-Za-z0-9_.-]{0,31}$").matches(key) ||
                    when (value) {
                        is String -> value.length > 100
                        is Boolean -> false
                        is Byte, is Short, is Int, is Long, is Float, is Double ->
                            !validNumber((value as Number).toDouble())
                        else -> true
                    }
            }) {
            invalid("bad params")
            return null
        }
        return snapshot
    }

    private fun enqueue(event: Event): Boolean {
        synchronized(eventLock) {
            if (optedOut || stopped) return false
            events.add(event)
            val maxEvents = minOf(
                effectiveBatchSize * (MAX_QUEUE_BATCHES - 1),
                (MAX_BATCH_BYTES / MAX_EVENT_BYTES_ESTIMATE) * (MAX_QUEUE_BATCHES - 1),
            )
            trimEventsLocked(maxEvents)
            val rateLimited = rateLimit?.let { retryClockNanos() - it.untilNanos < 0L } == true
            if (!config.captureOnly && !optedOut && !rateLimited && events.size >= effectiveBatchSize) {
                scope.launch { flushInBackground() }
            }
            return true
        }
    }

    private suspend fun flushInBackground() {
        try {
            flush()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            reportDiagnostic("background flush failed")
        }
    }

    private fun takeBatch(): Batch? {
        rateLimit?.let { pending ->
            // Compare differences, even across a nanoTime wrap.
            if (retryClockNanos() - pending.untilNanos < 0L) return null
            rateLimit = null
            if (pending.batch != null) return pending.batch
        }
        if (events.isEmpty()) return null
        var count = minOf(events.size, effectiveBatchSize, MAX_EVENTS)
        var body = payload(events.take(count))
        while (count > 1 && body.toByteArray(Charsets.UTF_8).size > MAX_BATCH_BYTES) {
            count -= 1
            body = payload(events.take(count))
        }
        if (body.toByteArray(Charsets.UTF_8).size > MAX_BATCH_BYTES) {
            events.removeAt(0)
            invalid("event exceeds batch byte limit")
            return takeBatch()
        }
        events.subList(0, count).clear()
        return Batch(body, UUID.randomUUID().toString(), consentGeneration)
    }

    private suspend fun send(batch: Batch): Boolean = supervisorScope {
        val sending = async(start = CoroutineStart.LAZY) { sendAttempts(batch) }
        val registered = synchronized(eventLock) {
            if (!isCurrentGenerationLocked(batch.consentGeneration)) {
                false
            } else {
                activeBatch = sending
                true
            }
        }
        if (!registered) {
            sending.cancel()
            return@supervisorScope false
        }
        try {
            sending.start()
            sending.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (synchronized(eventLock) { isCurrentGenerationLocked(batch.consentGeneration) }) {
                throw cancelled
            }
            false
        } finally {
            synchronized(eventLock) {
                if (activeBatch === sending) activeBatch = null
            }
        }
    }

    private suspend fun sendAttempt(batch: Batch): IngestResponse? = supervisorScope {
        val attempt = synchronized(eventLock) {
            if (!isActive || !isCurrentGenerationLocked(batch.consentGeneration)) {
                null
            } else {
                // Invoke the transport before releasing the consent lock; Default makes the
                // built-in transport dispatch its blocking I/O instead of holding the lock.
                async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().ensureActive()
                    transport.send(config.endpoint, config.ingestKey, batch.idempotencyKey, batch.body)
                }
            }
        } ?: return@supervisorScope null
        attempt.await()
    }

    private suspend fun sendAttempts(batch: Batch): Boolean {
        for (attempt in (batch.attempts + 1)..MAX_ATTEMPTS) {
            val response = try {
                sendAttempt(batch) ?: return false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!synchronized(eventLock) { isCurrentGenerationLocked(batch.consentGeneration) }) {
                    return false
                }
                if (attempt == MAX_ATTEMPTS) {
                    invalid("batch dropped after transport failures")
                    return false
                }
                wait(retryDelay(attempt))
                continue
            }
            if (!synchronized(eventLock) { isCurrentGenerationLocked(batch.consentGeneration) }) {
                return false
            }
            when {
                response.status == 202 -> return true
                response.status == 401 -> {
                    val rejected = synchronized(eventLock) {
                        if (!isCurrentGenerationLocked(batch.consentGeneration)) {
                            false
                        } else {
                            stopped = true
                            rateLimit = null
                            events.clear()
                            cohortIdentifier = null
                            sessionStartedAt = null
                            sessionViewCount = 0
                            sessionFeatures.clear()
                            sessionInfoNames.clear()
                            processInForeground = false
                            true
                        }
                    }
                    if (rejected) invalid("ingest key rejected")
                    return false
                }
                response.status == 429 -> {
                    // Preserve the serialized batch (including its original idempotency key) up to
                    // MAX_ATTEMPTS, and always enforce the server's Retry-After window for later
                    // batches without holding the flush mutex over extended delays.
                    val delayMs = retryAfterMs(response.retryAfter) ?: retryDelay(attempt)
                    val nextBatch = if (attempt < MAX_ATTEMPTS) batch.copy(attempts = attempt) else null
                    val pending = synchronized(eventLock) {
                        if (!isCurrentGenerationLocked(batch.consentGeneration)) return false
                        if (nextBatch == null && delayMs == 0L) {
                            null
                        } else {
                            RateLimit(nextBatch, retryClockNanos() + delayMs * 1_000_000L)
                                .also { rateLimit = it }
                        }
                    }
                    if (nextBatch == null) {
                        invalid("batch dropped after rate limit")
                        return false
                    }
                    if (delayMs > MAX_INLINE_WAIT_MS) return false
                    // Preserve the short inline retry contract. Caller cancellation leaves
                    // the batch available to the next flush, subject to the same deadline.
                    wait(delayMs)
                    synchronized(eventLock) {
                        if (rateLimit !== pending) return false
                        rateLimit = null
                    }
                }
                response.status >= 500 && attempt < MAX_ATTEMPTS -> wait(retryDelay(attempt))
                response.status == 413 -> {
                    val adapted = synchronized(eventLock) {
                        if (!isCurrentGenerationLocked(batch.consentGeneration)) {
                            false
                        } else {
                            effectiveBatchSize = maxOf(1, effectiveBatchSize / 2)
                            trimEventsLocked()
                            true
                        }
                    }
                    if (adapted) invalid("batch rejected as too large")
                    return false
                }
                else -> {
                    invalid("batch rejected with HTTP ${response.status}")
                    return false
                }
            }
        }
        return false
    }

    private fun retryDelay(attempt: Int): Long {
        val upperBound = minOf(500L * (1L shl (attempt - 1)), 30_000L)
        return jitter(upperBound).coerceIn(0L, upperBound)
    }

    private fun retryAfterMs(value: String?): Long? {
        val raw = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (raw.all { it in '0'..'9' }) {
            // Saturate even if the decimal string would overflow Long.
            val seconds = raw.toLongOrNull() ?: MAX_RETRY_AFTER_SECONDS
            return seconds.coerceAtMost(MAX_RETRY_AFTER_SECONDS) * 1_000L
        }
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT")
        format.isLenient = false
        val position = ParsePosition(0)
        val target = format.parse(raw, position)?.time ?: return null
        if (position.index != raw.length) return null
        return (target - retryWallMs()).coerceIn(0L, MAX_RETRY_AFTER_MS)
    }

    private fun startSessionLocked() {
        if (config.privacyMode == PrivacyMode.COHORT && cohortIdentifier == null) return
        sessionStartedAt = sessionClockNanos()
        sessionViewCount = 0
        sessionFeatures.clear()
        sessionInfoNames.clear()
    }

    private fun endSessionLocked() {
        val started = sessionStartedAt ?: return
        val durationSeconds = ((sessionClockNanos() - started) / 1_000_000_000L).coerceAtLeast(0L)
        val duration = when {
            durationSeconds < 10 -> "lt10s"
            durationSeconds < 30 -> "10-30s"
            durationSeconds < 60 -> "30s-1m"
            durationSeconds < 180 -> "1-3m"
            durationSeconds < 600 -> "3-10m"
            durationSeconds < 1_800 -> "10-30m"
            else -> "30m+"
        }
        val views = when {
            sessionViewCount == 0 -> "0"
            sessionViewCount == 1 -> "1"
            sessionViewCount <= 3 -> "2-3"
            sessionViewCount <= 6 -> "4-6"
            sessionViewCount <= 10 -> "7-10"
            sessionViewCount <= 20 -> "11-20"
            else -> "21+"
        }
        if (!optedOut && !stopped) {
            events.add(
                Event(
                    type = "session",
                    name = "",
                    ts = (System.currentTimeMillis() / 60_000L) * 60L,
                    durationBucket = duration,
                    viewsBucket = views,
                    features = sessionFeatures.toList().take(20),
                    cohortHash = cohortHash(),
                ),
            )
            trimEventsLocked()
        }
        sessionStartedAt = null
        sessionViewCount = 0
        sessionFeatures.clear()
        sessionInfoNames.clear()
    }

    private fun cohortHash(): String? {
        if (config.privacyMode != PrivacyMode.COHORT) return null
        val identifier = synchronized(eventLock) { cohortIdentifier } ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
            .digest((identifier + config.clientSalt).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
    }

    private fun payload(batchEvents: List<Event>): String = buildString {
        append("{\"v\":1,\"appId\":")
        appendJson(config.appId)
        append(",\"env\":")
        appendJson(config.environment.wireValue)
        if (config.testMode) append(",\"test\":true")
        append(",\"sdk\":{\"name\":\"periscopiq-android\",\"version\":")
        appendJson(SDK_VERSION)
        append("},\"privacyMode\":")
        appendJson(config.privacyMode.wireValue)
        append(",\"context\":{\"platform\":\"android\",\"osMajor\":")
        append(config.osMajor)
        append(",\"deviceClass\":")
        appendJson(config.deviceClass.wireValue)
        append(",\"appVersion\":")
        appendJson(config.appVersion)
        append(",\"locale\":")
        appendJson(config.locale)
        append("},\"events\":[")
        batchEvents.forEachIndexed { index, event ->
            if (index > 0) append(',')
            append("{\"type\":")
            appendJson(event.type)
            if (event.type != "session") {
                append(",\"name\":")
                appendJson(event.name)
            }
            append(",\"ts\":")
            append(event.ts)
            event.params?.let { params ->
                append(",\"params\":{")
                params.entries.forEachIndexed { paramIndex, (key, value) ->
                    if (paramIndex > 0) append(',')
                    appendJson(key)
                    append(':')
                    appendJsonValue(value)
                }
                append('}')
            }
            event.value?.let {
                append(",\"value\":")
                appendJsonValue(it)
            }
            event.unit?.let {
                append(",\"unit\":")
                appendJson(it)
            }
            event.durationBucket?.let {
                append(",\"durationBucket\":")
                appendJson(it)
            }
            event.viewsBucket?.let {
                append(",\"viewsBucket\":")
                appendJson(it)
            }
            event.features?.takeIf { it.isNotEmpty() }?.let { features ->
                append(",\"features\":[")
                features.forEachIndexed { featureIndex, feature ->
                    if (featureIndex > 0) append(',')
                    appendJson(feature)
                }
                append(']')
            }
            event.cohortHash?.let {
                append(",\"cohortHash\":")
                appendJson(it)
            }
            append('}')
        }
        append("]}")
    }

    private fun StringBuilder.appendJsonValue(value: Any) {
        when (value) {
            is String -> appendJson(value)
            is Boolean -> append(value)
            is Number -> append(value.toString())
            else -> error("unsupported JSON value")
        }
    }

    private fun StringBuilder.appendJson(value: String) {
        append('"')
        value.forEach { char ->
            when (char) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (char.code < 0x20) {
                    append("\\u%04x".format(char.code))
                } else {
                    append(char)
                }
            }
        }
        append('"')
    }

    private fun validName(name: String): Boolean = EVENT_NAME.matches(name) && !name.startsWith("app.")

    private fun validNumber(value: Double): Boolean =
        value.isFinite() && (abs(value) <= 1e12) && (!value.isInteger() || abs(value) < 16_777_216)

    private fun Double.isInteger(): Boolean = this % 1.0 == 0.0

    private fun invalid(message: String) {
        if (config.debug) reportDiagnostic(message)
    }

    private fun reportDiagnostic(message: String) {
        try {
            config.diagnostic(message)
        } catch (_: Exception) {
            // A host diagnostic callback must not crash the application.
        }
    }

    private fun trimEventsLocked(maxEvents: Int = minOf(
        effectiveBatchSize * (MAX_QUEUE_BATCHES - 1),
        (MAX_BATCH_BYTES / MAX_EVENT_BYTES_ESTIMATE) * (MAX_QUEUE_BATCHES - 1),
    )) {
        if (events.size > maxEvents) events.subList(0, events.size - maxEvents).clear()
    }
}
