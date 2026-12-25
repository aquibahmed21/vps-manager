package com.aquib.vpshost

import android.Manifest
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aquib.vpsui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { AppTheme { Surface(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) { Root() } } }
    }
}

private enum class Tab(val label: String, val on: ImageVector, val off: ImageVector) {
    HOME("Home", Icons.Filled.Home, Icons.Outlined.Home),
    LLM("LLM", Icons.Filled.AutoAwesome, Icons.Outlined.AutoAwesome),
    USERS("Users", Icons.Filled.People, Icons.Outlined.People),
    ACTIVITY("Activity", Icons.Filled.Timeline, Icons.Outlined.Timeline),
    SETTINGS("Settings", Icons.Filled.Settings, Icons.Outlined.Settings),
}

@Composable
private fun Root() {
    val ctx = LocalContext.current
    var missing by remember { mutableStateOf(Permissions.missing(ctx)) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) { // re-check when the user returns from system settings
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) { missing = Permissions.missing(ctx); if (missing.isEmpty()) Watchdog.ensure(ctx) }
        }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    if (missing.isNotEmpty()) PermissionGate(missing) { missing = Permissions.missing(ctx) } else AppShell()
}

@Composable
private fun AppShell() {
    val ctx = LocalContext.current
    var tab by rememberSaveable { mutableStateOf(Tab.HOME) }
    // Results live here so they survive tab switches.
    val testProbe = remember { Probe() }
    val verifyProbe = remember { Probe() }
    val tokenProbe = remember { Probe() }
    val llmProbe = remember { Probe() }
    val prefs = remember { Prefs(ctx) }

    Scaffold(
        contentWindowInsets = WindowInsets(0),
        containerColor = MaterialTheme.colorScheme.background,
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surfaceContainer, tonalElevation = 0.dp) {
                Tab.values().forEach { t ->
                    val sel = tab == t
                    NavigationBarItem(selected = sel, onClick = { tab = t }, icon = { Icon(if (sel) t.on else t.off, t.label) },
                        label = { Text(t.label, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelMedium) }, alwaysShowLabel = true)
                }
            }
        },
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                Tab.HOME -> DashboardScreen(testProbe, verifyProbe) { tab = Tab.SETTINGS }
                Tab.LLM -> ModelsScreen(llmProbe)
                Tab.USERS -> UsersScreen { method, path, body ->
                    withContext(Dispatchers.IO) {
                        val (code, text) = OwnerApi.call(prefs, method, path, body?.toString())
                        val j = runCatching { JSONObject(text) }.getOrDefault(JSONObject())
                        if (code !in 200..299) throw Exception(j.optString("error").ifBlank { "Failed ($code)" })
                        j
                    }
                }
                Tab.ACTIVITY -> ActivityScreen()
                Tab.SETTINGS -> SettingsScreen(tokenProbe)
            }
        }
    }
}

private fun Perm.icon() = when (this) {
    Perm.NOTIFICATIONS -> Icons.Filled.Notifications
    Perm.ALL_FILES -> Icons.Filled.Folder
    Perm.BATTERY -> Icons.Filled.BatteryFull
    Perm.DEVICE_ADMIN -> Icons.Filled.AdminPanelSettings
    Perm.DND_ACCESS -> Icons.Filled.DoNotDisturbOn
}

@Composable
private fun PermissionGate(missing: List<Perm>, refresh: () -> Unit) {
    val activity = LocalContext.current as ComponentActivity
    val notif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }
    val total = Perm.values().size
    Page {
        Hero(Icons.Filled.Lock, "Permissions", "${total - missing.size} of $total granted", Warn)
        missing.forEach { p ->
            ItemCard {
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    IconTile(p.icon(), size = 38.dp)
                    Column(Modifier.weight(1f)) {
                        Text(p.title, style = MaterialTheme.typography.titleSmall)
                        Text(p.why, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Btn("Grant", { Permissions.request(activity, p) { notif.launch(Manifest.permission.POST_NOTIFICATIONS) } }, filled = true)
                }
            }
        }
    }
}
