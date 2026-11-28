# PeriscopIQ Android SDK

The Android SDK lives here as a Kotlin/JVM artifact so it can be consumed by Android apps without
adding an Android runtime dependency. It uses Kotlin coroutines for its bounded, in-memory event
buffer and batching. It has no SharedPreferences, file, advertising-ID, or device-ID integration.
The host app owns persisted opt-out preferences and any identity used for Cohort mode.

## Local development and conformance

From the repository root, with Gradle and a JDK 17+ installed:

```sh
gradle --offline -p sdks/kotlin test
```

`ConformanceTest` reads `packages/conformance/scenarios.json` directly and exercises its batching,
retry, timeout, retry-limit, opt-out, privacy-mode and payload-validity cases with an in-memory
transport. It never contacts ingest. The shared vectors in `docs/sdk/spec.md` are also used to
verify Cohort hashing. The SDK's Android instrumentation storage guard is in `sample/src/androidTest`
and can be run after the artifact is available from Maven Central.

## Android process lifecycle

Keep the SDK instance process-scoped. Observe `ProcessLifecycleOwner` in the host app: call
`onProcessForeground()` on `ON_START`, and `onProcessBackground()` on `ON_STOP`. The latter closes
the volatile session and attempts a flush; no session or event state is persisted. The SDK does not
read Android IDs, `SharedPreferences`, raw user-agent data, or IP/network-derived location.

Zero-ID is the default and does not access or derive any identifier. In Cohort mode, the default
source is the static, deliberately non-unique string `android:<appVersion>`; an app may provide an
app-owned identifier with `setUserIdentifier`. The SDK hashes that source plus `clientSalt` in
memory and sends only the 64-character hash. Do not use Android ID, advertising IDs, or device
fingerprints as that source. The raw source is never persisted or transmitted.

`debug`, `debugBuild`, or `instrumentationTest` enables capture-only behavior. The host application's
`BuildConfig.DEBUG` is a required `debugBuild` setting; set `instrumentationTest` in instrumentation
tests. The default `testMode` follows `debugBuild`, independently of the environment.

## Sample and release

`sample/` is a consumer app configured to resolve
`com.periscopiq:android-sdk:0.1.0` from Maven Central; it intentionally depends on the published
coordinate rather than a local project substitution. It becomes resolvable after the first owner
release.

The manual publish workflow is disabled unless the repository variable
`ANDROID_SDK_PUBLISH_ENABLED` is exactly `true`. Maven Central account credentials and signing
material must be configured as GitHub Actions secrets before enabling it. This checkout does not
publish artifacts or contain signing credentials.
