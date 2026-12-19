package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.outlined.RadioButtonUnchecked
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.engine.build.formatBytes
import com.example.model.BuildOptions
import com.example.model.BuildStatusState
import com.example.model.DetectedProjectInfo
import com.example.model.SelectedZipInfo
import com.example.model.StageProgress
import com.example.model.StageStatus
import com.example.ui.Zip2ApkUiState
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalSemanticColors

@Composable
fun HomeScreen(
    uiState: Zip2ApkUiState,
    onSelectZipClick: () -> Unit,
    onClearZipClick: () -> Unit,
    onStartApkClick: () -> Unit,
    onOpenResultClick: () -> Unit,
    onOpenDiagnosticsClick: () -> Unit,
    onSnackbarDismissed: () -> Unit,
    onUpdateBuildOptions: ((BuildOptions) -> BuildOptions) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.snackbarMessage) {
        val msg = uiState.snackbarMessage
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            onSnackbarDismissed()
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background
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
                HeaderSection(
                    onOpenDiagnosticsClick = onOpenDiagnosticsClick
                )

                ZipSelectionCard(
                    selectedZip = uiState.selectedZip,
                    isBuilding = uiState.isBuilding,
                    onSelectZipClick = onSelectZipClick,
                    onClearZipClick = onClearZipClick
                )

                BuildOptionsCard(
                    options = uiState.buildOptions,
                    enabled = !uiState.isBuilding,
                    onUpdateBuildOptions = onUpdateBuildOptions
                )

                StartApkButton(
                    enabled = uiState.selectedZip != null && !uiState.isBuilding,
                    isBuilding = uiState.isBuilding,
                    onClick = onStartApkClick
                )

                BuildProgressSection(
                    stages = uiState.pipeline.stages,
                    isBuilding = uiState.isBuilding
                )

                BuildStatusSection(
                    statusState = uiState.pipeline.statusState,
                    detectedProject = uiState.pipeline.detectedProject,
                    logs = uiState.pipeline.logs,
                    onOpenDiagnosticsClick = onOpenDiagnosticsClick
                )

                ResultSummarySection(
                    statusState = uiState.pipeline.statusState,
                    onOpenResultClick = onOpenResultClick
                )

                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun HeaderSection(
    onOpenDiagnosticsClick: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Image(
                painter = painterResource(id = R.drawable.img_zip2apk_logo_1797221947200),
                contentDescription = stringResource(R.string.cd_app_logo),
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp))
            )

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = stringResource(R.string.app_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Security,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(12.dp)
                        )
                        Text(
                            text = stringResource(R.string.offline_badge),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            IconButton(
                onClick = onOpenDiagnosticsClick,
                modifier = Modifier.testTag("diagnostics_button")
            ) {
                Icon(
                    imageVector = Icons.Filled.Memory,
                    contentDescription = stringResource(R.string.cd_diagnostics_button),
                    tint = MaterialTheme.colorScheme.secondary
                )
            }
        }
    }
}

