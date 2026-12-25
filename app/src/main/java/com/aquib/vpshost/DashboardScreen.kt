package com.aquib.vpshost

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aquib.vpsui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun DashboardScreen(testProbe: Probe, verifyProbe: Probe, openSettings: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val st by HostService.state.collectAsState()
    val scope = rememberCoroutineScope()
    val tokenSet = prefs.githubToken.isNotEmpty()
    val url = st.tunnelUrl
    var confirmFresh by remember { mutableStateOf(false) }

    val online = st.running && url != null && st.nodeUp
    val hero = when {
        !st.running -> Triple(Icons.Filled.PowerSettingsNew, "Stopped", Bad)
        online -> Triple(Icons.Filled.CloudDone, "Online", Good)
        else -> Triple(Icons.Filled.Sync, st.busy.ifEmpty { "Starting" }, Warn)
    }

    Page {
        Hero(hero.first, hero.second, url?.removePrefix("https://")?.substringBefore(".trycloudflare.com") ?: if (st.running) "Please wait" else "Tap start", hero.third) { if (url != null) CopyIcon(url, "Copy URL") }

        if (!tokenSet) ItemCard(openSettings) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconTile(Icons.Filled.Warning, Warn, 36.dp)
                Text("GitHub token missing", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                Icon(Icons.Filled.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Panel {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconAction(Icons.Filled.SystemUpdate, "Update & restart", { HostService.updateAndRestart(ctx) }, enabled = st.running)
                if (st.running) IconAction(Icons.Filled.Stop, "Stop server", { HostService.stop(ctx) }, tint = Bad)
                else IconAction(Icons.Filled.PlayArrow, "Start server", { HostService.start(ctx) }, tint = Good)
                IconAction(Icons.Filled.NetworkCheck, "Verify tunnel", { scope.launch { testProbe.run { TunnelTester.run(url!!) } } }, enabled = url != null, probe = testProbe)
                IconAction(Icons.Filled.CloudDone, "Verify repo", { scope.launch { verifyProbe.run { verifyRepo(ctx, prefs, url!!) } } }, enabled = url != null, probe = verifyProbe)
                IconAction(Icons.Filled.RestartAlt, "Start fresh", { confirmFresh = true }, tint = Bad)
            }
            ResultBanner("Tunnel", testProbe)
            ResultBanner("Repo", verifyProbe)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatTile(Icons.Filled.Dns, "Server", if (st.nodeUp) "Running" else "Stopped", if (st.nodeUp) Good else Bad, Modifier.weight(1f))
            StatTile(Icons.Filled.AutoAwesome, "Model", when { st.llm.ready -> "Ready"; st.llm.running -> "Loading"; else -> "Idle" },
                when { st.llm.ready -> Good; st.llm.running -> Warn; else -> MaterialTheme.colorScheme.outline }, Modifier.weight(1f))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatTile(Icons.Filled.Wifi, "Internet", if (st.online) "Online" else "Offline", if (st.online) Good else Bad, Modifier.weight(1f))
            val pub = when {
                url != null && st.publishedUrl == url -> "Synced" to Good
                !tokenSet -> "No token" to Warn
                else -> "Pending" to Warn
            }
            StatTile(Icons.Filled.Cloud, "GitHub", pub.first, pub.second, Modifier.weight(1f))
        }

        Panel("Server code", Icons.Filled.Code) {
            StatusRow("Repo", "${Config.EXPRESS_OWNER}/${Config.EXPRESS_REPO}")
            StatusRow("Version", st.repoSha.take(7).ifEmpty { "None" }, mono = true)
            StatusRow("Updated", niceDate(st.repoDate))
            StatusRow("Auto-check", "Daily 2 am")
        }
    }

    if (confirmFresh) Confirm("Start fresh?", "Restart", { confirmFresh = false; HostService.freshStart(ctx) }, { confirmFresh = false },
        text = "Stops all, new address.", danger = true, icon = Icons.Filled.RestartAlt)
}

/** Does the pointer repo, the live site and the phone's server code agree with this tunnel and GitHub? */
private suspend fun verifyRepo(ctx: android.content.Context, prefs: Prefs, current: String): Outcome {
    val gh = GitHubPublisher { prefs.githubToken }
    val repoUrl = runCatching { gh.remoteUrl() }.getOrNull() ?: return Outcome(Kind.FAIL, "Can't read", "Check token")
    val pages = gh.pagesUrl()
    val pointer = when {
        repoUrl == current && pages == current -> Outcome(Kind.OK, "Matches")
        repoUrl == current -> Outcome(Kind.WARN, "Site lagging", "Site: ${pages ?: "older"}")
        else -> Outcome(Kind.FAIL, "Mismatch", "Repo: $repoUrl\nTunnel: $current")
    }
    val remote = withContext(Dispatchers.IO) { RepoManager(ctx).remoteVersion() }
    val mine = prefs.repoSha
    val behind = remote != null && mine.isNotEmpty() && remote.sha != mine
    val code = when {
        remote == null -> "Code: unchecked"
        mine.isEmpty() -> "Code: none"
        behind -> "Code: ${mine.take(7)} → ${remote.sha.take(7)}"
        else -> "Code: ${mine.take(7)} current"
    }
    val kind = if (pointer.kind == Kind.FAIL) Kind.FAIL else if (pointer.kind == Kind.WARN || behind) Kind.WARN else Kind.OK
    val title = if (kind == Kind.OK) "All good" else if (behind && pointer.kind == Kind.OK) "Code behind" else pointer.title
    return Outcome(kind, title, (pointer.detail + "\n" + code).trim())
}
