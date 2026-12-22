package com.aquib.vpshost

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Backend call: (method, path, body) -> JSON. Paths: meshcall, meshcall/<phone>, families, families/<id>, families/<id>/users[/<uid>]. Lists come back as {"items":[...]}. */
typealias UsersCall = suspend (String, String, JSONObject?) -> JSONObject

private fun String.enc() = java.net.URLEncoder.encode(this, "UTF-8")
private fun JSONArray.objs(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
private val dateFmt = SimpleDateFormat("d MMM yyyy", Locale.getDefault())

/** Manage MeshCall accounts (phone + password) and Family access (PIN codes with a role). */
@Composable
fun UsersScreen(call: UsersCall) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(tab == 0, { tab = 0 }, label = { Text("MeshCall") }, leadingIcon = { Icon(Icons.Filled.Call, null, Modifier.size(16.dp)) })
            FilterChip(tab == 1, { tab = 1 }, label = { Text("Family") }, leadingIcon = { Icon(Icons.Filled.FamilyRestroom, null, Modifier.size(16.dp)) })
        }
        if (tab == 0) MeshcallUsers(call) else FamilyAccess(call)
    }
}

@Composable
private fun Msg(error: String?, info: String?) {
    error?.let { Text(it, color = Bad, style = MaterialTheme.typography.bodySmall) }
    info?.let { Text(it, color = Good, style = MaterialTheme.typography.bodySmall) }
}

@Composable
private fun Item(onClick: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer).clickable(onClick = onClick).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
}

@Composable
private fun SecretField(value: String, onChange: (String) -> Unit, label: String, numeric: Boolean = false) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), singleLine = true, label = { Text(label) },
        visualTransformation = if (show) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = if (numeric) KeyboardType.NumberPassword else KeyboardType.Password),
        trailingIcon = { IconButton({ show = !show }) { Icon(if (show) Icons.Filled.VisibilityOff else Icons.Filled.Visibility, if (show) "Hide" else "Show") } })
}

// ================= MeshCall =================

