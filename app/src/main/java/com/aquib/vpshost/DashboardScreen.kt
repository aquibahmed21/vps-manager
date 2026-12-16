package com.aquib.vpshost

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen(testProbe: Probe, verifyProbe: Probe, openSettings: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val st by HostService.state.collectAsState()
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) { if (copied) { delay(2000); copied = false } }
    val tokenSet = prefs.githubToken.isNotEmpty()
    val url = st.tunnelUrl

    val online = st.running && url != null && st.nodeUp
    val (title, subtitle, accent) = when {
        !st.running -> Triple("Stopped", "Start the server to go online.", Bad)
        online -> Triple("Online", "Reachable from anywhere through Cloudflare.", Good)
        else -> Triple(st.busy.ifEmpty { "Starting" }, "This can take up to a minute.", Warn)
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {

        // hero
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), colors = CardDefaults.cardColors(containerColor = accent.copy(alpha = 0.12f))) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = androidx.compose.foundation.shape.CircleShape, color = accent, modifier = Modifier.size(40.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(if (online) Icons.Filled.Check else if (st.running) Icons.Filled.Refresh else Icons.Filled.PlayArrow, null, tint = androidx.compose.ui.graphics.Color.White)
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(title, style = MaterialTheme.typography.titleLarge)
                        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }

        if (!tokenSet) Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = Warn.copy(alpha = 0.14f))) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, null, tint = Warn, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text("GitHub token missing. The tunnel URL can't be published.", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                TextButton(openSettings) { Text("Add token", fontSize = 12.sp) }
            }
        }

        Panel("Server controls") {
            var confirmFresh by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ControlButton(Icons.Filled.SystemUpdate, "Update & restart", enabled = st.running) { HostService.updateAndRestart(ctx) }
                if (st.running) ControlButton(Icons.Filled.Stop, "Stop server", tint = Bad) { HostService.stop(ctx) }
                else ControlButton(Icons.Filled.PlayArrow, "Start server", tint = Good) { HostService.start(ctx) }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ControlButton(Icons.Filled.NetworkCheck, "Verify tunnel", enabled = url != null, probe = testProbe) { scope.launch { testProbe.run { TunnelTester.run(url!!) } } }
                ControlButton(Icons.Filled.CloudDone, "Verify repository", enabled = url != null, probe = verifyProbe) { scope.launch { verifyProbe.run { verifyRepo(ctx, prefs, url!!) } } }
            }
            OutlinedButton({ confirmFresh = true }, Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, Bad.copy(alpha = 0.6f)), colors = ButtonDefaults.outlinedButtonColors(contentColor = Bad)) {
                Icon(Icons.Filled.RestartAlt, null, Modifier.size(20.dp)); Spacer(Modifier.width(10.dp)); Text("Stop all & start fresh", fontSize = 14.sp)
            }
            ResultBanner("Tunnel test", testProbe)
            ResultBanner("Repository check", verifyProbe)
            if (confirmFresh) AlertDialog(onDismissRequest = { confirmFresh = false }, icon = { Icon(Icons.Filled.RestartAlt, null, tint = Bad) },
                title = { Text("Stop all and start fresh?") },
                text = { Text("This stops the website server, the tunnel and the LLM, then starts everything again with a new public address. Your apps are offline for about a minute.") },
                confirmButton = { TextButton({ confirmFresh = false; HostService.freshStart(ctx) }) { Text("Start fresh", color = Bad) } },
                dismissButton = { TextButton({ confirmFresh = false }) { Text("Cancel") } })
        }

        Panel("Public URL") {
            SelectionContainer { Text(url ?: "Not available yet", style = MaterialTheme.typography.bodyLarge, fontFamily = FontFamily.Monospace) }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconAction(if (copied) Icons.Filled.Check else Icons.Filled.ContentCopy, if (copied) "Copied" else "Copy", enabled = url != null) {
                    clipboard.setText(AnnotatedString(url!!)); copied = true
                }
            }
        }

        Panel("Status") {
            StatusRow("Node server", if (st.nodeUp) "Running on port ${Config.SERVER_PORT}" else "Not running", if (st.nodeUp) Good else Bad)
            StatusRow("LLM", when { st.llm.ready -> "Ready: ${st.llm.model}"; st.llm.running -> "Loading..."; else -> "Stopped" },
                when { st.llm.ready -> Good; st.llm.running -> Warn; else -> MaterialTheme.colorScheme.outline })
            StatusRow("Internet", if (st.online) "Connected" else "Offline", if (st.online) Good else Bad)
            val pub = when {
                url != null && st.publishedUrl == url -> "Up to date on GitHub" to Good
                !tokenSet -> "Not published (no token)" to Warn
                url != null -> "Publishing..." to Warn
                else -> "Waiting for tunnel" to Warn
            }
            StatusRow("GitHub", pub.first, pub.second)
        }

        Panel("Server code") {
            StatusRow("Repository", "${Config.EXPRESS_OWNER}/${Config.EXPRESS_REPO}")
            StatusRow("Version", st.repoSha.take(7).ifEmpty { "Not downloaded" }, mono = true)
            StatusRow("Version date", niceDate(st.repoDate))
            StatusRow("Auto-check", "Every day at 2:00 am")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconAction(Icons.Filled.Sync, "Check for updates only", enabled = st.running) { HostService.update(ctx) }
            }
        }
    }
}

