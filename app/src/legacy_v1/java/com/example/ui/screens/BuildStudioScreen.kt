package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FolderZip
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.engine.build.BuildResult
import com.example.engine.build.BuildStage
import com.example.engine.build.ProjectInspection
import com.example.engine.build.SampleProjectKind
import com.example.service.ActiveBuildSnapshot
import com.example.ui.BuilderUiState
import com.example.ui.theme.JetBrainsMonoFamily
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun BuildStudioScreen(
  uiState: BuilderUiState,
  buildSnapshot: ActiveBuildSnapshot,
  onPickZip: () -> Unit,
  onLoadSample: (SampleProjectKind) -> Unit,
  onStartBuild: () -> Unit,
  onCancelBuild: () -> Unit,
  onSaveApk: (File) -> Unit,
  onSaveBundleZip: (File) -> Unit,
  onShareApk: (File) -> Unit,
  onOpenConfigure: () -> Unit,
) {
  Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      item {
        HeroForgeBanner(
          isRunning = buildSnapshot.isRunning,
          variantName = uiState.selectedVariant,
          buildSnapshot = buildSnapshot,
        )
      }

      item {
        ProjectSourceCard(
          uiState = uiState,
          onPickZip = onPickZip,
          onLoadSample = onLoadSample,
        )
      }

      uiState.inspectionError?.let { err ->
        item {
          Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
          ) {
            Row(
              modifier = Modifier.padding(16.dp),
              horizontalArrangement = Arrangement.spacedBy(12.dp),
              verticalAlignment = Alignment.Top,
            ) {
              Icon(
                Icons.Filled.Error,
                contentDescription = "Inspection error",
                tint = MaterialTheme.colorScheme.error,
              )
              Text(
                text = err,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
              )
            }
          }
        }
      }

      uiState.inspection?.let { inspection ->
        item {
          ProjectInspectionCard(
            inspection = inspection,
            selectedVariant = uiState.selectedVariant,
            r8Enabled = uiState.r8ShrinkEnabled,
            kspEnabled = uiState.kspEnabled,
            useCustomKeystore = uiState.useCustomKeystore,
            onOpenConfigure = onOpenConfigure,
          )
        }
      }

      item {
        BuildControlsCard(
          hasProject = uiState.selectedZipFile != null,
          hasBlockingIssues = uiState.inspection?.blockingIssues?.isNotEmpty() == true,
          isRunning = buildSnapshot.isRunning,
          selectedVariant = uiState.selectedVariant,
          onStartBuild = onStartBuild,
          onCancelBuild = onCancelBuild,
        )
      }

      if (buildSnapshot.isRunning || buildSnapshot.logs.isNotEmpty()) {
        item {
          PipelineProgressAndLogsCard(buildSnapshot = buildSnapshot)
        }
      }

      val result = buildSnapshot.lastResult
      if (result != null && !buildSnapshot.isRunning) {
        item {
          BuildResultCard(
            result = result,
            onSaveApk = onSaveApk,
            onSaveBundleZip = onSaveBundleZip,
            onShareApk = onShareApk,
          )
        }
      }
    }
  }
}

