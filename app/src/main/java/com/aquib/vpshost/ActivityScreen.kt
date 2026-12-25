package com.aquib.vpshost

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.aquib.vpsui.*

/** Insights and Logs in one tab. */
@Composable
fun ActivityScreen() {
    var part by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) { Chips(listOf("Insights", "Logs"), part, listOf(Icons.Filled.Insights, Icons.Filled.Terminal)) { part = it } }
        Box(Modifier.weight(1f).fillMaxWidth()) { if (part == 0) InsightsScreen { h -> Telemetry.query(h) } else LogsScreen() }
    }
}
