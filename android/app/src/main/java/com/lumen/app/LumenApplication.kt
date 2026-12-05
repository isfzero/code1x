package com.lumen.app

import android.app.Application
import com.lumen.core.vpn.CrashRecorder

/** Starts crash recording before any activity, service or background thread runs. */
class LumenApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashRecorder.install(this)
        // Reading the system's exit records can take a moment, so it stays off the start path.
        Thread({ CrashRecorder.recordExitReasons(this) }, "exit-reasons").apply { isDaemon = true }.start()
    }
}
