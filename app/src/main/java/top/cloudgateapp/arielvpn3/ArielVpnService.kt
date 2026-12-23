/*
 * VPN service hosting the embedded sing-box core (libbox v1.14.10).
 * Lifecycle follows the SFA (sing-box-for-android) bg/ layer behaviour
 * by SagerNet / nekohasekai (GPL-3.0-or-later + no-name-association term).
 * This app uses its own name/package and is distributed under GPL-3.0.
 * See README.md / LICENSE.
 */
package top.cloudgateapp.arielvpn3

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.IpPrefix
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import android.util.Log
import androidx.core.app.NotificationCompat
import io.nekohasekai.libbox.CommandClient
import io.nekohasekai.libbox.CommandClientHandler
import io.nekohasekai.libbox.CommandClientOptions
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.ConnectionEvents
import io.nekohasekai.libbox.LogIterator
import io.nekohasekai.libbox.OutboundGroupIterator
import io.nekohasekai.libbox.OutboundGroupItemIterator
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.RoutePrefix
import io.nekohasekai.libbox.RoutePrefixIterator
import io.nekohasekai.libbox.SetupOptions
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.libbox.TunOptions
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.InetAddress
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

class ArielVpnService : VpnService(), CommandServerHandler {

    companion object {
        private const val TAG = "ArielVpnService"
        const val ACTION_START = "top.cloudgateapp.arielvpn3.START"
        const val ACTION_STOP = "top.cloudgateapp.arielvpn3.STOP"
        private const val CHANNEL_ID = "arielvpn3_status"
        private const val NOTIFICATION_ID = 1

        @Volatile
        private var libboxReady = false

        /** True only after openTun actually established the TUN. */
        @Volatile
        var tunEstablished = false

        @Synchronized
        fun setupLibbox(context: Context) {
            if (libboxReady) return
            val baseDir = context.filesDir.apply { mkdirs() }
            val workingDir = File(baseDir, "sing-box").apply { mkdirs() }
            val tempDir = context.cacheDir.apply { mkdirs() }
            val options = SetupOptions().apply {
                basePath = baseDir.absolutePath
                workingPath = workingDir.absolutePath
                tempPath = tempDir.absolutePath
                fixAndroidStack = true
                commandServerListenPort = 0 // unix socket in basePath
                commandServerSecret = ""
                logMaxLines = 3000L // libbox 1.14.10: long
                debug = true // diagnostics: core debug messages to Log screen
            }
            Libbox.setup(options)
            libboxReady = true
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var commandServer: CommandServer? = null
    private var logClient: CommandClient? = null
    private var tunFd: ParcelFileDescriptor? = null
    @Volatile private var monitoring = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val uplinkNetworks = mutableSetOf<Network>()

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                executor.execute { stopCore() }
            }
            else -> {
                // Must call startForeground promptly after
                // startForegroundService(), before any slow work.
                startForegroundCompat("ချိတ်နေသည်…")
                if (VpnState.status == VpnState.Status.STARTED ||
                    VpnState.status == VpnState.Status.STARTING
                ) {
                    return START_NOT_STICKY
                }
                VpnState.status = VpnState.Status.STARTING
                VpnState.errorMessage = null
                executor.execute { startCore() }
            }
        }
        return START_NOT_STICKY
    }

    override fun onRevoke() {
        // Another VPN took over, or the user revoked permission.
        Log.w(TAG, "onRevoke")
        executor.execute { stopCore() }
        super.onRevoke()
    }

    override fun onDestroy() {
        executor.execute { stopCore() }
        super.onDestroy()
    }

    private fun startCore() {
        try {
            // Never show connected without VPN consent + TUN.
            if (prepare(this) != null) {
                AppLog.e(TAG, "startCore: VPN permission not granted (prepare != null)")
                VpnState.status = VpnState.Status.ERROR
                VpnState.errorMessage = "VPN ခွင့်ပြုချက် မရသေးပါ"
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }
            tunEstablished = false
            val config = applySplitTunnel(Store.cachedConfig()
                ?: error("config မရှိသေးပါ"))
            setupLibbox(this)
            DefaultNetworkMonitor.start(this)
            // Give the monitor a moment to learn the real uplink before
            // the core starts dialling (urltest/DNS race on cold start).
            var waitedMs = 0
            while (DefaultNetworkMonitor.defaultNetwork == null && waitedMs < 2000) {
                Thread.sleep(100); waitedMs += 100
            }
            AppLog.i(TAG, "startCore: defaultNetwork=${DefaultNetworkMonitor.defaultNetwork} waited=${waitedMs}ms nodes=${Store.nodeCount}")
            val server = CommandServer(this, PlatformImpl(this))
            commandServer = server
            server.start()
            val overrides = OverrideOptions().apply {
                setAutoRedirect(false)
            }
            server.startOrReloadService(config, overrides)
            if (!tunEstablished) {
                error("VPN tunnel မတက်ပါ (openTun မခေါ်ရသေးပါ)")
            }
            startLogClient()
            // Truly-connected gate (owner 2026-12-21): core up is not
            // enough. Probe through the tunnel; only then green.
            // App sockets are not protect()ed, so this HTTP request
            // traverses the TUN like user traffic.
            if (!probeTunnel()) {
                error("အင်တာနက် မရပါ။ Wi-Fi/mobile data စစ်ပြီး ပြန်ချိတ်ပါ")
            }
            VpnState.status = VpnState.Status.STARTED
            VpnState.errorMessage = null
            startForegroundCompat("Arielvpn-v3 ချိတ်ထားပါတယ်")
            AppLog.i(TAG, "core started")
            startConnectivityMonitoring()
        } catch (e: Exception) {
            AppLog.e(TAG, "core start failed", e)
            VpnState.status = VpnState.Status.ERROR
            VpnState.errorMessage = e.message ?: "ချိတ်မရပါ"
            cleanupCore()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /**
     * While connected, internet dropping must not keep showing
     * connected (owner 2026-12-21): (1) uplink NetworkCallback -
     * last non-VPN internet network lost => error + stop;
     * (2) tunnel probe every 60s, 2 consecutive failures => error.
     */
    private fun startConnectivityMonitoring() {
        monitoring = true
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    synchronized(uplinkNetworks) { uplinkNetworks.add(network) }
                }
                override fun onLost(network: Network) {
                    val empty = synchronized(uplinkNetworks) {
                        uplinkNetworks.remove(network); uplinkNetworks.isEmpty()
                    }
                    AppLog.w(TAG, "uplink lost, empty=$empty status=${VpnState.status}")
                    if (empty && VpnState.status == VpnState.Status.STARTED) {
                        failDisconnected("အင်တာနက် ပြတ်သွားပါတယ်။ Wi-Fi/mobile data စစ်ပြီး ပြန်ချိတ်ပါ")
                    }
                }
            }
            networkCallback = cb
            runCatching { cm.registerNetworkCallback(request, cb) }
                .onFailure { AppLog.w(TAG, "network callback register failed", it) }
        }
        Thread {
            var consecutiveFailures = 0
            while (monitoring && VpnState.status == VpnState.Status.STARTED) {
                Thread.sleep(60_000)
                if (!monitoring || VpnState.status != VpnState.Status.STARTED) break
                if (probeOnce()) {
                    consecutiveFailures = 0
                } else {
                    consecutiveFailures++
                    AppLog.w(TAG, "monitor probe failed x$consecutiveFailures")
                    if (consecutiveFailures >= 2 &&
                        VpnState.status == VpnState.Status.STARTED
                    ) {
                        failDisconnected("အင်တာနက် မရတော့ပါ။ ပြန်ချိတ်ကြည့်ပါ")
                        break
                    }
                }
            }
        }.start()
    }

    private fun failDisconnected(message: String) {
        if (VpnState.status != VpnState.Status.STARTED) return
        AppLog.e(TAG, "failDisconnected: $message")
        VpnState.status = VpnState.Status.ERROR
        VpnState.errorMessage = message
        executor.execute {
            cleanupCore()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun probeOnce(): Boolean {
        return try {
            val conn = URL("https://www.gstatic.com/generate_204")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = 4000
            conn.readTimeout = 4000
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            conn.disconnect()
            code in 200..399
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Verify real internet through the tunnel before showing
     * connected. Retries while urltest picks a node. ~30s worst case.
     */
    private fun probeTunnel(): Boolean {
        val urls = listOf(
            "https://www.gstatic.com/generate_204",
            "https://www.google.com/generate_204",
        )
        repeat(8) { attempt ->
            for (url in urls) {
                try {
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 3000
                    conn.readTimeout = 3000
                    conn.instanceFollowRedirects = false
                    val code = conn.responseCode
                    conn.disconnect()
                    AppLog.i(TAG, "probe attempt=${attempt + 1} $url code=$code")
                    if (code in 200..399) return true
                } catch (e: Exception) {
                    AppLog.w(TAG, "probe attempt=${attempt + 1} $url failed: ${e.message}")
                }
            }
            if (VpnState.status != VpnState.Status.STARTING) return false
            Thread.sleep(1500)
        }
        return false
    }

    /**
     * Regular core logs do NOT arrive via writeDebugMessage (that is only
     * for debug/panic messages); they stream over the command channel.
     * Subscribe so the Log screen shows sing-box lines.
     */
    private fun startLogClient() {
        runCatching {
            val handler = object : CommandClientHandler {
                override fun connected() { AppLog.i(TAG, "logClient connected") }
                override fun disconnected(message: String) {
                    AppLog.i(TAG, "logClient disconnected: $message")
                }
                override fun setDefaultLogLevel(level: Int) {}
                override fun clearLogs() {}
                override fun writeLogs(messageList: LogIterator) {
                    while (messageList.hasNext()) {
                        val entry = messageList.next()
                        AppLog.add("sing-box", entry.message)
                    }
                }
                override fun writeStatus(message: StatusMessage) {}
                override fun writeGroups(message: OutboundGroupIterator) {}
                override fun writeOutbounds(message: OutboundGroupItemIterator) {}
                override fun initializeClashMode(modeList: StringIterator, currentMode: String) {}
                override fun updateClashMode(newMode: String) {}
                override fun writeConnectionEvents(events: ConnectionEvents) {}
            }
            val options = CommandClientOptions().apply {
                addCommand(Libbox.CommandLog)
            }
            val client = CommandClient(handler, options)
            logClient = client
            Thread {
                runCatching { client.connect() }
                    .onFailure { AppLog.w(TAG, "logClient connect failed", it) }
            }.start()
        }.onFailure { AppLog.w(TAG, "logClient start failed", it) }
    }

    private fun stopCore() {
        if (VpnState.status == VpnState.Status.STOPPED) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        VpnState.status = VpnState.Status.STOPPING
        cleanupCore()
        VpnState.status = VpnState.Status.STOPPED
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupCore() {
        monitoring = false
        networkCallback?.let { cb ->
            runCatching {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(cb)
            }
        }
        networkCallback = null
        synchronized(uplinkNetworks) { uplinkNetworks.clear() }
        tunEstablished = false
        logClient?.let { runCatching { it.disconnect() } }
        logClient = null
        val server = commandServer
        commandServer = null
        if (server != null) {
            runCatching { server.closeService() }
                .onFailure { Log.w(TAG, "closeService failed", it) }
            runCatching { server.close() }
                .onFailure { Log.w(TAG, "command server close failed", it) }
        }
        tunFd?.let { runCatching { it.close() } }
        tunFd = null
        DefaultNetworkMonitor.stop()
        DefaultNetworkMonitor.setListener(null)
        DefaultNetworkMonitor.myInterfaceName = null
    }

    /**
     * Called by libbox (PlatformInterface.openTun) on a Go thread.
     * Builds the Android TUN from the core's TunOptions and returns the fd.
     * libbox dups the fd; we keep the ParcelFileDescriptor and close it on
     * stop/revoke. Getters are called explicitly: Kotlin synthetic
     * properties break on acronym-led getters such as getMTU().
     */
    fun openTun(options: TunOptions): Int {
        if (prepare(this) != null) error("android: missing vpn permission")

        val builder = Builder()
            .setSession("Arielvpn-v3")
            .setMtu(options.getMTU())
        // SFA does NOT setBlocking(true): libbox/Go tun expects a
        // non-blocking fd (default). Blocking mode can stall the core
        // tun reader -> tunnel up, no traffic.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        val inet4Address = options.getInet4Address().toPrefixList()
        for (address in inet4Address) {
            builder.addAddress(address.address(), address.prefix())
        }
        val inet6Address = options.getInet6Address().toPrefixList()
        for (address in inet6Address) {
            builder.addAddress(address.address(), address.prefix())
        }

        if (options.getAutoRoute()) {
            val dnsServers = runCatching { options.getDNSServerAddress().toList() }
                .onFailure { Log.w(TAG, "no DNS server address from core", it) }
                .getOrDefault(emptyList())
            if (dnsServers.isEmpty()) {
                // Core gave no DNS address: point Android DNS at the tun
                // gateway so queries enter the tunnel and get hijacked.
                AppLog.i(TAG, "openTun: no DNS from core, using 172.19.0.2")
                runCatching { builder.addDnsServer("172.19.0.2") }
            } else {
                AppLog.i(TAG, "openTun: DNS servers $dnsServers")
                for (dnsServer in dnsServers) {
                    runCatching { builder.addDnsServer(dnsServer) }
                }
            }
            AppLog.i(TAG, "openTun: inet4=${inet4Address.map { it.address() + "/" + it.prefix() }} inet6=${inet6Address.map { it.address() + "/" + it.prefix() }} mtu=${options.getMTU()}")

            // Log every route list from the core, then GUARANTEE default
            // routes: if the core list is empty or non-default, user
            // traffic would never enter the tun (connected, no internet,
            // zero node traffic). Adding 0.0.0.0/0 + ::/0 is dedup-safe;
            // more-specific excludeRoute entries still win by longest
            // prefix, and private IPs are direct-ruled in the config.
            fun fmt(routes: List<RoutePrefix>) =
                routes.map { it.address() + "/" + it.prefix() }
            val inet4Routes = runCatching { options.getInet4RouteAddress().toPrefixList() }
                .getOrDefault(emptyList())
            val inet6Routes = runCatching { options.getInet6RouteAddress().toPrefixList() }
                .getOrDefault(emptyList())
            val inet4Excludes = runCatching { options.getInet4RouteExcludeAddress().toPrefixList() }
                .getOrDefault(emptyList())
            val inet6Excludes = runCatching { options.getInet6RouteExcludeAddress().toPrefixList() }
                .getOrDefault(emptyList())
            val inet4Range = runCatching { options.getInet4RouteRange().toPrefixList() }
                .getOrDefault(emptyList())
            val inet6Range = runCatching { options.getInet6RouteRange().toPrefixList() }
                .getOrDefault(emptyList())
            AppLog.i(TAG, "openTun: api=${Build.VERSION.SDK_INT} inet4Routes=${fmt(inet4Routes)} inet6Routes=${fmt(inet6Routes)} inet4Excludes=${fmt(inet4Excludes)} inet6Excludes=${fmt(inet6Excludes)} inet4Range=${fmt(inet4Range)} inet6Range=${fmt(inet6Range)}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                for (route in inet4Routes) builder.addRoute(route.toIpPrefix())
                for (route in inet6Routes) builder.addRoute(route.toIpPrefix())
                if (inet4Address.isNotEmpty() &&
                    inet4Routes.none { it.prefix() == 0 }
                ) {
                    AppLog.i(TAG, "openTun: adding guaranteed default route 0.0.0.0/0")
                    builder.addRoute("0.0.0.0", 0)
                }
                if (inet6Address.isNotEmpty() &&
                    inet6Routes.none { it.prefix() == 0 }
                ) {
                    AppLog.i(TAG, "openTun: adding guaranteed default route ::/0")
                    builder.addRoute("::", 0)
                }
                for (route in inet4Excludes) builder.excludeRoute(route.toIpPrefix())
                for (route in inet6Excludes) builder.excludeRoute(route.toIpPrefix())
            } else {
                for (route in inet4Range) builder.addRoute(route.address(), route.prefix())
                for (route in inet6Range) builder.addRoute(route.address(), route.prefix())
                if (inet4Address.isNotEmpty() && inet4Range.none { it.prefix() == 0 }) {
                    AppLog.i(TAG, "openTun: adding guaranteed default route 0.0.0.0/0 (pre-33)")
                    builder.addRoute("0.0.0.0", 0)
                }
                if (inet6Address.isNotEmpty() && inet6Range.none { it.prefix() == 0 }) {
                    AppLog.i(TAG, "openTun: adding guaranteed default route ::/0 (pre-33)")
                    builder.addRoute("::", 0)
                }
            }

            val includePackages = runCatching { options.getIncludePackage().toList() }
                .getOrDefault(emptyList())
            val excludePackages = runCatching { options.getExcludePackage().toList() }
                .getOrDefault(emptyList())
            if (includePackages.isNotEmpty()) {
                for (pkg in includePackages) {
                    if (pkg == packageName) continue
                    try {
                        builder.addAllowedApplication(pkg)
                    } catch (e: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "addAllowedApplication failed: $pkg")
                    }
                }
            } else {
                // SFA does not disallow its own package by default;
                // core sockets are protected via protect(fd).
                for (pkg in excludePackages) {
                    if (pkg == packageName) continue
                    try {
                        builder.addDisallowedApplication(pkg)
                    } catch (e: PackageManager.NameNotFoundException) {
                        Log.w(TAG, "addDisallowedApplication failed: $pkg")
                    }
                }
            }
        }

        val pfd = builder.establish()
            ?: error("android: the application is not prepared or is revoked")
        tunFd?.let { runCatching { it.close() } }
        tunFd = pfd
        tunEstablished = true
        AppLog.i(TAG, "openTun: established fd=${pfd.fd}")
        return pfd.fd
    }

    private fun RoutePrefixIterator.toPrefixList(): List<RoutePrefix> {
        val result = mutableListOf<RoutePrefix>()
        while (hasNext()) result.add(next())
        return result
    }

    private fun RoutePrefix.toIpPrefix(): IpPrefix =
        IpPrefix(InetAddress.getByName(address()), prefix())


    /**
     * Split tunnel: inject user-selected packages as exclude_package on
     * every TUN inbound so those apps bypass the VPN entirely (direct).
     * Server-side direct rules stay untouched underneath. If an imported
     * config uses include_package, selected apps are removed from it;
     * if that empties the include list it is dropped so exclude applies.
     */
    private fun applySplitTunnel(configJson: String): String {
        val selected = Store.splitPackages.filter { it.isNotBlank() && it != packageName }
        if (selected.isEmpty()) return configJson
        return runCatching {
            val root = JSONObject(configJson)
            val inbounds = root.optJSONArray("inbounds") ?: return configJson
            var changed = false
            for (i in 0 until inbounds.length()) {
                val inbound = inbounds.optJSONObject(i) ?: continue
                if (inbound.optString("type") != "tun") continue
                val include = inbound.optJSONArray("include_package")
                if (include != null && include.length() > 0) {
                    val kept = JSONArray()
                    for (j in 0 until include.length()) {
                        val pkg = include.optString(j)
                        if (pkg.isNotBlank() && pkg !in selected) kept.put(pkg)
                    }
                    if (kept.length() == 0) inbound.remove("include_package")
                    else inbound.put("include_package", kept)
                }
                val exclude = inbound.optJSONArray("exclude_package") ?: JSONArray()
                val existing = mutableSetOf<String>()
                for (j in 0 until exclude.length()) existing.add(exclude.optString(j))
                for (pkg in selected) if (existing.add(pkg)) exclude.put(pkg)
                inbound.put("exclude_package", exclude)
                changed = true
            }
            if (changed) {
                AppLog.i(TAG, "split tunnel: ${selected.size} app(s) direct")
                root.toString()
            } else configJson
        }.onFailure { AppLog.w(TAG, "split tunnel inject failed: ${it.message}") }
            .getOrDefault(configJson)
    }

    // ---- CommandServerHandler ----

    override fun serviceStop() {
        executor.execute { stopCore() }
    }

    override fun serviceReload() {
        executor.execute {
            val server = commandServer ?: return@execute
            val config = applySplitTunnel(Store.cachedConfig() ?: return@execute)
            runCatching {
                server.startOrReloadService(
                    config,
                    OverrideOptions().apply { setAutoRedirect(false) },
                )
            }.onFailure { Log.e(TAG, "service reload failed", it) }
        }
    }

    override fun getSystemProxyStatus(): SystemProxyStatus =
        SystemProxyStatus().apply {
            setAvailable(false)
            setEnabled(false)
        }

    override fun setSystemProxyEnabled(enabled: Boolean) {
        // No Android system HTTP proxy in this app.
    }

    override fun writeDebugMessage(message: String) {
        Log.d("sing-box", message)
        AppLog.add("sing-box", message)
    }

    override fun triggerNativeCrash() {
        // Refuse: never crash a customer app on core request.
        Log.w(TAG, "triggerNativeCrash ignored")
    }

    override fun connectSSHAgent(): Int = -1

    // ---- Notifications ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Arielvpn-v3 အခြေအနေ",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
    }

    private fun startForegroundCompat(text: String) {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ArielVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Arielvpn-v3")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(R.mipmap.ic_launcher, "ဖြုတ်ရန်", stopIntent)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    fun sendCoreNotification(notification: Notification) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channelId = "core-${notification.typeID}"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    notification.typeName.ifBlank { "Arielvpn-v3" },
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val built = NotificationCompat.Builder(this, channelId)
            .setContentTitle(notification.title)
            .setContentText(notification.body)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setAutoCancel(true)
            .build()
        manager.notify(notification.identifier, notification.typeID, built)
    }

    fun cancelCoreNotification(identifier: String, typeID: Int) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(identifier, typeID)
    }
}
