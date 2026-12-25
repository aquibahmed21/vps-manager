package com.aquib.vpshost

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aquib.vpsui.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject

private enum class SettingsPage(val label: String, val icon: ImageVector, val subtitle: String) {
    VOIP("VoIP", Icons.Filled.Call, "Calls & relays"),
    FAMILY("Family", Icons.Filled.FamilyRestroom, "Root PIN"),
    SERVER("Server", Icons.Filled.Cloud, "Tunnel & GitHub"),
    DEVICE("Device", Icons.Filled.PhoneAndroid, "Alarm & permissions"),
    ABOUT("About", Icons.Filled.Info, "Version"),
}

@Composable
fun SettingsScreen(tokenProbe: Probe) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    var page by remember { mutableStateOf<SettingsPage?>(null) }
    val p = page
    if (p == null) Page {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)
        SettingsPage.values().forEach { NavRow(it.icon, it.label, it.subtitle) { page = it } }
    } else SubPage(p.label, { page = null }) {
        when (p) {
            SettingsPage.VOIP -> VoipSettings(prefs)
            SettingsPage.FAMILY -> FamilySettings(prefs)
            SettingsPage.SERVER -> ServerSettings(prefs, tokenProbe)
            SettingsPage.DEVICE -> DeviceSettings(prefs)
            SettingsPage.ABOUT -> AboutSettings(ctx)
        }
    }
}

// ── ICE data types ────────────────────────────────────────────────────────────

internal data class TurnEntry(val urls: String, val username: String = "", val credential: String = "")
private data class IcePreset(val name: String, val obj: JSONObject, val selected: Boolean = false)

// ── ICE config JSON helpers ───────────────────────────────────────────────────

internal fun parseStunJson(json: String): MutableList<String> {
    if (json.isBlank()) return mutableListOf()
    return try {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toMutableList()
    } catch (_: Exception) { mutableListOf() }
}

internal fun parseTurnJson(json: String): MutableList<TurnEntry> {
    if (json.isBlank()) return mutableListOf()
    return try {
        val arr = JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { obj ->
                val urls = obj.optString("urls").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                TurnEntry(urls, obj.optString("username"), obj.optString("credential"))
            }
        }.toMutableList()
    } catch (_: Exception) { mutableListOf() }
}

private fun serializeStunJson(list: List<String>): String =
    JSONArray().also { a -> list.forEach { a.put(it) } }.toString()

private fun serializeTurnJson(list: List<TurnEntry>): String =
    JSONArray().also { a ->
        list.forEach { e ->
            a.put(JSONObject().apply {
                put("urls", e.urls)
                if (e.username.isNotBlank()) put("username", e.username)
                if (e.credential.isNotBlank()) put("credential", e.credential)
            })
        }
    }.toString()

private fun iceConfigToJson(prefs: Prefs): String = JSONObject().apply {
    put("stunServers", JSONArray(prefs.stunServersJson.ifBlank { "[]" }))
    put("turnServers", JSONArray(prefs.turnServersJson.ifBlank { "[]" }))
}.toString(2)

/**
 * Merges a preset/config object into the existing lists (appends, deduplicates by URL).
 * Handles both new array format and legacy single-field format.
 * Returns counts of newly added STUN and TURN entries.
 */
internal fun mergeIcePreset(
    obj: JSONObject,
    stunList: MutableList<String>,
    turnList: MutableList<TurnEntry>,
): Pair<Int, Int> {
    var addedStun = 0
    var addedTurn = 0
    val newStun: List<String> = when {
        obj.has("stunServers") -> parseStunJson(obj.getJSONArray("stunServers").toString())
        obj.optString("stunServer").isNotBlank() -> listOf(obj.getString("stunServer"))
        else -> emptyList()
    }
    val newTurn: List<TurnEntry> = when {
        obj.has("turnServers") -> parseTurnJson(obj.getJSONArray("turnServers").toString())
        obj.optString("turnServer").isNotBlank() -> listOf(TurnEntry(obj.getString("turnServer"), obj.optString("turnUsername"), obj.optString("turnCredential")))
        else -> emptyList()
    }
    val existingStunUrls = stunList.toSet()
    for (url in newStun) {
        if (url !in existingStunUrls) { stunList.add(url); addedStun++ }
    }
    val existingTurnUrls = turnList.map { it.urls }.toSet()
    for (entry in newTurn) {
        if (entry.urls !in existingTurnUrls) { turnList.add(entry); addedTurn++ }
    }
    return addedStun to addedTurn
}

