package com.aquib.vpshost

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Insights (charts, events) and Logs in one place, so the bottom bar stays at five tabs. */
@Composable
fun ActivityScreen() {
    var part by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(part == 0, { part = 0 }, label = { Text("Insights") }, leadingIcon = { Icon(Icons.Filled.Insights, null, Modifier.size(16.dp)) })
            FilterChip(part == 1, { part = 1 }, label = { Text("Logs") }, leadingIcon = { Icon(Icons.Filled.Terminal, null, Modifier.size(16.dp)) })
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (part == 0) InsightsScreen { h -> Telemetry.query(h) } else LogsScreen()
        }
    }
}
