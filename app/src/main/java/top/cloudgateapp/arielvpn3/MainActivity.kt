package top.cloudgateapp.arielvpn3

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Single Activity, plain Views (lowest compile risk - no Compose).
 * Burmese UI: voucher login, then one big Connect/Disconnect button.
 * No profile/import/server-list/settings UI by design.
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var loginLayout: LinearLayout
    private lateinit var homeLayout: LinearLayout
    private lateinit var voucherInput: EditText
    private lateinit var loginButton: Button
    private lateinit var loginMessage: TextView
    private lateinit var nameText: TextView
    private lateinit var daysText: TextView
    private lateinit var announcementText: TextView
    private lateinit var connectButton: PowerButton
    private lateinit var powerLabel: TextView
    private lateinit var statusText: TextView
    private lateinit var batteryButton: Button
    private lateinit var settingsLayout: LinearLayout
    private lateinit var splitLayout: LinearLayout
    private lateinit var gearButton: Button
    private lateinit var splitSettingsButton: Button
    private lateinit var splitSearch: EditText
    private lateinit var splitList: LinearLayout
    private lateinit var splitNote: TextView
    private lateinit var headerLogo: ImageView
    private lateinit var headerTitle: TextView

    private data class AppEntry(val pkg: String, val label: String, val icon: Drawable?)
    private var cachedApps: List<AppEntry>? = null
    private var splitLoading = false

    private var busy = false
    private var lastAnnouncementRendered: String? = null
    private var lastStatus: VpnState.Status? = null
    private var pendingConnectAfterVpnPermission = false
    private var pendingConnectAfterNotificationPermission = false
    private var batterySettingsOpened = false
    private var announcementRefreshInFlight = false
    private var lastBatteryCheckMs = 0L
    private var cachedBatteryUnrestricted = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshHomeState()
            handler.postDelayed(this, 500)
        }
    }

    // Announcement refresh onResume + Connect press only (no timer).
    private fun refreshAnnouncement() {
        val token = Store.token
        if (token.isNullOrBlank() || announcementRefreshInFlight) return
        if (!::homeLayout.isInitialized || homeLayout.visibility != View.VISIBLE) return
        announcementRefreshInFlight = true
        Thread {
            val result = Api.status(token)
            runOnUiThread {
                announcementRefreshInFlight = false
                if (result is Api.Result.Success) {
                    saveSession(result.json)
                    refreshHomeState()
                }
                // Errors ignored: keep showing last announcement.
            }
        }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingConnectAfterVpnPermission =
            savedInstanceState?.getBoolean(KEY_PENDING_CONNECT, false) ?: false
        Store.init(this)
        setContentView(buildUi())
        if (!Store.importLink.isNullOrBlank()) {
            showHome()
        } else if (Store.token.isNullOrBlank()) {
            showLogin(null)
        } else {
            showHome()
            checkStatusOnLaunch()
        }
        handleDebugIntent(intent)
    }

    // ---- Debug/CI self-test hook (debuggable builds only) ----
    // adb shell am start -n top.cloudgateapp.arielvpn3/.MainActivity \
    //   --es voucher ARIEL-XXXX-XXXX-XXXX --ez autoconnect true \
    //   --ez selftest true --es device_id emulator-ci-fixed
    // Logs "SELFTEST OK ..." / "SELFTEST FAIL ..." to logcat + AppLog.
    // Release APKs are not debuggable, so this is inert for customers.
    private fun handleDebugIntent(intent: Intent?) {
        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable || intent == null) return
        val voucher = intent.getStringExtra("voucher")?.trim()?.uppercase()
        val autoconnect = intent.getBooleanExtra("autoconnect", false)
        val selftest = intent.getBooleanExtra("selftest", false)
        if (voucher.isNullOrEmpty() && !autoconnect && !selftest) return
        intent.getStringExtra("device_id")?.takeIf { it.isNotBlank() }?.let {
            DeviceId.debugOverride = it
        }
        if (selftest) {
            // Prove split-tunnel exclude_package injection is accepted by
            // the core while this app's own traffic still uses the tunnel.
            Store.splitPackages = setOf("com.android.chrome")
            AppLog.i("SELFTEST", "split selection set: com.android.chrome")
        }
        AppLog.i("SELFTEST", "START voucher=${!voucher.isNullOrEmpty()} autoconnect=$autoconnect selftest=$selftest")
        Thread {
            val baselineIp = if (selftest) selfTestTraceIp() else null
            AppLog.i("SELFTEST", "baseline ip=$baselineIp")
            if (!voucher.isNullOrEmpty()) {
                when (val result = Api.login(voucher)) {
                    is Api.Result.Success -> runOnUiThread {
                        Store.voucher = voucher
                        saveSession(result.json)
                        showHome()
                        AppLog.i("SELFTEST", "login OK")
                        if (autoconnect) onConnectClicked()
                    }
                    is Api.Result.ApiError ->
                        AppLog.e("SELFTEST", "FAIL login api error ${result.code}")
                    is Api.Result.NetworkError ->
                        AppLog.e("SELFTEST", "FAIL login network error")
                }
            } else if (autoconnect) {
                runOnUiThread { onConnectClicked() }
            }
            if (selftest) runSelfTest(baselineIp)
        }.start()
    }

    private fun runSelfTest(baselineIp: String?) {
        val deadline = System.currentTimeMillis() + 90_000
        while (System.currentTimeMillis() < deadline &&
            VpnState.status != VpnState.Status.STARTED
        ) {
            if (VpnState.status == VpnState.Status.ERROR) {
                AppLog.e("SELFTEST", "FAIL vpn error ${VpnState.errorMessage}")
                return
            }
            Thread.sleep(1000)
        }
        if (VpnState.status != VpnState.Status.STARTED) {
            AppLog.e("SELFTEST", "FAIL vpn not started status=${VpnState.status}")
            return
        }
        AppLog.i("SELFTEST", "vpn STARTED, fetching through tunnel")
        var lastReason = "no attempt"
        repeat(6) { attempt ->
            Thread.sleep(if (attempt == 0) 3000 else 5000)
            val google = selfTestHttpCode("https://www.google.com/generate_204")
            val facebook = selfTestHttpCode("https://www.facebook.com/")
            val ip = selfTestTraceIp()
            AppLog.i(
                "SELFTEST",
                "attempt=${attempt + 1} google=$google facebook=$facebook ip=$ip baseline=$baselineIp",
            )
            val ipChanged = baselineIp.isNullOrBlank() || (!ip.isNullOrBlank() && ip != baselineIp)
            if (google == 204 && facebook in 200..399 && ipChanged) {
                AppLog.i("SELFTEST", "OK google=$google facebook=$facebook ip=$ip baseline=$baselineIp")
                return
            }
            lastReason = "google=$google facebook=$facebook ip=$ip baseline=$baselineIp"
        }
        AppLog.e("SELFTEST", "FAIL $lastReason")
    }

    private fun selfTestHttpCode(url: String): Int = runCatching {
        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", "Arielvpn-v3-selftest")
        try {
            conn.responseCode
        } finally {
            conn.disconnect()
        }
    }.onFailure { AppLog.w("SELFTEST", "fetch $url failed: ${it.message}") }
        .getOrDefault(-1)

    private fun selfTestTraceIp(): String? = runCatching {
        val conn = java.net.URL("https://www.cloudflare.com/cdn-cgi/trace")
            .openConnection() as java.net.HttpURLConnection
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        try {
            conn.inputStream.bufferedReader().readText()
                .lineSequence()
                .firstOrNull { it.startsWith("ip=") }
                ?.removePrefix("ip=")
                ?.trim()
        } finally {
            conn.disconnect()
        }
    }.onFailure { AppLog.w("SELFTEST", "trace failed: ${it.message}") }
        .getOrNull()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PENDING_CONNECT, pendingConnectAfterVpnPermission)
    }

    override fun onResume() {
        super.onResume()
        if (batterySettingsOpened) {
            // Back from battery settings: verify for real, never hide
            // on tap/return alone (owner rule). Button disappears
            // only when unrestricted is actually detected.
            batterySettingsOpened = false
            lastBatteryCheckMs = 0L
            if (::statusText.isInitialized && !busy && !VpnState.isBusy) {
                statusText.text = if (isBatteryUnrestricted()) {
                    "Battery restriction ပိတ်ပြီးပါပြီ"
                } else {
                    "Battery restriction မပိတ်ရသေးပါ။ ခလုတ်နှိပ်ပြီး No restrictions ကို ရွေးပေးပါ"
                }
            }
            refreshHomeState()
        }
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
        refreshAnnouncement()
    }

    override fun onPause() {
        handler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    // ---- UI construction ----

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics,
    ).toInt()


    private fun telegramContactButton(): Button = Button(this).apply {
        text = "Telegram မှ ဆက်သွယ်ရန် @arielvpnservice"
        textSize = 15f
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16) }
        setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://t.me/arielvpnservice")))
            } catch (e: Exception) {
                AppLog.e("MainActivity", "telegram link open failed: ${e.message}")
            }
        }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(40), dp(24), dp(24))
        }

        headerLogo = ImageView(this).apply {
            setImageResource(R.mipmap.ic_launcher)
            layoutParams = LinearLayout.LayoutParams(dp(120), dp(120))
        }
        root.addView(headerLogo)

        headerTitle = TextView(this).apply {
            text = "Arielvpn-v3"
            textSize = 26f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(24))
        }
        root.addView(headerTitle)

        // Login section
        loginLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        loginLayout.addView(TextView(this).apply {
            text = "Voucher code ထည့်ပါ"
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        })
        voucherInput = EditText(this).apply {
            hint = "ARIEL-XXXX-XXXX-XXXX"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            gravity = Gravity.CENTER
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        loginLayout.addView(voucherInput)
        loginButton = Button(this).apply {
            text = "ဝင်ရန်"
            textSize = 18f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(56),
            ).apply { topMargin = dp(16) }
            setOnClickListener { onLoginClicked() }
        }
        loginLayout.addView(loginButton)
        loginMessage = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.rgb(183, 28, 28))
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        loginLayout.addView(loginMessage)
        // Secondary generic import (own sub/config link). Voucher stays primary.
        loginLayout.addView(Button(this).apply {
            text = "Sub link ဖြင့် ဝင်ရန်"
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(24) }
            setOnClickListener { showImportDialog() }
        })
        loginLayout.addView(telegramContactButton())
        root.addView(loginLayout)

        // Home section
        homeLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        nameText = TextView(this).apply {
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        homeLayout.addView(nameText)
        daysText = TextView(this).apply {
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(28))
        }
        homeLayout.addView(daysText)
        announcementText = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(7, 20, 38))
            setBackgroundColor(Color.rgb(254, 243, 199))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(20) }
            visibility = View.GONE
            movementMethod = LinkMovementMethod.getInstance()
            highlightColor = Color.TRANSPARENT
        }
        homeLayout.addView(announcementText)
        connectButton = PowerButton(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(200), dp(200))
            contentDescription = "ချိတ်ရန်"
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                onConnectClicked()
            }
        }
        homeLayout.addView(connectButton)
        powerLabel = TextView(this).apply {
            text = "ချိတ်ရန်"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
        }
        homeLayout.addView(powerLabel)
        statusText = TextView(this).apply {
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(8))
        }
        homeLayout.addView(statusText)
        batteryButton = Button(this).apply {
            text = "Battery restriction ပိတ်ပေးပါ"
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52),
            ).apply { topMargin = dp(12); bottomMargin = dp(12) }
            visibility = View.GONE
            setOnClickListener { onBatteryClicked() }
        }
        homeLayout.addView(batteryButton)
        homeLayout.addView(telegramContactButton())
        root.addView(homeLayout)

        // Settings section (gear top-right): split tunnel, log, logout.
        settingsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        settingsLayout.addView(TextView(this).apply {
            text = "Settings"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(20))
        })
        splitSettingsButton = Button(this).apply {
            text = "App ရွေးရန် (Split Tunnel)"
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(60),
            ).apply { bottomMargin = dp(14) }
            setOnClickListener { showSplitTunnel() }
        }
        settingsLayout.addView(splitSettingsButton)
        settingsLayout.addView(Button(this).apply {
            text = "Log ကြည့်ရန်"
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(60),
            ).apply { bottomMargin = dp(14) }
            setOnClickListener { showLogDialog() }
        })
        settingsLayout.addView(Button(this).apply {
            text = "Code ပြောင်းရန် / ထွက်ရန်"
            textSize = 17f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(60),
            ).apply { bottomMargin = dp(14) }
            setOnClickListener { onLogoutClicked() }
        })
        settingsLayout.addView(Button(this).apply {
            text = "← ပြန်သွားရန်"
            textSize = 15f
            setOnClickListener { showHome() }
        })
        root.addView(settingsLayout)

        // Split tunnel app picker.
        splitLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        splitLayout.addView(TextView(this).apply {
            text = "App ရွေးရန် (Split Tunnel)"
            textSize = 21f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        })
        splitLayout.addView(TextView(this).apply {
            text = "ရွေးထားတဲ့ app တွေက VPN မဖြတ်ဘဲ direct သွားပါမယ်။ ကျန်တာ အရင်အတိုင်း VPN သွားပါမယ်။"
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(12))
        })
        splitSearch = EditText(this).apply {
            hint = "App ရှာရန်"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 16f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {
                    renderSplitList()
                }
                override fun afterTextChanged(s: Editable?) {}
            })
        }
        splitLayout.addView(splitSearch)
        splitNote = TextView(this).apply {
            text = "ပြောင်းပြီးရင် ပြန်ချိတ်ပေးပါ"
            textSize = 15f
            setTextColor(Color.rgb(183, 28, 28))
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(12))
        }
        splitLayout.addView(splitNote)
        splitList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        splitLayout.addView(splitList)
        splitLayout.addView(Button(this).apply {
            text = "← Settings သို့ ပြန်သွားရန်"
            textSize = 15f
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(16); gravity = Gravity.CENTER_HORIZONTAL }
            setOnClickListener { showSettings() }
        })
        root.addView(splitLayout)

        val scroll = ScrollView(this).apply { addView(root) }
        gearButton = Button(this).apply {
            text = "⚙"
            textSize = 26f
            contentDescription = "Settings"
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56)).apply {
                gravity = Gravity.TOP or Gravity.END
                topMargin = dp(10)
                marginEnd = dp(10)
            }
            setOnClickListener { showSettings() }
        }
        return FrameLayout(this).apply {
            addView(scroll, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ))
            addView(gearButton)
        }
    }

    private fun showLogin(message: String?) {
        loginLayout.visibility = View.VISIBLE
        homeLayout.visibility = View.GONE
        if (::settingsLayout.isInitialized) settingsLayout.visibility = View.GONE
        if (::splitLayout.isInitialized) splitLayout.visibility = View.GONE
        if (::gearButton.isInitialized) gearButton.visibility = View.GONE
        if (::headerLogo.isInitialized) headerLogo.visibility = View.VISIBLE
        if (::headerTitle.isInitialized) headerTitle.visibility = View.VISIBLE
        loginMessage.text = message ?: ""
        loginButton.isEnabled = true
        busy = false
    }

    private fun showHome() {
        loginLayout.visibility = View.GONE
        homeLayout.visibility = View.VISIBLE
        if (::settingsLayout.isInitialized) settingsLayout.visibility = View.GONE
        if (::splitLayout.isInitialized) splitLayout.visibility = View.GONE
        if (::gearButton.isInitialized) gearButton.visibility = View.VISIBLE
        if (::headerLogo.isInitialized) headerLogo.visibility = View.VISIBLE
        if (::headerTitle.isInitialized) headerTitle.visibility = View.VISIBLE
        nameText.text = Store.name
        daysText.text = if (!Store.importLink.isNullOrBlank()) "ကိုယ်ပိုင် sub link" else "သက်တမ်း ${Store.daysLeft} ရက် ကျန်ပါတယ်"
        refreshHomeState()
    }


    private fun showSettings() {
        loginLayout.visibility = View.GONE
        homeLayout.visibility = View.GONE
        splitLayout.visibility = View.GONE
        settingsLayout.visibility = View.VISIBLE
        gearButton.visibility = View.GONE
        headerLogo.visibility = View.GONE
        headerTitle.visibility = View.GONE
        val count = Store.splitPackages.size
        splitSettingsButton.text = "App ရွေးရန် (Split Tunnel) · $count ခု"
    }

    private fun showSplitTunnel() {
        loginLayout.visibility = View.GONE
        homeLayout.visibility = View.GONE
        settingsLayout.visibility = View.GONE
        splitLayout.visibility = View.VISIBLE
        gearButton.visibility = View.GONE
        headerLogo.visibility = View.GONE
        headerTitle.visibility = View.GONE
        splitNote.text = if (VpnState.isConnected) {
            "အခု ချိတ်ထားပါတယ် — ပြောင်းပြီးရင် ဖြုတ်ပြီး ပြန်ချိတ်ပေးပါ"
        } else {
            "ပြောင်းပြီးရင် ပြန်ချိတ်ပေးပါ"
        }
        if (cachedApps == null && !splitLoading) {
            splitLoading = true
            splitList.removeAllViews()
            splitList.addView(TextView(this).apply {
                text = "App စာရင်း ယူနေသည်…"
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(0, dp(20), 0, dp(20))
            })
            Thread {
                val apps = loadLauncherApps()
                runOnUiThread {
                    splitLoading = false
                    cachedApps = apps
                    renderSplitList()
                }
            }.start()
        } else {
            renderSplitList()
        }
    }

    private fun loadLauncherApps(): List<AppEntry> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching {
            packageManager.queryIntentActivities(intent, 0)
        }.getOrDefault(emptyList())
        val byPkg = linkedMapOf<String, AppEntry>()
        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == packageName || byPkg.containsKey(pkg)) continue
            val label = runCatching { info.loadLabel(packageManager).toString() }
                .getOrDefault(pkg)
            val icon = runCatching { info.loadIcon(packageManager) }.getOrNull()
            byPkg[pkg] = AppEntry(pkg, label, icon)
        }
        AppLog.i("MainActivity", "split tunnel app list: ${byPkg.size} apps")
        return byPkg.values.toList()
    }

    private fun renderSplitList() {
        if (!::splitList.isInitialized) return
        val apps = cachedApps ?: return
        val selected = Store.splitPackages
        val query = if (::splitSearch.isInitialized) {
            splitSearch.text.toString().trim().lowercase()
        } else ""
        val filtered = apps.filter {
            query.isEmpty() || it.label.lowercase().contains(query) ||
                it.pkg.lowercase().contains(query)
        }.sortedWith(
            compareByDescending<AppEntry> { it.pkg in selected }
                .thenBy { it.label.lowercase() },
        )
        splitList.removeAllViews()
        if (filtered.isEmpty()) {
            splitList.addView(TextView(this).apply {
                text = "App မတွေ့ပါ"
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(0, dp(20), 0, dp(20))
            })
            return
        }
        for (app in filtered) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), dp(8), dp(6), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                )
            }
            row.addView(ImageView(this).apply {
                if (app.icon != null) setImageDrawable(app.icon)
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                    marginEnd = dp(12)
                }
            })
            row.addView(TextView(this).apply {
                text = app.label
                textSize = 16f
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            })
            val toggle = Switch(this).apply {
                isChecked = app.pkg in selected
                contentDescription = app.label
            }
            toggle.setOnCheckedChangeListener { _, isChecked ->
                onSplitToggled(app, isChecked, toggle)
            }
            row.addView(toggle)
            splitList.addView(row)
        }
    }

    private fun onSplitToggled(app: AppEntry, enable: Boolean, toggle: Switch) {
        val blocked = setOf(
            "com.facebook.katana", "com.facebook.orca", "com.facebook.lite",
            "com.instagram.android",
        )
        if (enable && app.pkg in blocked) {
            AlertDialog.Builder(this)
                .setTitle("သတိပေးချက်")
                .setMessage(
                    "${app.label} ကို direct ရွေးရင် VPN မဖြတ်တော့လို့ " +
                        "အင်တာနက် ပိတ်ခံထားရတဲ့နေရာမှာ သုံးမရဖြစ်နိုင်ပါတယ်။ " +
                        "တကယ် ရွေးမှာလား?",
                )
                .setPositiveButton("ရွေးမယ်") { _, _ -> saveSplitSelection(app.pkg, true) }
                .setNegativeButton("မရွေးတော့ပါ") { _, _ ->
                    toggle.setOnCheckedChangeListener(null)
                    toggle.isChecked = false
                    toggle.setOnCheckedChangeListener { _, checked ->
                        onSplitToggled(app, checked, toggle)
                    }
                }
                .setOnCancelListener {
                    toggle.setOnCheckedChangeListener(null)
                    toggle.isChecked = false
                    toggle.setOnCheckedChangeListener { _, checked ->
                        onSplitToggled(app, checked, toggle)
                    }
                }
                .show()
            return
        }
        saveSplitSelection(app.pkg, enable)
    }

    private fun saveSplitSelection(pkg: String, enable: Boolean) {
        val current = Store.splitPackages.toMutableSet()
        if (enable) current.add(pkg) else current.remove(pkg)
        Store.splitPackages = current
        AppLog.i("MainActivity", "split tunnel selection: ${current.size} app(s)")
        if (VpnState.isConnected) {
            splitNote.text = "ပြောင်းပြီးပါပြီ — ဖြုတ်ပြီး ပြန်ချိတ်ပေးပါ"
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            ::splitLayout.isInitialized && splitLayout.visibility == View.VISIBLE ->
                showSettings()
            ::settingsLayout.isInitialized && settingsLayout.visibility == View.VISIBLE ->
                showHome()
            else -> super.onBackPressed()
        }
    }

    /** Make URLs and bare domains (e.g. poker.medcloud.click) in the
     *  announcement tappable, opening the browser. */
    private fun linkifyAnnouncement(text: String): CharSequence {
        val pattern = Regex(
            """https?://[^\s]+|(?:[A-Za-z0-9-]+\.)+[A-Za-z]{2,}(?:/[^\s]*)?"""
        )
        val spannable = SpannableString(text)
        for (match in pattern.findAll(text)) {
            var end = match.range.last + 1
            // Trim trailing sentence punctuation from the link.
            while (end > match.range.first && text[end - 1] in ".,!?;:)]}\"'") end--
            if (end <= match.range.first) continue
            val raw = text.substring(match.range.first, end)
            val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw
            else "https://$raw"
            spannable.setSpan(object : ClickableSpan() {
                override fun onClick(widget: View) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (e: Exception) {
                        AppLog.e("MainActivity", "announcement link open failed: ${e.message}")
                    }
                }

                override fun updateDrawState(ds: TextPaint) {
                    ds.color = Color.rgb(21, 101, 192)
                    ds.isUnderlineText = true
                }
            }, match.range.first, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return spannable
    }

    private fun refreshHomeState() {
        if (!::homeLayout.isInitialized || homeLayout.visibility != View.VISIBLE) return
        if (::batteryButton.isInitialized) {
            batteryButton.visibility =
                if (isBatteryUnrestricted()) View.GONE else View.VISIBLE
        }
        nameText.text = Store.name
        daysText.text = if (!Store.importLink.isNullOrBlank()) "ကိုယ်ပိုင် sub link" else "သက်တမ်း ${Store.daysLeft} ရက် ကျန်ပါတယ်"
        if (::announcementText.isInitialized) {
            val announcement = Store.announcement.trim()
            if (announcement != lastAnnouncementRendered) {
                lastAnnouncementRendered = announcement
                announcementText.text =
                    if (announcement.isEmpty()) "" else linkifyAnnouncement("📢 $announcement")
            }
            announcementText.visibility = if (announcement.isEmpty()) View.GONE else View.VISIBLE
        }
        val status = VpnState.status
        if (status != lastStatus) {
            // Haptic on real state transitions only.
            when (status) {
                VpnState.Status.STARTED -> connectButton.performHapticFeedback(
                    if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
                    else HapticFeedbackConstants.LONG_PRESS,
                )
                VpnState.Status.ERROR -> connectButton.performHapticFeedback(
                    if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.REJECT
                    else HapticFeedbackConstants.LONG_PRESS,
                )
                else -> Unit
            }
            lastStatus = status
        }
        when (status) {
            VpnState.Status.STARTED -> {
                connectButton.setPowerState(PowerButton.State.ON)
                powerLabel.text = "ဖြုတ်ရန်"
                connectButton.contentDescription = "ဖြုတ်ရန်"
                connectButton.isEnabled = !busy
                if (!busy) {
                    val nodes = Store.nodeCount
                    statusText.text = if (nodes > 0) {
                        "ချိတ်ပြီးပါပြီ · node $nodes ခု · အမြန်ဆုံး node ကို အလိုအလျောက် ရွေးထားပါတယ်"
                    } else {
                        "ချိတ်ပြီးပါပြီ"
                    }
                }
            }
            VpnState.Status.STARTING -> {
                connectButton.setPowerState(PowerButton.State.BUSY)
                powerLabel.text = "ချိတ်နေသည်…"
                connectButton.isEnabled = false
                if (!busy) statusText.text = "ချိတ်နေသည်…"
            }
            VpnState.Status.STOPPING -> {
                connectButton.setPowerState(PowerButton.State.BUSY)
                powerLabel.text = "ဖြုတ်နေသည်…"
                connectButton.isEnabled = false
            }
            VpnState.Status.ERROR -> {
                connectButton.setPowerState(PowerButton.State.ERROR)
                powerLabel.text = "ချိတ်ရန်"
                connectButton.contentDescription = "ချိတ်ရန်"
                connectButton.isEnabled = !busy
                if (!busy) {
                    statusText.text = VpnState.errorMessage?.let { "ချိတ်မရပါ: $it" }
                        ?: "ချိတ်မရပါ၊ ပြန်စမ်းကြည့်ပါ"
                }
            }
            VpnState.Status.STOPPED -> {
                connectButton.setPowerState(PowerButton.State.OFF)
                powerLabel.text = "ချိတ်ရန်"
                connectButton.contentDescription = "ချိတ်ရန်"
                connectButton.isEnabled = !busy
                if (!busy && statusText.text.isNullOrBlank()) {
                    statusText.text = "ခလုတ်ကို နှိပ်ပြီး ချိတ်ပါ"
                }
            }
        }
    }

    // ---- Login / status ----

    private fun onLoginClicked() {
        val voucher = voucherInput.text.toString().trim().uppercase()
        if (voucher.isEmpty()) {
            loginMessage.text = "Voucher code ထည့်ပါ"
            return
        }
        loginButton.isEnabled = false
        loginMessage.text = "စစ်နေသည်…"
        Thread {
            val result = Api.login(voucher)
            runOnUiThread {
                when (result) {
                    is Api.Result.Success -> {
                        Store.voucher = voucher
                        saveSession(result.json)
                        showHome()
                    }
                    is Api.Result.ApiError -> {
                        loginButton.isEnabled = true
                        loginMessage.text = burmeseError(result.code)
                    }
                    is Api.Result.NetworkError -> {
                        loginButton.isEnabled = true
                        loginMessage.text = NETWORK_ERROR_MM
                    }
                }
            }
        }.start()
    }

    private fun showImportDialog() {
        val input = EditText(this).apply {
            hint = "https://… (sub link / config link)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle("Sub link ဖြင့် ဝင်ရန်")
            .setMessage("ကိုယ်ပိုင် subscription link သို့မဟုတ် config link ကို ထည့်ပါ")
            .setView(input)
            .setPositiveButton("ဝင်ရန်") { _, _ ->
                val link = input.text.toString().trim()
                if (link.isEmpty()) {
                    loginMessage.text = "link ထည့်ပါ"
                    return@setPositiveButton
                }
                loginMessage.text = "link စစ်နေသည်…"
                Thread {
                    val imported = Import.fetchAndConvert(link)
                    runOnUiThread {
                        if (imported == null) {
                            loginMessage.text =
                                "link မမှန်ပါ သို့မဟုတ် node မတွေ့ပါ၊ ပြန်စမ်းကြည့်ပါ"
                        } else {
                            Store.clearSession()
                            Store.importLink = link
                            Store.name = "Sub link"
                            Store.nodeCount = imported.nodes
                            Store.saveConfig(imported.configJson)
                            showHome()
                        }
                    }
                }.start()
            }
            .setNegativeButton("မလုပ်တော့ပါ", null)
            .show()
    }

    private fun checkStatusOnLaunch() {
        val token = Store.token ?: return
        Thread {
            val result = Api.status(token)
            runOnUiThread {
                when (result) {
                    is Api.Result.Success -> {
                        saveSession(result.json)
                        showHome()
                    }
                    is Api.Result.ApiError -> {
                        // expired / disabled / device_mismatch / bad token:
                        // clear session, disconnect, back to login.
                        disconnectService()
                        Store.clearSession()
                        showLogin(burmeseError(result.code))
                    }
                    is Api.Result.NetworkError -> {
                        val graceMs = 48L * 60 * 60 * 1000
                        val lastOk = Store.lastStatusOk
                        if (lastOk > 0 && System.currentTimeMillis() - lastOk <= graceMs) {
                            // Offline grace: keep using the app for 48h.
                            showHome()
                            statusText.text = NETWORK_ERROR_MM
                        } else {
                            showLogin(NETWORK_ERROR_MM)
                        }
                    }
                }
            }
        }.start()
    }

    private fun saveSession(json: JSONObject) {
        Store.saveSession(
            token = json.optString("token"),
            name = json.optString("name"),
            expires = json.optLong("expires", 0L),
            daysLeft = json.optInt("days_left", 0),
            announcement = json.optString("announcement"),
        )
    }

    private fun showLogDialog() {
        val logText = AppLog.dump()
        val textView = TextView(this).apply {
            text = logText
            textSize = 11f
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(textView) }
        AlertDialog.Builder(this)
            .setTitle("Log")
            .setView(scroll)
            .setPositiveButton("Copy") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE)
                    as android.content.ClipboardManager
                clipboard.setPrimaryClip(
                    android.content.ClipData.newPlainText("Arielvpn-v3 log", logText),
                )
                statusText.text = "Log copy လုပ်ပြီးပါပြီ"
            }
            .setNeutralButton("Share") { _, _ ->
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "Arielvpn-v3 log")
                    putExtra(Intent.EXTRA_TEXT, logText)
                }
                runCatching { startActivity(Intent.createChooser(share, "Log ပို့ရန်")) }
            }
            .setNegativeButton("ပိတ်ရန်", null)
            .show()
    }

    private fun onLogoutClicked() {
        disconnectService()
        Store.clearSession()
        voucherInput.text.clear()
        showLogin(null)
    }

    // ---- Connect / disconnect ----

    private fun onConnectClicked() {
        refreshAnnouncement()
        if (VpnState.isConnected) {
            disconnectService()
            statusText.text = "ဖြုတ်ပြီးပါပြီ"
            return
        }
        if (busy || VpnState.isBusy) return
        // No uplink at all (Wi-Fi + mobile off): never start, never
        // show connected. Owner report 2026-12-21.
        if (!hasUplink()) {
            AppLog.w("MainActivity", "connect blocked: no uplink network")
            statusText.text = "အင်တာနက် မရှိပါ။ Wi-Fi သို့မဟုတ် mobile data ဖွင့်ပေးပါ"
            connectButton.setPowerState(PowerButton.State.ERROR)
            return
        }
        // Sequence dialogs: notification permission first, then VPN
        // permission - never stack both system dialogs at once.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingConnectAfterNotificationPermission = true
            statusText.text = "အသိပေးချက် ခွင့်ပြုချက် တောင်းနေသည်…"
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATIONS,
            )
            return
        }
        requestVpnPermissionThenConnect()
    }

    private fun requestVpnPermissionThenConnect() {
        val prepareIntent = VpnService.prepare(this)
        AppLog.i("MainActivity", "prepare() intent=${prepareIntent != null}")
        if (prepareIntent != null) {
            pendingConnectAfterVpnPermission = true
            statusText.text = "VPN ခွင့်ပြုချက် တောင်းနေသည်… ပေါ်လာတဲ့ dialog မှာ OK နှိပ်ပါ"
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(prepareIntent, REQUEST_VPN)
            } catch (e: Exception) {
                pendingConnectAfterVpnPermission = false
                AppLog.e("MainActivity", "VPN permission dialog launch failed", e)
                statusText.text = "VPN ခွင့်ပြုချက် dialog ဖွင့်မရပါ: ${e.message}"
                connectButton.isEnabled = true
            }
        } else {
            fetchConfigAndConnect()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS &&
            pendingConnectAfterNotificationPermission
        ) {
            pendingConnectAfterNotificationPermission = false
            // Continue regardless of grant/deny - notification is optional.
            requestVpnPermissionThenConnect()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_VPN && pendingConnectAfterVpnPermission) {
            pendingConnectAfterVpnPermission = false
            AppLog.i("MainActivity", "VPN permission result=$resultCode prepareNull=${VpnService.prepare(this) == null}")
            if (resultCode == RESULT_OK && VpnService.prepare(this) == null) {
                fetchConfigAndConnect()
            } else {
                statusText.text =
                    "VPN ခွင့်ပြုချက် မရပါ။ Connect ကို ပြန်နှိပ်ပြီး dialog မှာ OK နှိပ်ပေးပါ"
                connectButton.isEnabled = true
                refreshHomeState()
            }
        }
    }

    // ---- Battery exemption ----

    private fun isIgnoringBatteryOptimizations(): Boolean {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    /**
     * Real verification only: AOSP whitelist OR MIUI PowerKeeper
     * per-app mode "No restrictions" (bgControl=noRestrict in its
     * provider). MIUI manual No-restrictions does not set
     * isIgnoringBatteryOptimizations, hence the provider check.
     * Unknown/refused provider = not verified = button stays.
     */
    private fun isBatteryUnrestricted(): Boolean {
        if (isIgnoringBatteryOptimizations()) return true
        val now = System.currentTimeMillis()
        if (now - lastBatteryCheckMs < 2000) return cachedBatteryUnrestricted
        lastBatteryCheckMs = now
        cachedBatteryUnrestricted = miuiPowerKeeperNoRestrict() == true
        return cachedBatteryUnrestricted
    }

    private fun miuiPowerKeeperNoRestrict(): Boolean? {
        if (!isXiaomiDevice()) return null
        return try {
            contentResolver.query(
                Uri.parse("content://com.miui.powerkeeper.configure/userTable"),
                arrayOf("pkgName", "bgControl"),
                "pkgName = ?",
                arrayOf(packageName),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    "noRestrict" == cursor.getString(
                        cursor.getColumnIndexOrThrow("bgControl"),
                    )
                } else {
                    false // no row = default restricted mode
                }
            }
        } catch (e: Exception) {
            AppLog.w("MainActivity", "PowerKeeper query failed: ${e.message}")
            null
        }
    }

    private fun isXiaomiDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER?.lowercase().orEmpty()
        if (manufacturer.contains("xiaomi") || manufacturer.contains("redmi") ||
            manufacturer.contains("poco")
        ) {
            return true
        }
        return systemProperty("ro.miui.ui.version.name").isNotEmpty() ||
            systemProperty("ro.mi.os.version.name").isNotEmpty()
    }

    private fun systemProperty(key: String): String = try {
        val cls = Class.forName("android.os.SystemProperties")
        cls.getMethod("get", String::class.java).invoke(null, key) as? String ?: ""
    } catch (e: Exception) {
        ""
    }

    private fun onBatteryClicked() {
        // Separate user tap only - never stacked with VPN/notification dialogs.
        // On MIUI the standard dialog is hijacked into a multi-mode
        // picker; open PowerKeeper per-app screen where the user picks
        // "No restrictions", which we then verify via its provider.
        var opened = false
        if (isXiaomiDevice()) {
            val label = runCatching {
                packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(packageName, 0),
                ).toString()
            }.getOrDefault("")
            val vendor = Intent().apply {
                component = ComponentName(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
                )
                putExtra("package_name", packageName)
                putExtra("package_label", label)
            }
            opened = runCatching { startActivity(vendor) }.isSuccess
            if (!opened) {
                val fallback = Intent("miui.intent.action.HIDDEN_APPS_CONFIG_ACTIVITY")
                    .putExtra("package_name", packageName)
                    .putExtra("package_label", label)
                opened = runCatching { startActivity(fallback) }.isSuccess
            }
            if (opened && ::statusText.isInitialized) {
                statusText.text = "No restrictions ကို ရွေးပေးပါ"
            }
        }
        if (!opened) {
            val direct = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            )
            opened = runCatching { startActivity(direct) }.isSuccess ||
                runCatching {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }.isSuccess
        }
        batterySettingsOpened = opened
    }

    /** True if a non-VPN network with internet capability exists. */
    private fun hasUplink(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return true
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) return true
        }
        return false
    }

    private fun fetchConfigAndConnect() {
        // Final consent gate: never start the service without it.
        if (VpnService.prepare(this) != null) {
            AppLog.w("MainActivity", "fetchConfigAndConnect blocked: no VPN consent")
            requestVpnPermissionThenConnect()
            return
        }
        // Generic import mode: refresh config from the user's own link.
        val importLink = Store.importLink
        if (!importLink.isNullOrBlank()) {
            busy = true
            connectButton.isEnabled = false
            statusText.text = "config ယူနေသည်…"
            Thread {
                val imported = Import.fetchAndConvert(importLink)
                runOnUiThread {
                    busy = false
                    if (imported != null) {
                        Store.saveConfig(imported.configJson)
                        Store.nodeCount = imported.nodes
                        statusText.text = "ချိတ်နေသည်…"
                        startVpnService()
                    } else {
                        connectWithCachedConfigOrError(
                            "link ကနေ config မရပါ၊ ပြန်စမ်းကြည့်ပါ",
                        )
                    }
                }
            }.start()
            return
        }
        val token = Store.token
        if (token.isNullOrBlank()) {
            showLogin(null)
            return
        }
        busy = true
        connectButton.isEnabled = false
        statusText.text = "config ယူနေသည်…"
        Thread {
            val result = Api.singbox(token)
            runOnUiThread {
                when (result) {
                    is Api.Result.Success -> {
                        val config = result.json.optJSONObject("config")
                        if (config == null) {
                            busy = false
                            statusText.text = "config မရပါ၊ ပြန်စမ်းကြည့်ပါ"
                            refreshHomeState()
                            return@runOnUiThread
                        }
                        Store.saveConfig(config.toString())
                        // Refresh name/days from the same response.
                        Store.name = result.json.optString("name", Store.name)
                        Store.daysLeft = result.json.optInt("days_left", Store.daysLeft)
                        Store.expires = result.json.optLong("expires", Store.expires)
                        Store.nodeCount = result.json.optInt("nodes", Store.nodeCount)
                        busy = false
                        statusText.text = "ချိတ်နေသည်…"
                        startVpnService()
                    }
                    is Api.Result.ApiError -> {
                        busy = false
                        if (result.httpStatus in 400..499) {
                            disconnectService()
                            Store.clearSession()
                            showLogin(burmeseError(result.code))
                        } else {
                            connectWithCachedConfigOrError(burmeseError(result.code))
                        }
                    }
                    is Api.Result.NetworkError -> {
                        busy = false
                        connectWithCachedConfigOrError(NETWORK_ERROR_MM)
                    }
                }
            }
        }.start()
    }

    private fun connectWithCachedConfigOrError(errorText: String) {
        if (Store.cachedConfig() != null) {
            statusText.text = "config အဟောင်းဖြင့် ချိတ်နေသည်…"
            startVpnService()
        } else {
            statusText.text = errorText
            refreshHomeState()
        }
    }

    private fun startVpnService() {
        val intent = Intent(this, ArielVpnService::class.java)
            .setAction(ArielVpnService.ACTION_START)
        ContextCompat.startForegroundService(this, intent)
        refreshHomeState()
    }

    private fun disconnectService() {
        if (VpnState.status == VpnState.Status.STOPPED) return
        val intent = Intent(this, ArielVpnService::class.java)
            .setAction(ArielVpnService.ACTION_STOP)
        runCatching { startService(intent) }
    }

    companion object {
        private const val REQUEST_VPN = 1001
        private const val REQUEST_NOTIFICATIONS = 1002
        private const val KEY_PENDING_CONNECT = "pending_connect"
    }
}