@Composable
private fun HeroForgeBanner(
  isRunning: Boolean,
  variantName: String,
  buildSnapshot: ActiveBuildSnapshot,
) {
  Card(
    shape = RoundedCornerShape(20.dp),
    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
  ) {
    Box(modifier = Modifier.fillMaxWidth().height(152.dp)) {
      Image(
        painter = painterResource(id = R.drawable.img_forge_hero_1797598731493),
        contentDescription = "ZIP2APK Forge banner",
        contentScale = ContentScale.Crop,
        modifier = Modifier.fillMaxSize(),
      )
      Box(
        modifier =
          Modifier.fillMaxSize()
            .background(
              Brush.verticalGradient(
                listOf(Color(0x660B1220), Color(0xEE0B1220))
              )
            )
      )
      Column(
        modifier = Modifier.fillMaxSize().padding(18.dp),
        verticalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Surface(
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.9f),
            shape = RoundedCornerShape(50),
          ) {
            Text(
              text = if (isRunning) "STAGE ${buildSnapshot.stageIndex}/11 ACTIVE" else "11-STAGE APK-ONLY ENGINE",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onPrimaryContainer,
              modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            )
          }
          Surface(
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f),
            shape = RoundedCornerShape(50),
          ) {
            Text(
              text = variantName.uppercase(),
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSecondaryContainer,
              modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp),
            )
          }
        }
        Column {
          Text(
            text = "ZIP2APK Builder",
            style = MaterialTheme.typography.headlineMedium,
            color = Color.White,
          )
          Text(
            text = "Multi-module • Flavors • KSP • R8 Shrink • Custom JKS • Offline SDK",
            style = MaterialTheme.typography.bodyMedium,
            color = Color(0xFFCBD5E1),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProjectSourceCard(
  uiState: BuilderUiState,
  onPickZip: () -> Unit,
  onLoadSample: (SampleProjectKind) -> Unit,
) {
  ElevatedCard(shape = RoundedCornerShape(16.dp)) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text("Project Source (.ZIP)", style = MaterialTheme.typography.titleMedium)
          Text(
            text =
              if (uiState.selectedZipName.isNotBlank()) uiState.selectedZipName
              else "Select an Android/Kotlin project .zip or load a built-in test project",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Spacer(Modifier.width(8.dp))
        Button(
          onClick = onPickZip,
          modifier = Modifier.heightIn(min = 48.dp).testTag("pick_zip_button"),
        ) {
          Icon(Icons.Filled.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
          Spacer(Modifier.width(8.dp))
          Text("Pick .ZIP")
        }
      }

      if (uiState.isInspecting) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
      }

      Text(
        text = "Quick Sample Projects",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        SampleProjectKind.entries.forEach { kind ->
          val tag =
            when (kind) {
              SampleProjectKind.KOTLIN_BASIC -> "sample_kotlin_chip"
              SampleProjectKind.COMPOSE_MATERIAL3 -> "sample_compose_chip"
              SampleProjectKind.MULTI_MODULE_ROOM_HILT -> "sample_multimodule_chip"
            }
          AssistChip(
            onClick = { onLoadSample(kind) },
            label = { Text(kind.title) },
            modifier = Modifier.heightIn(min = 48.dp).testTag(tag),
            leadingIcon = {
              Icon(Icons.Filled.Layers, contentDescription = null, modifier = Modifier.size(16.dp))
            },
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProjectInspectionCard(
  inspection: ProjectInspection,
  selectedVariant: String,
  r8Enabled: Boolean,
  kspEnabled: Boolean,
  useCustomKeystore: Boolean,
  onOpenConfigure: () -> Unit,
) {
  ElevatedCard(shape = RoundedCornerShape(16.dp)) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(inspection.projectName, style = MaterialTheme.typography.titleLarge)
          Text(
            text = "${inspection.applicationId} • v${inspection.versionName} (SDK ${inspection.minSdk}–${inspection.targetSdk})",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        FilledTonalButton(
          onClick = onOpenConfigure,
          modifier = Modifier.heightIn(min = 48.dp).testTag("open_configure_button"),
        ) {
          Text("Configure")
        }
      }

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        StatusPill("Variant: $selectedVariant", MaterialTheme.colorScheme.secondaryContainer)
        StatusPill(
          "Modules: ${inspection.topologicalBuildOrder.joinToString(" → ")}",
          MaterialTheme.colorScheme.surfaceVariant,
        )
        StatusPill(
          if (r8Enabled) "R8: On" else "R8: Off",
          MaterialTheme.colorScheme.primaryContainer,
        )
        StatusPill(
          if (kspEnabled) "KSP: ${inspection.detectedAnnotations.size} markers" else "KSP: Off",
          MaterialTheme.colorScheme.surfaceVariant,
        )
        StatusPill(
          if (useCustomKeystore) "Signing: Custom JKS" else "Signing: Debug",
          MaterialTheme.colorScheme.tertiaryContainer,
        )
        if (inspection.hasFirebasePlugin || inspection.hasGoogleServicesJson) {
          StatusPill(
            text =
              if (inspection.googleServicesPackageMatch) "Firebase: Verified"
              else "Firebase: Config Issue",
            color =
              if (inspection.googleServicesPackageMatch) MaterialTheme.colorScheme.primaryContainer
              else MaterialTheme.colorScheme.errorContainer,
          )
        }
      }

      AnimatedVisibility(visible = inspection.blockingIssues.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          inspection.blockingIssues.forEach { issue ->
            Surface(
              color = MaterialTheme.colorScheme.errorContainer,
              shape = RoundedCornerShape(12.dp),
              modifier = Modifier.fillMaxWidth().testTag("guardrail_error_card"),
            ) {
              Row(
                modifier = Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
              ) {
                Icon(
                  Icons.Filled.Warning,
                  contentDescription = "Unsupported feature",
                  tint = MaterialTheme.colorScheme.error,
                )
                Column {
                  Text(
                    text = "${issue.title} (${issue.filePath}:${issue.lineNumber})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                  )
                  Text(
                    text = issue.message,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                  )
                }
              }
            }
          }
        }
      }
    }
  }
}

@Composable
private fun BuildControlsCard(
  hasProject: Boolean,
  hasBlockingIssues: Boolean,
  isRunning: Boolean,
  selectedVariant: String,
  onStartBuild: () -> Unit,
  onCancelBuild: () -> Unit,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.spacedBy(12.dp),
  ) {
    Button(
      onClick = onStartBuild,
      enabled = hasProject && !isRunning,
      modifier = Modifier.weight(1f).height(52.dp).testTag("build_apk_button"),
    ) {
      Icon(Icons.Filled.Build, contentDescription = null, modifier = Modifier.size(18.dp))
      Spacer(Modifier.width(8.dp))
      Text(
        text =
          when {
            isRunning -> "Building ($selectedVariant)..."
            hasBlockingIssues -> "Build (Validation Errors)"
            else -> "Build Signed APK"
          }
      )
    }

    if (isRunning) {
      Button(
        onClick = onCancelBuild,
        colors =
          ButtonDefaults.buttonColors(
            containerColor = MaterialTheme.colorScheme.error,
            contentColor = Color.White,
          ),
        modifier = Modifier.height(52.dp).testTag("cancel_build_button"),
      ) {
        Icon(Icons.Filled.Cancel, contentDescription = "Cancel build", modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(6.dp))
        Text("Cancel")
      }
    }
  }
}

@Composable
private fun PipelineProgressAndLogsCard(buildSnapshot: ActiveBuildSnapshot) {
  ElevatedCard(shape = RoundedCornerShape(16.dp)) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = "Pipeline (${buildSnapshot.stageIndex}/${buildSnapshot.totalStages})",
          style = MaterialTheme.typography.titleMedium,
        )
        Text(
          text = "${(buildSnapshot.fraction * 100).toInt()}%",
          style = MaterialTheme.typography.labelLarge,
          color = MaterialTheme.colorScheme.primary,
        )
      }

      LinearProgressIndicator(
        progress = { buildSnapshot.fraction.coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
      )

      Text(
        text = buildSnapshot.statusMessage,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        BuildStage.entries.forEach { stage ->
          val active = buildSnapshot.isRunning && stage.number == buildSnapshot.stageIndex
          val done = stage.number < buildSnapshot.stageIndex || (!buildSnapshot.isRunning && buildSnapshot.lastResult is BuildResult.Success)
          Surface(
            shape = RoundedCornerShape(8.dp),
            color =
              when {
                active -> MaterialTheme.colorScheme.secondaryContainer
                done -> MaterialTheme.colorScheme.primaryContainer
                else -> MaterialTheme.colorScheme.surfaceVariant
              },
          ) {
            Row(
              modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
              Box(
                modifier =
                  Modifier.size(8.dp)
                    .clip(CircleShape)
                    .background(
                      when {
                        active -> MaterialTheme.colorScheme.secondary
                        done -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.outline
                      }
                    )
              )
              Text(
                text = "${stage.number}. ${stage.title}",
                style = MaterialTheme.typography.labelSmall,
              )
            }
          }
        }
      }

      Surface(
        color = Color(0xFF070C16),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Column(
          modifier = Modifier.padding(12.dp).heightIn(max = 200.dp),
          verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
          buildSnapshot.logs.takeLast(14).forEach { line ->
            Text(
              text = line,
              style = MaterialTheme.typography.labelSmall,
              color =
                when {
                  line.contains("ERROR") -> Color(0xFFFDA4AF)
                  line.contains("Warning") -> Color(0xFFFDE68A)
                  else -> Color(0xFF86EFAC)
                },
            )
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BuildResultCard(
  result: BuildResult,
  onSaveApk: (File) -> Unit,
  onSaveBundleZip: (File) -> Unit,
  onShareApk: (File) -> Unit,
) {
  when (result) {
    is BuildResult.Success -> {
      ElevatedCard(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(
              Icons.Filled.CheckCircle,
              contentDescription = "Build succeeded",
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(28.dp),
            )
            Column {
              Text(
                text = "Signed APK Ready",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
              )
              Text(
                text = "${result.signedApkFile.name} • ${result.apkSizeBytes / 1024} KB • ${result.durationMs} ms",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }

          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            StatusPill("Scheme: ${result.signatureScheme}", MaterialTheme.colorScheme.primaryContainer)
            StatusPill("Modules: ${result.modulesBuilt}", MaterialTheme.colorScheme.secondaryContainer)
            StatusPill("KSP Files: ${result.generatedKspFiles}", MaterialTheme.colorScheme.surfaceVariant)
            if (result.mappingFile != null) {
              StatusPill("R8 mapping.txt", MaterialTheme.colorScheme.tertiaryContainer)
            }
          }

          Text(
            text = "SHA-256: ${result.sha256Apk.take(32)}…\nSigner: ${result.signerSubject}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )

          FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Button(
              onClick = { onSaveApk(result.signedApkFile) },
              modifier = Modifier.heightIn(min = 48.dp).testTag("save_apk_button"),
            ) {
              Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
              Text("Save .APK")
            }
            OutlinedButton(
              onClick = { onSaveBundleZip(result.outputBundleZip) },
              modifier = Modifier.heightIn(min = 48.dp).testTag("save_outputs_zip_button"),
            ) {
              Icon(Icons.Filled.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
              Text("Save Outputs .ZIP")
            }
            FilledTonalButton(
              onClick = { onShareApk(result.signedApkFile) },
              modifier = Modifier.heightIn(min = 48.dp).testTag("share_apk_button"),
            ) {
              Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(Modifier.width(6.dp))
              Text("Share / Install")
            }
          }
        }
      }
    }

    is BuildResult.Failed -> {
      Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Text(
            text = "Build Failed at Stage ${result.failedStage.number}: ${result.failedStage.title}",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
          )
          Text(
            text = result.errorMessage,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onErrorContainer,
          )
        }
      }
    }

    is BuildResult.Cancelled -> {
      Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
      ) {
        Row(
          modifier = Modifier.padding(16.dp),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Icon(
            Icons.Filled.Cancel,
            contentDescription = "Cancelled",
            tint = MaterialTheme.colorScheme.onTertiaryContainer,
          )
          Text(
            text = "Build cancelled at ${result.cancelledAtStage.title} (${result.durationMs} ms).",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onTertiaryContainer,
          )
        }
      }
    }
  }
}

@Composable
internal fun StatusPill(text: String, color: Color) {
  Surface(color = color, shape = RoundedCornerShape(50)) {
    Text(
      text = text,
      style = MaterialTheme.typography.labelSmall,
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}