@Composable
private fun ColumnScope.MeshcallUsers(call: UsersCall) {
    val scope = rememberCoroutineScope()
    var users by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<JSONObject?>(null) }
    var resetFor by remember { mutableStateOf<JSONObject?>(null) }
    var deleteFor by remember { mutableStateOf<JSONObject?>(null) }

    fun load() { scope.launch {
        loading = true
        try { users = call("GET", "meshcall", null).getJSONArray("items").objs(); error = null } catch (e: Exception) { error = e.message ?: "Failed" } finally { loading = false }
    } }
    fun act(done: String, method: String, phone: String, body: JSONObject?) { scope.launch {
        try { call(method, "meshcall/" + phone.enc(), body); info = done; error = null; load() } catch (e: Exception) { error = e.message ?: "Failed"; info = null }
    } }
    LaunchedEffect(Unit) { load() }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(query, { query = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Search name or phone") }, leadingIcon = { Icon(Icons.Filled.Search, null) })
        if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else IconButton({ info = null; load() }) { Icon(Icons.Filled.Refresh, "Refresh") }
    }
    Msg(error, info)
    val shown = users.filter { query.isBlank() || it.optString("name").contains(query, true) || it.optString("phone").contains(query, true) }
    Text("${shown.size} user(s)  ·  ${users.count { it.optBoolean("online") }} online", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(shown, key = { it.optString("phone") }) { u ->
            Item({ picked = u; info = null }) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(u.optString("name").ifBlank { "(no name)" }, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (u.optBoolean("online")) Pill("Online", Good)
                    when (u.optString("role")) { "root" -> Pill("Root", Warn); "admin" -> Pill("Admin", Warn) }
                    if (u.optBoolean("blocked")) Pill("Blocked", Bad)
                }
                val joined = u.optLong("createdAt").takeIf { it > 0 }?.let { "  ·  joined " + dateFmt.format(Date(it)) } ?: ""
                Text(u.optString("phone") + joined, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    picked?.let { u ->
        val phone = u.optString("phone"); val role = u.optString("role"); val blocked = u.optBoolean("blocked"); val isRoot = role == "root"
        AlertDialog(onDismissRequest = { picked = null }, title = { Text(u.optString("name").ifBlank { phone }) },
            text = { Column {
                Text(phone, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                if (!isRoot) TextButton({ picked = null; act(if (blocked) "Unblocked" else "Blocked", "PATCH", phone, JSONObject().put("blocked", !blocked)) }) {
                    Icon(if (blocked) Icons.Filled.LockOpen else Icons.Filled.Block, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(if (blocked) "Unblock (let them log in)" else "Block (stop them logging in)") }
                if (!isRoot) TextButton({ picked = null; act(if (role == "admin") "Admin removed" else "Made admin", "PATCH", phone, JSONObject().put("role", if (role == "admin") "user" else "admin")) }) {
                    Icon(Icons.Filled.AdminPanelSettings, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(if (role == "admin") "Remove admin" else "Make admin") }
                TextButton({ picked = null; resetFor = u }) { Icon(Icons.Filled.LockReset, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("Reset password") }
                if (!isRoot) TextButton({ picked = null; deleteFor = u }) { Icon(Icons.Filled.Delete, null, Modifier.size(18.dp), tint = Bad); Spacer(Modifier.width(8.dp)); Text("Delete account", color = Bad) }
            } },
            confirmButton = { TextButton({ picked = null }) { Text("Close") } })
    }
    resetFor?.let { u ->
        var pw by remember(u) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { resetFor = null }, title = { Text("New password for ${u.optString("name").ifBlank { u.optString("phone") }}") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SecretField(pw, { pw = it }, "New password")
                Text("At least 6 characters. Their old password and current logins stop working.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } },
            confirmButton = { TextButton({ val p = u.optString("phone"); resetFor = null; act("Password changed", "PATCH", p, JSONObject().put("password", pw)) }, enabled = pw.length >= 6) { Text("Change") } },
            dismissButton = { TextButton({ resetFor = null }) { Text("Cancel") } })
    }
    deleteFor?.let { u ->
        AlertDialog(onDismissRequest = { deleteFor = null }, icon = { Icon(Icons.Filled.Warning, null, tint = Warn) }, title = { Text("Delete ${u.optString("name").ifBlank { u.optString("phone") }}?") },
            text = { Text("The account is removed for good and can't be undone. They can register again with the same number.") },
            confirmButton = { TextButton({ val p = u.optString("phone"); deleteFor = null; act("Deleted", "DELETE", p, null) }) { Text("Delete", color = Bad) } },
            dismissButton = { TextButton({ deleteFor = null }) { Text("Cancel") } })
    }
}

// ================= Family =================

private val ROLES = listOf("viewer", "writer", "admin")
private fun roleHelp(r: String) = when (r) { "viewer" -> "Can only look"; "writer" -> "Can look and change the tree and photos"; else -> "Can change everything, and manage PINs" }
private fun pinOk(p: String) = p.length in 4..12 && p.all { it.isDigit() }

@Composable
private fun RolePicker(value: String, onChange: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { ROLES.forEach { r -> FilterChip(value == r, { onChange(r) }, label = { Text(r.replaceFirstChar { it.uppercase() }) }) } }
        Text(roleHelp(value), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun ColumnScope.FamilyAccess(call: UsersCall) {
    val scope = rememberCoroutineScope()
    var families by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var pins by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    var newFamily by remember { mutableStateOf(false) }
    var renameFamily by remember { mutableStateOf(false) }
    var deleteFamily by remember { mutableStateOf<JSONObject?>(null) }
    var addPin by remember { mutableStateOf(false) }
    var editPin by remember { mutableStateOf<JSONObject?>(null) }
    var removePin by remember { mutableStateOf<JSONObject?>(null) }
    var rootPin by remember { mutableStateOf(false) }

    fun loadPins(id: String) { scope.launch { try { pins = call("GET", "families/$id/users", null).getJSONArray("items").objs() } catch (e: Exception) { error = e.message ?: "Failed" } } }
    fun load() { scope.launch {
        loading = true
        try { families = call("GET", "families", null).getJSONArray("items").objs(); error = null; val cur = openId; if (cur != null) { if (families.any { it.optString("id") == cur }) loadPins(cur) else openId = null } }
        catch (e: Exception) { error = e.message ?: "Failed" } finally { loading = false }
    } }
    fun act(done: String, method: String, path: String, body: JSONObject?) { scope.launch {
        try { call(method, path, body); info = done; error = null; load() } catch (e: Exception) { error = e.message ?: "Failed"; info = null }
    } }
    LaunchedEffect(Unit) { load() }
    BackHandlerIfOpen(openId != null) { openId = null; pins = emptyList() }

    val fam = families.firstOrNull { it.optString("id") == openId }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (fam != null) {
            IconButton({ openId = null; pins = emptyList(); info = null }) { Icon(Icons.Filled.ArrowBack, "Back") }
            Column(Modifier.weight(1f)) {
                Text(fam.optString("name"), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(fam.optString("id"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton({ renameFamily = true }) { Icon(Icons.Filled.Edit, "Rename") }
            IconButton({ addPin = true }) { Icon(Icons.Filled.PersonAdd, "Add a PIN") }
            IconButton({ deleteFamily = fam }) { Icon(Icons.Filled.DeleteForever, "Delete family", tint = Bad) }
        } else {
            Text("${families.size} families", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            IconButton({ rootPin = true; info = null }) { Icon(Icons.Filled.Key, "Change root PIN") }
            IconButton({ newFamily = true }) { Icon(Icons.Filled.Add, "New family") }
        }
        if (loading) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else IconButton({ info = null; load() }) { Icon(Icons.Filled.Refresh, "Refresh") }
    }
    Msg(error, info)

    if (fam == null) {
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(families, key = { it.optString("id") }) { f ->
                Item({ openId = f.optString("id"); pins = emptyList(); info = null; loadPins(f.optString("id")) }) {
                    Text(f.optString("name"), style = MaterialTheme.typography.titleSmall)
                    Text(f.optString("id") + "  ·  ${f.optInt("users")} PIN(s)  ·  ${f.optInt("photos")} photo(s)", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    } else {
        Text("PINs can't be shown (the server keeps only a scrambled copy). You can set a new one.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxWidth().weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(pins, key = { it.optString("id") }) { p ->
                Item({ editPin = p; info = null }) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Filled.Pin, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(p.optString("label"), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (p.optBoolean("disabled")) Pill("Off", Bad)
                        Pill(p.optString("role").replaceFirstChar { it.uppercase() }, if (p.optString("role") == "admin") Warn else if (p.optString("role") == "writer") Good else MaterialTheme.colorScheme.outline)
                    }
                }
            }
        }
    }

    if (rootPin) {
        var pin by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { rootPin = false }, icon = { Icon(Icons.Filled.Key, null) }, title = { Text("New Family root PIN") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SecretField(pin, { pin = it.filter(Char::isDigit) }, "Root PIN (4–12 digits)", numeric = true)
                Text("Root can open every family and manage all PINs. The old root PIN stops working and root is logged out everywhere.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } },
            confirmButton = { TextButton({ rootPin = false; act("Root PIN changed", "PATCH", "family-root", JSONObject().put("pin", pin)) }, enabled = pinOk(pin)) { Text("Change") } },
            dismissButton = { TextButton({ rootPin = false }) { Text("Cancel") } })
    }
    if (newFamily) {
        var name by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { newFamily = false }, title = { Text("New family") },
            text = { OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Family name") }) },
            confirmButton = { TextButton({ newFamily = false; act("Created", "POST", "families", JSONObject().put("name", name.trim())) }, enabled = name.isNotBlank()) { Text("Create") } },
            dismissButton = { TextButton({ newFamily = false }) { Text("Cancel") } })
    }
    if (renameFamily) {
        var name by remember { mutableStateOf(fam?.optString("name") ?: "") }
        AlertDialog(onDismissRequest = { renameFamily = false }, title = { Text("Rename") },
            text = { OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Family name") }) },
            confirmButton = { TextButton({ renameFamily = false; act("Renamed", "PATCH", "families/$openId", JSONObject().put("name", name.trim())) }, enabled = name.isNotBlank()) { Text("Save") } },
            dismissButton = { TextButton({ renameFamily = false }) { Text("Cancel") } })
    }
    deleteFamily?.let { f ->
        var typed by remember(f) { mutableStateOf("") }
        AlertDialog(onDismissRequest = { deleteFamily = null }, icon = { Icon(Icons.Filled.Warning, null, tint = Warn) }, title = { Text("Delete ${f.optString("name")}?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("This removes the family, its tree, all its photos and every PIN. It can't be undone.")
                OutlinedTextField(typed, { typed = it.trim() }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Type \"${f.optString("id")}\" to confirm") })
            } },
            confirmButton = { TextButton({ val id = f.optString("id"); deleteFamily = null; openId = null; act("Family deleted", "DELETE", "families/$id", null) }, enabled = typed == f.optString("id")) { Text("Delete", color = Bad) } },
            dismissButton = { TextButton({ deleteFamily = null }) { Text("Cancel") } })
    }
    if (addPin && fam != null) {
        var label by remember { mutableStateOf("") }; var role by remember { mutableStateOf("viewer") }; var pin by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { addPin = false }, title = { Text("Add a PIN") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(label, { label = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Who is this for? (label)") })
                RolePicker(role) { role = it }
                SecretField(pin, { pin = it.filter(Char::isDigit) }, "PIN (4–12 digits)", numeric = true)
            } },
            confirmButton = { TextButton({ addPin = false; act("PIN added", "POST", "families/${fam.optString("id")}/users", JSONObject().put("label", label.ifBlank { role }).put("role", role).put("pin", pin)) }, enabled = pinOk(pin)) { Text("Add") } },
            dismissButton = { TextButton({ addPin = false }) { Text("Cancel") } })
    }
    editPin?.let { p ->
        var label by remember(p) { mutableStateOf(p.optString("label")) }; var role by remember(p) { mutableStateOf(p.optString("role")) }; var pin by remember(p) { mutableStateOf("") }; var off by remember(p) { mutableStateOf(p.optBoolean("disabled")) }
        val path = "families/$openId/users/${p.optString("id")}"
        AlertDialog(onDismissRequest = { editPin = null }, title = { Text("Change access") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(label, { label = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Label") })
                RolePicker(role) { role = it }
                SecretField(pin, { pin = it.filter(Char::isDigit) }, "New PIN (leave empty to keep)", numeric = true)
                Row(verticalAlignment = Alignment.CenterVertically) { Text("Disabled", Modifier.weight(1f)); Switch(off, { off = it }) }
                Text("Changing the role or PIN logs that person out.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton({ removePin = p; editPin = null }) { Icon(Icons.Filled.Delete, null, Modifier.size(18.dp), tint = Bad); Spacer(Modifier.width(8.dp)); Text("Remove this PIN", color = Bad) }
            } },
            confirmButton = { TextButton({
                val b = JSONObject(); if (label != p.optString("label")) b.put("label", label); if (role != p.optString("role")) b.put("role", role); if (pin.isNotEmpty()) b.put("pin", pin); if (off != p.optBoolean("disabled")) b.put("disabled", off)
                editPin = null; if (b.length() > 0) act("Saved", "PATCH", path, b)
            }, enabled = pin.isEmpty() || pinOk(pin)) { Text("Save") } },
            dismissButton = { TextButton({ editPin = null }) { Text("Cancel") } })
    }
    removePin?.let { p ->
        AlertDialog(onDismissRequest = { removePin = null }, title = { Text("Remove ${p.optString("label")}?") },
            text = { Text("This PIN stops working and that person is logged out. A family must keep at least one admin.") },
            confirmButton = { TextButton({ removePin = null; act("PIN removed", "DELETE", "families/$openId/users/${p.optString("id")}", null) }) { Text("Remove", color = Bad) } },
            dismissButton = { TextButton({ removePin = null }) { Text("Cancel") } })
    }
}

@Composable
private fun BackHandlerIfOpen(enabled: Boolean, onBack: () -> Unit) = androidx.activity.compose.BackHandler(enabled = enabled, onBack = onBack)
