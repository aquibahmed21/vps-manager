package com.aquib.vpshost

import com.aquib.vpsui.*

import android.content.Context
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Settings the Monitor app can read and change remotely (mirrors the host's own Settings and AI screens).
 * Plain settings travel through [read] and [write]. Passwords, PINs and keys travel only through [secrets] and [writeSecrets].
 */
object ManageConfig {
    private fun turnJson(prefs: Prefs) = JSONArray().also { a ->
        parseTurnJson(prefs.turnServersJson).forEach { a.put(JSONObject().put("urls", it.urls).put("username", it.username).put("credential", it.credential)) }
    }

    private fun stunJson(prefs: Prefs) = JSONArray().also { a -> parseStunJson(prefs.stunServersJson).forEach { a.put(it) } }

    fun read(ctx: Context, prefs: Prefs): JSONObject {
        val ver = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
        val perms = JSONArray().also { a -> Perm.values().forEach { a.put(JSONObject().put("title", it.title).put("granted", Permissions.has(ctx, it))) } }
        return JSONObject()
            .put("ice", JSONObject().put("stun", stunJson(prefs)).put("turn", turnJson(prefs)))
            .put("llm", JSONObject().put("auto", prefs.llmAuto).put("requireKey", prefs.llmRequireKey))
            .put("tunnel", JSONObject().put("host", prefs.tunnelHost).put("fixed", prefs.tunnelToken.isNotBlank()))
            .put("github", JSONObject().put("tokenSet", prefs.githubToken.isNotBlank()))
            .put("batteryAlarm", prefs.batteryAlarm)
            .put("repos", JSONObject().put("code", "${Config.EXPRESS_OWNER}/${Config.EXPRESS_REPO}").put("pointer", "${Config.POINTER_OWNER}/${Config.POINTER_REPO}")
                .put("site", Config.POINTER_PAGES_URL).put("folder", RepoManager(ctx).repoDir.path))
            .put("permissions", perms)
            .put("about", JSONObject().put("version", ver).put("runtime", "Node.js 18 (embedded) + cloudflared"))
    }

    /** Applies any of: ice {stun, turn}, llmAuto, llmRequireKey, batteryAlarm. Returns what changed. */
    fun write(ctx: Context, prefs: Prefs, b: JSONObject): List<String> {
        val changed = ArrayList<String>()
        b.optJSONObject("ice")?.let { ice ->
            val stun = ice.optJSONArray("stun") ?: JSONArray()
            val turn = ice.optJSONArray("turn") ?: JSONArray()
            val stunOut = JSONArray(); for (i in 0 until stun.length()) stun.optString(i).trim().takeIf { it.isNotEmpty() }?.let { stunOut.put(it) }
            val turnOut = JSONArray()
            for (i in 0 until turn.length()) {
                val o = turn.optJSONObject(i) ?: continue
                val urls = o.optString("urls").trim()
                if (urls.isEmpty()) continue
                turnOut.put(JSONObject().put("urls", urls).apply {
                    o.optString("username").takeIf { it.isNotBlank() }?.let { put("username", it) }
                    o.optString("credential").takeIf { it.isNotBlank() }?.let { put("credential", it) }
                })
            }
            prefs.stunServersJson = stunOut.toString(); prefs.turnServersJson = turnOut.toString(); changed += "STUN/TURN servers"
        }
        if (b.has("llmAuto")) { prefs.llmAuto = b.getBoolean("llmAuto"); changed += "AI start on demand" }
        if (b.has("llmRequireKey")) { prefs.llmRequireKey = b.getBoolean("llmRequireKey"); changed += "AI key requirement" }
        if (b.has("llmAuto") || b.has("llmRequireKey")) LlamaManager(ctx) { _, _ -> }.writeConf(prefs.llmKey, HostService.state.value.llm.ready, prefs.llmRequireKey)
        if (b.has("batteryAlarm")) {
            val on = b.getBoolean("batteryAlarm"); prefs.batteryAlarm = on
            if (on) BatteryGuardService.start(ctx) else BatteryGuardService.stop(ctx)
            changed += "low-battery alarm"
        }
        return changed
    }

    fun secrets(prefs: Prefs): JSONObject = JSONObject()
        .put("adminToken", prefs.adminToken).put("llmKey", prefs.llmKey).put("githubToken", prefs.githubToken)
        .put("tunnelToken", prefs.tunnelToken).put("tunnelHost", prefs.tunnelHost).put("rootPin", prefs.rootPin)
        .put("rootPhone", prefs.rootPhone).put("rootPassword", prefs.rootPassword)
        .put("adminPhones", prefs.adminPhones).put("adminPasswords", prefs.adminPasswords)

    /**
     * Applies any of the keys in [secrets]. "newLlmKey" and "newAdminToken" (true) make the phone create a fresh value.
     * Returns the names changed (never the values) and the new admin token when it was replaced.
     */
    fun writeSecrets(ctx: Context, prefs: Prefs, b: JSONObject): Pair<List<String>, String?> {
        val changed = ArrayList<String>(); var newAdmin: String? = null
        fun str(k: String) = b.optString(k)
        if (b.has("githubToken")) { prefs.githubToken = str("githubToken"); changed += "GitHub token" }
        if (b.has("tunnelToken")) { prefs.tunnelToken = str("tunnelToken"); changed += "tunnel token" }
        if (b.has("tunnelHost")) { prefs.tunnelHost = str("tunnelHost"); changed += "tunnel hostname" }
        if (b.has("rootPin")) { prefs.rootPin = str("rootPin"); changed += "root PIN" }
        if (b.has("rootPhone")) { prefs.rootPhone = str("rootPhone"); changed += "root phone" }
        if (b.has("rootPassword")) { prefs.rootPassword = str("rootPassword"); changed += "root password" }
        if (b.has("adminPhones")) { prefs.adminPhones = str("adminPhones"); changed += "admin phones" }
        if (b.has("adminPasswords")) { prefs.adminPasswords = str("adminPasswords"); changed += "admin passwords" }
        if (b.has("llmKey")) { prefs.llmKey = str("llmKey").trim().ifEmpty { Prefs.newKey() }; changed += "AI key" }
        if (b.optBoolean("newLlmKey")) { prefs.llmKey = Prefs.newKey(); changed += "AI key" }
        if (changed.contains("AI key")) LlamaManager(ctx) { _, _ -> }.writeConf(prefs.llmKey, HostService.state.value.llm.ready, prefs.llmRequireKey)
        if (b.optBoolean("newAdminToken")) {
            newAdmin = "adm-" + ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
            prefs.adminToken = newAdmin; changed += "admin token"
        }
        return changed to newAdmin
    }

    /** Tests the saved STUN and TURN lists from this phone's network, like the Settings screen's "Test all". */
    fun iceTest(prefs: Prefs): JSONObject {
        val stun = parseStunJson(prefs.stunServersJson); val turn = parseTurnJson(prefs.turnServersJson)
        val checks = runBlocking { IceProbe.checkAll(stun, turn.map { Triple(it.urls, it.username, it.credential) }) }
        return JSONObject().put("checks", JSONArray().also { a -> checks.forEach { a.put(JSONObject().put("label", it.label).put("kind", it.kind.name).put("detail", it.detail)) } })
    }

    fun githubCheck(prefs: Prefs): JSONObject {
        val (ok, msg) = runBlocking { GitHubPublisher { prefs.githubToken }.checkAccess() }
        return JSONObject().put("ok", ok).put("message", msg)
    }

    /** One chat question through the same local path the Node server uses. */
    fun llmTest(prefs: Prefs): JSONObject {
        val o = runBlocking { testPrompt("http://127.0.0.1:${Config.SERVER_PORT}/v1", prefs.llmKey, false) }
        return JSONObject().put("kind", o.kind.name).put("title", o.title).put("detail", o.detail)
    }
}
