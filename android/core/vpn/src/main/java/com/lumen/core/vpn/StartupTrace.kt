package com.lumen.core.vpn

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.StrictMode
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach

/**
 * Timeline of one app start. Every line reads "+<ms since process start>  <event>". The timeline is
 * written to startup-trace.txt in the log folder and copied into the diagnostics export under
 * "=== Startup ===". Marks are appended on a background thread, so tracing never blocks the start.
 */
object StartupTrace {
    private const val TAG = "LumenStartup"
    private const val FILE_NAME = "startup-trace.txt"
    private const val MAX_EMISSIONS_PER_FLOW = 20
    private const val MAX_MAIN_THREAD_VIOLATIONS = 300

    private val writer: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "startup-trace").apply { isDaemon = true }
    }

    @Volatile private var origin: Long = 0L
    @Volatile private var file: File? = null
    @Volatile private var violations = 0

    /** Call first thing in Application.onCreate. */
    fun begin(context: Context) {
        val app = context.applicationContext ?: context
        origin = runCatching { Process.getStartUptimeMillis() }.getOrDefault(SystemClock.uptimeMillis())
        val target = File(VpnLogBus.logDirectory(app), FILE_NAME)
        file = target
        writer.execute {
            runCatching {
                target.parentFile?.mkdirs()
                target.writeText("")
            }
        }
        mark("Application.onCreate")
    }

    fun mark(event: String) {
        val line = "+%6d ms  %s".format(SystemClock.uptimeMillis() - origin, event)
        Log.i(TAG, line)
        val target = file ?: return
        writer.execute { runCatching { target.appendText(line + "\n") } }
    }

    /** Runs [block] and records how long it took. */
    /** Inline so that suspend calls can be made inside [block]. */
    inline fun <T> time(event: String, block: () -> T): T {
        val started = System.nanoTime()
        try {
            return block()
        } finally {
            elapsed(event, started)
        }
    }

    fun elapsed(event: String, startedNanos: Long) {
        mark("$event took ${(System.nanoTime() - startedNanos) / 1_000_000} ms")
    }

    /**
     * Reports disk and network work done on the main thread for [durationMs] after start.
     * Each violation becomes a timeline line with the stack location where it happened.
     */
    fun watchMainThread(durationMs: Long) {
        val builder = StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .detectDiskWrites()
            .detectNetwork()
        if (Build.VERSION.SDK_INT >= 28) {
            builder.penaltyListener(writer) { violation ->
                if (violations++ < MAX_MAIN_THREAD_VIOLATIONS) {
                    val where = violation.stackTrace
                        .filter { it.className.startsWith("com.lumen") }
                        .take(3)
                        .joinToString(" <- ") { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                    mark("MAIN THREAD ${violation.javaClass.simpleName} at ${where.ifEmpty { "?" }}")
                }
            }
        } else {
            builder.penaltyLog()
        }
        StrictMode.setThreadPolicy(builder.build())
        Handler(Looper.getMainLooper()).postDelayed({
            StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.LAX)
            mark("main thread watch ended (${violations} violations)")
        }, durationMs)
    }

    fun read(context: Context): String = runCatching {
        File(VpnLogBus.logDirectory(context.applicationContext ?: context), FILE_NAME).readText()
    }.getOrDefault("(no startup trace)")
}

/** Logs the first emissions of a flow with their size, so repeated re-emission during start is visible. */
fun <T> Flow<T>.traceEmissions(label: String, sizeOf: (T) -> Int): Flow<T> {
    var count = 0
    return onEach { value ->
        count++
        when {
            count <= 20 -> StartupTrace.mark("$label emission #$count (size ${sizeOf(value)})")
            count == 21 -> StartupTrace.mark("$label: further emissions not logged")
        }
    }
}
