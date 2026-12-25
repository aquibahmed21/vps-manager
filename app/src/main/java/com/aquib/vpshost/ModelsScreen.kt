package com.aquib.vpshost

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.aquib.vpsui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

internal class Suggested(val name: String, val size: String, val url: String)
internal val SUGGESTED = listOf(
    Suggested("Gemma 4 E2B", "3.1 GB", "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf"),
    Suggested("Gemma 4 vision", "0.6 GB", "https://huggingface.co/ggml-org/gemma-4-E2B-it-GGUF/resolve/main/mmproj-gemma-4-E2B-it-Q8_0.gguf"),
    Suggested("Qwen 2.5 0.5B", "0.5 GB", "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"),
)

@Composable
fun ModelsScreen(testProbe: Probe) {
    val ctx = LocalContext.current
    val prefs = remember { Prefs(ctx) }
    val st by HostService.state.collectAsState()
    val llm = st.llm
    val scope = rememberCoroutineScope()

    var models by remember { mutableStateOf(LlamaManager.models()) }
    var selected by remember { mutableStateOf(prefs.llmModel) }
    var key by remember { mutableStateOf(prefs.llmKey) }
    var requireKey by remember { mutableStateOf(prefs.llmRequireKey) }
    var autoOn by remember { mutableStateOf(prefs.llmAuto) }
    var url by remember { mutableStateOf("") }
    var ctxText by remember { mutableStateOf(prefs.llmCtx.toString()) }
    var thrText by remember { mutableStateOf(prefs.llmThreads.toString()) }
    var confirmDelete by remember { mutableStateOf<File?>(null) }
    LaunchedEffect(llm.dlName) { models = withContext(Dispatchers.IO) { LlamaManager.models() } }
    LaunchedEffect(Unit) { while (true) { models = withContext(Dispatchers.IO) { LlamaManager.models() }; delay(4000) } }
    if (selected.isNotEmpty() && models.none { it.name == selected } && !llm.running) { selected = ""; prefs.llmModel = "" } // file removed elsewhere

    val hero = when {
        llm.ready -> Triple(Icons.Filled.CheckCircle, "Ready", Good)
        llm.running -> Triple(Icons.Filled.Sync, llm.busy.ifEmpty { "Loading" }, Warn)
        llm.error.isNotEmpty() -> Triple(Icons.Filled.ErrorOutline, "Failed", Bad)
        else -> Triple(Icons.Filled.Bedtime, if (autoOn) "Idle" else "Stopped", MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val sub = when { llm.running || llm.ready -> llm.model; llm.error.isNotEmpty() -> llm.error; selected.isEmpty() -> "Pick a model"; else -> selected }

    Page {
        Hero(hero.first, hero.second, sub, hero.third) {
            if (!llm.running) IconAction(Icons.Filled.PlayArrow, "Start model", {
                prefs.llmModel = selected; prefs.llmCtx = ctxText.toIntOrNull()?.coerceIn(256, 131072) ?: 4096
                prefs.llmThreads = thrText.toIntOrNull()?.coerceIn(1, 16) ?: 4; HostService.llmStart(ctx)
            }, enabled = selected.isNotEmpty(), tint = Good)
            else IconAction(Icons.Filled.Stop, "Stop model", { HostService.llmStop(ctx) }, tint = Bad)
        }

        Panel("Models", Icons.Filled.Storage, info = "Folder: ${LlamaManager.modelsDir.path}") {
            if (models.isEmpty()) Text("None yet", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            models.forEach { f ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected == f.name, { if (!llm.running) { selected = f.name; prefs.llmModel = f.name } }, enabled = !llm.running)
                    Column(Modifier.weight(1f)) {
                        Text(f.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2)
                        Text(LlamaManager.sizeText(f.length()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    MiniIcon(Icons.Filled.Delete, "Delete", { confirmDelete = f }, tint = Bad, enabled = !(llm.running && llm.model == f.name))
                }
            }
            LlamaManager.visionFiles().forEach { v ->
                Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconTile(Icons.Filled.Visibility, size = 28.dp); Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Vision add-on", style = MaterialTheme.typography.bodyMedium)
                        Text(LlamaManager.sizeText(v.length()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    MiniIcon(Icons.Filled.Delete, "Delete", { confirmDelete = v }, tint = Bad, enabled = !llm.running)
                }
            }
            if (llm.running) Text("Stop to change", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        Panel("Download", Icons.Filled.Download, info = "Pick a suggestion or paste a direct .gguf link. Interrupted downloads resume.") {
            SUGGESTED.forEach { s ->
                ItemCard(if (llm.dlName.isEmpty()) { { url = s.url } } else null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(s.name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                        Text(s.size, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            Field("Link", url, { url = it }, enabled = llm.dlName.isEmpty(), hint = "https://…/model.gguf")
            if (llm.dlName.isNotEmpty()) {
                val frac = if (llm.dlTotal > 0) (llm.dlDone.toFloat() / llm.dlTotal).coerceIn(0f, 1f) else null
                Text("${llm.dlName} · ${LlamaManager.sizeText(llm.dlDone)}" + if (frac != null) " · ${(frac * 100).toInt()}%" else "", style = MaterialTheme.typography.bodySmall)
                if (frac != null) LinearProgressIndicator({ frac }, Modifier.fillMaxWidth()) else LinearProgressIndicator(Modifier.fillMaxWidth())
                Btn("Cancel", { HostService.cancelDownload(ctx) })
            } else {
                if (llm.dlError.isNotEmpty()) Text("Failed: ${llm.dlError}", style = MaterialTheme.typography.bodySmall, color = Bad)
                Btn("Download", { HostService.download(ctx, url.trim()) }, icon = Icons.Filled.Download, filled = true, enabled = url.trim().startsWith("http"))
            }
        }

        Panel("Connect", Icons.Filled.Link, info = "Any OpenAI-compatible client works. One request runs at a time, replies are capped at 1024 tokens.") {
            val base = st.tunnelUrl?.let { "$it/v1" }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(base ?: "No URL yet", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontFamily = if (base != null) FontFamily.Monospace else null, maxLines = 2)
                if (base != null) CopyIcon(base, "Copy URL")
            }
            ToggleRow("On demand", autoOn, { autoOn = it; prefs.llmAuto = it; LlamaManager(ctx) { _, _ -> }.writeConf(key, llm.ready) },
                sub = if (autoOn) "Stops after 10 min idle" else "Manual start", info = "Starts when a question arrives (the first one waits until ready) and stops after 10 minutes without questions.")
            ToggleRow("Require key", requireKey, { requireKey = it; prefs.llmRequireKey = it; LlamaManager(ctx) { _, _ -> }.writeConf(key, llm.ready, it) },
                sub = if (requireKey) "Bearer token" else "Open to all", info = "Clients must send Authorization: Bearer <key>. Without it anyone with the URL can use the model.")
            if (requireKey) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(key.take(6) + "…" + key.takeLast(4), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                CopyIcon(key, "Copy key")
                MiniIcon(Icons.Filled.Autorenew, "New key", { key = Prefs.newKey(); prefs.llmKey = key; LlamaManager(ctx) { _, _ -> }.writeConf(key, llm.ready) })
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                IconAction(Icons.Filled.Chat, "Test prompt", {
                    scope.launch { testProbe.run { testPrompt(base ?: "http://127.0.0.1:${Config.SERVER_PORT}/v1", key, base != null) } }
                }, enabled = llm.ready || autoOn, probe = testProbe)
                Text("Test prompt", style = MaterialTheme.typography.bodyMedium)
            }
            ResultBanner("Test", testProbe)
        }

        Panel("Options", Icons.Filled.Tune, info = "Bigger context uses more memory. 4 threads suits most phones. Applies on next start.") {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Field("Context", ctxText, { ctxText = it.filter(Char::isDigit).take(6) }, Modifier.weight(1f), numeric = true, enabled = !llm.running)
                Field("Threads", thrText, { thrText = it.filter(Char::isDigit).take(2) }, Modifier.weight(1f), numeric = true, enabled = !llm.running)
            }
        }
    }

    confirmDelete?.let { f ->
        Confirm("Delete model?", "Delete", { f.delete(); File(f.path + ".part").delete(); if (selected == f.name) { selected = ""; prefs.llmModel = "" }; models = LlamaManager.models(); confirmDelete = null },
            { confirmDelete = null }, text = "${f.name} · ${LlamaManager.sizeText(f.length())}", danger = true, icon = Icons.Filled.Delete)
    }
}

/** One chat completion through the same path a client would use (the tunnel when it exists). */
internal suspend fun testPrompt(base: String, key: String, viaTunnel: Boolean): Outcome = withContext(Dispatchers.IO) {
    val body = JSONObject().put("max_tokens", 48).put("messages", org.json.JSONArray().put(
        JSONObject().put("role", "user").put("content", "Reply with one short friendly sentence.")))
    val t0 = System.currentTimeMillis()
    val c = URL("$base/chat/completions").openConnection() as HttpURLConnection
    c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15_000; c.readTimeout = 120_000
    c.setRequestProperty("Content-Type", "application/json"); c.setRequestProperty("Authorization", "Bearer $key")
    c.outputStream.use { it.write(body.toString().toByteArray()) }
    val code = c.responseCode
    val text = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
    val ms = System.currentTimeMillis() - t0
    val where = if (viaTunnel) "Tunnel" else "Local"
    if (code !in 200..299) return@withContext Outcome(Kind.FAIL, "HTTP $code", "$where\n${text.take(300)}")
    val j = JSONObject(text)
    val reply = j.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
    val tps = j.optJSONObject("timings")?.optDouble("predicted_per_second", 0.0) ?: 0.0
    Outcome(Kind.OK, "Working", "$where · $ms ms" + (if (tps > 0) " · %.1f tok/s".format(tps) else "") + "\n\n$reply")
}
