package com.example.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.data.history.BuildHistoryEntity
import com.example.ui.HistoryFilter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HistoryScreen(
  historyList: List<BuildHistoryEntity>,
  filter: HistoryFilter,
  onSetFilter: (HistoryFilter) -> Unit,
  onDeleteEntry: (Long) -> Unit,
  onClearAll: () -> Unit,
  onExportApk: (File) -> Unit,
) {
  val filtered =
    historyList.filter { item ->
      when (filter) {
        HistoryFilter.ALL -> true
        HistoryFilter.SUCCESS -> item.status == "SUCCESS"
        HistoryFilter.FAILED -> item.status != "SUCCESS"
      }
    }

  Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text("Build History", style = MaterialTheme.typography.headlineMedium)
          if (historyList.isNotEmpty()) {
            TextButton(
              onClick = onClearAll,
              modifier = Modifier.heightIn(min = 48.dp).testTag("clear_history_button"),
            ) {
              Text("Clear All")
            }
          }
        }
      }

      item {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
          HistoryFilter.entries.forEach { f ->
            FilterChip(
              selected = filter == f,
              onClick = { onSetFilter(f) },
              label = { Text(f.label) },
              modifier = Modifier.heightIn(min = 48.dp).testTag("history_filter_${f.name}"),
            )
          }
        }
      }

      if (filtered.isEmpty()) {
        item {
          ElevatedCard(shape = RoundedCornerShape(16.dp)) {
            Column(
              modifier = Modifier.fillMaxWidth().padding(28.dp),
              horizontalAlignment = Alignment.CenterHorizontally,
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Icon(
                Icons.Filled.History,
                contentDescription = null,
                modifier = Modifier.size(40.dp),
                tint = MaterialTheme.colorScheme.primary,
              )
              Text("No builds recorded yet", style = MaterialTheme.typography.titleMedium)
              Text(
                "Run a build from the Build Studio tab to track APK outputs, R8 metrics, and logs.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      } else {
        items(filtered, key = { it.id }) { item ->
          HistoryItemCard(
            item = item,
            onDelete = { onDeleteEntry(item.id) },
            onExportApk = onExportApk,
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HistoryItemCard(
  item: BuildHistoryEntity,
  onDelete: () -> Unit,
  onExportApk: (File) -> Unit,
) {
  val dateStr =
    SimpleDateFormat("MMM dd, HH:mm", Locale.getDefault()).format(Date(item.timestampMs))
  val statusColor =
    when (item.status) {
      "SUCCESS" -> MaterialTheme.colorScheme.primaryContainer
      "CANCELLED" -> MaterialTheme.colorScheme.tertiaryContainer
      else -> MaterialTheme.colorScheme.errorContainer
    }

  ElevatedCard(shape = RoundedCornerShape(16.dp)) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(item.projectName, style = MaterialTheme.typography.titleMedium)
          Text(
            text = "$dateStr • ${item.variantName} • ${item.durationMs} ms",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        IconButton(onClick = onDelete, modifier = Modifier.testTag("delete_history_${item.id}")) {
          Icon(
            Icons.Filled.Delete,
            contentDescription = "Delete build record",
            modifier = Modifier.size(20.dp),
          )
        }
      }

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        StatusPill(item.status, statusColor)
        if (item.apkSizeBytes > 0L) {
          StatusPill("${item.apkSizeBytes / 1024} KB", MaterialTheme.colorScheme.secondaryContainer)
        }
        if (item.r8Enabled) StatusPill("R8", MaterialTheme.colorScheme.surfaceVariant)
        if (item.kspEnabled) StatusPill("KSP", MaterialTheme.colorScheme.surfaceVariant)
        if (item.customKeystoreUsed) StatusPill("Custom JKS", MaterialTheme.colorScheme.surfaceVariant)
        if (item.modulesCount > 1) StatusPill("${item.modulesCount} modules", MaterialTheme.colorScheme.surfaceVariant)
      }

      item.errorMessage?.let { err ->
        Text(
          text = err,
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.error,
        )
      }

      val apkFile = item.apkFilePath?.let { File(it) }?.takeIf { it.exists() }
      if (apkFile != null) {
        OutlinedButton(
          onClick = { onExportApk(apkFile) },
          modifier = Modifier.heightIn(min = 48.dp),
        ) {
          Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(Modifier.width(6.dp))
          Text("Save ${apkFile.name}")
        }
      }
    }
  }
}
