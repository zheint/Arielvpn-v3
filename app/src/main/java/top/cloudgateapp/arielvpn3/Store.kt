package top.cloudgateapp.arielvpn3

import android.content.Context
import java.io.File

/** App-private storage: session in SharedPreferences, config in a file. */
object Store {
    private const val PREFS = "arielvpn3"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var token: String?
        get() = prefs(appContext).getString("token", null)
        set(value) = prefs(appContext).edit().putString("token", value).apply()

    var voucher: String?
        get() = prefs(appContext).getString("voucher", null)
        set(value) = prefs(appContext).edit().putString("voucher", value).apply()

    var name: String
        get() = prefs(appContext).getString("name", "") ?: ""
        set(value) = prefs(appContext).edit().putString("name", value).apply()

    var expires: Long
        get() = prefs(appContext).getLong("expires", 0L)
        set(value) = prefs(appContext).edit().putLong("expires", value).apply()

    var daysLeft: Int
        get() = prefs(appContext).getInt("days_left", 0)
        set(value) = prefs(appContext).edit().putInt("days_left", value).apply()

    /** Epoch millis of the last successful /api/status or /api/login. */
    var lastStatusOk: Long
        get() = prefs(appContext).getLong("last_status_ok", 0L)
        set(value) = prefs(appContext).edit().putLong("last_status_ok", value).apply()

    var nodeCount: Int
        get() = prefs(appContext).getInt("node_count", 0)
        set(value) = prefs(appContext).edit().putInt("node_count", value).apply()

    var fallbackDeviceId: String?
        get() = prefs(appContext).getString("fallback_device_id", null)
        set(value) = prefs(appContext).edit().putString("fallback_device_id", value).apply()

    /**
     * User has been to the battery-settings screen and come back.
     * MIUI "No restrictions" does not set
     * PowerManager.isIgnoringBatteryOptimizations, so without this the
     * battery button would never disappear on Mi phones. Device-level:
     * deliberately not cleared by clearSession().
     */
    var batteryStepDone: Boolean
        get() = prefs(appContext).getBoolean("battery_step_done", false)
        set(value) = prefs(appContext).edit().putBoolean("battery_step_done", value).apply()

    fun saveSession(token: String, name: String, expires: Long, daysLeft: Int) {
        prefs(appContext).edit()
            .putString("token", token)
            .putString("name", name)
            .putLong("expires", expires)
            .putInt("days_left", daysLeft)
            .putLong("last_status_ok", System.currentTimeMillis())
            .apply()
    }

    fun clearSession() {
        prefs(appContext).edit()
            .remove("token")
            .remove("voucher")
            .remove("name")
            .remove("expires")
            .remove("days_left")
            .remove("last_status_ok")
            .apply()
        configFile().delete()
    }

    fun configFile(): File = File(appContext.filesDir, "config.json")

    fun saveConfig(json: String) {
        configFile().writeText(json)
    }

    fun cachedConfig(): String? {
        val file = configFile()
        if (!file.exists()) return null
        val text = runCatching { file.readText() }.getOrNull()
        return text?.takeIf { it.isNotBlank() }
    }

    lateinit var appContext: Context

    fun init(context: Context) {
        appContext = context.applicationContext
    }
}