private suspend fun verifyRepo(ctx: android.content.Context, prefs: Prefs, current: String): Outcome {
    val gh = GitHubPublisher { prefs.githubToken }
    val repoUrl = runCatching { gh.remoteUrl() }.getOrNull()
        ?: return Outcome(Kind.FAIL, "Can't read repo", "Check the GitHub token in Settings and the internet connection.")
    val pages = gh.pagesUrl()
    val pointer = when {
        repoUrl == current && pages == current -> Outcome(Kind.OK, "Matches", "Pointer repository and live site both point to this tunnel.")
        repoUrl == current -> Outcome(Kind.WARN, "Pending", "Pointer repository is correct. The live site still serves ${pages ?: "an older URL"} and should update within a few minutes.")
        else -> Outcome(Kind.FAIL, "Mismatch", "Pointer repository has:\n$repoUrl\nTunnel is:\n$current")
    }
    // Also compare the server code on the phone with the newest commit on GitHub.
    val remote = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { RepoManager(ctx).remoteVersion() }
    val mine = prefs.repoSha
    val code = when {
        remote == null -> "Server code: couldn't reach GitHub to compare."
        mine.isEmpty() -> "Server code: not downloaded yet."
        remote.sha == mine -> "Server code: up to date (${mine.take(7)})."
        else -> "Server code is behind: phone ${mine.take(7)}, GitHub ${remote.sha.take(7)}. Press Update & restart."
    }
    val behind = remote != null && mine.isNotEmpty() && remote.sha != mine
    val kind = if (pointer.kind == Kind.FAIL) Kind.FAIL else if (pointer.kind == Kind.WARN || behind) Kind.WARN else Kind.OK
    return Outcome(kind, if (kind == Kind.OK) "All good" else if (behind && pointer.kind == Kind.OK) "Code behind" else pointer.title, pointer.detail + "\n" + code)
}

@Composable
private fun RowScope.ControlButton(icon: ImageVector, label: String, enabled: Boolean = true, tint: androidx.compose.ui.graphics.Color? = null, probe: Probe? = null, onClick: () -> Unit) {
    val outcomeTint = probe?.outcome?.kind?.let { when (it) { Kind.OK -> Good; Kind.WARN -> Warn; Kind.FAIL -> Bad } }
    val color = tint ?: outcomeTint ?: MaterialTheme.colorScheme.primary
    FilledTonalButton(onClick, Modifier.weight(1f).height(52.dp), enabled = enabled && probe?.running != true, shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 10.dp), colors = ButtonDefaults.filledTonalButtonColors(contentColor = color)) {
        if (probe?.running == true) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(icon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, fontSize = 13.sp, maxLines = 2, lineHeight = 15.sp)
    }
}

/** "2026-11-22T19:00:00Z" -> "22 Nov 2026, 19:00" in local time. */
fun niceDate(iso: String): String = runCatching {
    val d = java.time.OffsetDateTime.parse(iso).atZoneSameInstant(java.time.ZoneId.systemDefault())
    d.format(java.time.format.DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", java.util.Locale.getDefault()))
}.getOrDefault(if (iso.isEmpty()) "Unknown" else iso)