@Composable
private fun ZipSelectionCard(
    selectedZip: SelectedZipInfo?,
    isBuilding: Boolean,
    onSelectZipClick: () -> Unit,
    onClearZipClick: () -> Unit
) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(
            width = 1.dp,
            color = if (selectedZip != null) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Surface(
                    shape = CircleShape,
                    color = if (selectedZip != null) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    modifier = Modifier.size(44.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Filled.FolderZip,
                            contentDescription = null,
                            tint = if (selectedZip != null) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (selectedZip != null) "Selected Project ZIP" else "Android Kotlin Project Archive",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = selectedZip?.displayName ?: stringResource(R.string.no_zip_selected),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("selected_zip_filename")
                    )
                    if (selectedZip != null) {
                        Text(
                            text = if (selectedZip.sizeBytes > 0) {
                                "Archive size: ${formatBytes(selectedZip.sizeBytes)} • Kotlin / Java Gradle ZIP"
                            } else {
                                "Ready for local verification"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }

                if (selectedZip != null && !isBuilding) {
                    IconButton(
                        onClick = onClearZipClick,
                        modifier = Modifier.testTag("clear_zip_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.cd_clear_zip),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            OutlinedButton(
                onClick = onSelectZipClick,
                enabled = !isBuilding,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp)
                    .testTag("select_zip_button"),
                shape = MaterialTheme.shapes.medium
            ) {
                Icon(
                    imageVector = Icons.Filled.FolderZip,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (selectedZip == null) {
                        stringResource(R.string.select_zip_file)
                    } else {
                        stringResource(R.string.change_zip_file)
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuildOptionsCard(
    options: BuildOptions,
    enabled: Boolean,
    onUpdateBuildOptions: ((BuildOptions) -> BuildOptions) -> Unit
) {
    val selectedOutputCount = listOf(
        options.buildDebugApk,
        options.buildReleaseApk,
        options.buildReleaseAab
    ).count { it }

    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.testTag("build_options_card")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(R.string.build_options_title),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = options.buildDebugApk,
                    onClick = {
                        if (!options.buildDebugApk || selectedOutputCount > 1) {
                            onUpdateBuildOptions { it.copy(buildDebugApk = !it.buildDebugApk) }
                        }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_debug_apk)) },
                    modifier = Modifier.testTag("option_debug_apk")
                )
                FilterChip(
                    selected = options.buildReleaseApk,
                    onClick = {
                        if (!options.buildReleaseApk || selectedOutputCount > 1) {
                            onUpdateBuildOptions { it.copy(buildReleaseApk = !it.buildReleaseApk) }
                        }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_release_apk)) },
                    modifier = Modifier.testTag("option_release_apk")
                )
                FilterChip(
                    selected = options.buildReleaseAab,
                    onClick = {
                        if (!options.buildReleaseAab || selectedOutputCount > 1) {
                            onUpdateBuildOptions { it.copy(buildReleaseAab = !it.buildReleaseAab) }
                        }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_release_aab)) },
                    modifier = Modifier.testTag("option_release_aab")
                )
                FilterChip(
                    selected = options.reuseSavedSigningKey,
                    onClick = {
                        onUpdateBuildOptions { it.copy(reuseSavedSigningKey = !it.reuseSavedSigningKey) }
                    },
                    enabled = enabled,
                    label = { Text(stringResource(R.string.option_reuse_keystore)) },
                    modifier = Modifier.testTag("option_reuse_keystore")
                )
            }
            Text(
                text = stringResource(R.string.build_options_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun StartApkButton(
    enabled: Boolean,
    isBuilding: Boolean,
    onClick: () -> Unit
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .testTag("start_apk_button"),
        shape = MaterialTheme.shapes.medium,
        colors = ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary
        )
    ) {
        if (isBuilding) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.5.dp,
                color = MaterialTheme.colorScheme.onPrimary
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.building_apk),
                style = MaterialTheme.typography.labelLarge
            )
        } else {
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = null,
                modifier = Modifier.size(22.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.start_apk),
                style = MaterialTheme.typography.labelLarge
            )
        }
    }
}

@Composable
private fun BuildProgressSection(
    stages: List<StageProgress>,
    isBuilding: Boolean
) {
    val activeStage = stages.firstOrNull { it.status == StageStatus.ACTIVE }

    Card(
        modifier = Modifier.testTag("build_progress_section"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Build,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.build_progress_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                val doneCount = stages.count { it.status == StageStatus.DONE }
                Text(
                    text = "$doneCount/${stages.size} stages",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (isBuilding && activeStage != null) {
                val fraction = activeStage.progressFraction
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                    )
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))

            stages.forEach { stageProgress ->
                StageRow(stageProgress = stageProgress)
            }
        }
    }
}

