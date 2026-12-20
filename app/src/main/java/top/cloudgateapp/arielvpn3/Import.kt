package top.cloudgateapp.arielvpn3

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Generic import: user pastes their own subscription / config link.
 * Supports (a) sing-box JSON config URL, (b) base64 or plain URI
 * subscription (vless/vmess/trojan/ss/hysteria2), (c) a single URI.
 * URI lists are converted app-side into the same sing-box config shape
 * the backend builds (urltest Auto + direct rules). Background thread.
 */
object Import {

    data class Imported(val configJson: String, val nodes: Int)

    fun fetchAndConvert(link: String): Imported? {
        val text = fetch(link.trim()) ?: return null
        return convert(text)
    }

    fun convert(rawText: String): Imported? {
        val text = rawText.trim()
        if (text.isEmpty()) return null
        // (a) sing-box JSON config
        if (text.startsWith("{")) {
            val json = runCatching { JSONObject(text) }.getOrNull()
            val outbounds = json?.optJSONArray("outbounds")
            if (json != null && outbounds != null && outbounds.length() > 0) {
                return Imported(ensureTunInbound(json).toString(), countNodes(outbounds))
            }
        }
        // (b) URI list, plain or base64
        var lines = text.lines().map { it.trim() }.filter { it.contains("://") }
        if (lines.isEmpty()) {
            val decoded = runCatching {
                String(Base64.decode(text.replace('-', '+').replace('_', '/'), Base64.DEFAULT))
            }.getOrNull()
            if (decoded != null) {
                lines = decoded.lines().map { it.trim() }.filter { it.contains("://") }
            }
        }
        if (lines.isEmpty()) return null
        val nodes = mutableListOf<JSONObject>()
        val seen = mutableMapOf<String, Int>()
        for (line in lines) {
            val ob = parseLink(line) ?: continue
            if (ob.optString("server").isBlank()) continue
            var tag = ob.optString("tag").ifBlank { "node" }
            val count = (seen[tag] ?: 0) + 1
            seen[tag] = count
            if (count > 1) tag = "$tag $count"
            ob.put("tag", tag)
            nodes.add(ob)
        }
        if (nodes.isEmpty()) return null
        return Imported(buildConfig(nodes).toString(), nodes.size)
    }

