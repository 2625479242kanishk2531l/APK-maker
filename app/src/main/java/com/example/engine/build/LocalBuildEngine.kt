package com.example.engine.build

import android.content.Context
import android.net.Uri
import android.os.Build
import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.gradle.GradleBuildRunner
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.toolchain.LocalToolchainManager
import com.example.engine.toolchain.ToolchainPackManifestParser
import com.example.engine.zip.SecureZipProcessor
import com.example.model.ArtifactVariant
import com.example.model.BuildArtifact
import com.example.model.BuildOptions
import com.example.model.BuildResult
import com.example.model.BuildStage
import com.example.model.BuildStatusState
import com.example.model.DetectedProjectInfo
import com.example.model.SelectedZipInfo
import com.example.model.StageProgress
import com.example.model.StageStatus
import com.example.model.ToolchainAssessment
import com.example.model.defaultStageList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipInputStream

data class BuildPipelineSnapshot(
    val stages: List<StageProgress> = defaultStageList(),
    val statusState: BuildStatusState = BuildStatusState.Idle,
    val detectedProject: DetectedProjectInfo? = null,
    val toolchainAssessment: ToolchainAssessment? = null,
    val logs: List<String> = emptyList()
)

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024.0) return String.format(Locale.US, "%.2f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}

class LocalBuildEngine(
    private val context: Context,
    private val zipProcessor: SecureZipProcessor = SecureZipProcessor(),
    private val projectAnalyzer: AndroidProjectAnalyzer = AndroidProjectAnalyzer(),
    private val toolchainManager: LocalToolchainManager = LocalToolchainManager(context),
    private val dependencyResolver: OfflineDependencyResolver = OfflineDependencyResolver(),
    private val gradleBuildRunner: GradleBuildRunner = GradleBuildRunner(dependencyResolver),
    private val artifactVerifier: ArtifactVerifier = ArtifactVerifier(),
    private val signingKeyManager: LocalSigningKeyManager = LocalSigningKeyManager(),
    private val apkSigner: LocalApkSigner = LocalApkSigner(),
    private val inProcessCompiler: InProcessAndroidCompiler = InProcessAndroidCompiler()
) {
    private val _snapshot = MutableStateFlow(BuildPipelineSnapshot())
    val snapshot: StateFlow<BuildPipelineSnapshot> = _snapshot.asStateFlow()

    suspend fun refreshDiagnostics(): ToolchainAssessment = withContext(Dispatchers.IO) {
        val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
        _snapshot.update { it.copy(toolchainAssessment = assessment) }
        assessment
    }

    suspend fun resetPipeline(reInspectToolchain: Boolean = false) {
        _snapshot.update { current ->
            current.copy(
                stages = defaultStageList(),
                statusState = BuildStatusState.Idle,
                detectedProject = null,
                logs = emptyList()
            )
        }
        if (reInspectToolchain) {
            refreshDiagnostics()
        }
    }

    suspend fun importToolchainPack(uri: Uri): Result<ToolchainAssessment> = withContext(Dispatchers.IO) {
        val stagingDir = File(context.cacheDir, "toolchain_import_${UUID.randomUUID()}")
        val parser = ToolchainPackManifestParser()
        val result = runCatching {
            val stream = context.contentResolver.openInputStream(uri)
                ?: error("Unable to open selected toolchain pack stream.")

            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            val canonicalRoot = stagingDir.canonicalPath + File.separator
            val buffer = ByteArray(32 * 1024)
            var extractedEntries = 0

            stream.use { rawStream ->
                ZipInputStream(BufferedInputStream(rawStream, 32 * 1024)).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val entryName = entry.name
                        if (entryName.contains('\u0000')) {
                            error("Unsafe ZIP entry in toolchain pack: $entryName")
                        }
                        val outFile = File(stagingDir, entryName)
                        val outCanonical = outFile.canonicalPath
                        if (outCanonical != stagingDir.canonicalPath && !outCanonical.startsWith(canonicalRoot)) {
                            error("Blocked ZIP Slip entry in toolchain pack: $entryName")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else {
                            outFile.parentFile?.mkdirs()
                            outFile.outputStream().use { fout ->
                                while (true) {
                                    val read = zis.read(buffer)
                                    if (read <= 0) break
                                    fout.write(buffer, 0, read)
                                }
                            }
                            extractedEntries++
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }

            require(extractedEntries > 0) { "Toolchain pack ZIP archive is empty." }

            val device = toolchainManager.probeDeviceCapabilities()
            parser.validatePackDirectory(
                packRoot = stagingDir,
                deviceAbis = device.supportedAbis,
                deviceApiLevel = device.androidApiLevel
            )

            val targetDir = toolchainManager.toolchainRootDir
            val backupDir = File(context.filesDir, "toolchain_backup_${UUID.randomUUID()}")
            var movedExisting = false
            try {
                if (targetDir.exists()) {
                    if (targetDir.renameTo(backupDir)) {
                        movedExisting = true
                    } else {
                        targetDir.deleteRecursively()
                    }
                }
                targetDir.parentFile?.mkdirs()
                if (!stagingDir.renameTo(targetDir)) {
                    stagingDir.copyRecursively(targetDir, overwrite = true)
                    stagingDir.deleteRecursively()
                }
                if (movedExisting) {
                    backupDir.deleteRecursively()
                }
            } catch (ex: Exception) {
                targetDir.deleteRecursively()
                if (movedExisting && backupDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                throw ex
            }

            val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
            _snapshot.update { it.copy(toolchainAssessment = assessment) }
            assessment
        }

        if (result.isFailure) {
            stagingDir.deleteRecursively()
        }
        result
    }

    suspend fun runBuild(
        selectedZip: SelectedZipInfo,
        options: BuildOptions = BuildOptions()
    ) = withContext(Dispatchers.IO) {
        val buildStartMs = System.currentTimeMillis()
        val jobId = UUID.randomUUID().toString().replace("-", "").take(8)
        val workspaceDir = File(context.cacheDir, "build_jobs/$jobId")
        val archiveFile = File(workspaceDir, "input.zip")
        val extractDir = File(workspaceDir, "source")

        cleanupPreviousTempWorkspaces(currentJobId = jobId)
        workspaceDir.mkdirs()

        _snapshot.update {
            it.copy(
                stages = defaultStageList(),
                statusState = BuildStatusState.Running(
                    currentStage = BuildStage.ZIP_VALIDATION,
                    statusHeadline = "Validating selected ZIP archive…"
                ),
                detectedProject = null,
                logs = emptyList()
            )
        }

        var currentStage = BuildStage.ZIP_VALIDATION

        try {
            // Stage 1: ZIP validation
            updateStage(
                stage = BuildStage.ZIP_VALIDATION,
                status = StageStatus.ACTIVE,
                detail = "Checking PK header, ZIP entries, and SHA-256…",
                progress = 0.1f
            )
            appendLog("[Stage 1/11] Validating archive: ${selectedZip.displayName}")

            val uri = Uri.parse(selectedZip.uriString)
            val validation = zipProcessor.copyAndValidateFromUri(
                contentResolver = context.contentResolver,
                uri = uri,
                destArchiveFile = archiveFile,
                expectedTotalBytes = selectedZip.sizeBytes.takeIf { it > 0L }
            ) { bytesRead, totalBytes ->
                val frac = if (totalBytes != null && totalBytes > 0L) {
                    (bytesRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                } else null
                updateStage(
                    stage = BuildStage.ZIP_VALIDATION,
                    status = StageStatus.ACTIVE,
                    detail = "Validated ${formatBytes(bytesRead)}",
                    processedCount = bytesRead,
                    totalCount = totalBytes,
                    progress = frac
                )
            }

            appendLog(
                "Archive valid: ${validation.entryCount} entries, ${formatBytes(validation.sizeBytes)}, SHA-256=${validation.sha256.take(16)}…"
            )
            updateStage(
                stage = BuildStage.ZIP_VALIDATION,
                status = StageStatus.DONE,
                detail = "${validation.entryCount} ZIP entries verified (${formatBytes(validation.sizeBytes)})",
                processedCount = validation.sizeBytes,
                totalCount = validation.sizeBytes,
                progress = 1f
            )

            // Stage 2: Extraction
            currentStage = BuildStage.EXTRACTION
            setRunningHeadline(currentStage, "Extracting source files safely…")
            updateStage(
                stage = BuildStage.EXTRACTION,
                status = StageStatus.ACTIVE,
                detail = "Unpacking with path-traversal protection…",
                progress = 0f
            )
            appendLog("[Stage 2/11] Extracting archive into isolated workspace…")

            val extraction = zipProcessor.extractSafely(
                archiveFile = archiveFile,
                destinationDir = extractDir,
                totalEntriesHint = validation.entryCount
            ) { entriesDone, bytesWritten, _ ->
                if (entriesDone % 25 == 0 || entriesDone == validation.entryCount) {
                    val frac = if (validation.entryCount > 0) {
                        (entriesDone.toFloat() / validation.entryCount.toFloat()).coerceIn(0f, 1f)
                    } else null
                    updateStage(
                        stage = BuildStage.EXTRACTION,
                        status = StageStatus.ACTIVE,
                        detail = "Extracted $entriesDone/${validation.entryCount} entries (${formatBytes(bytesWritten)})",
                        processedCount = entriesDone.toLong(),
                        totalCount = validation.entryCount.toLong(),
                        progress = frac
                    )
                }
            }

            appendLog("Extracted ${extraction.fileCount} files (${formatBytes(extraction.totalBytesWritten)}).")
            updateStage(
                stage = BuildStage.EXTRACTION,
                status = StageStatus.DONE,
                detail = "${extraction.fileCount} files extracted (${formatBytes(extraction.totalBytesWritten)})",
                processedCount = extraction.fileCount.toLong(),
                totalCount = extraction.fileCount.toLong(),
                progress = 1f
            )

            // Stage 3: Project analysis
            currentStage = BuildStage.PROJECT_ANALYSIS
            setRunningHeadline(currentStage, "Inspecting Gradle project structure…")
            updateStage(
                stage = BuildStage.PROJECT_ANALYSIS,
                status = StageStatus.ACTIVE,
                detail = "Parsing settings, build.gradle(.kts), manifests, and modules…"
            )
            appendLog("[Stage 3/11] Analyzing Android project metadata…")

            val projectInfo = projectAnalyzer.analyze(extraction.extractedRoot)
            _snapshot.update { it.copy(detectedProject = projectInfo) }

            appendLog("Detected project type: ${projectInfo.projectType.title}")
            appendLog(
                "App module=${projectInfo.appModuleName ?: "none"}, appId=${projectInfo.applicationId ?: "unknown"}, " +
                    "Kotlin=${projectInfo.kotlinFileCount}, Java=${projectInfo.javaFileCount}, XML=${projectInfo.xmlResourceCount}, " +
                    "Compose=${projectInfo.usesCompose}"
            )
            projectInfo.warnings.forEach { warn -> appendLog("Analysis note: $warn") }

            if (!projectInfo.projectType.isSupportedNativeAndroid) {
                val msg = projectInfo.warnings.firstOrNull()
                    ?: "Uploaded ZIP is not a native Android Gradle project."
                failPipeline(
                    stage = BuildStage.PROJECT_ANALYSIS,
                    headline = "Unsupported Project Archive",
                    errorMessage = msg
                )
                return@withContext
            }

            updateStage(
                stage = BuildStage.PROJECT_ANALYSIS,
                status = StageStatus.DONE,
                detail = "${projectInfo.projectType.title} (${projectInfo.kotlinFileCount} .kt, ${projectInfo.javaFileCount} .java)"
            )

            // Stage 4: Toolchain preparation
            currentStage = BuildStage.TOOLCHAIN_PREPARATION
            setRunningHeadline(currentStage, "Verifying offline Android SDK, compilers, and JKS…")
            updateStage(
                stage = BuildStage.TOOLCHAIN_PREPARATION,
                status = StageStatus.ACTIVE,
                detail = "Checking Bionic AAPT2, K2JVMCompiler, ECJ, D8, apksig, android.jar, m2repository…"
            )
            appendLog("[Stage 4/11] Verifying on-device compiler toolchain & signing environment…")

            val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
            _snapshot.update { it.copy(toolchainAssessment = assessment) }

            val isRobolectric = Build.FINGERPRINT.contains("robolectric", ignoreCase = true)
            val envLabel = if (isRobolectric) "HostRobolectricJVM" else "AndroidDevice"
            val maxHeapMb = (Runtime.getRuntime().maxMemory() / (1024L * 1024L)).toInt()
            appendLog(
                "Runtime[$envLabel]: API=${assessment.device.androidApiLevel}, ABIs=${assessment.device.supportedAbis.joinToString()}, " +
                    "HeapMax=${maxHeapMb}MB, RAM=${assessment.device.availableRamMb}/${assessment.device.totalRamMb}MB, " +
                    "FreeStorage=${assessment.device.freeStorageMb}MB"
            )
            assessment.components.forEach { comp ->
                appendLog("Toolchain[${comp.id}] -> ${comp.status.name}: ${comp.detail}")
            }

            if (!assessment.isReadyForNativeCompilation) {
                val title = assessment.blockerTitle ?: "On-Device Compiler Toolchain Incomplete"
                val reason = assessment.blockerReason ?: "Required Android build tools are not ready."
                appendLog("Build blocked at Toolchain preparation: $title")
                updateStage(
                    stage = BuildStage.TOOLCHAIN_PREPARATION,
                    status = StageStatus.BLOCKED,
                    detail = title
                )
                _snapshot.update {
                    it.copy(
                        statusState = BuildStatusState.Blocked(
                            stage = BuildStage.TOOLCHAIN_PREPARATION,
                            headline = title,
                            explanation = reason,
                            detectedProject = projectInfo,
                            toolchainAssessment = assessment
                        )
                    )
                }
                return@withContext
            }

            val toolchainPaths = toolchainManager.resolveRunnablePaths()
            val canRunInProcess = toolchainPaths.androidJar != null && toolchainPaths.aapt2Executable != null
            val canRunExternalGradle = toolchainPaths.javaExecutable != null &&
                toolchainPaths.gradleHomeDir != null &&
                toolchainPaths.m2RepositoryDir != null &&
                toolchainPaths.androidSdkRootDir != null

            if (!canRunInProcess && !canRunExternalGradle) {
                val reason = "Toolchain reported ready, but runnable compiler/SDK paths could not be resolved."
                updateStage(stage = BuildStage.TOOLCHAIN_PREPARATION, status = StageStatus.BLOCKED, detail = reason)
                _snapshot.update {
                    it.copy(
                        statusState = BuildStatusState.Blocked(
                            stage = BuildStage.TOOLCHAIN_PREPARATION,
                            headline = "Toolchain Paths Unresolved",
                            explanation = reason,
                            detectedProject = projectInfo,
                            toolchainAssessment = assessment
                        )
                    )
                }
                return@withContext
            }

            val modeLabel = if (canRunExternalGradle) "External Gradle + OpenJDK" else "In-Process Offline Engine (AAPT2+kotlinc+ECJ+D8)"
            updateStage(
                stage = BuildStage.TOOLCHAIN_PREPARATION,
                status = StageStatus.DONE,
                detail = "Toolchain ready ($modeLabel)"
            )

            // Stage 5: Dependency resolution
            currentStage = BuildStage.DEPENDENCY_RESOLUTION
            setRunningHeadline(currentStage, "Resolving offline Maven & AAR dependencies…")
            updateStage(
                stage = BuildStage.DEPENDENCY_RESOLUTION,
                status = StageStatus.ACTIVE,
                detail = "Inspecting local m2repository and project libs/…"
            )
            appendLog("[Stage 5/11] Resolving offline dependencies from local m2repository…")

            val effectiveOptions = if (!options.buildDebugApk && !options.buildReleaseApk) {
                options.copy(buildReleaseApk = true)
            } else {
                options
            }

            val unsignedDebugApk: File?
            val unsignedReleaseApk: File?

            if (canRunExternalGradle) {
                val depCheck = dependencyResolver.verifyOfflineDependencies(
                    projectInfo = projectInfo,
                    m2RepositoryDir = toolchainPaths.m2RepositoryDir
                )
                appendLog(depCheck.summary)
                if (!depCheck.isResolved) {
                    failPipeline(
                        stage = BuildStage.DEPENDENCY_RESOLUTION,
                        headline = "Missing Offline Dependencies",
                        errorMessage = depCheck.summary
                    )
                    return@withContext
                }
                updateStage(
                    stage = BuildStage.DEPENDENCY_RESOLUTION,
                    status = StageStatus.DONE,
                    detail = depCheck.summary
                )

                val tasks = buildList {
                    if (effectiveOptions.buildDebugApk) add(":${projectInfo.appModuleName ?: "app"}:assembleDebug")
                    if (effectiveOptions.buildReleaseApk) add(":${projectInfo.appModuleName ?: "app"}:assembleRelease")
                }
                val gradleUserHome = File(context.filesDir, "gradle_home")
                val gradleRes = gradleBuildRunner.executeOfflineBuild(
                    projectInfo = projectInfo,
                    toolchainPaths = toolchainPaths,
                    workDir = workspaceDir,
                    gradleUserHome = gradleUserHome,
                    tasks = tasks,
                    maxHeapMb = (maxHeapMb / 2).coerceIn(384, 1536),
                    onStageHint = { stage, msg ->
                        currentStage = stage
                        setRunningHeadline(stage, msg)
                        updateStage(stage = stage, status = StageStatus.ACTIVE, detail = msg)
                    },
                    onLogLine = { line -> appendLog(line) }
                )
                if (!gradleRes.success) {
                    failPipeline(
                        stage = currentStage,
                        headline = "Gradle Build Failed",
                        errorMessage = gradleRes.errorSummary ?: "Offline Gradle execution failed."
                    )
                    return@withContext
                }
                unsignedDebugApk = gradleRes.debugApkFile
                unsignedReleaseApk = gradleRes.releaseApkFile
            } else {
                val depBundle = dependencyResolver.resolveForInProcessBuild(
                    projectInfo = projectInfo,
                    m2RepositoryDir = toolchainPaths.m2RepositoryDir,
                    projectRootDir = File(projectInfo.projectRootPath),
                    aarExtractDir = File(workspaceDir, "aar_cache")
                )
                appendLog(depBundle.summary)
                if (!depBundle.isResolved) {
                    failPipeline(
                        stage = BuildStage.DEPENDENCY_RESOLUTION,
                        headline = "Offline Dependency Resolution Failed",
                        errorMessage = depBundle.summary
                    )
                    return@withContext
                }
                updateStage(
                    stage = BuildStage.DEPENDENCY_RESOLUTION,
                    status = StageStatus.DONE,
                    detail = depBundle.summary
                )

                // Stages 6-9: In-Process Offline Compilation (AAPT2 -> K2JVMCompiler -> ECJ -> D8 -> APK packaging)
                val compileRes = inProcessCompiler.compileProject(
                    projectInfo = projectInfo,
                    dependencyBundle = depBundle,
                    androidJar = toolchainPaths.androidJar!!,
                    aapt2Executable = toolchainPaths.aapt2Executable!!,
                    zipalignExecutable = toolchainPaths.zipalignExecutable,
                    workDir = workspaceDir,
                    options = effectiveOptions,
                    onStageStart = { stage, msg ->
                        currentStage = stage
                        setRunningHeadline(stage, msg)
                        updateStage(stage = stage, status = StageStatus.ACTIVE, detail = msg)
                        appendLog("[Stage ${stage.order}/11] $msg")
                    },
                    onStageDone = { stage, msg ->
                        updateStage(stage = stage, status = StageStatus.DONE, detail = msg, progress = 1f)
                    },
                    onLogLine = { line -> appendLog(line) },
                    m2RepositoryDir = toolchainPaths.m2RepositoryDir
                )

                if (!compileRes.success) {
                    val failedStage = compileRes.failedStage ?: currentStage
                    failPipeline(
                        stage = failedStage,
                        headline = "${failedStage.label} Failed",
                        errorMessage = compileRes.errorMessage ?: "Compilation failed."
                    )
                    return@withContext
                }
                unsignedDebugApk = compileRes.unsignedDebugApk
                unsignedReleaseApk = compileRes.unsignedReleaseApk
            }

            markPreviousBuildStagesDone(
                BuildStage.RESOURCE_COMPILATION,
                BuildStage.KOTLIN_JAVA_COMPILATION,
                BuildStage.DEX_GENERATION,
                BuildStage.APK_PACKAGING
            )

            // Stage 10: APK Signing
            currentStage = BuildStage.APK_SIGNING
            setRunningHeadline(currentStage, "Signing APKs with local .jks keystore (v1+v2+v3)…")
            updateStage(
                stage = BuildStage.APK_SIGNING,
                status = StageStatus.ACTIVE,
                detail = "Applying AOSP apksig RSA-2048 signature…"
            )
            appendLog("[Stage 10/11] Signing generated APK(s) with local .jks upload keystore…")

            val signingIdentity = signingKeyManager.ensureLocalUploadJks(
                keystoreFile = toolchainManager.keystoreFile,
                forceRegenerate = !effectiveOptions.reuseSavedSigningKey
            )
            appendLog(
                "Using JKS keystore ${signingIdentity.keystoreFile.name} (alias=${signingIdentity.alias}, " +
                    "SHA-256=${signingIdentity.sha256Fingerprint.take(23)}…)"
            )

            val rawAppBase = projectInfo.applicationId
                ?.substringAfterLast('.')
                ?.takeIf { it.isNotBlank() }
                ?: projectInfo.namespace
                    ?.substringAfterLast('.')
                    ?.takeIf { it.isNotBlank() }
                ?: selectedZip.displayName.removeSuffix(".zip").ifBlank { "app" }
            val safeFolderBase = rawAppBase.lowercase().replace(Regex("[^a-z0-9._-]"), "_")
            val outputFolder = File(context.filesDir, "APK_Outputs/${safeFolderBase}_APK_Outputs").apply {
                deleteRecursively()
                mkdirs()
            }

            val minSdk = (projectInfo.minSdk ?: 24).coerceAtLeast(21)
            val signedDebugFile = unsignedDebugApk?.let { raw ->
                val target = File(outputFolder, "${safeFolderBase}-debug-signed.apk")
                val res = apkSigner.signAndVerifyApk(
                    inputApk = raw,
                    outputSignedApk = target,
                    identity = signingIdentity,
                    minSdkVersion = minSdk
                )
                if (!res.verified) {
                    failPipeline(
                        stage = BuildStage.APK_SIGNING,
                        headline = "Debug APK Signing Failed",
                        errorMessage = res.errors.joinToString("; ").ifBlank { res.schemeSummary }
                    )
                    return@withContext
                }
                appendLog("Signed & verified Debug APK: ${target.name} (${res.schemeSummary})")
                target
            }

            val signedReleaseFile = unsignedReleaseApk?.let { raw ->
                val target = File(outputFolder, "${safeFolderBase}-release-signed.apk")
                val res = apkSigner.signAndVerifyApk(
                    inputApk = raw,
                    outputSignedApk = target,
                    identity = signingIdentity,
                    minSdkVersion = minSdk
                )
                if (!res.verified) {
                    failPipeline(
                        stage = BuildStage.APK_SIGNING,
                        headline = "Release APK Signing Failed",
                        errorMessage = res.errors.joinToString("; ").ifBlank { res.schemeSummary }
                    )
                    return@withContext
                }
                appendLog("Signed & verified Release APK: ${target.name} (${res.schemeSummary})")
                target
            }

            if (signedDebugFile == null && signedReleaseFile == null) {
                failPipeline(
                    stage = BuildStage.APK_SIGNING,
                    headline = "No APK Produced",
                    errorMessage = "Build completed without producing any Debug or Release APK."
                )
                return@withContext
            }

            updateStage(
                stage = BuildStage.APK_SIGNING,
                status = StageStatus.DONE,
                detail = "Signed ${listOfNotNull(signedDebugFile, signedReleaseFile).size} APK(s) with v1+v2+v3"
            )

            // Stage 11: Signature verification & final output folder packaging
            currentStage = BuildStage.SIGNATURE_VERIFICATION
            setRunningHeadline(currentStage, "Verifying APK structure and cryptographic signatures…")
            updateStage(
                stage = BuildStage.SIGNATURE_VERIFICATION,
                status = StageStatus.ACTIVE,
                detail = "Running ApkVerifier + AXML/ARSC/DEX structural checks…"
            )
            appendLog("[Stage 11/11] Verifying final signed APK structure & signatures…")

            val verifiedDebugArtifact = signedDebugFile?.let { file ->
                val structCheck = artifactVerifier.verifyApk(file)
                val sigCheck = apkSigner.verifySignedApk(file)
                if (!structCheck.isValid || !sigCheck.verified) {
                    failPipeline(
                        stage = BuildStage.SIGNATURE_VERIFICATION,
                        headline = "Debug APK Verification Failed",
                        errorMessage = "${structCheck.reason} / ${sigCheck.errors.joinToString()}"
                    )
                    return@withContext
                }
                BuildArtifact(
                    fileName = file.name,
                    filePath = file.absolutePath,
                    sizeBytes = file.length(),
                    sha256 = toolchainManager.computeFileSha256(file),
                    variant = ArtifactVariant.DEBUG_APK,
                    isSigned = true,
                    signatureVerified = true,
                    signatureScheme = sigCheck.schemeSummary,
                    signerSha256 = sigCheck.signerSha256
                )
            }

            val verifiedReleaseArtifact = signedReleaseFile?.let { file ->
                val structCheck = artifactVerifier.verifyApk(file)
                val sigCheck = apkSigner.verifySignedApk(file)
                if (!structCheck.isValid || !sigCheck.verified) {
                    failPipeline(
                        stage = BuildStage.SIGNATURE_VERIFICATION,
                        headline = "Release APK Verification Failed",
                        errorMessage = "${structCheck.reason} / ${sigCheck.errors.joinToString()}"
                    )
                    return@withContext
                }
                BuildArtifact(
                    fileName = file.name,
                    filePath = file.absolutePath,
                    sizeBytes = file.length(),
                    sha256 = toolchainManager.computeFileSha256(file),
                    variant = ArtifactVariant.RELEASE_APK,
                    isSigned = true,
                    signatureVerified = true,
                    signatureScheme = sigCheck.schemeSummary,
                    signerSha256 = sigCheck.signerSha256
                )
            }

            appendLog("Saved signed APKs inside folder: ${outputFolder.absolutePath}")
            val durationMs = (System.currentTimeMillis() - buildStartMs).coerceAtLeast(1L)

            val buildResult = BuildResult(
                jobId = jobId,
                sourceZipName = selectedZip.displayName,
                projectInfo = projectInfo,
                debugApk = verifiedDebugArtifact,
                releaseApk = verifiedReleaseArtifact,
                buildDurationMs = durationMs,
                logLines = _snapshot.value.logs,
                outputFolderPath = outputFolder.absolutePath
            )

            File(outputFolder, "BUILD_INFO.txt").writeText(
                ResultBundlePackager.buildBuildInfoText(buildResult),
                Charsets.UTF_8
            )

            updateStage(
                stage = BuildStage.SIGNATURE_VERIFICATION,
                status = StageStatus.DONE,
                detail = "All signed APKs verified cleanly in ${durationMs}ms",
                progress = 1f
            )

            _snapshot.update { current ->
                current.copy(
                    statusState = BuildStatusState.Succeeded(
                        result = buildResult.copy(logLines = current.logs)
                    )
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (ex: Exception) {
            failPipeline(
                stage = currentStage,
                headline = "${currentStage.label} Failed",
                errorMessage = ex.message ?: ex::class.java.simpleName
            )
        }
    }

    private fun failPipeline(
        stage: BuildStage,
        headline: String,
        errorMessage: String
    ) {
        appendLog("ERROR [$stage]: $errorMessage")
        updateStage(
            stage = stage,
            status = StageStatus.FAILED,
            detail = errorMessage
        )
        _snapshot.update {
            it.copy(
                statusState = BuildStatusState.Failed(
                    stage = stage,
                    headline = headline,
                    errorMessage = errorMessage
                )
            )
        }
    }

    private fun markPreviousBuildStagesDone(vararg stages: BuildStage) {
        val targetSet = stages.toSet()
        _snapshot.update { current ->
            current.copy(
                stages = current.stages.map { entry ->
                    if (entry.stage in targetSet && entry.status == StageStatus.ACTIVE) {
                        entry.copy(status = StageStatus.DONE, progressFraction = 1f)
                    } else {
                        entry
                    }
                }
            )
        }
    }

    private fun setRunningHeadline(stage: BuildStage, headline: String) {
        _snapshot.update { current ->
            current.copy(
                statusState = BuildStatusState.Running(
                    currentStage = stage,
                    statusHeadline = headline
                )
            )
        }
    }

    private fun updateStage(
        stage: BuildStage,
        status: StageStatus,
        detail: String = "",
        processedCount: Long = 0L,
        totalCount: Long? = null,
        progress: Float? = null
    ) {
        _snapshot.update { current ->
            current.copy(
                stages = current.stages.map { item ->
                    if (item.stage == stage) {
                        item.copy(
                            status = status,
                            detail = detail.ifBlank { item.detail },
                            processedCount = processedCount,
                            totalCount = totalCount ?: item.totalCount,
                            progressFraction = progress ?: item.progressFraction
                        )
                    } else {
                        item
                    }
                }
            )
        }
    }

    private fun appendLog(line: String) {
        _snapshot.update { current ->
            val trimmed = if (current.logs.size >= 400) {
                current.logs.drop(current.logs.size - 399) + line
            } else {
                current.logs + line
            }
            current.copy(logs = trimmed)
        }
    }

    private fun cleanupPreviousTempWorkspaces(currentJobId: String) {
        val jobsRoot = File(context.cacheDir, "build_jobs")
        if (!jobsRoot.isDirectory) return
        jobsRoot.listFiles()?.forEach { dir ->
            if (dir.name != currentJobId) {
                dir.deleteRecursively()
            }
        }
    }
}
