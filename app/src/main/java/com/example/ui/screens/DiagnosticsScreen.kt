package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FileOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.model.ComponentStatus
import com.example.model.ToolchainAssessment
import com.example.model.ToolchainComponent
import com.example.ui.theme.LocalSemanticColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    assessment: ToolchainAssessment?,
    isImporting: Boolean,
    onBackClick: () -> Unit,
    onImportToolchainClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val semantic = LocalSemanticColors.current

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.diagnostics_screen_title)) },
                navigationIcon = {
                    IconButton(onClick = onBackClick) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back_button)
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 600.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (assessment == null) {
                    Text("Loading device toolchain capabilities…")
                    return@Column
                }

                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Memory,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.secondary
                            )
                            Text(
                                text = "Device & Android Sandbox Probe",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }
                        Text(
                            text = "ABIs: ${assessment.device.supportedAbis.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "Android API ${assessment.device.androidApiLevel} • RAM: ${assessment.device.availableRamMb} MB free / ${assessment.device.totalRamMb} MB total",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = "Free Internal Storage: ${assessment.device.freeStorageMb} MB",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = if (assessment.device.enforcesNoExecInAppData) {
                                "SELinux W^X Active: Native compiler binaries must live in jniLibs/<abi>/lib*.so (filesDir execution is blocked by Android OS)."
                            } else {
                                "App-private execution allowed on this API level."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.warning
                        )
                    }
                }

                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Offline Android Kotlin Toolchain Status",
                            style = MaterialTheme.typography.titleMedium
                        )
                        assessment.packManifest?.let { manifest ->
                            Text(
                                text = "Installed Toolchain Pack v${manifest.packVersion} • ABIs: ${manifest.supportedAbis.joinToString()}",
                                style = MaterialTheme.typography.bodySmall,
                                color = semantic.success
                            )
                        }
                        assessment.manifestValidationError?.let { err ->
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        assessment.components.forEach { component ->
                            ComponentRow(component)
                        }
                    }
                }

                Button(
                    onClick = onImportToolchainClick,
                    enabled = !isImporting,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .testTag("import_toolchain_button")
                ) {
                    if (isImporting) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Importing Toolchain Pack…")
                    } else {
                        Icon(
                            imageVector = Icons.Filled.FileOpen,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.import_toolchain_pack))
                    }
                }

                Card(
                    shape = MaterialTheme.shapes.large,
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "On-Device Architecture Notes (No Cloud Server)",
                            style = MaterialTheme.typography.titleSmall
                        )
                        assessment.architecturalNotes.forEachIndexed { index, note ->
                            Text(
                                text = "${index + 1}. $note",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ComponentRow(component: ToolchainComponent) {
    val semantic = LocalSemanticColors.current
    val (icon, tint, label) = when (component.status) {
        ComponentStatus.READY -> Triple(Icons.Filled.CheckCircle, semantic.success, "READY")
        ComponentStatus.BLOCKED_BY_SANDBOX -> Triple(Icons.Filled.Warning, semantic.warning, "SANDBOX BLOCKED")
        ComponentStatus.INCOMPATIBLE_ABI -> Triple(Icons.Filled.Error, MaterialTheme.colorScheme.error, "BAD ABI")
        ComponentStatus.CORRUPTED_OR_INVALID -> Triple(Icons.Filled.Error, MaterialTheme.colorScheme.error, "CORRUPTED")
        ComponentStatus.MISSING -> Triple(Icons.Filled.Error, MaterialTheme.colorScheme.error, "MISSING")
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = component.name,
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = tint
                )
            }
            Text(
                text = component.detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
