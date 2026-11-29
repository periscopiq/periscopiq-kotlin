package com.periscopiq.android.sample

import android.os.StrictMode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.periscopiq.android.AndroidSdkConfig
import com.periscopiq.android.DeviceClass
import com.periscopiq.android.IngestResponse
import com.periscopiq.android.IngestTransport
import com.periscopiq.android.PeriscopIQ
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ZeroIdStorageTest {
    @Test
    fun zeroIdEventCollectionPerformsNoDiskWrites() = runBlocking {
        val violations = mutableListOf<Throwable>()
        val previousPolicy = StrictMode.getThreadPolicy()
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskWrites()
                .penaltyListener({ command -> command.run() }) { violations.add(it) }
                .build(),
        )
        val transport = object : IngestTransport {
            var sends = 0

            override suspend fun send(
                endpoint: String,
                ingestKey: String,
                idempotencyKey: String,
                body: String,
            ): IngestResponse {
                sends += 1
                return IngestResponse(202)
            }
        }
        val sdk = PeriscopIQ(
            AndroidSdkConfig(
                appId = "app_test000000000000000000000000",
                ingestKey = "pq_ing_production_123456789012345678901234",
                appVersion = "1.2.3",
                locale = "en-US",
                osMajor = 14,
                deviceClass = DeviceClass.PHONE,
                debugBuild = true,
                instrumentationTest = true,
            ),
            transport,
        )
        try {
            sdk.onProcessForeground()
            sdk.view("page.home")
            sdk.event("purchase_completed", params = mapOf("plan" to "pro"))
            sdk.onProcessBackground()
            assertTrue("Zero-ID SDK attempted a persistent write", violations.isEmpty())
            assertEquals("Instrumentation runs must suppress delivery", 0, transport.sends)
        } finally {
            sdk.close()
            StrictMode.setThreadPolicy(previousPolicy)
        }
    }
}
