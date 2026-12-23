package com.amgai.core

import android.app.Application

/**
 * Initializes the process-wide AMGAI runtime before any Activity or Service accesses it.
 */
class AmgaiApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AmgaiRuntime.init(this)
    }
}
