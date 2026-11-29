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

## Tests

```sh
./gradlew test
```

`ConformanceTest` reads `conformance/scenarios.json` (a vendored copy of the shared cross-SDK scenarios)
and exercises batching, retry, timeout, retry-limit, opt-out, privacy-mode and payload-validity cases
with an in-memory transport. It never contacts ingest. The production-source privacy guard runs as a
unit test in `./gradlew build`. The Android instrumentation storage guard is in
`sample/src/androidTest` and is not run in CI.
The G6 production-source guard runs in the unit-test suite on pull requests and pushes to `main`.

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
the volatile session and attempts a flush; no session or event state is persisted. The SDK does not
read Android IDs, `SharedPreferences`, raw user-agent data, or IP addresses, and does not derive
location from IP. Its event payload includes only the device locale (language,
script when present, and a valid ISO alpha-2 region when available); with no region, the region is
omitted so the server can use Cloudflare `cf.country`. The ingest server necessarily receives the
network connection's source address, but the SDK does not read or add that address to event data.
The host app must declare Android's `INTERNET` permission to use the built-in HTTPS transport.

Zero-ID is the default and does not access or derive any identifier. In Cohort mode, the default
source is the static, deliberately non-unique string `android:<appVersion>`; an app may provide an
app-owned identifier with `setUserIdentifier`. The SDK hashes that source plus `clientSalt` in
memory and sends only the 64-character hash. Do not use Android ID, advertising IDs, or device
fingerprints as that source. The raw source is never persisted or transmitted.

`debug`, `debugBuild`, or `instrumentationTest` enables capture-only behavior. The host application's
`BuildConfig.DEBUG` is a required `debugBuild` setting; set `instrumentationTest` in instrumentation
tests. The default `testMode` follows `debugBuild`, independently of the environment.

## Sample and release

`sample/` is a consumer app configured to resolve `com.periscopiq:android-sdk:0.1.0` from Maven Central;
it will only resolve after the first release, which has not happened yet. Publishing configuration is in
`publish.gradle.kts` and needs Maven Central credentials and signing keys supplied by the maintainers;
none are included here.

## License

MIT, Copyright (c) 2026 PeriscopIQ. See `LICENSE`.
