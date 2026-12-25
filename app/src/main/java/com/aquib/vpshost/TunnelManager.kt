package com.aquib.vpshost

import com.aquib.vpsui.*

import android.content.Context
import java.io.File

/** Runs cloudflared (shipped as libcloudflared.so so Android allows executing it) and extracts the quick-tunnel URL. */
class TunnelManager(private val ctx: Context, private val log: (String, Lvl) -> Unit) {
    private var proc: Process? = null
    @Volatile var url: String? = null; private set
    val alive get() = proc?.isAlive == true

    private val urlRegex = Regex("https://([a-z0-9-]+)\\.trycloudflare\\.com")

    fun start(onUrl: (String) -> Unit) {
        stop()
        val bin = File(ctx.applicationInfo.nativeLibraryDir, "libcloudflared.so")
        if (!bin.exists()) { log("cloudflared binary missing: ${bin.path}", Lvl.ERROR); return }
        // A named tunnel (token + hostname set in Settings) keeps the same public address across restarts.
        val prefs = Prefs(ctx)
        val named = prefs.tunnelToken.isNotBlank() && prefs.tunnelHost.isNotBlank()
        val args = if (named) listOf(bin.path, "tunnel", "--no-autoupdate", "--protocol", "http2", "--metrics", "127.0.0.1:$METRICS_PORT", "run", "--token", prefs.tunnelToken)
        else listOf(bin.path, "tunnel", "--no-autoupdate", "--protocol", "http2", "--metrics", "127.0.0.1:$METRICS_PORT", "--url", "http://127.0.0.1:${Config.SERVER_PORT}")
        val pb = ProcessBuilder(args).redirectErrorStream(true)
        pb.environment()["HOME"] = ctx.filesDir.path
        pb.environment()["TMPDIR"] = ctx.cacheDir.path
        pb.environment()["SSL_CERT_DIR"] = "/system/etc/security/cacerts" // Go has no CA store on Android
        val p = pb.start(); proc = p; url = null
        if (named) { val fixed = "https://${prefs.tunnelHost}"; url = fixed; log("Using the fixed address $fixed", Lvl.INFO); onUrl(fixed) }
        Thread({
            // Stopping destroys the process, which makes this read throw; that is expected, not a crash.
            try {
                p.inputStream.bufferedReader().forEachLine { line ->
                    logLine(line)
                    val m = urlRegex.find(line)
                    if (m != null && m.groupValues[1] != "api" && url == null) { url = m.value; onUrl(m.value) }
                }
            } catch (_: java.io.IOException) { }
        }, "cf-reader").start()
    }

    /** True once cloudflared has a live connection to Cloudflare's edge. Asked locally, so it never touches DNS
     *  (probing a brand-new hostname too early can get a "not found" answer cached by the phone or router). */
    fun ready(): Boolean = runCatching {
        val c = java.net.URL("http://127.0.0.1:$METRICS_PORT/ready").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 2000; c.readTimeout = 2000; c.responseCode == 200
    }.getOrDefault(false)

    /** Does Cloudflare's public DNS know this tunnel name yet? Asked over HTTPS to 1.1.1.1 so the phone's own resolver
     *  (and the router) never cache a "not found" for it. */
    fun dnsLive(): Boolean = runCatching {
        val host = url?.removePrefix("https://") ?: return false
        val c = java.net.URL("https://1.1.1.1/dns-query?name=$host&type=A").openConnection() as java.net.HttpURLConnection
        c.setRequestProperty("accept", "application/dns-json"); c.connectTimeout = 4000; c.readTimeout = 4000
        org.json.JSONObject(c.inputStream.bufferedReader().readText()).optInt("Status", 3) == 0
    }.getOrDefault(true) // if the DNS-over-HTTPS check itself can't run, don't block publishing

    /** Condense cloudflared's output: drop its ASCII tables, keep level, strip the timestamp. */
    private fun logLine(line: String) {
        val m = Regex("^\\S+Z (INF|ERR|WRN) (.*)$").find(line)
        val msg = (m?.groupValues?.get(2) ?: line).trim()
        if (msg.startsWith("|") || msg.startsWith("+") || msg.isEmpty()) return
        // "local resolver" is cloudflared's optional private-DNS proxy; irrelevant here, so don't show it as an error.
        val lvl = when {
            msg.contains("DNS local resolver") -> Lvl.WARN
            msg.contains("Unable to reach the origin service") -> Lvl.WARN // a request arrived while Node was restarting
            m?.groupValues?.get(1) == "ERR" -> Lvl.ERROR
            m?.groupValues?.get(1) == "WRN" -> Lvl.WARN
            else -> Lvl.INFO
        }
        log(if (msg.contains("Unable to reach the origin service")) "tunnel: a request arrived while the Node server was restarting (harmless)" else "tunnel: ${msg.take(220)}", lvl)
    }

    fun stop() { proc?.destroyForcibly(); proc = null; url = null }

    companion object { const val METRICS_PORT = 20241 }
}
