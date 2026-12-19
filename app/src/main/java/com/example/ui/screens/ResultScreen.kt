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
import androidx.compose.material.icons.filled.Android
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.engine.build.formatBytes
import com.example.model.BuildArtifact
import com.example.model.BuildResult
import com.example.ui.theme.LocalSemanticColors

import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import com.example.model.InstallStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultScreen(
    buildResult: BuildResult?,
    installStatus: InstallStatus = InstallStatus.Idle,
    onBackClick: () -> Unit,
    onInstallApk: (BuildArtifact) -> Unit = {},
    onOpenInstallSettings: () -> Unit = {},
    onLaunchInstalledApp: (String) -> Unit = {},
    onDownloadArtifact: (BuildArtifact) -> Unit,
    onDownloadOutputsZip: (BuildResult) -> Unit,
    onShareArtifact: (BuildArtifact) -> Unit,
    onShareOutputsZip: (BuildResult) -> Unit,
    onBuildAgainClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val semantic = LocalSemanticColors.current

    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.result_screen_title)) },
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
                if (buildResult == null || !buildResult.hasAnyOutput) {
                    Card(
                        shape = MaterialTheme.shapes.large,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "No Build Output Available",
                                style = MaterialTheme.typography.titleLarge
                            )
                            Text(
                                text = "Return to the Home screen and run a complete build first.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Button(
                                onClick = onBuildAgainClick,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("build_again_button")
                            ) {
                                Text(stringResource(R.string.build_again))
                            }
                        }
                    }
                    return@Column
                }

                val primaryArtifact = buildResult.primaryArtifact!!
                val primaryApk = buildResult.primaryApk

                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = semantic.successContainer.copy(alpha = 0.45f),
                    border = BorderStroke(1.dp, semantic.success.copy(alpha = 0.6f))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            tint = semantic.success,
                            modifier = Modifier.size(36.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Build Completed Offline",
                                style = MaterialTheme.typography.titleMedium,
                                color = semantic.success
                            )
                            Text(
                                text = "Compiled from ${buildResult.sourceZipName} in ${buildResult.buildDurationMs / 1000.0}s",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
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
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Android,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(28.dp)
                            )
                            Column {
                                Text(
                                    text = primaryArtifact.fileName,
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.testTag("result_apk_filename")
                                )
                                Text(
                                    text = "Size: ${formatBytes(primaryArtifact.sizeBytes)}",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.secondary,
                                    modifier = Modifier.testTag("result_apk_size")
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.VerifiedUser,
                                contentDescription = null,
                                tint = semantic.success,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = primaryArtifact.signatureScheme ?: if (primaryArtifact.isSigned) {
                                    "Signed ${primaryArtifact.variant.label}"
                                } else {
                                    "Unsigned ${primaryArtifact.variant.label}"
                                },
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        Text(
                            text = "Artifact SHA-256: ${primaryArtifact.sha256}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        primaryArtifact.signerSha256?.let { certSha ->
                            Text(
                                text = "Signer Cert SHA-256: $certSha",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        buildResult.outputFolderPath?.let { folderPath ->
                            Text(
                                text = "Output Folder: $folderPath",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        buildResult.logFilePath?.let { logPath ->
                            Text(
                                text = "Build Log: $logPath",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        buildResult.releaseDexFallbackWarning?.let { warn ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = semantic.warningContainer.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, semantic.warning.copy(alpha = 0.65f))
                            ) {
                                Text(
                                    text = warn,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.warning,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp)
                                )
                            }
                        }
                        buildResult.aabWarning?.let { warn ->
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                color = semantic.warningContainer.copy(alpha = 0.45f),
                                border = BorderStroke(1.dp, semantic.warning.copy(alpha = 0.65f))
                            ) {
                                Text(
                                    text = warn,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = semantic.warning,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp)
                                )
                            }
                        }
                    }
                }

                Button(
                    onClick = { if (primaryApk != null) onInstallApk(primaryApk) },
                    enabled = primaryApk != null && primaryApk.isSigned && primaryApk.signatureVerified,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("install_apk_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.InstallMobile,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.install_apk))
                }

                if (primaryApk == null) {
                    Text(
                        text = stringResource(R.string.aab_cannot_install_directly),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (installStatus !is InstallStatus.Idle) {
                    InstallStatusCard(
                        installStatus = installStatus,
                        applicationId = buildResult.projectInfo.applicationId,
                        onOpenInstallSettings = onOpenInstallSettings,
                        onLaunchInstalledApp = onLaunchInstalledApp
                    )
                }

                if (primaryApk != null) {
                    Button(
                        onClick = { onDownloadArtifact(primaryApk) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp)
                            .testTag("download_apk_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.download_apk))
                    }
                }

                buildResult.debugApk?.let { debug ->
                    OutlinedButton(
                        onClick = { onDownloadArtifact(debug) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("download_debug_apk_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("${stringResource(R.string.download_debug_apk)} (${formatBytes(debug.sizeBytes)})")
                    }
                }

                buildResult.releaseApk?.let { release ->
                    OutlinedButton(
                        onClick = { onDownloadArtifact(release) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("download_release_apk_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("${stringResource(R.string.download_release_apk)} (${formatBytes(release.sizeBytes)})")
                    }
                }

                buildResult.releaseAab?.let { aab ->
                    OutlinedButton(
                        onClick = { onDownloadArtifact(aab) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("download_release_aab_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("${stringResource(R.string.download_release_aab)} (${formatBytes(aab.sizeBytes)})")
                    }
                    OutlinedButton(
                        onClick = { onShareArtifact(aab) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("share_release_aab_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Share,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("${stringResource(R.string.share_release_aab)} (${aab.fileName})")
                    }
                }

                Button(
                    onClick = { onDownloadOutputsZip(buildResult) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("download_bundle_zip_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Download,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.download_outputs_zip))
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (primaryApk != null) {
                        OutlinedButton(
                            onClick = { onShareArtifact(primaryApk) },
                            modifier = Modifier
                                .weight(1f)
                                .height(48.dp)
                                .testTag("share_apk_button")
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Share,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(stringResource(R.string.share_apk))
                        }
                    }

                    OutlinedButton(
                        onClick = { onShareOutputsZip(buildResult) },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("share_outputs_zip_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Share,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(stringResource(R.string.share_outputs_zip))
                    }
                }

                Button(
                    onClick = onBuildAgainClick,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("build_again_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(stringResource(R.string.build_again))
                }
            }
        }
    }
}

@Composable
private fun InstallStatusCard(
    installStatus: InstallStatus,
    applicationId: String?,
    onOpenInstallSettings: () -> Unit,
    onLaunchInstalledApp: (String) -> Unit
) {
    val semantic = LocalSemanticColors.current
    val (title, body, tint) = when (installStatus) {
        is InstallStatus.Idle -> return
        is InstallStatus.PermissionRequired -> Triple(
            "Install Permission Required",
            installStatus.message,
            semantic.warning
        )
        is InstallStatus.Preparing -> Triple(
            "Preparing Installer Session",
            "Streaming ${installStatus.fileName} to Android PackageInstaller…",
            MaterialTheme.colorScheme.secondary
        )
        is InstallStatus.PendingUserConfirmation -> Triple(
            "Awaiting User Confirmation",
            "Confirm installation in the Android system dialog for ${installStatus.fileName}.",
            MaterialTheme.colorScheme.secondary
        )
        is InstallStatus.Succeeded -> Triple(
            "APK Installed",
            "Android confirmed installation of ${installStatus.fileName}.",
            semantic.success
        )
        is InstallStatus.Cancelled -> Triple(
            "Installation Cancelled",
            "Installation of ${installStatus.fileName} was cancelled.",
            semantic.warning
        )
        is InstallStatus.Failed -> Triple(
            "Installation Failed",
            installStatus.reason,
            MaterialTheme.colorScheme.error
        )
    }

    Card(
        modifier = Modifier.testTag("install_status_card"),
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, tint.copy(alpha = 0.6f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = title, style = MaterialTheme.typography.titleSmall, color = tint)
            Text(text = body, style = MaterialTheme.typography.bodySmall)
            if (installStatus is InstallStatus.PermissionRequired) {
                OutlinedButton(
                    onClick = onOpenInstallSettings,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("open_install_settings_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Settings,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.open_install_settings))
                }
            }
            if (installStatus is InstallStatus.Succeeded && !applicationId.isNullOrBlank()) {
                Button(
                    onClick = { onLaunchInstalledApp(applicationId) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("launch_installed_app_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.launch_installed_app))
                }
            }
        }
    }
}
