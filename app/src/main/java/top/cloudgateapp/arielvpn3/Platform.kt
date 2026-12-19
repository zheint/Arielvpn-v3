/*
 * Platform layer for the embedded sing-box core (libbox v1.14.10).
 *
 * Written for Arielvpn-v3 following the behaviour of the SFA
 * (sing-box-for-android) bg/ layer by SagerNet / nekohasekai, which is
 * licensed under GPL-3.0-or-later with an additional term that derivative
 * works may not use the sing-box/SFA name or imply association.
 * This app uses its own name/package and is distributed under GPL-3.0.
 * See README.md / LICENSE.
 */
package top.cloudgateapp.arielvpn3

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import io.nekohasekai.libbox.BridgeOptions
import io.nekohasekai.libbox.BridgeSession
import io.nekohasekai.libbox.ConnectionOwner
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.Func
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.LocalDNSTransport
import io.nekohasekai.libbox.NeighborUpdateListener
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.PlatformUser
import io.nekohasekai.libbox.ShellSession
import io.nekohasekai.libbox.StringIterator
import io.nekohasekai.libbox.TunOptions
import io.nekohasekai.libbox.WIFIState
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import io.nekohasekai.libbox.NetworkInterface as LibboxNetworkInterface
import io.nekohasekai.libbox.NetworkInterfaceIterator as LibboxNetworkInterfaceIterator

private const val TAG = "Platform"

/** StringIterator backed by a Kotlin list (gomobile has no slices). */
class StringListIterator(private val items: List<String>) : StringIterator {
    private var index = 0
    override fun len(): Int = items.size
    override fun hasNext(): Boolean = index < items.size
    override fun next(): String = items[index++]
}

fun StringIterator.toList(): List<String> {
    val result = mutableListOf<String>()
    while (hasNext()) result.add(next())
    return result
}

/**
 * Tracks the real (non-VPN) default network and reports it to libbox.
 * Without this, the core fails dialling with "no available network
 * interface". Approach follows SFA's DefaultNetworkMonitor/Listener:
 * best-matching network callback on API 31+, requestNetwork below that
 * (registerDefaultNetworkCallback returns the VPN network itself).
 */
object DefaultNetworkMonitor {
    @Volatile
    var defaultNetwork: Network? = null
        private set

    @Volatile
    var myInterfaceName: String? = null

    @Volatile
    private var listener: InterfaceUpdateListener? = null

    private var connectivity: ConnectivityManager? = null
    @Volatile private var lastNotified: String? = null
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var handlerThread: HandlerThread? = null

    @Volatile
    var appContext: Context? = null

    @Synchronized
    fun start(context: Context) {
        appContext = context.applicationContext
        if (callback != null) return
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        connectivity = cm
        val thread = HandlerThread("ariel-network-callback").apply { start() }
        handlerThread = thread
        val handler = Handler(thread.looper)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
                    AppLog.i(TAG, "monitor: ignoring VPN network $network")
                    return
                }
                AppLog.i(TAG, "monitor: onAvailable $network")
                defaultNetwork = network
                notifyListener(network)
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                    AppLog.i(TAG, "monitor: ignoring VPN caps $network")
                    return
                }
                if (network == defaultNetwork) notifyListener(network)
            }

            override fun onLost(network: Network) {
                if (network == defaultNetwork) {
                    defaultNetwork = null
                    lastNotified = null
                    listener?.updateDefaultInterface("", -1, false, false)
                }
            }
        }
        callback = cb
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            when {
                Build.VERSION.SDK_INT >= 31 ->
                    cm.registerBestMatchingNetworkCallback(request, cb, handler)
                Build.VERSION.SDK_INT >= 28 ->
                    cm.requestNetwork(request, cb, handler)
                Build.VERSION.SDK_INT >= 26 ->
                    cm.registerDefaultNetworkCallback(cb, handler)
                else ->
                    cm.registerDefaultNetworkCallback(cb)
            }
        } catch (e: Exception) {
            Log.w(TAG, "network callback registration failed", e)
        }
        if (defaultNetwork == null) {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            if (active != null && caps != null &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) {
                defaultNetwork = active
                AppLog.i(TAG, "monitor: fallback activeNetwork $active")
            } else {
                AppLog.i(TAG, "monitor: no non-VPN activeNetwork fallback")
            }
        }
    }

    @Synchronized
    fun stop() {
        val cb = callback ?: return
        callback = null
        runCatching { connectivity?.unregisterNetworkCallback(cb) }
        handlerThread?.quitSafely()
        handlerThread = null
        defaultNetwork = null
        lastNotified = null
    }

    fun setListener(newListener: InterfaceUpdateListener?) {
        listener = newListener
        lastNotified = null
        if (newListener != null) {
            val network = defaultNetwork
            if (network != null) {
                Thread { notifyListener(network) }.start()
            } else {
                newListener.updateDefaultInterface("", -1, false, false)
            }
        }
    }

    private fun notifyListener(network: Network) {
        val current = listener ?: return
        val cm = connectivity ?: return
        // LinkProperties can lag onAvailable slightly; retry briefly.
        for (attempt in 0 until 10) {
            val linkProperties = cm.getLinkProperties(network)
            val name = linkProperties?.interfaceName
            if (name != null) {
                val index = runCatching { NetworkInterface.getByName(name)?.index ?: -1 }
                    .getOrDefault(-1)
                val caps = cm.getNetworkCapabilities(network)
                val metered = caps?.hasCapability(
                    NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
                ) == false
                // Debounce: onCapabilitiesChanged fires repeatedly with
                // the same interface; re-notifying resets the core's
                // interface/dialer state every few seconds.
                val key = "$name/$index"
                if (key == lastNotified) return
                lastNotified = key
                AppLog.i(TAG, "monitor: updateDefaultInterface name=$name index=$index metered=$metered")
                current.updateDefaultInterface(name, index, false, false) // SFA: metered/constrained always false
                return
            }
            Thread.sleep(100)
        }
    }
}

