package top.cloudgateapp.arielvpn3

import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * Backend API client (HttpURLConnection + org.json, no extra dependency).
 * Every call tries the primary domain, then the fallback domain.
 * Must be called from a background thread.
 */
object Api {
    private const val TAG = "Api"
    private val BASES = listOf(
        "https://login.joyjoybb.com",
        "https://v3.cloudgateapp.top",
        "https://a3.aariel.website",
        "https://api3.cloudgateapp.top",
    )
    private const val TIMEOUT_MS = 10_000
    const val APP_VERSION = "1.1.2"

    sealed class Result {
        data class Success(val json: JSONObject) : Result()
        /** Backend answered with an error code, e.g. invalid_code. */
        data class ApiError(val code: String, val httpStatus: Int) : Result()
        /** No domain could be reached at all. */
        object NetworkError : Result()
    }

    fun login(voucher: String): Result = post(
        "/api/login",
        JSONObject()
            .put("voucher", voucher)
            .put("device_id", DeviceId.get())
            .put("app_version", APP_VERSION),
    )

    fun status(token: String): Result = post(
        "/api/status",
        JSONObject()
            .put("token", token)
            .put("device_id", DeviceId.get()),
    )

    fun singbox(token: String): Result = post(
        "/api/singbox",
        JSONObject()
            .put("token", token)
            .put("device_id", DeviceId.get()),
    )

    private fun post(path: String, body: JSONObject): Result {
        var lastApiError: Result.ApiError? = null
        for (base in BASES) {
            try {
                val result = postOnce(base + path, body)
                when (result) {
                    is Result.Success -> return result
                    is Result.ApiError -> {
                        // Auth/business errors are definitive: do not retry
                        // on the fallback domain (avoids double rate-limit
                        // counting on login). 5xx may be domain-specific.
                        if (result.httpStatus in 400..499) return result
                        lastApiError = result
                    }
                    is Result.NetworkError -> Unit
                }
            } catch (e: Exception) {
                Log.w(TAG, "POST $path via $base failed: ${e.message}")
            }
        }
        return lastApiError ?: Result.NetworkError
    }

    private fun postOnce(url: String, body: JSONObject): Result {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            val payload = body.toString().toByteArray(Charsets.UTF_8)
            connection.setFixedLengthStreamingMode(payload.size)
            connection.outputStream.use { it.write(payload) }

            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.let {
                BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use { reader -> reader.readText() }
            } ?: ""
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (status in 200..299 && json != null && json.optBoolean("ok", false)) {
                return Result.Success(json)
            }
            val code = json?.optString("error")?.takeIf { it.isNotBlank() }
                ?: json?.optString("code")?.takeIf { it.isNotBlank() }
                ?: "http_$status"
            return Result.ApiError(code, status)
        } finally {
            connection.disconnect()
        }
    }
}

/** Burmese user-facing message for a backend error code. */
fun burmeseError(code: String): String = when (code) {
    "invalid_code" -> "code မှားနေပါတယ်"
    "device_mismatch" -> "ဒီ code က တခြားဖုန်းမှာ သုံးထားပြီးပါပြီ"
    "expired" -> "သက်တမ်းကုန်သွားပါပြီ"
    "disabled" -> "ဒီ code ကို ပိတ်ထားပါတယ်"
    "upstream_unavailable", "no_nodes" -> "server ဘက်က အဆင်မပြေသေးပါ၊ ခဏနေမှ ပြန်စမ်းကြည့်ပါ"
    else -> "အဆင်မပြေပါ၊ ပြန်စမ်းကြည့်ပါ"
}

const val NETWORK_ERROR_MM = "အင်တာနက် မရပါ၊ ပြန်စမ်းကြည့်ပါ"
