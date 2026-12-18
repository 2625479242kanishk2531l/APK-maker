package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Key
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.example.engine.build.BuildTypeOption
import com.example.ui.BuilderUiState

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ConfigureScreen(
  uiState: BuilderUiState,
  onSelectVariant: (String) -> Unit,
  onSetBuildType: (BuildTypeOption) -> Unit,
  onSetR8Shrink: (Boolean) -> Unit,
  onUpdateProguardRules: (String) -> Unit,
  onSetKspEnabled: (Boolean) -> Unit,
  onSetMultiModule: (Boolean) -> Unit,
  onSetUseCustomKeystore: (Boolean) -> Unit,
  onPickKeystore: () -> Unit,
  onUpdateStorePassword: (String) -> Unit,
  onUpdateKeyAlias: (String) -> Unit,
  onUpdateKeyPassword: (String) -> Unit,
  onVerifyKeystore: () -> Unit,
) {
  Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      item {
        ElevatedCard(shape = RoundedCornerShape(16.dp)) {
          Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Build Variant & Product Flavors", style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
              BuildTypeOption.entries.forEach { bt ->
                FilterChip(
                  selected = uiState.buildType == bt,
                  onClick = { onSetBuildType(bt) },
                  label = { Text(bt.label) },
                  modifier = Modifier.heightIn(min = 48.dp).testTag("build_type_${bt.id}"),
                )
              }
            }

            val variants = uiState.inspection?.variants.orEmpty()
            if (variants.isNotEmpty()) {
              Text(
                text = "Available Variants",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
              FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
              ) {
                variants.forEach { v ->
                  FilterChip(
                    selected = uiState.selectedVariant == v.name,
                    onClick = { onSelectVariant(v.name) },
                    label = { Text("${v.name} (${v.effectiveApplicationId})") },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("variant_${v.name}"),
                  )
                }
              }
            } else {
              Text(
                text = "Load a project ZIP or sample to inspect productFlavors.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }

      item {
        ElevatedCard(shape = RoundedCornerShape(16.dp)) {
          Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Compiler, R8 Shrink & KSP", style = MaterialTheme.typography.titleLarge)

            ToggleRow(
              title = "R8 Shrink & Minify (Release Builds)",
              subtitle = "Prunes unreachable classes using proguard-rules.pro and emits mapping.txt",
              checked = uiState.r8ShrinkEnabled,
              onCheckedChange = onSetR8Shrink,
              testTag = "r8_shrink_switch",
            )

            AnimatedVisibility(visible = uiState.r8ShrinkEnabled) {
              OutlinedTextField(
                value = uiState.customProguardRules,
                onValueChange = onUpdateProguardRules,
                label = { Text("Extra ProGuard / R8 Keep Rules") },
                placeholder = { Text("-keep class com.example.** { *; }") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth().testTag("proguard_rules_input"),
              )
            }

            ToggleRow(
              title = "KSP / KAPT Annotation Processing",
              subtitle = "Generates Room DAO/Database, Hilt/Dagger, and Moshi adapter code",
              checked = uiState.kspEnabled,
              onCheckedChange = onSetKspEnabled,
              testTag = "ksp_switch",
            )

            ToggleRow(
              title = "Multi-Module Topological Build",
              subtitle = "Resolves settings.gradle.kts includes and compiles library modules before :app",
              checked = uiState.multiModuleEnabled,
              onCheckedChange = onSetMultiModule,
              testTag = "multimodule_switch",
            )
          }
        }
      }

      item {
        ElevatedCard(shape = RoundedCornerShape(16.dp)) {
          Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("APK Signing Keystore (v1+v2+v3)", style = MaterialTheme.typography.titleLarge)

            ToggleRow(
              title = "Use Custom Keystore (.jks / .keystore / .p12)",
              subtitle = "Signs with your own release key using Pure-Kotlin JKS & apksig",
              checked = uiState.useCustomKeystore,
              onCheckedChange = onSetUseCustomKeystore,
              testTag = "custom_keystore_switch",
            )

            AnimatedVisibility(visible = uiState.useCustomKeystore) {
              Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                  modifier = Modifier.fillMaxWidth(),
                  horizontalArrangement = Arrangement.SpaceBetween,
                  verticalAlignment = Alignment.CenterVertically,
                ) {
                  Text(
                    text = uiState.customKeystoreName.ifBlank { "No keystore selected" },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                  )
                  Spacer(Modifier.width(8.dp))
                  OutlinedButton(
                    onClick = onPickKeystore,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("pick_keystore_button"),
                  ) {
                    Icon(Icons.Filled.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Pick .JKS")
                  }
                }

                OutlinedTextField(
                  value = uiState.keystorePassword,
                  onValueChange = onUpdateStorePassword,
                  label = { Text("Keystore Password") },
                  visualTransformation = PasswordVisualTransformation(),
                  singleLine = true,
                  modifier = Modifier.fillMaxWidth().testTag("keystore_password_input"),
                )

                OutlinedTextField(
                  value = uiState.keyAlias,
                  onValueChange = onUpdateKeyAlias,
                  label = { Text("Key Alias (leave blank to auto-pick)") },
                  singleLine = true,
                  modifier = Modifier.fillMaxWidth().testTag("key_alias_input"),
                )

                if (uiState.discoveredAliases.isNotEmpty()) {
                  FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    uiState.discoveredAliases.forEach { alias ->
                      AssistChip(
                        onClick = { onUpdateKeyAlias(alias) },
                        label = { Text(alias) },
                        modifier = Modifier.heightIn(min = 48.dp),
                      )
                    }
                  }
                }

                OutlinedTextField(
                  value = uiState.keyPassword,
                  onValueChange = onUpdateKeyPassword,
                  label = { Text("Key Password (optional if same as store)") },
                  visualTransformation = PasswordVisualTransformation(),
                  singleLine = true,
                  modifier = Modifier.fillMaxWidth().testTag("key_password_input"),
                )

                Button(
                  onClick = onVerifyKeystore,
                  modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("verify_keystore_button"),
                ) {
                  Icon(Icons.Filled.VerifiedUser, contentDescription = null, modifier = Modifier.size(18.dp))
                  Spacer(Modifier.width(8.dp))
                  Text("Inspect & Verify Keystore")
                }

                uiState.keystoreStatusMessage?.let { msg ->
                  Text(
                    text = msg,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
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
private fun ToggleRow(
  title: String,
  subtitle: String,
  checked: Boolean,
  onCheckedChange: (Boolean) -> Unit,
  testTag: String,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
      Text(title, style = MaterialTheme.typography.titleMedium)
      Text(
        subtitle,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
    Switch(
      checked = checked,
      onCheckedChange = onCheckedChange,
      modifier = Modifier.testTag(testTag),
    )
  }
}
