# PeriscopIQ Android SDK

PeriscopIQ is privacy-first app analytics. Zero-ID is the default mode; an optional Anonymous Cohort
mode is available. Documentation: https://docs.periscopiq.com

Status: not yet published to Maven Central. Build from source (below).

The Android SDK is a Kotlin/JVM artifact so it can be consumed by Android apps without
adding an Android runtime dependency. It uses Kotlin coroutines for its bounded, in-memory event
buffer and batching. It has no SharedPreferences, file, advertising-ID, or device-ID integration.
The host app owns persisted opt-out preferences and any identity used for Cohort mode.

## Build from source

Requires JDK 17+. Clone the repository and build the SDK:

```sh
git clone https://github.com/periscopiq/periscopiq-kotlin
cd periscopiq-kotlin
./gradlew build
```

This builds the SDK and runs its tests; it does not install the artifact into a local Maven repository.
The coordinates intended for release are `com.periscopiq:android-sdk:0.1.0`; they do not resolve yet.
See the source in `src/main/kotlin/com/periscopiq/android/PeriscopIQ.kt` and
`src/test/kotlin/.../QuickstartExampleTest.kt` for minimal usage.

## Event acceptance

`event(name, ts, params)` keeps its existing `Unit` return. For callers that need an acceptance
result, `tryEvent(name: String, ts: Long? = null, params: Map<String, Any>? = null): Boolean`
returns `true` when the validated event has been inserted into the bounded in-memory queue while
the SDK is active and the current consent generation is enabled. It returns `false` for invalid
input, opt-out, a stopped SDK (including after HTTP 401 or `close()`), or consent changing while the
event is being validated.

Acceptance means **queued, not delivered or persisted**. The event may subsequently be evicted,
discarded, or cleared by opt-out or close, including before the caller observes the result.
Capture-only configurations can return `true` even though they never transmit. A host that persists
a marker after acceptance must account for the possibility that the accepted event is later lost.

## Tests

```sh
./gradlew test
```

`ConformanceTest` reads `conformance/scenarios.json` (a vendored copy of the shared cross-SDK scenarios)
and exercises batching, retry, timeout, retry-limit, opt-out, privacy-mode and payload-validity cases
with an in-memory transport. It never contacts ingest. The production-source privacy guard runs as a
unit test in `./gradlew build`. The Android instrumentation storage guard is in
`sample/app/src/androidTest` and is not run in CI.
The G6 production-source guard runs in the unit-test suite on pull requests and pushes to `main`.
`ConsentLifecycleTest` exercises in-flight and delayed retries, stale responses, concurrent event
validation, cancellation, and foreground session timing with deterministic transport and clock gates.
`EventAcceptanceTest` checks `tryEvent` acceptance, invalid input, opt-out, stopped SDKs, capture-only
behavior, and a consent change during validation.
`RetryAfterQueueTest` checks bounded HTTP 429 `Retry-After` windows (delta seconds and HTTP-date),
preservation of parked batches across long delays up to five total attempts, final-attempt blocking
for subsequent batches, caller cancellation, and consent/cohort resets.

## Store privacy labels (draft — pending legal review)

SDK contribution only; the host app's own collection and sharing practices are separate.

