package com.lumen.app

import android.app.Application
import com.lumen.core.vpn.CrashRecorder
import com.lumen.core.vpn.StartupTrace

/** Starts crash recording before any activity, service or background thread runs. */
class LumenApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        StartupTrace.begin(this)
        StartupTrace.watchMainThread(20_000)
        CrashRecorder.install(this)
        // Reading the system's exit records can take a moment, so it stays off the start path.
        Thread({ CrashRecorder.recordExitReasons(this) }, "exit-reasons").apply { isDaemon = true }.start()
    }
}