// ── shared pieces ─────────────────────────────────────────────────────────────

/** Row with up / down / delete icons for an ordered list. */
@Composable
private fun OrderRow(idx: Int, last: Int, onUp: () -> Unit, onDown: () -> Unit, onDelete: () -> Unit, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        content()
        MiniIcon(Icons.Filled.KeyboardArrowUp, "Move up", onUp, enabled = idx > 0)
        MiniIcon(Icons.Filled.KeyboardArrowDown, "Move down", onDown, enabled = idx < last)
        MiniIcon(Icons.Filled.Delete, "Remove", onDelete, tint = Bad)
    }
}

/** Collapsible "add" form: a button that opens [form], with Add / Cancel. */
@Composable
private fun AddForm(label: String, canAdd: Boolean, onAdd: () -> Unit, onCancel: () -> Unit = {}, form: @Composable ColumnScope.() -> Unit) {
    var open by remember { mutableStateOf(false) }
    if (!open) { Btn(label, { open = true }, icon = Icons.Filled.Add); return }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { form() }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Btn("Add", { onAdd(); open = false }, enabled = canAdd, filled = true)
        Btn("Cancel", { open = false; onCancel() })
    }
}

@Composable
private fun TurnFields(e: TurnEntry, onChange: (TurnEntry) -> Unit) {
    Field("URL", e.urls, { onChange(e.copy(urls = it)) }, hint = "turn:host:3478")
    Field("Username", e.username, { onChange(e.copy(username = it)) })
    Field("Credential", e.credential, { onChange(e.copy(credential = it)) }, secret = true)
}

// ── VoIP ──────────────────────────────────────────────────────────────────────

