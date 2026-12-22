package com.example.core.util

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight local crash recorder that captures uncaught exceptions into app-private storage
 * so the user can view and copy the exact stack trace on the next app launch.
 */
object CrashReportStore {

    private const val TAG = "RayCrash"
    private const val FILE_NAME = "last_crash_report.txt"
    private const val MAX_REPORT_CHARS = 16_000

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val report = buildReport(threadName = thread.name, throwable = throwable)
                Log.e(TAG, report)
                writeReport(appContext, report)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun readLastReport(context: Context): String? = runCatching {
        val file = reportFile(context)
        if (!file.exists() || file.length() <= 0L) return@runCatching null
        file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull()

    fun clear(context: Context) {
        runCatching {
            val file = reportFile(context)
            if (file.exists()) file.delete()
        }
    }

    internal fun buildReport(
        threadName: String,
        throwable: Throwable,
        timestampMs: Long = System.currentTimeMillis()
    ): String {
        val stack = StringWriter().use { sw ->
            PrintWriter(sw).use { pw ->
                throwable.printStackTrace(pw)
            }
            sw.toString()
        }
        val dateText = runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(timestampMs))
        }.getOrDefault(timestampMs.toString())

        val raw = buildString {
            appendLine("Time: $dateText")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("Thread: $threadName")
            appendLine("Error: ${throwable::class.java.name}: ${throwable.message.orEmpty()}")
            appendLine()
            append(stack)
        }
        return if (raw.length > MAX_REPORT_CHARS) raw.take(MAX_REPORT_CHARS) + "\n... [truncated]" else raw
    }

    private fun writeReport(context: Context, content: String) {
        val file = reportFile(context)
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
    }

    private fun reportFile(context: Context): File = File(context.filesDir, FILE_NAME)
}
