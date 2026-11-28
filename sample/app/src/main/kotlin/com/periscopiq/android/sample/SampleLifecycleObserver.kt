package com.periscopiq.android.sample

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.periscopiq.android.PeriscopIQ
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SampleLifecycleObserver(private val sdk: PeriscopIQ) : DefaultLifecycleObserver {
    override fun onStart(owner: LifecycleOwner) {
        sdk.onProcessForeground()
    }

    override fun onStop(owner: LifecycleOwner) {
        CoroutineScope(Dispatchers.IO).launch {
            sdk.onProcessBackground()
        }
    }
}

fun observeProcessLifecycle(sdk: PeriscopIQ) {
    ProcessLifecycleOwner.get().lifecycle.addObserver(SampleLifecycleObserver(sdk))
}