    private fun fetch(link: String): String? {
        // A bare share URI pasted directly (no fetch needed).
        if (!link.startsWith("http://") && !link.startsWith("https://")) {
            return link
        }
        return runCatching {
            val conn = URL(link).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "Arielvpn-v3")
            try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.bufferedReader().readText()
            } finally {
                conn.disconnect()
            }
        }.onFailure { AppLog.w("Import", "fetch failed: ${it.message}") }.getOrNull()
    }

    private fun countNodes(outbounds: JSONArray): Int {
        var n = 0
        for (i in 0 until outbounds.length()) {
            val type = outbounds.optJSONObject(i)?.optString("type") ?: continue
            if (type !in setOf("selector", "urltest", "direct", "block", "dns")) n++
        }
        return n
    }

    /** Imported JSON may lack our tun inbound; add it if absent. */
    private fun ensureTunInbound(json: JSONObject): JSONObject {
        val inbounds = json.optJSONArray("inbounds") ?: JSONArray()
        var hasTun = false
        for (i in 0 until inbounds.length()) {
            if (inbounds.optJSONObject(i)?.optString("type") == "tun") hasTun = true
        }
        if (!hasTun) {
            inbounds.put(tunInbound())
            json.put("inbounds", inbounds)
        }
        return json
    }

    private fun tunInbound(): JSONObject = JSONObject()
        .put("type", "tun").put("tag", "tun-in")
        .put("address", JSONArray(listOf("172.19.0.1/30", "fdfe:dcba:9876::1/126")))
        .put("auto_route", true).put("strict_route", true)
        .put("stack", "mixed").put("mtu", 9000)
        .put("route_address", JSONArray(listOf("0.0.0.0/0", "::/0")))

    // ---- URI parsing (mirrors backend sb_parse_*) ----

    private fun b64d(s: String): ByteArray {
        var v = s.trim().replace('-', '+').replace('_', '/')
        while (v.length % 4 != 0) v += "="
        return Base64.decode(v, Base64.DEFAULT)
    }

    private fun queryParams(uri: Uri): Map<String, String> =
        uri.queryParameterNames.associateWith { uri.getQueryParameter(it) ?: "" }

    private fun tlsBlock(params: Map<String, String>, host: String): JSONObject? {
        val sec = (params["security"] ?: "").lowercase()
        if (sec != "tls" && sec != "reality") return null
        val tls = JSONObject()
            .put("enabled", true)
            .put("server_name", params["sni"]?.takeIf { it.isNotBlank() } ?: host)
            .put("insecure", false)
        params["alpn"]?.takeIf { it.isNotBlank() }?.let {
            tls.put("alpn", JSONArray(it.split(",").filter { a -> a.isNotBlank() }))
        }
        tls.put("utls", JSONObject().put("enabled", true)
            .put("fingerprint", params["fp"]?.takeIf { it.isNotBlank() } ?: "chrome"))
        if (sec == "reality") {
            tls.put("reality", JSONObject().put("enabled", true)
                .put("public_key", params["pbk"] ?: "")
                .put("short_id", params["sid"] ?: ""))
        }
        return tls
    }

    private fun transportBlock(params: Map<String, String>): JSONObject? =
        when ((params["type"] ?: "tcp").lowercase()) {
            "ws" -> JSONObject().put("type", "ws")
                .put("path", params["path"]?.takeIf { it.isNotBlank() } ?: "/").apply {
                    params["host"]?.takeIf { it.isNotBlank() }?.let {
                        put("headers", JSONObject().put("Host", it))
                    }
                }
            "grpc" -> JSONObject().put("type", "grpc")
                .put("service_name", params["serviceName"] ?: "")
            "httpupgrade", "http-upgrade" -> JSONObject().put("type", "httpupgrade")
                .put("path", params["path"]?.takeIf { it.isNotBlank() } ?: "/").apply {
                    params["host"]?.takeIf { it.isNotBlank() }?.let { put("host", it) }
                }
            "http" -> JSONObject().put("type", "http")
                .put("path", params["path"]?.takeIf { it.isNotBlank() } ?: "/").apply {
                    params["host"]?.takeIf { it.isNotBlank() }?.let {
                        put("host", JSONArray(listOf(it)))
                    }
                }
            else -> null
        }

    private fun parseLink(link: String): JSONObject? = runCatching {
        val uri = Uri.parse(link)
        val scheme = uri.scheme?.lowercase() ?: return null
        val host = uri.host ?: ""
        var name = (uri.fragment ?: "").substringBefore("?").trim()
        if (name.isBlank()) name = host.ifBlank { "node" }
        name = name.replace(Regex("\\s+"), " ").take(60).ifBlank { "node" }
        val params = queryParams(uri)
        when (scheme) {
            "vless" -> {
                if ((params["type"] ?: "").lowercase() == "xhttp") return null
                JSONObject().put("type", "vless").put("tag", name)
                    .put("server", host).put("server_port", if (uri.port > 0) uri.port else 443)
                    .put("uuid", Uri.decode(uri.userInfo ?: "")).apply {
                        params["flow"]?.takeIf { it.isNotBlank() }?.let { put("flow", it) }
                        tlsBlock(params, host)?.let { put("tls", it) }
                        transportBlock(params)?.let { put("transport", it) }
                    }
            }
            "trojan" -> {
                if ((params["type"] ?: "").lowercase() == "xhttp") return null
                JSONObject().put("type", "trojan").put("tag", name)
                    .put("server", host).put("server_port", if (uri.port > 0) uri.port else 443)
                    .put("password", Uri.decode(uri.userInfo ?: "")).apply {
                        put("tls", tlsBlock(params, host) ?: JSONObject()
                            .put("enabled", true)
                            .put("server_name", params["sni"]?.takeIf { it.isNotBlank() } ?: host))
                        transportBlock(params)?.let { put("transport", it) }
                    }
            }
            "ss" -> {
                val userInfo = Uri.decode(uri.userInfo ?: "")
                var method = userInfo
                var password = ""
                // userInfo may be method:password (password in authority part
                // is not exposed separately; Uri keeps it in userInfo).
                if (userInfo.contains(":")) {
                    method = userInfo.substringBefore(":")
                    password = userInfo.substringAfter(":")
                } else {
                    val decoded = String(b64d(userInfo))
                    method = decoded.substringBefore(":")
                    password = decoded.substringAfter(":", "")
                }
                if (password.isEmpty()) return null
                JSONObject().put("type", "shadowsocks").put("tag", name)
                    .put("server", host).put("server_port", if (uri.port > 0) uri.port else 8388)
                    .put("method", method).put("password", password)
            }
            "hysteria2", "hy2" -> JSONObject().put("type", "hysteria2").put("tag", name)
                .put("server", host).put("server_port", if (uri.port > 0) uri.port else 443)
                .put("password", Uri.decode(uri.userInfo ?: "")).apply {
                    if (params["obfs"] == "salamander" && !params["obfs-password"].isNullOrBlank()) {
                        put("obfs", JSONObject().put("type", "salamander")
                            .put("password", params["obfs-password"]))
                    }
                    put("tls", JSONObject().put("enabled", true)
                        .put("server_name", params["sni"]?.takeIf { it.isNotBlank() } ?: host)
                        .put("insecure", params["insecure"] in setOf("1", "true")))
                }
            "vmess" -> {
                val cfg = JSONObject(String(b64d(link.substring(8).substringBefore("#"))))
                val p = mapOf(
                    "type" to cfg.optString("net", "tcp"),
                    "security" to if (cfg.optString("tls") == "tls") "tls" else "",
                    "sni" to cfg.optString("sni").ifBlank { cfg.optString("host") },
                    "host" to cfg.optString("host"),
                    "path" to cfg.optString("path", "/"),
                    "serviceName" to cfg.optString("path"),
                )
                if (p["type"]?.lowercase() == "xhttp") return null
                val server = cfg.optString("add")
                JSONObject().put("type", "vmess")
                    .put("tag", name.ifBlank { cfg.optString("ps", "vmess") })
                    .put("server", server)
                    .put("server_port", cfg.optString("port").toIntOrNull() ?: 443)
                    .put("uuid", cfg.optString("id"))
                    .put("security", cfg.optString("scy", "auto"))
                    .put("alter_id", cfg.optString("aid").toIntOrNull() ?: 0).apply {
                        tlsBlock(p, server)?.let { put("tls", it) }
                        transportBlock(p)?.let { put("transport", it) }
                    }
            }
            else -> null
        }
    }.onFailure { AppLog.w("Import", "parse failed: ${it.message}") }.getOrNull()

    // ---- Config build (same shape/rules as backend sb_build_config) ----

    private fun buildConfig(nodes: List<JSONObject>): JSONObject {
        val tags = nodes.map { it.getString("tag") }
        val outbounds = JSONArray()
            .put(JSONObject().put("type", "selector").put("tag", "Proxy")
                .put("outbounds", JSONArray(listOf("Auto") + tags)).put("default", "Auto"))
            .put(JSONObject().put("type", "urltest").put("tag", "Auto")
                .put("outbounds", JSONArray(tags))
                .put("url", "https://www.gstatic.com/generate_204")
                .put("interval", "15m").put("tolerance", 50))
        nodes.forEach { outbounds.put(it) }
        outbounds.put(JSONObject().put("type", "direct").put("tag", "direct"))
        outbounds.put(JSONObject().put("type", "block").put("tag", "block"))

        val rules = JSONArray()
            .put(JSONObject().put("action", "sniff"))
            .put(JSONObject().put("protocol", "dns").put("action", "hijack-dns"))
            .put(JSONObject().put("ip_is_private", true).put("outbound", "direct"))
            .put(JSONObject().put("domain_suffix", JSONArray(listOf(
                "youtube.com", "youtu.be", "googlevideo.com", "ytimg.com",
                "youtube-nocookie.com", "tiktok.com", "tiktokcdn.com",
                "tiktokv.com", "muscdn.com", "musical.ly",
                "telegram.org", "telegram.me", "t.me", "telegra.ph",
            ))).put("outbound", "direct"))
            .put(JSONObject().put("package_name", JSONArray(listOf(
                "com.google.android.youtube", "com.zhiliaoapp.musically",
                "com.ss.android.ugc.trill", "org.telegram.messenger",
                "org.thunderdog.challegram", "org.telegram.messenger.web",
            ))).put("outbound", "direct"))
            .put(JSONObject().put("domain", JSONArray(listOf("mm"))).put("outbound", "direct"))
            .put(JSONObject().put("domain_suffix", JSONArray(listOf(
                ".mm", "kbzpay.com", "kbzbank.com", "ayabank.com",
                "ayaibanking.com", "yomabank.com",
            ))).put("outbound", "direct"))
            .put(JSONObject().put("package_name", JSONArray(listOf(
                "com.kbzbank.kpaycustomer", "mm.com.wavemoney.wavepay",
                "com.yomabank.mobile",
            ))).put("outbound", "direct"))
            .put(JSONObject().put("network", "udp").put("port", 443).put("action", "reject"))

        return JSONObject()
            .put("log", JSONObject().put("level", "debug").put("timestamp", true))
            .put("dns", JSONObject()
                .put("servers", JSONArray()
                    .put(JSONObject().put("type", "https").put("tag", "dns-remote")
                        .put("server", "1.1.1.1").put("detour", "Proxy"))
                    .put(JSONObject().put("type", "https").put("tag", "dns-local")
                        .put("server", "8.8.8.8")))
                .put("final", "dns-remote").put("strategy", "ipv4_only"))
            .put("inbounds", JSONArray().put(tunInbound())
                .put(JSONObject().put("type", "mixed").put("tag", "mixed-in")
                    .put("listen", "127.0.0.1").put("listen_port", 2080)))
            .put("outbounds", outbounds)
            .put("route", JSONObject().put("rules", rules)
                .put("final", "Proxy").put("auto_detect_interface", true)
                .put("default_domain_resolver", "dns-local"))
    }
}
