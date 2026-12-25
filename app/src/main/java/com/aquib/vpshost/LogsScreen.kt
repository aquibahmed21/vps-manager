package com.aquib.vpshost

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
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
import com.aquib.vpsui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private val SOURCES = listOf("App", "Server", "LLM")

@Composable
fun LogsScreen() {
    val ctx = LocalContext.current
    val st by HostService.state.collectAsState()
    val clipboard = LocalClipboardManager.current
    var source by remember { mutableIntStateOf(0) }
    var problems by remember { mutableStateOf(false) }
    var serverLog by remember { mutableStateOf<List<String>>(emptyList()) }

    // Node's own log file, refreshed while this tab is open.
    LaunchedEffect(source) {
        if (source != 1) return@LaunchedEffect
        val f = RepoManager(ctx).logFile
        while (true) {
            serverLog = withContext(Dispatchers.IO) { if (f.exists()) f.readLines().takeLast(300) else listOf("Empty") }
            delay(3000)
        }
    }

    val app = st.logs.filter { (!problems || it.level != Lvl.INFO) && (source != 2 || it.msg.startsWith("llm:")) }
    val text = if (source != 1) app.joinToString("\n") { "${it.time} ${it.level.name} ${it.msg}" } else serverLog.joinToString("\n")
    val bad = MaterialTheme.colorScheme.onSurface

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Chips(SOURCES, source) { source = it }
        Toolbar(if (source != 1) "${app.size} entries" else "Last 300 lines", false, null, Modifier) {
            if (source != 1) MiniIcon(Icons.Filled.Warning, "Problems only", { problems = !problems }, tint = if (problems) Warn else null)
            MiniIcon(Icons.Filled.ContentCopy, "Copy all", { clipboard.setText(AnnotatedString(text)) }, enabled = text.isNotEmpty())
            if (source != 1) MiniIcon(Icons.Filled.DeleteSweep, "Clear", { HostService.clearLogs() }, enabled = st.logs.isNotEmpty())
        }
        Card(Modifier.fillMaxSize(), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
            SelectionContainer {
                if (source != 1) LazyColumn(Modifier.fillMaxSize().padding(12.dp), reverseLayout = true, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (app.isEmpty()) item { Text("Empty", style = MaterialTheme.typography.bodySmall) }
                    items(app.reversed()) { l ->
                        val c = when (l.level) { Lvl.ERROR -> Bad; Lvl.WARN -> Warn; else -> bad }
                        Row {
                            Text(l.time, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            Text(l.msg, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, color = c)
                        }
                    }
                } else LazyColumn(Modifier.fillMaxSize().padding(12.dp), reverseLayout = true) {
                    items(serverLog.reversed()) { line ->
                        val c = if (line.contains("error", true) || line.contains("uncaught", true)) Bad else bad
                        Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp, lineHeight = 15.sp, color = c)
                    }
                }
            }
        }
    }
}