@Composable
private fun ColumnScope.VoipSettings(prefs: Prefs) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val stunList = remember { mutableStateListOf<String>().also { it.addAll(parseStunJson(prefs.stunServersJson)) } }
    val turnList = remember { mutableStateListOf<TurnEntry>().also { it.addAll(parseTurnJson(prefs.turnServersJson)) } }
    var presets by remember { mutableStateOf<List<IcePreset>>(emptyList()) }
    var importMsg by remember { mutableStateOf("") }
    LaunchedEffect(importMsg) { if (importMsg.isNotEmpty()) { delay(4000); importMsg = "" } }

    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try { ctx.contentResolver.openOutputStream(uri)?.use { it.write(iceConfigToJson(prefs).toByteArray()) }; importMsg = "Exported" }
        catch (e: Exception) { importMsg = "Export failed" }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        try {
            val root = JSONObject(ctx.contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() } ?: "")
            if (root.has("presets")) {
                val arr = root.getJSONArray("presets")
                presets = (0 until arr.length()).map { i -> val o = arr.getJSONObject(i); IcePreset(o.optString("name", "Preset ${i + 1}"), o) }
                importMsg = "${presets.size} presets"
            } else {
                val (s, t) = mergeIcePreset(root, stunList, turnList)
                prefs.stunServersJson = serializeStunJson(stunList); prefs.turnServersJson = serializeTurnJson(turnList)
                importMsg = "+$s STUN, +$t TURN"
            }
        } catch (e: Exception) { importMsg = "Import failed" }
    }

    Panel("Accounts", Icons.Filled.People, info = "Phone numbers with elevated MeshCall access. Passwords apply on server restart; blank keeps the current one.") {
        var rootPhone by remember { mutableStateOf(prefs.rootPhone) }
        var rootPassword by remember { mutableStateOf(prefs.rootPassword) }
        var adminPhones by remember { mutableStateOf(prefs.adminPhones) }
        var adminPasswords by remember { mutableStateOf(prefs.adminPasswords) }
        Field("Root phone", rootPhone, { rootPhone = it }, hint = "9876543210")
        Field("Root password", rootPassword, { rootPassword = it }, secret = true)
        Field("Admin phones", adminPhones, { adminPhones = it }, hint = "comma separated")
        Field("Admin passwords", adminPasswords, { adminPasswords = it }, secret = true, hint = "phone:pass,…")
        SaveButton({ prefs.rootPhone = rootPhone; prefs.rootPassword = rootPassword; prefs.adminPhones = adminPhones; prefs.adminPasswords = adminPasswords })
    }

    Panel("STUN", Icons.Filled.Public, info = "Finds your public address. The first entry is tried first; add more for failover.") {
        var draft by remember { mutableStateOf("") }
        stunList.forEachIndexed { i, u ->
            OrderRow(i, stunList.lastIndex, { stunList.add(i - 1, stunList.removeAt(i)) }, { stunList.add(i + 1, stunList.removeAt(i)) }, { stunList.removeAt(i) }) {
                Text(u, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        AddForm("Add STUN", draft.isNotBlank(), { stunList.add(draft.trim()); draft = "" }, { draft = "" }) { Field("URL", draft, { draft = it }, hint = "stun:host:3478") }
        SaveButton({ prefs.stunServersJson = serializeStunJson(stunList) })
    }

    Panel("TURN", Icons.Filled.Sync, info = "Relays media when direct connections fail. The first entry is tried first.") {
        var draft by remember { mutableStateOf(TurnEntry("")) }
        var open by remember { mutableIntStateOf(-1) }
        turnList.forEachIndexed { i, e ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OrderRow(i, turnList.lastIndex, { turnList.add(i - 1, turnList.removeAt(i)); if (open == i) open = i - 1 }, { turnList.add(i + 1, turnList.removeAt(i)); if (open == i) open = i + 1 },
                    { turnList.removeAt(i); open = -1 }) {
                    Column(Modifier.weight(1f).clickable { open = if (open == i) -1 else i }) {
                        Text(e.urls, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (e.username.isNotBlank()) Text(e.username, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                if (open == i) {
                    var edit by remember(e) { mutableStateOf(e) }
                    TurnFields(edit) { edit = it }
                    Btn("Update", { turnList[i] = edit.copy(urls = edit.urls.trim(), username = edit.username.trim()); open = -1 }, enabled = edit.urls.isNotBlank(), filled = true)
                }
            }
        }
        AddForm("Add TURN", draft.urls.isNotBlank(), { turnList.add(draft.copy(urls = draft.urls.trim(), username = draft.username.trim())); draft = TurnEntry("") }, { draft = TurnEntry("") }) { TurnFields(draft) { draft = it } }
        SaveButton({ prefs.turnServersJson = serializeTurnJson(turnList) })
    }

    Panel("Test", Icons.Filled.NetworkCheck, info = "Checks every listed server from this phone. Save first if you changed the lists.") {
        var checks by remember { mutableStateOf<List<IceCheck>?>(null) }
        var testing by remember { mutableStateOf(false) }
        val hasServers = stunList.isNotEmpty() || turnList.isNotEmpty()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (testing) "Testing…" else if (hasServers) "Test all" else "Add a server", Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            IconAction(Icons.Filled.NetworkCheck, "Test all", {
                testing = true
                scope.launch { checks = IceProbe.checkAll(stunList.toList(), turnList.map { Triple(it.urls, it.username, it.credential) }); testing = false }
            }, enabled = hasServers && !testing)
        }
        checks?.forEach { c ->
            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.padding(top = 5.dp)) { Dot(c.kind.color()) }
                Column(Modifier.weight(1f)) {
                    Text(c.label, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    Text(c.detail, style = MaterialTheme.typography.bodySmall, color = c.kind.color())
                }
            }
        }
        checks?.let { all -> Text("${all.count { it.kind == Kind.OK }} of ${all.size} working", style = MaterialTheme.typography.labelLarge) }
    }

    Panel("Import & export", Icons.Filled.SwapVert, info = "Export the STUN/TURN config as JSON, or import a preset file. A file with several presets shows a picker.") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Btn("Import", { importLauncher.launch(arrayOf("application/json", "*/*")) }, icon = Icons.Filled.FileOpen)
            Btn("Export", { exportLauncher.launch("meshcall-ice-config.json") }, icon = Icons.Filled.Share, filled = true)
        }
        if (importMsg.isNotEmpty()) Text(importMsg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        if (presets.isNotEmpty()) {
            val n = presets.count { it.selected }
            presets.forEachIndexed { idx, pr ->
                Row(Modifier.fillMaxWidth().clickable { presets = presets.toMutableList().also { it[idx] = pr.copy(selected = !pr.selected) } }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(pr.selected, { c -> presets = presets.toMutableList().also { it[idx] = pr.copy(selected = c) } })
                    Text(pr.name, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Btn(if (n > 0) "Merge $n" else "Merge", {
                    var s = 0; var t = 0
                    presets.filter { it.selected }.forEach { p -> val (a, b) = mergeIcePreset(p.obj, stunList, turnList); s += a; t += b }
                    prefs.stunServersJson = serializeStunJson(stunList); prefs.turnServersJson = serializeTurnJson(turnList)
                    importMsg = "+$s STUN, +$t TURN"; presets = emptyList()
                }, enabled = n > 0, filled = true)
                Btn("Cancel", { presets = emptyList() })
            }
        }
    }
}

// ── Family ────────────────────────────────────────────────────────────────────

@Composable
private fun ColumnScope.FamilySettings(prefs: Prefs) {
    Panel("Root PIN", Icons.Filled.Key, info = "Protects the family database. Changes apply after the server restarts. Changing it later needs a re-seed.") {
        var rootPin by remember { mutableStateOf(prefs.rootPin) }
        Field("Root PIN", rootPin, { rootPin = it }, secret = true, numeric = true)
        SaveButton({ prefs.rootPin = rootPin })
    }
}

// ── Server ────────────────────────────────────────────────────────────────────

@Composable
private fun ColumnScope.ServerSettings(prefs: Prefs, tokenProbe: Probe) {
    val scope = rememberCoroutineScope()

    Panel("Fixed address", Icons.Filled.Link, info = "Optional. Create a named tunnel in Cloudflare Zero Trust, route a hostname to http://localhost:${Config.SERVER_PORT}, then paste its token and hostname. Applies when the tunnel restarts. Leave empty for a quick tunnel.") {
        var host by remember { mutableStateOf(prefs.tunnelHost) }
        var token by remember { mutableStateOf(prefs.tunnelToken) }
        Field("Hostname", host, { host = it }, hint = "meshcall.example.com")
        Field("Tunnel token", token, { token = it }, secret = true)
        SaveButton({ prefs.tunnelToken = token; prefs.tunnelHost = host })
    }

    Panel("GitHub", Icons.Filled.Code, info = "A fine-grained token saves each new tunnel URL to ${Config.POINTER_OWNER}/${Config.POINTER_REPO}. Needs Contents read/write; Pages is optional.") {
        var token by remember { mutableStateOf(prefs.githubToken) }
        Field("Token", token, { token = it }, secret = true, hint = "github_pat_…")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SaveButton({ prefs.githubToken = token }, enabled = token.trim() != prefs.githubToken)
            IconAction(Icons.Filled.VerifiedUser, "Check token", {
                prefs.githubToken = token
                scope.launch { tokenProbe.run { val (ok, msg) = GitHubPublisher { prefs.githubToken }.checkAccess(); Outcome(if (ok) Kind.OK else Kind.FAIL, if (ok) "Token works" else "Token problem", msg) } }
            }, enabled = token.isNotBlank(), probe = tokenProbe)
        }
        ResultBanner("Token", tokenProbe)
    }

    Panel("Remote access", Icons.Filled.Key, info = "The Monitor app signs in with this admin token. Anyone holding it has full control, so keep it private.") {
        var adminToken by remember { mutableStateOf(prefs.adminToken) }
        var show by remember { mutableStateOf(false) }
        var confirmNew by remember { mutableStateOf(false) }
        Text(if (show) adminToken else adminToken.take(8) + "…" + adminToken.takeLast(4), style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MiniIcon(if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (show) "Hide" else "Show", { show = !show })
            CopyIcon(adminToken, "Copy token")
            MiniIcon(Icons.Filled.Autorenew, "New token", { confirmNew = true })
        }
        if (confirmNew) Confirm("New token?", "Replace", {
            adminToken = "adm-" + ByteArray(24).also { java.security.SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }; prefs.adminToken = adminToken; confirmNew = false
        }, { confirmNew = false }, text = "Signs out monitors.", danger = true, icon = Icons.Filled.Autorenew)
    }

    Panel("Repositories", Icons.Filled.Folder) {
        StatusRow("Server code", "${Config.EXPRESS_OWNER}/${Config.EXPRESS_REPO}")
        StatusRow("Pointer", "${Config.POINTER_OWNER}/${Config.POINTER_REPO}")
        StatusRow("Site", Config.POINTER_PAGES_URL.removePrefix("https://"), mono = true)
        StatusRow("Folder", RepoManager(LocalContext.current).repoDir.path, mono = true)
    }
}

// ── Device ────────────────────────────────────────────────────────────────────

@Composable
private fun ColumnScope.DeviceSettings(prefs: Prefs) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    Panel("Battery alarm", Icons.Filled.BatteryAlert, info = "Plays on the alarm channel at full volume, even in silent or Do Not Disturb. Stops while charging.") {
        val bs by BatteryGuardService.state.collectAsState()
        var enabled by remember { mutableStateOf(prefs.batteryAlarm) }
        var testing by remember { mutableStateOf(false) }
        ToggleRow("Loud alarm", enabled, { enabled = it; prefs.batteryAlarm = it; if (it) BatteryGuardService.start(ctx) else BatteryGuardService.stop(ctx) }, sub = "When battery is low")
        StatusRow("30% or less", "Every 30 s")
        StatusRow("15% or less", "Every 15 s")
        StatusRow("Under 10%", "Every 3 s")
        StatusRow("Battery", if (bs.level < 0) "Unknown" else "${bs.level}%" + if (bs.charging) " ⚡" else "",
            when { !enabled -> MaterialTheme.colorScheme.outline; bs.beepEverySec > 0 -> Bad; else -> Good })
        Btn(if (testing) "Beeping…" else "Test beep", { testing = true; scope.launch { runCatching { Beeper(ctx).beep() }; testing = false } }, icon = Icons.Filled.VolumeUp, enabled = !testing)
    }
    Panel("Permissions", Icons.Filled.Lock) {
        Perm.values().forEach { p -> val ok = Permissions.has(ctx, p); StatusRow(p.title, if (ok) "Granted" else "Missing", if (ok) Good else Bad) }
    }
}

// ── About ─────────────────────────────────────────────────────────────────────

@Composable
private fun ColumnScope.AboutSettings(ctx: android.content.Context) {
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?" }
    Panel("About", Icons.Filled.Info, info = "The server restarts itself after reboots, crashes and connection loss. Android's Force stop is the one thing no app survives; open the app again afterwards.") {
        StatusRow("Version", version)
        StatusRow("Runtime", "Node 18 + cloudflared")
    }
}
