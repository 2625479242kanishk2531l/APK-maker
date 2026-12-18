package com.example.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.history.BuildHistoryEntity
import com.example.data.history.BuildHistoryRepository
import com.example.data.history.Zip2ApkDatabase
import com.example.engine.build.ApkSignerAndZipalign
import com.example.engine.build.BuildRequest
import com.example.engine.build.BuildTypeOption
import com.example.engine.build.DeviceDiagnostics
import com.example.engine.build.KeystoreConfig
import com.example.engine.build.LocalBuildEngine
import com.example.engine.build.ProjectInspection
import com.example.engine.build.SampleProjectGenerator
import com.example.engine.build.SampleProjectKind
import com.example.engine.build.ToolchainAssetManager
import com.example.service.ActiveBuildSnapshot
import com.example.service.BuildCoordinator
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class HistoryFilter(val label: String) {
  ALL("All"),
  SUCCESS("Success"),
  FAILED("Failed / Cancelled"),
}

data class BuilderUiState(
  val selectedZipFile: File? = null,
  val selectedZipName: String = "",
  val inspection: ProjectInspection? = null,
  val inspectionError: String? = null,
  val isInspecting: Boolean = false,
  val selectedVariant: String = "debug",
  val buildType: BuildTypeOption = BuildTypeOption.DEBUG,
  val r8ShrinkEnabled: Boolean = true,
  val customProguardRules: String = "",
  val kspEnabled: Boolean = true,
  val multiModuleEnabled: Boolean = true,
  val useCustomKeystore: Boolean = false,
  val customKeystoreFile: File? = null,
  val customKeystoreName: String = "",
  val keystorePassword: String = "",
  val keyAlias: String = "",
  val keyPassword: String = "",
  val discoveredAliases: List<String> = emptyList(),
  val keystoreStatusMessage: String? = null,
  val historyFilter: HistoryFilter = HistoryFilter.ALL,
  val diagnostics: DeviceDiagnostics? = null,
  val isVerifyingPacks: Boolean = false,
  val exportToastMessage: String? = null,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

  private val appContext = application.applicationContext
  private val assetManager = ToolchainAssetManager(appContext)
  private val engine = LocalBuildEngine(appContext, assetManager)
  private val signer = ApkSignerAndZipalign()
  private val historyRepo =
    BuildHistoryRepository(Zip2ApkDatabase.getInstance(appContext).buildHistoryDao())

  private val _uiState = MutableStateFlow(BuilderUiState())
  val uiState: StateFlow<BuilderUiState> = _uiState.asStateFlow()

  val buildSnapshot: StateFlow<ActiveBuildSnapshot> = BuildCoordinator.snapshot

  val historyList: StateFlow<List<BuildHistoryEntity>> =
    historyRepo.historyFlow.stateIn(
      scope = viewModelScope,
      started = SharingStarted.WhileSubscribed(5000),
      initialValue = emptyList(),
    )

  init {
    refreshDiagnostics()
  }

  fun loadSampleProject(kind: SampleProjectKind) {
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isInspecting = true, inspectionError = null) }
      val sampleDir = File(appContext.cacheDir, "samples").apply { mkdirs() }
      val destZip = File(sampleDir, "${kind.name.lowercase()}.zip")
      SampleProjectGenerator.createSampleZip(kind, destZip)
      inspectZipFileInternal(destZip, "${kind.title}.zip")
    }
  }

  fun loadProjectFromUri(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isInspecting = true, inspectionError = null) }
      runCatching {
          val displayName = resolveDisplayName(uri) ?: "uploaded_project.zip"
          val inputDir = File(appContext.cacheDir, "inputs").apply { mkdirs() }
          val targetFile = File(inputDir, "project_${System.currentTimeMillis()}.zip")
          appContext.contentResolver.openInputStream(uri)?.use { inp ->
            FileOutputStream(targetFile).use { out -> inp.copyTo(out) }
          } ?: throw IllegalStateException("Unable to read selected ZIP URI")
          inspectZipFileInternal(targetFile, displayName)
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(
              isInspecting = false,
              inspectionError = err.message ?: "Failed to read ZIP file",
            )
          }
        }
    }
  }

  private suspend fun inspectZipFileInternal(zipFile: File, displayName: String) {
    runCatching {
        val inspection = engine.inspectZip(zipFile, appContext.cacheDir)
        val defaultVariant =
          inspection.variants.firstOrNull { it.buildType == _uiState.value.buildType }?.name
            ?: inspection.variants.firstOrNull()?.name
            ?: "debug"
        _uiState.update {
          it.copy(
            selectedZipFile = zipFile,
            selectedZipName = displayName,
            inspection = inspection,
            inspectionError = null,
            isInspecting = false,
            selectedVariant = defaultVariant,
            customProguardRules = inspection.proguardRulesText,
          )
        }
      }
      .onFailure { err ->
        _uiState.update {
          it.copy(
            selectedZipFile = zipFile,
            selectedZipName = displayName,
            inspection = null,
            isInspecting = false,
            inspectionError = err.message ?: "Failed to inspect project",
          )
        }
      }
  }

  fun selectVariant(variantName: String) {
    val variant = _uiState.value.inspection?.variants?.firstOrNull { it.name == variantName }
    _uiState.update {
      it.copy(
        selectedVariant = variantName,
        buildType = variant?.buildType ?: it.buildType,
      )
    }
  }

  fun setBuildType(type: BuildTypeOption) {
    val matchingVariant =
      _uiState.value.inspection?.variants?.firstOrNull { it.buildType == type }?.name
        ?: type.id
    _uiState.update { it.copy(buildType = type, selectedVariant = matchingVariant) }
  }

  fun setR8ShrinkEnabled(enabled: Boolean) {
    _uiState.update { it.copy(r8ShrinkEnabled = enabled) }
  }

  fun setCustomProguardRules(rules: String) {
    _uiState.update { it.copy(customProguardRules = rules) }
  }

  fun setKspEnabled(enabled: Boolean) {
    _uiState.update { it.copy(kspEnabled = enabled) }
  }

  fun setMultiModuleEnabled(enabled: Boolean) {
    _uiState.update { it.copy(multiModuleEnabled = enabled) }
  }

  fun setUseCustomKeystore(useCustom: Boolean) {
    _uiState.update { it.copy(useCustomKeystore = useCustom, keystoreStatusMessage = null) }
  }

  fun loadKeystoreFromUri(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
          val displayName = resolveDisplayName(uri) ?: "upload.jks"
          val ksDir = File(appContext.filesDir, "keystores").apply { mkdirs() }
          val targetFile = File(ksDir, "user_keystore_${System.currentTimeMillis()}.jks")
          appContext.contentResolver.openInputStream(uri)?.use { inp ->
            FileOutputStream(targetFile).use { out -> inp.copyTo(out) }
          } ?: throw IllegalStateException("Unable to read keystore file")
          _uiState.update {
            it.copy(
              useCustomKeystore = true,
              customKeystoreFile = targetFile,
              customKeystoreName = displayName,
              discoveredAliases = emptyList(),
              keystoreStatusMessage = "Loaded $displayName. Enter password to inspect/verify.",
            )
          }
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(keystoreStatusMessage = "Keystore load failed: ${err.message}")
          }
        }
    }
  }

  fun updateKeystorePassword(pw: String) {
    _uiState.update { it.copy(keystorePassword = pw) }
  }

  fun updateKeyAlias(alias: String) {
    _uiState.update { it.copy(keyAlias = alias) }
  }

  fun updateKeyPassword(pw: String) {
    _uiState.update { it.copy(keyPassword = pw) }
  }

  fun verifyAndInspectKeystore() {
    val state = _uiState.value
    val ksFile = state.customKeystoreFile
    if (ksFile == null || !ksFile.exists()) {
      _uiState.update { it.copy(keystoreStatusMessage = "Pick a .jks / .keystore / .p12 file first.") }
      return
    }
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
          val aliases = signer.inspectKeystoreAliases(ksFile, state.keystorePassword)
          val chosenAlias = state.keyAlias.ifBlank { aliases.firstOrNull().orEmpty() }
          val mat =
            signer.loadCustomKeystore(
              file = ksFile,
              storePassword = state.keystorePassword,
              requestedAlias = chosenAlias,
              keyPassword = state.keyPassword,
            )
          val subj = mat.certificates.firstOrNull()?.subjectX500Principal?.name ?: "Verified"
          _uiState.update {
            it.copy(
              discoveredAliases = aliases,
              keyAlias = mat.alias,
              keystoreStatusMessage = "Verified alias '${mat.alias}' ($subj)",
            )
          }
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(keystoreStatusMessage = "Verification failed: ${err.message}")
          }
        }
    }
  }

  fun startApkBuild() {
    val state = _uiState.value
    val zip = state.selectedZipFile ?: return
    val ksConfig =
      if (state.useCustomKeystore && state.customKeystoreFile != null) {
        KeystoreConfig.CustomKeystore(
          keystoreFile = state.customKeystoreFile,
          storePassword = state.keystorePassword,
          keyAlias = state.keyAlias,
          keyPassword = state.keyPassword,
        )
      } else {
        KeystoreConfig.DebugKeystore
      }

    val outputDir = File(appContext.filesDir, "apk_outputs").apply { mkdirs() }
    val request =
      BuildRequest(
        projectName = state.inspection?.projectName ?: state.selectedZipName.removeSuffix(".zip"),
        sourceZipFile = zip,
        selectedVariant = state.selectedVariant,
        buildType = state.buildType,
        r8ShrinkEnabled = state.r8ShrinkEnabled,
        customProguardRules = state.customProguardRules,
        kspEnabled = state.kspEnabled,
        multiModuleEnabled = state.multiModuleEnabled,
        keystoreConfig = ksConfig,
        outputDirectory = outputDir,
      )
    BuildCoordinator.startBackgroundBuild(appContext, request)
  }

  fun cancelApkBuild() {
    BuildCoordinator.cancelBuild()
  }

  fun setHistoryFilter(filter: HistoryFilter) {
    _uiState.update { it.copy(historyFilter = filter) }
  }

  fun deleteHistoryEntry(id: Long) {
    viewModelScope.launch(Dispatchers.IO) { historyRepo.deleteById(id) }
  }

  fun clearAllHistory() {
    viewModelScope.launch(Dispatchers.IO) { historyRepo.clearAll() }
  }

  fun refreshDiagnostics() {
    viewModelScope.launch(Dispatchers.IO) {
      _uiState.update { it.copy(isVerifyingPacks = true) }
      val diag = assetManager.collectDeviceDiagnostics()
      _uiState.update { it.copy(diagnostics = diag, isVerifyingPacks = false) }
    }
  }

  fun exportFileToUri(sourceFile: File, targetUri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      runCatching {
          appContext.contentResolver.openOutputStream(targetUri)?.use { out ->
            sourceFile.inputStream().use { inp -> inp.copyTo(out) }
          } ?: throw IllegalStateException("Cannot open destination URI")
          _uiState.update { it.copy(exportToastMessage = "Saved ${sourceFile.name}") }
        }
        .onFailure { err ->
          _uiState.update {
            it.copy(exportToastMessage = "Export failed: ${err.message}")
          }
        }
    }
  }

  fun clearExportToast() {
    _uiState.update { it.copy(exportToastMessage = null) }
  }

  private fun resolveDisplayName(uri: Uri): String? {
    return runCatching {
        appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
          val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
          if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
      }
      .getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
  }
}
