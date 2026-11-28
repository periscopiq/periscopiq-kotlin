package com.periscopiq.android

// BEGIN QUICKSTART SNIPPET
import com.periscopiq.android.AndroidSdkConfig
import com.periscopiq.android.DeviceClass
import com.periscopiq.android.PeriscopIQ
import com.periscopiq.android.PrivacyMode

fun configureAnalytics(coarseAndroidOsMajor: Int, debugBuild: Boolean) {
    val analytics = PeriscopIQ.configure(
        AndroidSdkConfig(
            appId = "app_YOUR_APP_ID",
            ingestKey = "YOUR_WRITE_ONLY_INGEST_KEY",
            appVersion = "1.0.0",
            privacyMode = PrivacyMode.ZERO_ID,
            osMajor = coarseAndroidOsMajor,
            deviceClass = DeviceClass.PHONE,
            debugBuild = debugBuild,
        ),
    )

    analytics.view("page.home")
    analytics.event("checkout_completed", params = mapOf("plan" to "pro"))
}
// END QUICKSTART SNIPPET