/**
 * Local DNS transport: hands DNS queries to Android's resolver on the
 * underlying (non-VPN) network. Required on Android, which has no
 * /etc/resolv.conf for the Go core to read.
 */
object LocalResolver : LocalDNSTransport {
    private val executor = Executors.newCachedThreadPool()

    private fun fallbackNetwork(): Network? {
        val context = DefaultNetworkMonitor.appContext ?: return null
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(active) ?: return null
        return if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) null else active
    }

    override fun raw(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            ctx.errorCode(2) // SERVFAIL; raw exchange needs API 29+
            return
        }
        val network = DefaultNetworkMonitor.defaultNetwork ?: fallbackNetwork()
        if (network == null) {
            AppLog.w(TAG, "localDNS exchange: no default network")
            ctx.errorCode(2)
            return
        }
        AppLog.i(TAG, "localDNS exchange via $network (${message.size} bytes)")
        val signal = CancellationSignal()
        ctx.onCancel(object : Func {
            override fun invoke() {
                signal.cancel()
            }
        })
        val callback = object : DnsResolver.Callback<ByteArray> {
            override fun onAnswer(answer: ByteArray, rcode: Int) {
                if (rcode == 0) ctx.rawSuccess(answer) else ctx.errorCode(rcode)
            }

            override fun onError(error: DnsResolver.DnsException) {
                val cause = error.cause
                if (cause is ErrnoException) ctx.errnoCode(cause.errno) else ctx.errorCode(2)
            }
        }
        DnsResolver.getInstance().rawQuery(
            network,
            message,
            DnsResolver.FLAG_NO_RETRY,
            executor,
            signal,
            callback,
        )
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val defaultNetwork = DefaultNetworkMonitor.defaultNetwork ?: fallbackNetwork()
        if (defaultNetwork == null) {
            AppLog.w(TAG, "localDNS lookup $domain: no default network")
            ctx.errorCode(2)
            return
        }
        AppLog.i(TAG, "localDNS lookup $domain via $defaultNetwork")
        val name = domain.trimEnd('.')
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val type = when {
                network.endsWith("4") -> DnsResolver.TYPE_A
                network.endsWith("6") -> DnsResolver.TYPE_AAAA
                else -> null
            }
            val signal = CancellationSignal()
            ctx.onCancel(object : Func {
                override fun invoke() {
                    signal.cancel()
                }
            })
            val callback = object : DnsResolver.Callback<Collection<java.net.InetAddress>> {
                override fun onAnswer(answer: Collection<java.net.InetAddress>, rcode: Int) {
                    if (rcode == 0) {
                        ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
                    } else {
                        ctx.errorCode(rcode)
                    }
                }

                override fun onError(error: DnsResolver.DnsException) {
                    val cause = error.cause
                    if (cause is ErrnoException) ctx.errnoCode(cause.errno) else ctx.errorCode(2)
                }
            }
            if (type != null) {
                DnsResolver.getInstance().query(
                    defaultNetwork, name, type, DnsResolver.FLAG_NO_RETRY, executor, signal, callback,
                )
            } else {
                DnsResolver.getInstance().query(
                    defaultNetwork, name, DnsResolver.FLAG_NO_RETRY, executor, signal, callback,
                )
            }
        } else {
            executor.execute {
                try {
                    val answer = defaultNetwork.getAllByName(name)
                    ctx.success(answer.mapNotNull { it.hostAddress }.joinToString("\n"))
                } catch (e: Exception) {
                    ctx.errorCode(3) // NXDOMAIN-ish; best effort pre-API 29
                }
            }
        }
    }
}

