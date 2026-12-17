package com.periscopiq.android.sample

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.periscopiq.android.AndroidSdkConfig
import com.periscopiq.android.DeviceClass
import com.periscopiq.android.Environment
import com.periscopiq.android.IngestResponse
import com.periscopiq.android.IngestTransport
import com.periscopiq.android.PeriscopIQ
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal val steps = listOf("onboarding.started", "tutorial.completed", "first_export.completed")

internal fun offlineClient(receiver: IngestTransport): PeriscopIQ = PeriscopIQ(
    AndroidSdkConfig(
        appId = "app_example01",
        ingestKey = "fixture",
        appVersion = "1.0.0",
        osMajor = Build.VERSION.SDK_INT,
        deviceClass = DeviceClass.PHONE,
        environment = Environment.DEBUG,
        testMode = true,
        endpoint = "https://offline.invalid/v1/ingest",
        // Exercise delivery only through the injected receiver. No INTERNET permission.
        debugBuild = false,
    ),
    receiver,
)

class OnboardingActivity : Activity() {
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val analytics = offlineClient(object : IngestTransport {
        override suspend fun send(
            endpoint: String,
            ingestKey: String,
            idempotencyKey: String,
            body: String,
        ) = IngestResponse(202)
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val titles = listOf("Start onboarding", "Complete tutorial", "Complete first export")
        var index = 0
        var enabled = true
        val status = TextView(this).apply { text = "Zero-ID · Offline receiver" }
        val step = Button(this).apply {
            text = titles.first()
            setOnClickListener {
                if (!enabled || index >= steps.size) return@setOnClickListener
                analytics.event(steps[index++])
                status.text = "$index actions in this run"
                text = titles.getOrElse(index) { "Complete" }
                isEnabled = index < steps.size
                if (!isEnabled) worker.launch { analytics.flush() }
            }
        }
        val toggle = Button(this).apply {
            text = "Opt out"
            setOnClickListener {
                if (enabled) analytics.optOut() else analytics.optIn()
                enabled = !enabled
                index = 0
                text = if (enabled) "Opt out" else "Opt in"
                status.text = if (enabled) "New run" else "Collection disabled"
                step.text = titles.first()
                step.isEnabled = enabled
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(step)
            addView(toggle)
        })
    }

    override fun onStart() {
        super.onStart()
        analytics.onProcessForeground()
    }

    override fun onStop() {
        worker.launch { analytics.onProcessBackground() }
        super.onStop()
    }

    override fun onDestroy() {
        analytics.close()
        worker.cancel()
        super.onDestroy()
    }
}
