package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.engine.build.BuildPipelineSnapshot
import com.example.engine.build.LocalBuildEngine
import com.example.engine.build.ResultBundlePackager
import com.example.engine.install.ApkInstallerManager
import com.example.engine.zip.SecureZipProcessor
import com.example.model.BuildArtifact
import com.example.model.BuildOptions
import com.example.model.BuildResult
import com.example.model.BuildStatusState
import com.example.model.ComponentStatus
import com.example.model.InstallStatus
import com.example.model.SelectedZipInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream

data class Zip2ApkUiState(
    val selectedZip: SelectedZipInfo? = null,
    val buildOptions: BuildOptions = BuildOptions(),
    val pipeline: BuildPipelineSnapshot = BuildPipelineSnapshot(),
    val installStatus: InstallStatus = InstallStatus.Idle,
    val isBuilding: Boolean = false,
    val isImportingToolchain: Boolean = false,
    val pendingNavigateToResult: Boolean = false,
    val snackbarMessage: String? = null
)

class Zip2ApkViewModel(application: Application) : AndroidViewModel(application) {

    private val zipProcessor = SecureZipProcessor()
    private val buildEngine = LocalBuildEngine(application.applicationContext, zipProcessor)
    private val apkInstaller = ApkInstallerManager(application.applicationContext)

    private val _selectedZip = MutableStateFlow<SelectedZipInfo?>(null)
    private val _buildOptions = MutableStateFlow(BuildOptions())
    private val _isBuilding = MutableStateFlow(false)
    private val _isImportingToolchain = MutableStateFlow(false)
    private val _pendingNavigateToResult = MutableStateFlow(false)
    private val _snackbarMessage = MutableStateFlow<String?>(null)

    private data class Flags(
        val selectedZip: SelectedZipInfo?,
        val buildOptions: BuildOptions,
        val isBuilding: Boolean,
        val isImportingToolchain: Boolean,
        val pendingNavigateToResult: Boolean,
        val snackbarMessage: String?
    )

    private val flagsFlow = combine(
        _selectedZip,
        _buildOptions,
        _isBuilding,
        _isImportingToolchain,
        _pendingNavigateToResult,
        _snackbarMessage
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        Flags(
            selectedZip = values[0] as SelectedZipInfo?,
            buildOptions = values[1] as BuildOptions,
            isBuilding = values[2] as Boolean,
            isImportingToolchain = values[3] as Boolean,
            pendingNavigateToResult = values[4] as Boolean,
            snackbarMessage = values[5] as String?
        )
    }