@Composable
private fun StageRow(stageProgress: StageProgress) {
    val semantic = LocalSemanticColors.current
    val iconTint by animateColorAsState(
        targetValue = when (stageProgress.status) {
            StageStatus.DONE -> semantic.success
            StageStatus.ACTIVE -> MaterialTheme.colorScheme.secondary
            StageStatus.BLOCKED -> semantic.warning
            StageStatus.FAILED -> MaterialTheme.colorScheme.error
            StageStatus.SKIPPED, StageStatus.PENDING -> MaterialTheme.colorScheme.outline
        },
        label = "stageTint"
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(20.dp),
            contentAlignment = Alignment.Center
        ) {
            when (stageProgress.status) {
                StageStatus.ACTIVE -> CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = iconTint
                )
                StageStatus.DONE -> Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Completed",
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
                StageStatus.BLOCKED -> Icon(
                    imageVector = Icons.Filled.Warning,
                    contentDescription = "Blocked",
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
                StageStatus.FAILED -> Icon(
                    imageVector = Icons.Filled.Error,
                    contentDescription = "Failed",
                    tint = iconTint,
                    modifier = Modifier.size(18.dp)
                )
                StageStatus.SKIPPED, StageStatus.PENDING -> Icon(
                    imageVector = Icons.Outlined.RadioButtonUnchecked,
                    contentDescription = "Pending",
                    tint = iconTint,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        Column(modifier = Modifier.weight(1f)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${stageProgress.stage.order}. ${stageProgress.stage.label}",
                    style = MaterialTheme.typography.titleSmall,
                    color = if (stageProgress.status == StageStatus.PENDING || stageProgress.status == StageStatus.SKIPPED) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )
                val statusTag = when (stageProgress.status) {
                    StageStatus.PENDING -> null
                    StageStatus.SKIPPED -> "SKIPPED"
                    StageStatus.ACTIVE -> stageProgress.progressFraction?.let { "${(it * 100).toInt()}%" } ?: "RUNNING"
                    StageStatus.DONE -> "DONE"
                    StageStatus.BLOCKED -> "BLOCKED"
                    StageStatus.FAILED -> "FAILED"
                }
                if (statusTag != null) {
                    Text(
                        text = statusTag,
                        style = MaterialTheme.typography.labelSmall,
                        color = iconTint
                    )
                }
            }
            if (stageProgress.detail.isNotBlank()) {
                Text(
                    text = stageProgress.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuildStatusSection(
    statusState: BuildStatusState,
    detectedProject: DetectedProjectInfo?,
    logs: List<String>,
    onOpenDiagnosticsClick: () -> Unit
) {
    val semantic = LocalSemanticColors.current
    var showLogs by remember { mutableStateOf(false) }

    LaunchedEffect(statusState) {
        if (statusState is BuildStatusState.Failed) {
            showLogs = true
        }
    }

    val (borderColor, containerColor) = when (statusState) {
        is BuildStatusState.Idle -> MaterialTheme.colorScheme.outlineVariant to MaterialTheme.colorScheme.surface
        is BuildStatusState.Running -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.6f) to MaterialTheme.colorScheme.surface
        is BuildStatusState.Blocked -> semantic.warning.copy(alpha = 0.7f) to semantic.warningContainer.copy(alpha = 0.35f)
        is BuildStatusState.Failed -> MaterialTheme.colorScheme.error.copy(alpha = 0.7f) to MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)
        is BuildStatusState.Succeeded -> semantic.success.copy(alpha = 0.7f) to semantic.successContainer.copy(alpha = 0.35f)
    }

    Card(
        modifier = Modifier.testTag("build_status_section"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = containerColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = when (statusState) {
                            is BuildStatusState.Blocked -> Icons.Filled.Warning
                            is BuildStatusState.Failed -> Icons.Filled.Error
                            is BuildStatusState.Succeeded -> Icons.Filled.CheckCircle
                            else -> Icons.Filled.Info
                        },
                        contentDescription = null,
                        tint = when (statusState) {
                            is BuildStatusState.Blocked -> semantic.warning
                            is BuildStatusState.Failed -> MaterialTheme.colorScheme.error
                            is BuildStatusState.Succeeded -> semantic.success
                            else -> MaterialTheme.colorScheme.secondary
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = stringResource(R.string.build_status_title),
                        style = MaterialTheme.typography.titleMedium
                    )
                }

                if (logs.isNotEmpty()) {
                    TextButton(
                        onClick = { showLogs = !showLogs },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Terminal,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (showLogs) "Hide Logs" else "Logs (${logs.size})")
                    }
                }
            }

            when (statusState) {
                is BuildStatusState.Idle -> {
                    Text(
                        text = stringResource(R.string.status_idle_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is BuildStatusState.Running -> {
                    Text(
                        text = statusState.statusHeadline,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                is BuildStatusState.Blocked -> {
                    Text(
                        text = statusState.headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = semantic.warning
                    )
                    Text(
                        text = statusState.explanation,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    OutlinedButton(
                        onClick = onOpenDiagnosticsClick,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("open_diagnostics_button"),
                        shape = MaterialTheme.shapes.small
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Memory,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Inspect Local Toolchain & Install Guide")
                    }
                }
                is BuildStatusState.Failed -> {
                    Text(
                        text = statusState.headline,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = semantic.terminalSurface,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f))
                    ) {
                        Text(
                            text = statusState.errorMessage,
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(10.dp)
                        )
                    }
                    statusState.logFilePath?.let { path ->
                        Text(
                            text = "Full log saved: $path",
                            fontFamily = JetBrainsMonoFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                is BuildStatusState.Succeeded -> {
                    val outputLabels = buildList {
                        if (statusState.result.debugApk != null) add("Debug APK")
                        if (statusState.result.releaseApk != null) add("Release APK")
                        if (statusState.result.releaseAab != null) add("Release AAB")
                    }.joinToString(", ")
                    Text(
                        text = "Built and signed offline on-device: $outputLabels.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = semantic.success
                    )
                    statusState.result.releaseDexFallbackWarning?.let { warn ->
                        Text(
                            text = "Warning: $warn",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.warning
                        )
                    }
                    statusState.result.aabWarning?.let { warn ->
                        Text(
                            text = "AAB Warning: $warn",
                            style = MaterialTheme.typography.bodySmall,
                            color = semantic.warning
                        )
                    }
                }
            }

            if (detectedProject != null) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Text(
                    text = "Detected Project Inspector",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    InfoBadge(label = detectedProject.projectType.title)
                    detectedProject.applicationId?.let { InfoBadge(label = "ID: $it") }
                    detectedProject.compileSdk?.let { InfoBadge(label = "compileSdk $it") }
                    detectedProject.minSdk?.let { InfoBadge(label = "minSdk $it") }
                    InfoBadge(label = "${detectedProject.kotlinFileCount} .kt")
                    InfoBadge(label = "${detectedProject.javaFileCount} .java")
                    InfoBadge(label = "${detectedProject.xmlResourceCount} res XML")
                    if (detectedProject.usesCompose) {
                        InfoBadge(label = "Jetpack Compose")
                    }
                }
            }

            AnimatedVisibility(visible = showLogs && logs.isNotEmpty()) {
                val previewLogs = logs.takeLast(120)
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = semantic.terminalSurface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        if (logs.size > previewLogs.size) {
                            Text(
                                text = "Showing last ${previewLogs.size} of ${logs.size} lines (full log saved to file)",
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        previewLogs.forEach { line ->
                            Text(
                                text = line,
                                fontFamily = JetBrainsMonoFamily,
                                style = MaterialTheme.typography.labelSmall,
                                color = when {
                                    line.contains("ERROR", ignoreCase = true) || line.contains("[CRASH]") ->
                                        MaterialTheme.colorScheme.error
                                    line.contains("WARN", ignoreCase = true) ->
                                        semantic.warning
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoBadge(label: String) {
    AssistChip(
        onClick = {},
        label = {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall
            )
        },
        leadingIcon = {
            Icon(
                imageVector = Icons.Filled.Code,
                contentDescription = null,
                modifier = Modifier.size(14.dp)
            )
        }
    )
}

@Composable
private fun ResultSummarySection(
    statusState: BuildStatusState,
    onOpenResultClick: () -> Unit
) {
    val result = (statusState as? BuildStatusState.Succeeded)?.result
    Card(
        modifier = Modifier.testTag("result_section"),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.Description,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.result_section_title),
                    style = MaterialTheme.typography.titleMedium
                )
            }

            if (result != null && result.hasAnyOutput) {
                val primary = result.primaryArtifact!!
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.small)
                        .clickable { onOpenResultClick() }
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = primary.fileName,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = buildString {
                                append(formatBytes(primary.sizeBytes))
                                append(" • ")
                                append(if (primary.isSigned) "Signed" else "Unsigned")
                                val count = listOfNotNull(result.debugApk, result.releaseApk, result.releaseAab).size
                                if (count > 1) append(" • $count outputs ready")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }

                Button(
                    onClick = onOpenResultClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("open_result_button")
                ) {
                    Text(stringResource(R.string.view_last_result))
                }
            } else {
                Text(
                    text = "No APK generated yet. Outputs appear here only after a real local compilation and signing run completes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
