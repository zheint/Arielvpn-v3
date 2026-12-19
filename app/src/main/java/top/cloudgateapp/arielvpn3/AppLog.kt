package top.cloudgateapp.arielvpn3

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** In-memory ring buffer of core + app log lines for the Log screen. */
object AppLog {
    private const val MAX_LINES = 500
    private val lines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(tag: String, message: String) {
        val line = "${timeFormat.format(Date())} [$tag] $message"
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    fun i(tag: String, message: String) {
        Log.i(tag, message)
        add(tag, message)
    }

    fun w(tag: String, message: String, error: Throwable? = null) {
        if (error != null) Log.w(tag, message, error) else Log.w(tag, message)
        add(tag, if (error != null) "$message: ${error.message}" else message)
    }

    fun e(tag: String, message: String, error: Throwable? = null) {
        if (error != null) Log.e(tag, message, error) else Log.e(tag, message)
        add(tag, if (error != null) "$message: ${error.message}" else message)
    }

    @Synchronized
    fun dump(): String =
        if (lines.isEmpty()) "(log မရှိသေးပါ)" else lines.joinToString("\n")

    @Synchronized
    fun clear() {
        lines.clear()
    }
}