    val uiState: StateFlow<Zip2ApkUiState> = combine(
        flagsFlow,
        buildEngine.snapshot,
        apkInstaller.installStatus
    ) { flags, pipeline, install ->
        Zip2ApkUiState(
            selectedZip = flags.selectedZip,
            buildOptions = flags.buildOptions,
            pipeline = pipeline,
            installStatus = install,
            isBuilding = flags.isBuilding,
            isImportingToolchain = flags.isImportingToolchain,
            pendingNavigateToResult = flags.pendingNavigateToResult,
            snackbarMessage = flags.snackbarMessage
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = Zip2ApkUiState()
    )

    init {
        refreshDiagnostics()
    }

    fun onZipSelected(uri: Uri) {
        if (_isBuilding.value) return
        val context = getApplication<Application>()
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                zipProcessor.queryUriMetadata(context.contentResolver, uri)
            }.onSuccess { info ->
                _selectedZip.value = info
                apkInstaller.resetStatus()
                buildEngine.resetPipeline(reInspectToolchain = false)
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Unable to read selected ZIP metadata."
            }
        }
    }

    fun updateBuildOptions(transform: (BuildOptions) -> BuildOptions) {
        if (_isBuilding.value) return
        _buildOptions.value = transform(_buildOptions.value)
    }

    fun clearSelectedZip() {
        if (_isBuilding.value) return
        _selectedZip.value = null
        apkInstaller.resetStatus()
        viewModelScope.launch {
            buildEngine.resetPipeline(reInspectToolchain = false)
        }
    }

    fun startApkBuild() {
        val target = _selectedZip.value ?: return
        if (_isBuilding.value) return
        apkInstaller.resetStatus()
        viewModelScope.launch {
            _isBuilding.value = true
            try {
                buildEngine.runBuild(target, _buildOptions.value)
                if (buildEngine.snapshot.value.statusState is BuildStatusState.Succeeded) {
                    _pendingNavigateToResult.value = true
                }
            } finally {
                _isBuilding.value = false
            }
        }
    }

    fun consumeResultNavigation() {
        _pendingNavigateToResult.value = false
    }

    fun refreshDiagnostics() {
        viewModelScope.launch {
            buildEngine.refreshDiagnostics()
        }
    }

    fun importToolchainPack(uri: Uri) {
        if (_isImportingToolchain.value || _isBuilding.value) return
        viewModelScope.launch {
            _isImportingToolchain.value = true
            val result = buildEngine.importToolchainPack(uri)
            _isImportingToolchain.value = false
            result.onSuccess { assessment ->
                val readyCount = assessment.components.count { it.status == ComponentStatus.READY }
                _snackbarMessage.value =
                    "Toolchain pack imported ($readyCount/${assessment.components.size} components ready)."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to import toolchain pack."
            }
        }
    }

    fun installApk(artifact: BuildArtifact, onLaunchPrompt: (Intent) -> Unit) {
        apkInstaller.installApk(artifact, onLaunchPrompt)
    }

    fun createUnknownAppSourcesIntent(): Intent {
        return apkInstaller.createUnknownAppSourcesSettingsIntent()
    }

    fun launchInstalledApp(packageName: String): Boolean {
        val launched = apkInstaller.launchInstalledApp(packageName)
        if (!launched) {
            _snackbarMessage.value = "Installed $packageName has no launchable main activity."
        }
        return launched
    }

    fun exportArtifactToUri(artifact: BuildArtifact, destUri: Uri) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val sourceFile = File(artifact.filePath)
                require(sourceFile.isFile) { "Artifact file no longer exists on disk." }
                context.contentResolver.openOutputStream(destUri)?.use { output ->
                    FileInputStream(sourceFile).use { input ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                } ?: error("Unable to open destination output stream.")
            }.onSuccess {
                _snackbarMessage.value = "Saved ${artifact.fileName} successfully."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to save ${artifact.fileName}."
            }
        }
    }

    fun exportOutputsZipToUri(buildResult: BuildResult, destUri: Uri) {
        val context = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val tempZip = File(context.cacheDir, "exports/bundle_${buildResult.jobId}.zip")
            runCatching {
                ResultBundlePackager().createOutputsFolderZip(buildResult, tempZip)
                context.contentResolver.openOutputStream(destUri)?.use { output ->
                    FileInputStream(tempZip).use { input ->
                        input.copyTo(output, bufferSize = 16 * 1024)
                    }
                } ?: error("Unable to open destination ZIP stream.")
            }.onSuccess {
                _snackbarMessage.value = "Saved APK outputs folder (.zip) successfully."
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Failed to create outputs ZIP."
            }
        }
    }

    fun buildShareOutputsZipIntent(buildResult: BuildResult): Intent? {
        val context = getApplication<Application>()
        val exportFile = File(context.cacheDir, "exports/${buildResult.jobId}_outputs.zip")
        return runCatching {
            ResultBundlePackager().createOutputsFolderZip(buildResult, exportFile)
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                exportFile
            )
            Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "${buildResult.sourceZipName.removeSuffix(".zip")}_outputs.zip")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.onFailure { err ->
            _snackbarMessage.value = err.message ?: "Unable to prepare outputs ZIP for sharing."
        }.getOrNull()
    }

    fun buildShareIntent(artifact: BuildArtifact): Intent? {
        val context = getApplication<Application>()
        val file = File(artifact.filePath)
        if (!file.isFile) {
            _snackbarMessage.value = "Artifact file not found for sharing."
            return null
        }
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            file
        )
        val mime = if (artifact.variant == com.example.model.ArtifactVariant.RELEASE_AAB) {
            "application/octet-stream"
        } else {
            "application/vnd.android.package-archive"
        }
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, artifact.fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    fun resetForNewBuild() {
        if (_isBuilding.value) return
        _selectedZip.value = null
        apkInstaller.resetStatus()
        viewModelScope.launch {
            buildEngine.resetPipeline(reInspectToolchain = false)
        }
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun currentBuildResult(): BuildResult? {
        return (uiState.value.pipeline.statusState as? BuildStatusState.Succeeded)?.result
    }

    override fun onCleared() {
        super.onCleared()
        apkInstaller.dispose()
    }
}