/** PlatformInterface implementation handed to libbox. */
class PlatformImpl(private val service: ArielVpnService) : PlatformInterface {
    private val ownerLogCount = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var lastIfaceLog: String? = null

    override fun localDNSTransport(): LocalDNSTransport = LocalResolver

    /** LOAD-BEARING: true + protect(fd) keeps core sockets out of the tunnel. */
    override fun usePlatformAutoDetectInterfaceControl(): Boolean = true

    override fun autoDetectInterfaceControl(fd: Int) {
        if (!service.protect(fd)) {
            Log.w(TAG, "protect($fd) returned false")
        }
    }

    override fun openTun(options: TunOptions): Int = service.openTun(options)

    override fun findConnectionOwner(
        ipProtocol: Int,
        sourceAddress: String,
        sourcePort: Int,
        destinationAddress: String,
        destinationPort: Int,
    ): ConnectionOwner {
        // Never throw: a failed owner lookup must not break routing
        // (package_name direct rules simply won't match).
        val uid = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cm = service.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val ownerUid = cm.getConnectionOwnerUid(
                    ipProtocol,
                    InetSocketAddress(sourceAddress, sourcePort),
                    InetSocketAddress(destinationAddress, destinationPort),
                )
                if (ownerUid == Process.INVALID_UID) -1 else ownerUid
            } else {
                Libbox.findConnectionOwner(
                    ipProtocol, sourceAddress, sourcePort, destinationAddress, destinationPort,
                ).getUserId()
            }
        }.onFailure { Log.w(TAG, "findConnectionOwner failed", it) }.getOrDefault(-1)
        if (ownerLogCount.incrementAndGet() <= 20) {
            AppLog.i(TAG, "findConnectionOwner proto=$ipProtocol $sourceAddress:$sourcePort -> $destinationAddress:$destinationPort uid=$uid")
        }
        if (uid < 0) {
            Log.w(TAG, "findConnectionOwner: no owner for $sourceAddress:$sourcePort -> $destinationAddress:$destinationPort")
            return ConnectionOwner().apply {
                setUserId(-1)
                setUserName("")
                setProcessPath("")
                setAndroidPackageNames(StringListIterator(emptyList()))
            }
        }
        val packages = runCatching {
            service.packageManager.getPackagesForUid(uid)?.toList() ?: emptyList()
        }.getOrDefault(emptyList())
        return ConnectionOwner().apply {
            setUserId(uid)
            setUserName(packages.firstOrNull() ?: "")
            setProcessPath("")
            setAndroidPackageNames(StringListIterator(packages))
        }
    }

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        DefaultNetworkMonitor.setListener(listener)
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        DefaultNetworkMonitor.setListener(null)
    }

    override fun getInterfaces(): LibboxNetworkInterfaceIterator {
        val cm = service.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val javaInterfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
        }.getOrDefault(emptyList())
        val result = mutableListOf<LibboxNetworkInterface>()
        for (network in cm.allNetworks) {
            val linkProperties = cm.getLinkProperties(network) ?: continue
            val caps = cm.getNetworkCapabilities(network) ?: continue
            // Never report our own VPN network to the core.
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val name = linkProperties.interfaceName ?: continue
            if (name == DefaultNetworkMonitor.myInterfaceName) continue
            // Java NetworkInterface is optional enrichment only - never gate
            // on it (it can be missing/incomplete on some Android builds).
            val javaInterface = javaInterfaces.find { it.name == name }
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libbox.InterfaceTypeWIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libbox.InterfaceTypeCellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libbox.InterfaceTypeEthernet
                else -> Libbox.InterfaceTypeOther
            }
            var flags = OsConstants.IFF_UP or OsConstants.IFF_RUNNING
            if (javaInterface?.isLoopback == true) flags = flags or OsConstants.IFF_LOOPBACK
            if (javaInterface?.isPointToPoint == true) flags = flags or OsConstants.IFF_POINTOPOINT
            if (javaInterface != null &&
                runCatching { javaInterface.supportsMulticast() }.getOrDefault(false)
            ) {
                flags = flags or OsConstants.IFF_MULTICAST
            }
            // Addresses from LinkProperties first; Java interface as fallback.
            var addresses = linkProperties.linkAddresses.mapNotNull { linkAddress ->
                val addr = linkAddress.address ?: return@mapNotNull null
                val host = if (addr is Inet6Address) {
                    Inet6Address.getByAddress(addr.address).hostAddress
                } else {
                    addr.hostAddress
                } ?: return@mapNotNull null
                "$host/${linkAddress.prefixLength}"
            }
            if (addresses.isEmpty() && javaInterface != null) {
                addresses = javaInterface.interfaceAddresses.map { address ->
                    val host = if (address.address is Inet6Address) {
                        Inet6Address.getByAddress(address.address.address).hostAddress
                    } else {
                        address.address.hostAddress
                    }
                    "$host/${address.networkPrefixLength}"
                }
            }
            val gateway = linkProperties.routes
                .filter { it.destination.prefixLength == 0 }
                .mapNotNull { it.gateway }
                .filterNot { it.isAnyLocalAddress }
                .mapNotNull { it.hostAddress }
            val mtu = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && linkProperties.mtu > 0 -> linkProperties.mtu
                javaInterface != null -> runCatching { javaInterface.mtu }.getOrDefault(0)
                else -> 0
            }
            val index = javaInterface?.index ?: runCatching { NetworkInterface.getByName(name)?.index ?: -1 }.getOrDefault(-1)
            val ifaceLog = "getInterfaces: $name index=$index mtu=$mtu addrs=$addresses gw=$gateway"
            if (ifaceLog != lastIfaceLog) { lastIfaceLog = ifaceLog; AppLog.i(TAG, ifaceLog) }
            result.add(
                LibboxNetworkInterface().apply {
                    setIndex(index)
                    setMTU(mtu)
                    setName(name)
                    setAddresses(StringListIterator(addresses))
                    setFlags(flags)
                    setType(type)
                    setDNSServer(
                        StringListIterator(
                            linkProperties.dnsServers.mapNotNull { it.hostAddress },
                        ),
                    )
                    // libbox 1.14.10 NetworkInterface has no DNSSearchDomain setter.
                    setGateway(StringListIterator(gateway))
                    setMetered(
                        !caps.hasCapability(
                            NetworkCapabilities.NET_CAPABILITY_NOT_METERED,
                        ),
                    )
                },
            )
        }
        val iterator = result.iterator()
        return object : LibboxNetworkInterfaceIterator {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): LibboxNetworkInterface = iterator.next()
        }
    }

    override fun underNetworkExtension(): Boolean = false

    override fun underAppStore(): Boolean = false

    override fun includeAllNetworks(): Boolean = false

    override fun readWIFIState(): WIFIState {
        return try {
            val wifiManager = service.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val info = wifiManager.connectionInfo ?: return Libbox.newWIFIState("", "")
            var ssid = info.ssid ?: ""
            if (ssid == "<unknown ssid>") return Libbox.newWIFIState("", "")
            if (ssid.startsWith("\"") && ssid.endsWith("\"") && ssid.length >= 2) {
                ssid = ssid.substring(1, ssid.length - 1)
            }
            Libbox.newWIFIState(ssid, info.bssid ?: "")
        } catch (e: Exception) {
            Libbox.newWIFIState("", "")
        }
    }

    override fun clearDNSCache() {
        // Android resolver cache is not app-clearable; nothing to do.
    }

    override fun sendNotification(notification: Notification) {
        service.sendCoreNotification(notification)
    }

    override fun cancelNotification(identifier: String, typeID: Int) {
        service.cancelCoreNotification(identifier, typeID)
    }

    override fun startNeighborMonitor(listener: NeighborUpdateListener) {
        // Neighbour table needs root on Android; silently provide no data
        // instead of failing service start for configs that ask for it.
    }

    override fun closeNeighborMonitor(listener: NeighborUpdateListener) {
    }

    override fun registerMyInterface(name: String) {
        DefaultNetworkMonitor.myInterfaceName = name
    }

    // Shell/SSH/bridge are deliberately refused: a server-supplied config
    // must never be able to open a shell or SSH server in a customer app.
    override fun usePlatformShell(): Boolean = false

    override fun checkPlatformShell() {
        error("platform shell is not supported")
    }

    override fun openShellSession(
        user: PlatformUser,
        command: String,
        environ: StringIterator,
        term: String,
        rows: Int,
        cols: Int,
    ): ShellSession {
        error("platform shell is not supported")
    }

    override fun lookupUser(username: String): PlatformUser {
        error("platform shell is not supported")
    }

    override fun lookupSFTPServer(): String {
        error("platform shell is not supported")
    }

    override fun readSystemSSHHostKey(): String {
        error("platform shell is not supported")
    }

    override fun tailscaleHostname(): String = Build.MODEL ?: "Android"

    override fun usePlatformBridge(): Boolean = false

    override fun createBridge(options: BridgeOptions): BridgeSession {
        error("platform bridge is not supported")
    }
}
