package com.aquib.vpshost

import com.aquib.vpsui.*

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Calls the Node server's user-management routes as "owner" (see 02-express-server/modules/owner.js).
 * The owner key is random, lives only in this app's private storage and is handed to Node as OWNER_KEY.
 * Only the paths listed in [map] can be reached, so this is not a general door into the server.
 */
object OwnerApi {
    private const val FAM = "[a-z0-9][a-z0-9_-]{0,63}"
    private val famPath = Regex("^families/($FAM)(/users(/[0-9a-f]{1,16})?)?$")

    /** Client path -> server path, or null if not allowed. */
    fun map(p: String): String? = when {
        p == "meshcall" -> "/api/admin/users"
        Regex("^meshcall/[^/]{1,40}$").matches(p) -> "/api/admin/users/" + p.removePrefix("meshcall/")
        p == "families" -> "/families"
        p == "family-root" -> "/owner/root-pin"
        famPath.matches(p) -> "/family/" + p.removePrefix("families/")
        else -> null
    }

    /** Returns (http status, body). Lists come back as {"items":[...]} so callers always get a JSON object. */
    fun call(prefs: Prefs, method: String, path: String, body: String?): Pair<Int, String> {
        val target = map(path) ?: return 404 to JSONObject().put("error", "Unknown users endpoint").toString()
        if (method !in setOf("GET", "POST", "PATCH", "DELETE")) return 400 to JSONObject().put("error", "Bad method").toString()
        return try {
            val c = URL("http://127.0.0.1:${Config.SERVER_PORT}$target").openConnection() as HttpURLConnection
            c.connectTimeout = 5000; c.readTimeout = 20_000; c.useCaches = false
            c.requestMethod = method
            c.setRequestProperty("X-Owner-Key", prefs.ownerKey)
            c.setRequestProperty("Accept", "application/json")
            if (body != null) { c.doOutput = true; c.setRequestProperty("Content-Type", "application/json"); c.outputStream.use { it.write(body.toByteArray()) } }
            val code = c.responseCode
            val text = (if (code >= 400) c.errorStream else c.inputStream)?.bufferedReader()?.readText().orEmpty()
            code to (if (text.trimStart().startsWith("[")) "{\"items\":$text}" else text.ifBlank { "{}" })
        } catch (e: Exception) { 502 to JSONObject().put("error", "Server not reachable: ${e.message}").toString() }
    }
}
