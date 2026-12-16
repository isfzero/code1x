package com.lumen.core.vpn

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps a record of every way this app's processes can die, so a report can show what happened.
 *
 * - Java and Kotlin crashes: the uncaught-exception handler writes the stack trace to the log
 *   and to a file. This runs in every process of the app, including the Tor processes.
 * - Everything else (ANR, native crash, low memory, killed by the system): on Android 11 and
 *   newer the system keeps a record of each process exit. On the next start those records are
 *   written to the log, and ANR and native-crash traces are saved to a file.
 *
 * Crash and exit files live in the log directory, so clearing the logs or the two-day purge
 * removes them too.
 */
object CrashRecorder {
    private const val TOR_TAIL_LINES = 120

    private const val PREFS = "crash_recorder"
    private const val KEY_LAST_EXIT = "last_exit_ts"
    private const val MAX_TRACE_BYTES = 256 * 1024
    private const val MAX_CRASH_CHARS = 60_000
    private const val EXPORT_CHARS = 200_000
    private const val EXPORT_LOG_ENTRIES = 1_000

    const val CRASH_PREFIX = "crash_"
    const val EXIT_PREFIX = "exit_"

    /** Records every uncaught exception of this process, then hands it to the previous handler. */
    fun install(context: Context) {
        val app = context.applicationContext ?: context
        VpnLogBus.init(app)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            record(app, thread.name, error)
            previous?.uncaughtException(thread, error)
        }
    }

    /** Writes one uncaught exception to the log and to a crash file. Never throws. */
    fun record(context: Context, threadName: String, error: Throwable) {
        runCatching {
            val app = context.applicationContext ?: context
            VpnLogBus.init(app)
            VpnLogBus.error(
                "CRASH",
                "Uncaught exception on $threadName: ${error.javaClass.name}: ${error.message.orEmpty()}",
                error
            )
            // The log line must reach the disk before the process dies.
            VpnLogBus.flushPersisted(1_500)
            val text = buildString {
                appendLine("Crash time: ${formatTime(System.currentTimeMillis())}")
                appendLine("Process: pid ${Process.myPid()}")
                appendLine("Thread: $threadName")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                appendLine()
                appendLine(error.stackTraceToString())
            }
            writeFile(app, "$CRASH_PREFIX${fileStamp(System.currentTimeMillis())}_${Process.myPid()}.txt", text.take(MAX_CRASH_CHARS))
        }
    }

    /**
     * Writes the process exits the system recorded since the last start: each one to the log,
     * and the trace of ANR and native crashes to a file. Runs at most once per exit.
     */
    @SuppressLint("NewApi")
    fun recordExitReasons(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        val app = context.applicationContext ?: context
        runCatching {
            VpnLogBus.init(app)
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val last = prefs.getLong(KEY_LAST_EXIT, 0L)
            val manager = app.getSystemService(ActivityManager::class.java)
            val exits = manager.getHistoricalProcessExitReasons(app.packageName, 0, 50)
            var newest = last
            for (info in exits.sortedBy { it.timestamp }) {
                if (info.timestamp <= last) continue
                newest = maxOf(newest, info.timestamp)
                val reason = exitReasonName(info.reason)
                val description = info.description.orEmpty()
                VpnLogBus.warning(
                    "EXIT",
                    "Process ${info.processName} ended: $reason (status ${info.status}, " +
                        "importance ${info.importance})" + if (description.isNotBlank()) ": $description" else ""
                )
                if (info.reason == ApplicationExitInfo.REASON_ANR ||
                    info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                ) {
                    val trace = info.traceInputStream?.use { readCapped(it) }
                    if (!trace.isNullOrBlank()) {
                        writeFile(app, "$EXIT_PREFIX${fileStamp(info.timestamp)}_${info.pid}_$reason.txt", trace)
                    }
                }
            }
            prefs.edit().putLong(KEY_LAST_EXIT, newest).apply()
        }
    }

    /**
     * Everything the user sends: every crash and exit file, then the recent log. Keeps the end
     * of the text when it is too long, because the newest lines matter most.
     */
    fun diagnostics(context: Context): String {
        val app = context.applicationContext ?: context
        VpnLogBus.flushPersisted(1_500)
        val records = VpnLogBus.logDirectory(app).listFiles { file ->
            file.isFile && (file.name.startsWith(CRASH_PREFIX) || file.name.startsWith(EXIT_PREFIX))
        }.orEmpty().sortedBy { it.name }.joinToString("\n\n") { file ->
            "=== ${file.name} ===\n" + runCatching { file.readText() }.getOrDefault("")
        }
        val log = VpnLogBus.exportText(EXPORT_LOG_ENTRIES)
        // Tor goes last: the export keeps the end of the text, and the Tor section is the part that is needed.
        // The version header is kept outside the truncation so every export says which build produced it.
        val header = "=== App ===\nVersion: ${appVersionLabel(app)}\n\n" +
            "=== Startup ===\n" + StartupTrace.read(app) + "\n\n"
        val body = (records + "\n\n=== Log ===\n" + log + "\n\n" + torDiagnostics(app))
            .takeLast(EXPORT_CHARS - header.length)
        return header + body
    }

    private fun appVersionLabel(app: Context): String = runCatching {
        @Suppress("DEPRECATION")
        val info = app.packageManager.getPackageInfo(app.packageName, 0)
        @Suppress("DEPRECATION")
        "${info.versionName} (build ${info.versionCode})"
    }.getOrDefault("unknown")

    /**
     * The Tor side of the diagnostics: per slot, its state, the torrc it ran with, and the last lines
     * of its output. This is where Tor's own reason for a stall (for example a pluggable transport
     * refusing a proxy) is written.
     */
    private fun torDiagnostics(app: Context): String = buildString {
        appendLine("=== Tor ===")
        for (slot in 0 until com.lumen.core.vpn.tor.TorSidecar.MAX_PARALLEL) {
            val dir = com.lumen.core.vpn.tor.TorRunnerService.slotDir(app, slot)
            if (!dir.isDirectory) continue
            appendLine("--- slot $slot ---")
            appendLine("state: " + runCatching { File(dir, "runner.state").readText().trim() }.getOrDefault("none"))
            runCatching { File(dir, "torrc").readText() }.getOrNull()?.let {
                appendLine("torrc:")
                appendLine(it.trimEnd())
            }
            for (name in listOf("stdout.log", "tor.log")) {
                val lines = runCatching { File(dir, name).readLines() }.getOrDefault(emptyList())
                if (lines.isEmpty()) continue
                appendLine("$name (last ${minOf(lines.size, TOR_TAIL_LINES)} lines):")
                lines.takeLast(TOR_TAIL_LINES).forEach { appendLine(it) }
            }
        }
    }

    private fun writeFile(context: Context, name: String, text: String) {
        val dir = VpnLogBus.logDirectory(context).apply { mkdirs() }
        File(dir, name).writeText(text)
    }

    private fun readCapped(input: InputStream): String {
        val buffer = ByteArray(MAX_TRACE_BYTES)
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read < 0) break
            total += read
        }
        return String(buffer, 0, total, Charsets.UTF_8)
    }

    @SuppressLint("NewApi")
    private fun exitReasonName(code: Int): String = when (code) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        else -> "REASON_$code"
    }

    private fun formatTime(timestamp: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestamp))

    private fun fileStamp(timestamp: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timestamp))
}
