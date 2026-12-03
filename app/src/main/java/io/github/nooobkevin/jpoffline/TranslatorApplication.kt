package io.github.nooobkevin.jpoffline

import android.app.Application

class TranslatorApplication : Application() {
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ResidentInference.requestTrim()
    }

    @Suppress("DEPRECATION")
    override fun onLowMemory() {
        super.onLowMemory()
        ResidentInference.requestTrim()
    }
}