- **Google Play Data safety:** App activity → App interactions; Diagnostics only when enabled.
  SDK data is not shared and the SDK does not collect device, advertising, or vendor identifiers.
  Optional Cohort mode hashes an app-provided identifier; its label classification needs legal review.
  Details:
  [Google Play Data safety](https://docs.periscopiq.com/privacy/google-play-data-safety/).
- **Apple privacy labels:** Product Interaction; Diagnostics only when enabled. Not Linked to You;
  not used for tracking; no App Tracking Transparency (ATT). Optional Cohort mode hashes an
  app-provided identifier, so its label classification needs legal review. Details:
  [Apple privacy labels](https://docs.periscopiq.com/privacy/privacy-labels/).

These are draft SDK-contribution labels pending legal review; Zero-ID is the default.

## Android process lifecycle

Keep the SDK instance process-scoped. Observe `ProcessLifecycleOwner` in the host app: call
`onProcessForeground()` on `ON_START`, and `onProcessBackground()` on `ON_STOP`. The latter closes
the volatile session and attempts a flush; no session or event state is persisted. Forward these
transitions while opted out too, so the SDK knows whether the process is foregrounded when consent
resumes. Foregrounding while opted out does not start a session. `optIn()` starts a fresh session
only when returning from opt-out while the process is foregrounded; repeated `optIn()` calls do
not reset it. If the process is in the background, the next foreground transition starts the session.

The host must restore its persisted preference and call `optOut()` before recording events or
forwarding lifecycle transitions when the user has not consented. `optOut()` clears buffered events
and session state, resets any app-provided Cohort source, invalidates the previous consent
generation, and requests cancellation of its active batch and retry delay. Re-enabling consent
cannot revive a previous batch, a queued event, an event still being validated, or a stale response.
An already-started request may still reach ingest: blocking `HttpURLConnection` I/O cannot always
be interrupted, and a delivered request cannot be recalled. A non-cooperative in-flight transport
can also delay new batches until it completes. Custom `IngestTransport.send` implementations should
suspend before blocking I/O, honor cancellation, and use finite timeouts. The SDK fences its own
attempts; a custom transport must not independently retry after cancellation. Invocation is serialized
with consent changes so synchronous blocking before the first suspension can delay `optOut()`.

The SDK does not read Android IDs, `SharedPreferences`, raw user-agent data, or IP addresses, and
does not derive location from IP. Its event payload includes only the device locale (language,
script when present, and a valid ISO alpha-2 region when available); with no region, the region is
omitted so the server can use Cloudflare `cf.country`. The ingest server necessarily receives the
network connection's source address, but the SDK does not read or add that address to event data.
The host app must declare Android's `INTERNET` permission to use the built-in HTTPS transport.

Zero-ID is the default and does not access or derive any identifier. In approved Cohort mode,
supply a reviewed app-scoped source with `setUserIdentifier` after collection is permitted.
Events before that decision are discarded. Debug diagnostics report `cohort_source_unavailable`.
Passing null, replacing the source or opting out discards pending events and session state.
Supply the source again after opt-in. In-flight requests may already have left the device.
Older clients without a host source could share one hash across installations of a version.
Do not compare historical unique counts or paths across this boundary without a quality note.
The SDK hashes that source plus `clientSalt` in
memory and sends only the 64-character hash. Do not use Android ID, advertising IDs, or device
fingerprints as that source. The raw source is never persisted or transmitted.

`debug`, `debugBuild`, or `instrumentationTest` enables capture-only behavior. The host application's
`BuildConfig.DEBUG` is a required `debugBuild` setting; set `instrumentationTest` in instrumentation
tests. The default `testMode` follows `debugBuild`, independently of the environment.

## Sample and release

The sample records three independent actions in memory and has no INTERNET permission.
It uses this checkout via Gradle dependency substitution. With JDK 17, Android SDK 36
and a dedicated Android API 33 phone emulator, use the following from the SDK root.

```sh
./gradlew -p sample app:assembleDebug app:assembleDebugAndroidTest
adb -s "$SERIAL" install -r sample/app/build/outputs/apk/debug/app-debug.apk
adb -s "$SERIAL" install -r sample/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s "$SERIAL" shell am start -W -n com.periscopiq.android.sample/.OnboardingActivity
adb -s "$SERIAL" shell am instrument -w -e fixture true com.periscopiq.android.sample.test/androidx.test.runner.AndroidJUnitRunner
```

Set `SERIAL` to the emulator's identifier. Expect two passing tests and one
`ONBOARDING_FIXTURE` from the synthetic 202 receiver. The fixture contains one
`onboarding.started`, one `tutorial.completed`, one `first_export.completed` and
one session summary. Interpret these as event counts. Zero-ID does not establish
a unique person or an ordered conversion. Each launch starts in memory.

The original capture-only test checks StrictMode on its caller thread. The mock
receiver test exercises worker dispatch, a 401 rejection, foreground/background
and opt-out. It does not assert that every system or worker thread is storage-free.
Use `-PusePublishedSdk=true` to check the Maven coordinate **after** publication.

Publishing configuration is in
`publish.gradle.kts` and needs Maven Central credentials and signing keys supplied by the maintainers;
none are included here.

## License

MIT, Copyright (c) 2026 PeriscopIQ. See `LICENSE`.