/**
 * Big circular power on/off button (owner request 2026-12-20).
 * Drawn with Canvas: filled circle + power symbol (arc + stem).
 * Colour state: OFF grey, ON green, BUSY amber, ERROR red.
 */
class PowerButton(context: Context) : View(context) {

    enum class State { OFF, ON, BUSY, ERROR }

    private var state: State = State.OFF

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val symbolPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }

    init {
        isClickable = true
        isFocusable = true
    }

    fun setPowerState(newState: State) {
        if (state != newState) {
            state = newState
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f - dp(6)
        val baseColor = when (state) {
            State.ON -> Color.rgb(46, 160, 67)
            State.BUSY -> Color.rgb(230, 150, 20)
            State.ERROR -> Color.rgb(200, 50, 50)
            State.OFF -> Color.rgb(120, 125, 135)
        }
        // Soft outer ring
        ringPaint.color = baseColor
        ringPaint.alpha = 70
        ringPaint.strokeWidth = dp(10).toFloat()
        canvas.drawCircle(cx, cy, radius - dp(5), ringPaint)
        // Filled circle
        fillPaint.color = baseColor
        fillPaint.alpha = if (isEnabled) 255 else 160
        canvas.drawCircle(cx, cy, radius - dp(16), fillPaint)
        // Power symbol: arc with a gap at top + vertical stem
        val symbolRadius = radius * 0.42f
        symbolPaint.strokeWidth = radius * 0.11f
        val arcRect = RectF(cx - symbolRadius, cy - symbolRadius, cx + symbolRadius, cy + symbolRadius)
        canvas.drawArc(arcRect, -55f, 290f, false, symbolPaint)
        canvas.drawLine(cx, cy - symbolRadius * 1.25f, cx, cy - symbolRadius * 0.15f, symbolPaint)
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics,
    ).toInt()
}
