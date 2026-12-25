package com.aquib.vpshost

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Remote-management API for the VPS Monitor app. Listens on loopback only; the Node gateway forwards /manage here
 * (so it travels through the same Cloudflare tunnel). EVERY request must carry "Authorization: Bearer <admin token>".
 */
class ManagementServer(private val ctx: Context, private val prefs: Prefs) {
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false

    // Brute-force guard: too many wrong tokens in a minute locks the API for a minute.
    private val failures = ArrayDeque<Long>()
    @Volatile private var lockedUntil = 0L

    fun start() {
        if (running) return
        running = true
        server = ServerSocket(Config.MANAGE_PORT, 32, InetAddress.getByName("127.0.0.1"))
        Thread({
            while (running) {
                val s = try { server?.accept() } catch (_: Exception) { null } ?: break
                pool.execute { runCatching { handle(s) }; runCatching { s.close() } }
            }
        }, "manage-accept").start()
    }

    fun stop() { running = false; runCatching { server?.close() }; pool.shutdownNow() }

    // ---------------- HTTP plumbing ----------------
    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>, val body: ByteArray) {
        fun json(): JSONObject = if (body.isEmpty()) JSONObject() else JSONObject(String(body))
    }

    private fun readLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = inp.read(); if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar()); if (sb.length > 16384) throw IllegalStateException("header too long")
        }
    }

    private fun parse(inp: InputStream): Req? {
        val first = readLine(inp) ?: return null
        val parts = first.split(" "); if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        while (true) { val l = readLine(inp) ?: break; if (l.isEmpty()) break; val i = l.indexOf(':'); if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim() }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len > 1_000_000) throw IllegalStateException("body too large")
        val body = ByteArray(len); var read = 0
        while (read < len) { val n = inp.read(body, read, len - read); if (n < 0) break; read += n }
        val rawPath = parts[1].substringBefore('?')
        val q = HashMap<String, String>()
        parts[1].substringAfter('?', "").split('&').filter { it.isNotEmpty() }.forEach { kv ->
            val k = kv.substringBefore('='); val v = kv.substringAfter('=', "")
            q[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
        }
        return Req(parts[0].uppercase(), rawPath, q, headers, body)
    }

    private fun respond(out: OutputStream, code: Int, body: ByteArray, type: String = "application/json", extra: Map<String, String> = emptyMap()) {
        val head = StringBuilder("HTTP/1.1 $code ${reason(code)}\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\nCache-Control: no-store\r\nConnection: close\r\n")
        extra.forEach { (k, v) -> head.append("$k: $v\r\n") }
        out.write((head.toString() + "\r\n").toByteArray()); out.write(body); out.flush()
    }
    private fun json(out: OutputStream, code: Int, o: Any) = respond(out, code, o.toString().toByteArray())
    private fun err(out: OutputStream, code: Int, msg: String) = json(out, code, JSONObject().put("error", msg))
    private fun reason(c: Int) = when (c) { 200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 403 -> "Forbidden"; 404 -> "Not Found"; 415 -> "Unsupported Media Type"; 416 -> "Range Not Satisfiable"; 206 -> "Partial Content"; 429 -> "Too Many Requests"; else -> "Error" }

    private fun authorized(r: Req): Boolean {
        val now = System.currentTimeMillis()
        if (now < lockedUntil) return false
        val given = r.headers["authorization"]?.removePrefix("Bearer ")?.trim().orEmpty()
        // The Node gateway (same phone) may only ask for the model to be started; it proves itself with the owner key, not the admin token.
        val wake = r.path.removePrefix("/manage") == "/llm/wake" && MessageDigest.isEqual(r.headers["x-owner-key"].orEmpty().toByteArray(), prefs.ownerKey.toByteArray())
        if (wake) return true
        val ok = MessageDigest.isEqual(given.toByteArray(), prefs.adminToken.toByteArray())
        if (!ok) synchronized(failures) {
            failures.addLast(now); while (failures.isNotEmpty() && now - failures.first() > 60_000) failures.removeFirst()
            if (failures.size >= 10) { lockedUntil = now + 60_000; failures.clear(); HostService.addLog("manage: too many wrong tokens; locked for 60 s", Lvl.WARN); Telemetry.event("problem", "Someone entered the wrong admin token too many times. Remote access is locked for one minute.") }
        }
        return ok
    }

    private fun handle(s: Socket) {
        s.soTimeout = 30_000
        val inp = BufferedInputStream(s.getInputStream()); val out = s.getOutputStream()
        val r = try { parse(inp) } catch (e: Exception) { err(out, 400, e.message ?: "bad request"); return } ?: return
        if (System.currentTimeMillis() < lockedUntil) { err(out, 429, "Too many wrong attempts. Try again in a minute."); return }
        if (!authorized(r)) { err(out, if (System.currentTimeMillis() < lockedUntil) 429 else 401, "Invalid or missing admin token"); return }
        try { route(r, out) } catch (e: Exception) { err(out, 500, e.message ?: e.javaClass.simpleName) }
    }

    // ---------------- routes ----------------
    private fun route(r: Req, out: OutputStream) {
        val p = r.path.removePrefix("/manage").trimEnd('/')
        when {
            r.method == "GET" && p == "/status" -> json(out, 200, status())
            r.method == "GET" && p == "/metrics" -> json(out, 200, Telemetry.query((r.query["hours"]?.toIntOrNull() ?: 24).coerceIn(1, 72)).toJson())
            r.method == "GET" && p == "/logs" -> json(out, 200, logs(r.query["source"] ?: "app", (r.query["n"]?.toIntOrNull() ?: 200).coerceIn(1, 1000)))
            r.method == "POST" && p == "/server/start" -> { remote("started the server"); HostService.start(ctx); ok(out) }
            r.method == "POST" && p == "/server/stop" -> { remote("stopped the server"); HostService.stop(ctx); ok(out) }
            r.method == "POST" && p == "/server/update" -> { remote("asked the server to check for code updates"); HostService.update(ctx); ok(out) }
            r.method == "POST" && p == "/server/restart-node" -> { remote("restarted the website server"); HostService.nodeRestartRequested = true; ok(out) }
            // Full restart: Node again, then a brand-new tunnel (new URL, published to the pointer). The reply goes out first.
            r.method == "POST" && p == "/server/restart-all" -> { remote("asked for a full restart with a new public address"); HostService.nodeRestartRequested = true; HostService.tunnelRestartRequested = true; ok(out) }
            r.method == "GET" && p == "/llm/models" -> json(out, 200, llmModels())
            r.method == "POST" && p == "/llm/select" -> {
                val name = r.json().optString("model")
                if (LlamaManager.models().none { it.name == name }) err(out, 404, "No such model") else { prefs.llmModel = name; ok(out) }
            }
            r.method == "POST" && p == "/llm/start" -> {
                remote("started the AI model")
                val b = r.json(); if (b.has("ctx")) prefs.llmCtx = b.getInt("ctx").coerceIn(256, 131072); if (b.has("threads")) prefs.llmThreads = b.getInt("threads").coerceIn(1, 16)
                if (b.optString("model").isNotEmpty()) prefs.llmModel = b.getString("model")
                HostService.llmStart(ctx); ok(out)
            }
            r.method == "POST" && p == "/llm/wake" -> json(out, 200, HostService.llmWake())
            r.method == "POST" && p == "/llm/stop" -> { remote("stopped the AI model"); HostService.llmStop(ctx); ok(out) }
            r.method == "POST" && p == "/llm/download" -> { val u = r.json().optString("url"); if (!u.startsWith("http")) err(out, 400, "url required") else { HostService.download(ctx, u); ok(out) } }
            r.method == "GET" && p == "/fs/list" -> fsList(r, out)
            r.method == "GET" && p == "/fs/read" -> fsRead(r, out)
            r.method == "GET" && p == "/fs/download" -> fsDownload(r, out)
            r.method == "GET" && p == "/fs/stream" -> fsStream(r, out)
            r.method == "POST" && p == "/fs/write" -> fsWrite(r, out)
            p.startsWith("/db/") -> dbRoute(r, p, out)
            p.startsWith("/users/") -> {
                val sub = p.removePrefix("/users/")
                val (code, text) = OwnerApi.call(prefs, r.method, sub, if (r.body.isEmpty()) null else String(r.body))
                if (r.method != "GET" && code in 200..299) remote("changed user access (${r.method} ${sub.substringBefore('/')})")
                respond(out, code, text.toByteArray())
            }
            r.method == "POST" && p == "/fs/delete" -> fsDelete(r, out)
            r.method == "POST" && p == "/fs/mkdir" -> fsMkdir(r, out)
            r.method == "POST" && p == "/fs/rename" -> fsRename(r, out)
            r.method == "POST" && p == "/llm/download-cancel" -> { remote("cancelled the model download"); HostService.cancelDownload(ctx); ok(out) }
            r.method == "POST" && p == "/llm/delete" -> llmDelete(r, out)
            r.method == "POST" && p == "/llm/test" -> json(out, 200, ManageConfig.llmTest(prefs))
            r.method == "GET" && p == "/config" -> json(out, 200, ManageConfig.read(ctx, prefs))
            r.method == "POST" && p == "/config" -> { val c = ManageConfig.write(ctx, prefs, r.json()); if (c.isNotEmpty()) remote("changed " + c.joinToString(", ")); ok(out) }
            r.method == "GET" && p == "/secrets" -> json(out, 200, ManageConfig.secrets(prefs))
            r.method == "POST" && p == "/secrets" -> {
                val (c, newAdmin) = ManageConfig.writeSecrets(ctx, prefs, r.json())
                if (c.isNotEmpty()) remote("changed " + c.joinToString(", "))
                json(out, 200, JSONObject().put("ok", true).apply { newAdmin?.let { put("adminToken", it) } })
            }
            r.method == "POST" && p == "/ice/test" -> json(out, 200, ManageConfig.iceTest(prefs))
            r.method == "POST" && p == "/github/check" -> json(out, 200, ManageConfig.githubCheck(prefs))
            r.method == "GET" && p == "/admin/health" -> nodeProxy(out, "/api/admin/health", false)
            r.method == "GET" && p == "/admin/backup" -> { remote("downloaded a server backup"); nodeProxy(out, "/api/admin/backup" + if (r.query["files"] == "1") "?files=1" else "", true) }
            else -> err(out, 404, "Unknown endpoint: ${r.method} ${r.path}")
        }
    }
    private fun remote(what: String) = Telemetry.event("remote", "The Monitor app $what.")
    private fun ok(out: OutputStream) = json(out, 200, JSONObject().put("ok", true))

    private fun status(): JSONObject {
        val st = HostService.state.value; val bs = BatteryGuardService.state.value
        val am = ctx.getSystemService(ActivityManager::class.java); val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val root = Environment.getExternalStorageDirectory(); val sf = StatFs(root.path)
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temp = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val ver = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull()
        return JSONObject()
            .put("server", JSONObject().put("running", st.running).put("nodeUp", st.nodeUp).put("online", st.online).put("busy", st.busy)
                .put("tunnelUrl", st.tunnelUrl ?: JSONObject.NULL).put("publishedUrl", st.publishedUrl ?: JSONObject.NULL).put("repoSha", st.repoSha).put("repoDate", st.repoDate).put("startedAt", st.serverStartedAt))
            .put("llm", JSONObject().put("running", st.llm.running).put("ready", st.llm.ready).put("model", st.llm.model).put("busy", st.llm.busy)
                .put("error", st.llm.error).put("download", JSONObject().put("name", st.llm.dlName).put("done", st.llm.dlDone).put("total", st.llm.dlTotal).put("error", st.llm.dlError)))
            .put("battery", JSONObject().put("level", bs.level).put("charging", bs.charging).put("tempC", temp).put("alarmEverySec", bs.beepEverySec))
            .put("memory", JSONObject().put("total", mi.totalMem).put("available", mi.availMem))
            .put("storage", JSONObject().put("total", sf.totalBytes).put("free", sf.availableBytes).put("root", root.path))
            .put("device", JSONObject().put("model", Build.MODEL).put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT).put("appVersion", ver))
            .put("uptimeMs", SystemClock.elapsedRealtime()).put("time", System.currentTimeMillis())
    }

    private fun logs(source: String, n: Int): JSONObject {
        val lines = JSONArray()
        when (source) {
            "server" -> { val f = RepoManager(ctx).logFile; if (f.exists()) f.readLines().takeLast(n).forEach { lines.put(JSONObject().put("level", if (it.contains("error", true)) "ERROR" else "INFO").put("msg", it)) } }
            else -> HostService.state.value.logs.filter { source != "llm" || it.msg.startsWith("llm:") }.takeLast(n)
                .forEach { lines.put(JSONObject().put("time", it.time).put("level", it.level.name).put("msg", it.msg)) }
        }
        return JSONObject().put("source", source).put("lines", lines)
    }

    private fun llmModels(): JSONObject {
        val a = JSONArray(); LlamaManager.models().forEach { a.put(JSONObject().put("name", it.name).put("size", it.length())) }
        val v = JSONArray(); LlamaManager.visionFiles().forEach { v.put(JSONObject().put("name", it.name).put("size", it.length())) }
        val sug = JSONArray(); SUGGESTED.forEach { sug.put(JSONObject().put("name", it.name).put("size", it.size).put("url", it.url)) }
        return JSONObject().put("models", a).put("vision", v).put("selected", prefs.llmModel).put("ctx", prefs.llmCtx).put("threads", prefs.llmThreads)
            .put("suggested", sug).put("auto", prefs.llmAuto).put("requireKey", prefs.llmRequireKey).put("dir", LlamaManager.modelsDir.path)
    }

    private fun llmDelete(r: Req, out: OutputStream) {
        val name = r.json().optString("name")
        val f = (LlamaManager.models() + LlamaManager.visionFiles()).firstOrNull { it.name == name } ?: return err(out, 404, "No such model")
        val st = HostService.state.value.llm
        if (st.running && (st.model == name || f.name.contains("mmproj", true))) return err(out, 400, "Stop the AI model first")
        f.delete(); File(f.path + ".part").delete()
        if (prefs.llmModel == name) prefs.llmModel = ""
        remote("deleted the model $name"); ok(out)
    }

    /** Asks the local Node server for an admin route as its owner and passes the answer through (streamed for big downloads). */
    private fun nodeProxy(out: OutputStream, target: String, stream: Boolean) {
        val c = java.net.URL("http://127.0.0.1:${Config.SERVER_PORT}$target").openConnection() as java.net.HttpURLConnection
        try {
            c.connectTimeout = 5000; c.readTimeout = 600_000
            c.setRequestProperty("X-Owner-Key", prefs.ownerKey)
            val code = c.responseCode
            val body = if (code in 200..299) c.inputStream else c.errorStream
            if (!stream || code !in 200..299) { respond(out, code, body?.readBytes() ?: ByteArray(0)); return }
            val head = StringBuilder("HTTP/1.1 200 OK\r\nContent-Type: ${c.contentType ?: "application/octet-stream"}\r\nCache-Control: no-store\r\nConnection: close\r\n")
            c.getHeaderField("Content-Disposition")?.let { head.append("Content-Disposition: $it\r\n") }
            out.write((head.toString() + "\r\n").toByteArray())
            body.use { it.copyTo(out, 64 * 1024) }; out.flush()
        } finally { c.disconnect() }
    }

    // ---------------- files ----------------
    private val storageRoot get() = Environment.getExternalStorageDirectory().canonicalFile
    private fun resolve(path: String?): File = File(if (path.isNullOrEmpty()) storageRoot.path else path).canonicalFile

    private fun fsList(r: Req, out: OutputStream) {
        val dir = resolve(r.query["path"])
        if (!dir.exists()) return err(out, 404, "Not found: ${dir.path}")
        if (!dir.isDirectory) return err(out, 400, "Not a folder: ${dir.path}")
        val kids = dir.listFiles() ?: return err(out, 403, "Can't read this folder (permission denied)")
        val arr = JSONArray()
        kids.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })).take(3000).forEach {
            arr.put(JSONObject().put("name", it.name).put("dir", it.isDirectory).put("size", if (it.isDirectory) -1 else it.length())
                .put("modified", it.lastModified()).put("canWrite", it.canWrite()))
        }
        json(out, 200, JSONObject().put("path", dir.path).put("parent", dir.parentFile?.path ?: JSONObject.NULL).put("entries", arr).put("truncated", kids.size > 3000))
    }

    private fun fsRead(r: Req, out: OutputStream) {
        val f = resolve(r.query["path"]); val max = (r.query["max"]?.toIntOrNull() ?: 200_000).coerceIn(1, 1_000_000)
        if (!f.isFile) return err(out, 404, "Not a file")
        val buf = ByteArray(minOf(f.length(), max.toLong()).toInt()); f.inputStream().use { var o = 0; while (o < buf.size) { val n = it.read(buf, o, buf.size - o); if (n < 0) break; o += n } }
        if (buf.any { it == 0.toByte() }) return err(out, 415, "This looks like a binary file; use download instead")
        json(out, 200, JSONObject().put("path", f.path).put("size", f.length()).put("truncated", f.length() > max).put("text", String(buf)))
    }

    private fun fsDownload(r: Req, out: OutputStream) {
        val f = resolve(r.query["path"]); if (!f.isFile) return err(out, 404, "Not a file")
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${f.length()}\r\nContent-Disposition: attachment; filename=\"${f.name.replace("\"", "")}\"\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        f.inputStream().use { it.copyTo(out, 64 * 1024) }; out.flush()
    }

    /** Plays a media file in place: supports HTTP Range so players can seek without downloading the whole file. */
    private fun fsStream(r: Req, out: OutputStream) {
        val f = resolve(r.query["path"]); if (!f.isFile) return err(out, 404, "Not a file")
        val size = f.length()
        var start = 0L; var end = size - 1; var partial = false
        val range = r.headers["range"]
        if (range != null && range.startsWith("bytes=") && size > 0) {
            val spec = range.removePrefix("bytes=").substringBefore(',').trim()
            val a = spec.substringBefore('-').trim(); val b = spec.substringAfter('-', "").trim()
            val parsed = if (a.isEmpty()) b.toLongOrNull()?.takeIf { it > 0 }?.let { n -> (maxOf(0L, size - n) to size - 1) }
                else a.toLongOrNull()?.let { s -> s to (if (b.isEmpty()) size - 1 else minOf(b.toLongOrNull() ?: -1L, size - 1)) }
            if (parsed == null || parsed.first > parsed.second || parsed.first >= size)
                return respond(out, 416, ByteArray(0), "text/plain", mapOf("Content-Range" to "bytes */$size", "Accept-Ranges" to "bytes"))
            start = parsed.first; end = parsed.second; partial = true
        }
        val len = if (size == 0L) 0L else end - start + 1
        val head = StringBuilder("HTTP/1.1 ${if (partial) "206 Partial Content" else "200 OK"}\r\n")
            .append("Content-Type: ${mediaType(f.name)}\r\nContent-Length: $len\r\nAccept-Ranges: bytes\r\n")
            .append("Content-Disposition: inline; filename=\"${f.name.replace("\"", "")}\"\r\n")
        if (partial) head.append("Content-Range: bytes $start-$end/$size\r\n")
        head.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
        out.write(head.toString().toByteArray())
        if (len > 0) java.io.RandomAccessFile(f, "r").use { raf ->
            raf.seek(start); val buf = ByteArray(64 * 1024); var left = len
            while (left > 0) { val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (n < 0) break; out.write(buf, 0, n); left -= n }
        }
        out.flush()
    }

    private fun mediaType(name: String) = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"; "webm" -> "video/webm"; "mkv" -> "video/x-matroska"; "mov" -> "video/quicktime"
        "3gp" -> "video/3gpp"; "mp3" -> "audio/mpeg"; "m4a", "aac" -> "audio/mp4"; "ogg", "oga", "opus" -> "audio/ogg"
        "wav" -> "audio/wav"; "flac" -> "audio/flac"; "amr" -> "audio/amr"
        else -> "application/octet-stream"
    }

    /** Refuses to touch the storage root itself or anything above it. */
    private fun protectedPath(f: File) = f == storageRoot || f.path.length < storageRoot.path.length || !f.path.startsWith(storageRoot.path)

    private fun fsDelete(r: Req, out: OutputStream) {
        val f = resolve(r.json().optString("path"))
        if (!f.exists()) return err(out, 404, "Not found")
        if (protectedPath(f)) return err(out, 403, "Refusing to delete the storage root or system folders")
        val done = if (f.isDirectory) f.deleteRecursively() else f.delete()
        HostService.addLog("manage: deleted ${f.path}" + if (done) "" else " (failed)", if (done) Lvl.WARN else Lvl.ERROR)
        Telemetry.event(if (done) "remote" else "problem", if (done) "The Monitor app deleted ${if (f.isDirectory) "the folder" else "the file"} ${f.name}." else "The Monitor app tried to delete ${f.name}, but it could not be removed.")
        if (done) ok(out) else err(out, 500, "Could not delete (in use or permission denied)")
    }

    private fun fsMkdir(r: Req, out: OutputStream) {
        val f = resolve(r.json().optString("path")); if (protectedPath(f)) return err(out, 403, "Not allowed here")
        if (f.mkdirs() || f.isDirectory) { Telemetry.event("remote", "The Monitor app created the folder ${f.name}."); ok(out) } else err(out, 500, "Could not create folder")
    }

    private fun fsRename(r: Req, out: OutputStream) {
        val b = r.json(); val f = resolve(b.optString("path")); val to = resolve(b.optString("to"))
        if (!f.exists()) return err(out, 404, "Not found")
        if (protectedPath(f) || protectedPath(to)) return err(out, 403, "Not allowed here")
        if (to.exists()) return err(out, 400, "Target already exists")
        if (f.renameTo(to)) { Telemetry.event("remote", "The Monitor app renamed ${f.name} to ${to.name}."); ok(out) } else err(out, 500, "Could not rename")
    }

    /** Saves edited text (e.g. a .json file) from the Monitor: written to a temp file then renamed, so a dropped connection can't leave half a file. */
    private fun fsWrite(r: Req, out: OutputStream) {
        val b = r.json(); val f = resolve(b.optString("path")); if (protectedPath(f)) return err(out, 403, "Not allowed here")
        if (!f.isFile) return err(out, 404, "Not a file")
        if (!b.has("text")) return err(out, 400, "Missing text")
        val tmp = File(f.parentFile, f.name + ".tmp-edit")
        try {
            tmp.writeText(b.getString("text"))
            if (!tmp.renameTo(f)) { f.writeText(b.getString("text")); tmp.delete() }
        } catch (e: Exception) { tmp.delete(); return err(out, 500, "Could not save: ${e.message}") }
        HostService.addLog("manage: edited ${f.path}", Lvl.WARN)
        Telemetry.event("remote", "The Monitor app edited the file ${f.name}.")
        ok(out)
    }

    private fun dbRoute(r: Req, p: String, out: OutputStream) {
        val b = if (r.method == "POST") r.json() else JSONObject()
        val f = resolve(if (r.method == "POST") b.optString("path") else r.query["path"])
        if (protectedPath(f)) return err(out, 403, "Not allowed here")
        val table = if (r.method == "POST") b.optString("table") else r.query["table"] ?: ""
        try {
            when {
                r.method == "GET" && p == "/db/tables" -> json(out, 200, DbTools.tables(f))
                r.method == "GET" && p == "/db/rows" -> json(out, 200, DbTools.rows(f, table, (r.query["limit"]?.toIntOrNull() ?: 50).coerceIn(1, 200), (r.query["offset"]?.toIntOrNull() ?: 0).coerceAtLeast(0)))
                r.method == "POST" && p == "/db/update" -> { DbTools.update(f, table, b.getLong("rowid"), b.getJSONObject("values")); dbLog(f, "edited a row in $table"); ok(out) }
                r.method == "POST" && p == "/db/insert" -> { val id = DbTools.insert(f, table, b.optJSONObject("values") ?: JSONObject()); dbLog(f, "added a row to $table"); json(out, 200, JSONObject().put("ok", true).put("rowid", id)) }
                r.method == "POST" && p == "/db/delete" -> { DbTools.delete(f, table, b.getLong("rowid")); dbLog(f, "deleted a row from $table"); ok(out) }
                r.method == "POST" && p == "/db/sql" -> { val res = DbTools.sql(f, b.optString("sql")); if (res.has("ok")) dbLog(f, "ran an SQL statement"); json(out, 200, res) }
                else -> err(out, 404, "Unknown endpoint")
            }
        } catch (e: DbTools.Bad) { err(out, e.code, e.message ?: "Bad request") }
        catch (e: Exception) { err(out, 400, e.message ?: "Database error") }
    }

    private fun dbLog(f: File, what: String) { HostService.addLog("manage: $what in ${f.path}", Lvl.WARN); Telemetry.event("remote", "The Monitor app $what in ${f.name}.") }
}
