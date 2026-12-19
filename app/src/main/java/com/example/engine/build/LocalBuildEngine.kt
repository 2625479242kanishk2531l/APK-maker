package com.example.engine.build

import android.content.Context
import android.net.Uri
import com.example.engine.aab.LocalAabBuilder
import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.toolchain.LocalToolchainManager
import com.example.engine.zip.SecureZipProcessor
import com.example.engine.zip.ZipSecurityException
import com.example.model.ArtifactVariant
import com.example.model.BuildArtifact
import com.example.model.BuildOptions
import com.example.model.BuildResult
import com.example.model.BuildStage
import com.example.model.BuildStatusState
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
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
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

data class BuildPipelineSnapshot(
    val stages: List<StageProgress> = defaultStageList(),
    val statusState: BuildStatusState = BuildStatusState.Idle,
    val detectedProject: DetectedProjectInfo? = null,
    val toolchainAssessment: ToolchainAssessment? = null,
    val logs: List<String> = emptyList()
)

fun formatBytes(bytes: Long): String {
    if (bytes < 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> "%.2f GB".format(bytes / gb)
        bytes >= mb -> "%.2f MB".format(bytes / mb)
        bytes >= kb -> "%.1f KB".format(bytes / kb)
        else -> "$bytes B"
    }
}

/**
 * Full 11-stage offline on-device Android builder producing:
 *   1. Signed & verified Debug APK (`DEBUG=true`, `BUILD_TYPE="debug"`)
 *   2. Signed & verified Release APK (`DEBUG=false`, `BUILD_TYPE="release"`)
 *   3. Signed & verified Release AAB (`BundleConfig.pb`, proto manifest/resources, Release DEX, PKCS#7 JAR signed)
 *
 * Uses zero network calls, strict Zip-Slip protection, persistent upload keystore caching,
 * full disk log persistence, and Throwable/OOM-safe error reporting.
 */
class LocalBuildEngine(
    private val context: Context,
    private val zipProcessor: SecureZipProcessor = SecureZipProcessor(),
    private val projectAnalyzer: AndroidProjectAnalyzer = AndroidProjectAnalyzer(),
    private val signingKeyManager: LocalSigningKeyManager = LocalSigningKeyManager(),
    private val toolchainManager: LocalToolchainManager = LocalToolchainManager(
        context = context,
        signingKeyManager = signingKeyManager
    ),
    private val dependencyResolver: OfflineDependencyResolver = OfflineDependencyResolver(),
    private val inProcessCompiler: InProcessAndroidCompiler = InProcessAndroidCompiler(),
    private val apkSigner: LocalApkSigner = LocalApkSigner(),
    private val aabBuilder: LocalAabBuilder = LocalAabBuilder(),
    private val artifactVerifier: ArtifactVerifier = ArtifactVerifier()
) {
    private val _snapshot = MutableStateFlow(BuildPipelineSnapshot())
    val snapshot: StateFlow<BuildPipelineSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var activeBuildLogFile: File? = null

    suspend fun refreshDiagnostics(): ToolchainAssessment = withContext(Dispatchers.IO) {
        val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
        _snapshot.update { it.copy(toolchainAssessment = assessment) }
        assessment
    }

    suspend fun resetPipeline(reInspectToolchain: Boolean = false) {
        activeBuildLogFile = null
        val assessment = if (reInspectToolchain) {
            withContext(Dispatchers.IO) { toolchainManager.inspectEnvironment(initializeKeystore = true) }
        } else {
            _snapshot.value.toolchainAssessment
        }
        _snapshot.value = BuildPipelineSnapshot(
            stages = defaultStageList(),
            statusState = BuildStatusState.Idle,
            detectedProject = null,
            toolchainAssessment = assessment,
            logs = emptyList()
        )
    }

    suspend fun importToolchainPack(uri: Uri): Result<ToolchainAssessment> = withContext(Dispatchers.IO) {
        val stagingDir = File(context.cacheDir, "toolchain_staging_${UUID.randomUUID()}")
        val archiveFile = File(context.cacheDir, "toolchain_import_${UUID.randomUUID()}.zip")
        val result = runCatching {
            zipProcessor.copyAndValidateFromUri(
                contentResolver = context.contentResolver,
                uri = uri,
                destArchiveFile = archiveFile,
                expectedTotalBytes = null
            )
            zipProcessor.extractSafely(archiveFile, stagingDir)

            val manifestFile = File(stagingDir, "manifest.json")
            require(manifestFile.isFile) { "Toolchain pack is missing manifest.json." }

            val parsedManifest = com.example.engine.toolchain.ToolchainPackManifestParser().parse(manifestFile).getOrThrow()
            val device = toolchainManager.probeDeviceCapabilities()
            val abiOverlap = parsedManifest.supportedAbis.any { it in device.supportedAbis }
            require(abiOverlap) {
                "Toolchain pack ABIs ${parsedManifest.supportedAbis} do not match device ABIs ${device.supportedAbis}."
            }
            require(device.androidApiLevel >= parsedManifest.minAndroidApi) {
                "Toolchain pack requires Android API ${parsedManifest.minAndroidApi}+ (device is API ${device.androidApiLevel})."
            }

            // Strictly verify every component SHA-256 and required entry before replacing existing toolchain
            for (spec in parsedManifest.components) {
                val targetFile = File(stagingDir, spec.relativePath)
                require(targetFile.exists()) {
                    "Toolchain component '${spec.name}' missing at ${spec.relativePath}."
                }
                if (!spec.expectedSha256.isNullOrBlank()) {
                    val actualSha = toolchainManager.computeFileSha256(targetFile)
                    require(actualSha.equals(spec.expectedSha256, ignoreCase = true)) {
                        "SHA-256 mismatch for '${spec.name}' (expected ${spec.expectedSha256}, got $actualSha)."
                    }
                }
                if (!spec.requiredEntryName.isNullOrBlank() && targetFile.isFile) {
                    ZipFile(targetFile).use { zf ->
                        require(zf.getEntry(spec.requiredEntryName) != null) {
                            "Component '${spec.name}' missing required entry '${spec.requiredEntryName}'."
                        }
                    }
                }
            }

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
            } catch (t: Throwable) {
                targetDir.deleteRecursively()
                if (movedExisting && backupDir.exists()) {
                    backupDir.renameTo(targetDir)
                }
                throw t
            }

            val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
            _snapshot.update { it.copy(toolchainAssessment = assessment) }
            assessment
        }

        stagingDir.deleteRecursively()
        archiveFile.delete()
        result
    }

    suspend fun runBuild(
        selectedZip: SelectedZipInfo,
        options: BuildOptions = BuildOptions()
    ) = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        val jobId = "job_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val jobRoot = File(context.filesDir, "builds/$jobId").apply { mkdirs() }
        val logDir = File(context.filesDir, "build_logs/$jobId").apply { mkdirs() }
        val compilerLogsDir = File(logDir, "compiler_logs").apply { mkdirs() }
        activeBuildLogFile = File(logDir, "build_$jobId.log")
        cleanupOldBuildLogs(keepCount = 10)
        cleanupOldBuilds(keepCount = 5, activeJobId = jobId)

        _snapshot.value = BuildPipelineSnapshot(
            stages = defaultStageList(),
            statusState = BuildStatusState.Running(BuildStage.ZIP_VALIDATION, "Starting offline build pipeline…"),
            detectedProject = null,
            toolchainAssessment = _snapshot.value.toolchainAssessment,
            logs = emptyList()
        )

        var currentStage = BuildStage.ZIP_VALIDATION
        val workZip = File(jobRoot, "input.zip")
        val extractedDir = File(jobRoot, "project")
        val compileWorkDir = File(jobRoot, "work")
        val aarExtractDir = File(jobRoot, "aar_cache")
        val outputFolderName = ResultBundlePackager.buildOutputsFolderName(selectedZip.displayName)
        val outputFolder = File(jobRoot, outputFolderName).apply { mkdirs() }

        try {
            appendLog("Job $jobId started for ${selectedZip.displayName} (${formatBytes(selectedZip.sizeBytes)})")

            // Stage 1: ZIP validation
            currentStage = BuildStage.ZIP_VALIDATION
            updateStage(currentStage, StageStatus.ACTIVE, "Validating ZIP integrity and signature…", 0.05f)
            val uri = Uri.parse(selectedZip.uriString)
            val validation = zipProcessor.copyAndValidateFromUri(
                contentResolver = context.contentResolver,
                uri = uri,
                destArchiveFile = workZip,
                expectedTotalBytes = selectedZip.sizeBytes.takeIf { it > 0L },
                onBytesRead = { read, total ->
                    val frac = if (total != null && total > 0L) (read.toFloat() / total.toFloat()).coerceIn(0f, 1f) else null
                    updateStage(
                        BuildStage.ZIP_VALIDATION,
                        StageStatus.ACTIVE,
                        "Validated ${formatBytes(read)}",
                        frac
                    )
                }
            )
            appendLog("ZIP validated: ${validation.entryCount} entries, ${formatBytes(validation.sizeBytes)}, SHA-256=${validation.sha256.take(16)}…")
            updateStage(currentStage, StageStatus.DONE, "${validation.entryCount} entries verified", 1f)

            // Stage 2: Extraction (Zip-Slip protected)
            currentStage = BuildStage.EXTRACTION
            updateStage(currentStage, StageStatus.ACTIVE, "Extracting project securely…", 0.05f)
            val extraction = zipProcessor.extractSafely(
                archiveFile = workZip,
                destinationDir = extractedDir,
                totalEntriesHint = validation.entryCount,
                onEntryExtracted = { done, _, _ ->
                    val frac = if (validation.entryCount > 0) (done.toFloat() / validation.entryCount.toFloat()).coerceIn(0f, 1f) else null
                    if (done == 1 || done % 25 == 0 || done == validation.entryCount) {
                        updateStage(
                            BuildStage.EXTRACTION,
                            StageStatus.ACTIVE,
                            "Extracted $done/${validation.entryCount} entries",
                            frac
                        )
                    }
                }
            )
            appendLog("Extracted ${extraction.fileCount} file(s) (${formatBytes(extraction.totalBytesWritten)}) safely.")
            updateStage(currentStage, StageStatus.DONE, "${extraction.fileCount} files extracted", 1f)

            // Stage 3: Project Analysis
            currentStage = BuildStage.PROJECT_ANALYSIS
            updateStage(currentStage, StageStatus.ACTIVE, "Inspecting Gradle scripts, manifest, and sources…")
            val projectInfo = projectAnalyzer.analyze(extraction.extractedRoot)
            _snapshot.update { it.copy(detectedProject = projectInfo) }
            appendLog(
                "Project: ${projectInfo.projectType.title} | appId=${projectInfo.applicationId ?: "n/a"} | " +
                    "ns=${projectInfo.namespace ?: "n/a"} | .kt=${projectInfo.kotlinFileCount} | .java=${projectInfo.javaFileCount} | " +
                    "res=${projectInfo.xmlResourceCount} | jvmTarget=${projectInfo.jvmTarget ?: "11 (default)"} | " +
                    "kotlin=${projectInfo.kotlinPluginVersion ?: "unspecified"} | compose=${projectInfo.usesCompose}"
            )
            projectInfo.warnings.forEach { appendLog("[project-WARN] $it") }

            if (!projectInfo.projectType.isSupportedNativeAndroid) {
                val reason = if (projectInfo.projectType == ProjectType.UNSUPPORTED_WEB_ARCHIVE) {
                    "Web/HTML archive detected. ZIP2APK Builder compiles native Android Kotlin/Java Gradle projects only."
                } else {
                    projectInfo.warnings.firstOrNull() ?: "Archive does not contain a valid Android Gradle project."
                }
                failPipeline(currentStage, "Unsupported Project Archive", reason)
                return@withContext
            }
            if (projectInfo.kotlinFileCount == 0 && projectInfo.javaFileCount == 0) {
                failPipeline(currentStage, "No Source Files", "Project contains zero Kotlin (.kt) or Java (.java) source files.")
                return@withContext
            }
            updateStage(
                currentStage,
                StageStatus.DONE,
                "${projectInfo.applicationId ?: projectInfo.namespace ?: "Android app"} (${projectInfo.kotlinFileCount} .kt, ${projectInfo.javaFileCount} .java)",
                1f
            )

            // Stage 4: Toolchain Preparation
            currentStage = BuildStage.TOOLCHAIN_PREPARATION
            updateStage(currentStage, StageStatus.ACTIVE, "Preparing offline SDK, AAPT2, Kotlin/Java, D8, and signer…")
            val assessment = toolchainManager.inspectEnvironment(initializeKeystore = true)
            _snapshot.update { it.copy(toolchainAssessment = assessment) }
            val device = assessment.device
            appendLog(
                "Runtime: API=${device.androidApiLevel}, ABIs=${device.supportedAbis.joinToString()}, " +
                    "RAM=${device.availableRamMb}/${device.totalRamMb} MB, freeStorage=${device.freeStorageMb} MB"
            )
            assessment.architecturalNotes.filter { it.startsWith("WARNING") }.forEach { appendLog(it) }

            if (!assessment.isReadyForNativeCompilation) {
                val explanation = assessment.blockerReason ?: "Required offline compiler components are missing."
                appendLog("BLOCKED: $explanation")
                updateStage(currentStage, StageStatus.BLOCKED, assessment.blockerTitle ?: "Toolchain unavailable")
                _snapshot.update {
                    it.copy(
                        statusState = BuildStatusState.Blocked(
                            stage = currentStage,
                            headline = assessment.blockerTitle ?: "Offline Toolchain Unavailable",
                            explanation = explanation,
                            detectedProject = projectInfo,
                            toolchainAssessment = assessment
                        )
                    )
                }
                return@withContext
            }

            val paths = toolchainManager.resolveRunnablePaths()
            val androidJar = paths.androidJar
            val aapt2Exec = paths.aapt2Executable
            if (androidJar == null || !androidJar.isFile || aapt2Exec == null || !aapt2Exec.isFile) {
                val missing = buildList {
                    if (androidJar == null || !androidJar.isFile) add("android.jar")
                    if (aapt2Exec == null || !aapt2Exec.isFile) add("aapt2")
                }.joinToString(", ")
                val explanation = "Required toolchain component(s) missing: $missing."
                updateStage(currentStage, StageStatus.BLOCKED, "Missing: $missing")
                _snapshot.update {
                    it.copy(
                        statusState = BuildStatusState.Blocked(
                            stage = currentStage,
                            headline = "Offline Toolchain Incomplete",
                            explanation = explanation,
                            detectedProject = projectInfo,
                            toolchainAssessment = assessment
                        )
                    )
                }
                return@withContext
            }
            updateStage(currentStage, StageStatus.DONE, "Offline toolchain ready (AAPT2, K2JVM, ECJ, D8, apksig)", 1f)

            // Stage 5: Offline Dependency Resolution
            currentStage = BuildStage.DEPENDENCY_RESOLUTION
            updateStage(currentStage, StageStatus.ACTIVE, "Resolving bundled offline dependencies & AAR resources…")
            val depBundle = dependencyResolver.resolveForInProcessBuild(
                projectInfo = projectInfo,
                m2RepositoryDir = paths.m2RepositoryDir,
                projectRootDir = File(projectInfo.projectRootPath),
                aarExtractDir = aarExtractDir
            )
            appendLog(depBundle.summary)
            if (depBundle.unsupportedPlugins.isNotEmpty()) {
                failPipeline(
                    currentStage,
                    "Unsupported Offline Plugin",
                    depBundle.summary
                )
                return@withContext
            }
            if (!depBundle.isResolved) {
                failPipeline(
                    currentStage,
                    "Missing Offline Dependencies",
                    depBundle.summary
                )
                return@withContext
            }
            updateStage(
                currentStage,
                StageStatus.DONE,
                "${depBundle.resolvedCoordinates.size} artifact(s), ${depBundle.classpathJars.size} JAR(s)",
                1f
            )

            // Stages 6-9: AAPT2 (APK + Proto AAB), Kotlin/Java compilation, Variant BuildConfig, D8 DEX, APK/AAB Packaging
            val compileResult = inProcessCompiler.compileProject(
                projectInfo = projectInfo,
                dependencyBundle = depBundle,
                androidJar = androidJar,
                aapt2Executable = aapt2Exec,
                zipalignExecutable = paths.zipalignExecutable,
                workDir = compileWorkDir,
                options = options,
                onStageStart = { stage, detail ->
                    currentStage = stage
                    updateStage(stage, StageStatus.ACTIVE, detail)
                },
                onStageDone = { stage, detail ->
                    updateStage(stage, StageStatus.DONE, detail, 1f)
                },
                onLogLine = { line -> appendLog(line) },
                m2RepositoryDir = paths.m2RepositoryDir,
                persistentLogsDir = compilerLogsDir
            )

            // Copy compiler logs into outputFolder/logs/
            if (compileResult.compilerLogFiles.isNotEmpty()) {
                val outLogs = File(outputFolder, "logs").apply { mkdirs() }
                compileResult.compilerLogFiles.forEach { (name, file) ->
                    if (file.isFile) {
                        runCatching { file.copyTo(File(outLogs, name), overwrite = true) }
                    }
                }
            }

            if (!compileResult.success) {
                val failedStage = compileResult.failedStage ?: currentStage
                failPipeline(
                    stage = failedStage,
                    headline = "${failedStage.label} Failed",
                    errorMessage = compileResult.errorMessage ?: "Compilation failed."
                )
                return@withContext
            }

            // Stage 10: Signing (Persistent cached upload keystore — APK v1+v2+v3 + AAB PKCS#7 JAR signing)
            currentStage = BuildStage.APK_SIGNING
            updateStage(currentStage, StageStatus.ACTIVE, "Signing APK(s) and AAB with persistent upload keystore…")
            val keystoreFile = toolchainManager.keystoreFile
            val identity = signingKeyManager.ensureLocalUploadJks(
                keystoreFile = keystoreFile,
                forceRegenerate = !options.reuseSavedSigningKey
            )
            appendLog(
                if (identity.reusedExisting) {
                    "Reused cached upload keystore (${keystoreFile.name}), alias='${identity.alias}', SHA-256=${identity.sha256Fingerprint.take(23)}…"
                } else {
                    "Generated new persistent upload keystore (${keystoreFile.name}), alias='${identity.alias}', SHA-256=${identity.sha256Fingerprint.take(23)}…"
                }
            )

            val minSdk = (projectInfo.minSdk ?: 24).coerceAtLeast(21)
            val baseFileName = (projectInfo.appModuleName ?: "app").replace(Regex("[^A-Za-z0-9._-]"), "_")

            var debugArtifact: BuildArtifact? = null
            var releaseArtifact: BuildArtifact? = null
            var aabArtifact: BuildArtifact? = null
            var finalAabWarning: String? = compileResult.aabWarning

            compileResult.unsignedDebugApk?.let { unsignedDebug ->
                val signedDebug = File(outputFolder, "$baseFileName-debug-signed.apk")
                val sigResult = apkSigner.signAndVerifyApk(unsignedDebug, signedDebug, identity, minSdkVersion = minSdk)
                val sha = computeFileSha256(signedDebug)
                debugArtifact = BuildArtifact(
                    fileName = signedDebug.name,
                    filePath = signedDebug.absolutePath,
                    sizeBytes = signedDebug.length(),
                    sha256 = sha,
                    variant = ArtifactVariant.DEBUG_APK,
                    isSigned = true,
                    signatureVerified = sigResult.verified,
                    signatureScheme = sigResult.schemeSummary,
                    signerSha256 = sigResult.signerSha256
                )
                if (!sigResult.verified) {
                    failPipeline(
                        BuildStage.SIGNATURE_VERIFICATION,
                        "Debug APK Signature Failed",
                        sigResult.errors.joinToString("; ").ifBlank { sigResult.schemeSummary }
                    )
                    return@withContext
                }
                appendLog("Signed & verified Debug APK: ${signedDebug.name} (${formatBytes(signedDebug.length())})")
            }

            compileResult.unsignedReleaseApk?.let { unsignedRelease ->
                val signedRelease = File(outputFolder, "$baseFileName-release-signed.apk")
                val sigResult = apkSigner.signAndVerifyApk(unsignedRelease, signedRelease, identity, minSdkVersion = minSdk)
                val sha = computeFileSha256(signedRelease)
                releaseArtifact = BuildArtifact(
                    fileName = signedRelease.name,
                    filePath = signedRelease.absolutePath,
                    sizeBytes = signedRelease.length(),
                    sha256 = sha,
                    variant = ArtifactVariant.RELEASE_APK,
                    isSigned = true,
                    signatureVerified = sigResult.verified,
                    signatureScheme = sigResult.schemeSummary,
                    signerSha256 = sigResult.signerSha256
                )
                if (!sigResult.verified) {
                    failPipeline(
                        BuildStage.SIGNATURE_VERIFICATION,
                        "Release APK Signature Failed",
                        sigResult.errors.joinToString("; ").ifBlank { sigResult.schemeSummary }
                    )
                    return@withContext
                }
                appendLog("Signed & verified Release APK: ${signedRelease.name} (${formatBytes(signedRelease.length())})")
            }

            compileResult.unsignedReleaseAab?.let { unsignedAab ->
                val signedAab = File(outputFolder, "$baseFileName-release-signed.aab")
                try {
                    val aabSig = aabBuilder.signAab(unsignedAab, signedAab, identity)
                    val aabVerify = artifactVerifier.verifyAab(signedAab)
                    val sha = computeFileSha256(signedAab)
                    if (!aabVerify.isValid) {
                        finalAabWarning = "Release AAB verification failed: ${aabVerify.reason}"
                        appendLog("[aab-ERROR] $finalAabWarning")
                        signedAab.delete()
                    } else {
                        aabArtifact = BuildArtifact(
                            fileName = signedAab.name,
                            filePath = signedAab.absolutePath,
                            sizeBytes = signedAab.length(),
                            sha256 = sha,
                            variant = ArtifactVariant.RELEASE_AAB,
                            isSigned = aabSig.signed,
                            signatureVerified = true,
                            signatureScheme = aabSig.signatureScheme,
                            signerSha256 = aabSig.signerSha256
                        )
                        appendLog("Signed & verified AAB bundle: ${signedAab.name} (${formatBytes(signedAab.length())})")
                    }
                } catch (t: Throwable) {
                    val detail = inProcessCompiler.extractRootCauseSummary(t)
                    finalAabWarning = "Failed signing Release AAB: $detail"
                    appendLog("[aab-ERROR] $finalAabWarning")
                    signedAab.delete()
                }
            }

            val signedSummary = buildList {
                if (debugArtifact != null) add("Debug APK")
                if (releaseArtifact != null) add("Release APK")
                if (aabArtifact != null) add("Release AAB")
            }.joinToString(" + ")
            if (signedSummary.isBlank()) {
                failPipeline(
                    stage = BuildStage.APK_SIGNING,
                    headline = "No Build Output Produced",
                    errorMessage = finalAabWarning ?: "No signed APK or AAB artifact could be created."
                )
                return@withContext
            }
            updateStage(currentStage, StageStatus.DONE, "Signed: $signedSummary", 1f)

            // Stage 11: Final Archive & Signature Verification
            currentStage = BuildStage.SIGNATURE_VERIFICATION
            updateStage(currentStage, StageStatus.ACTIVE, "Verifying binary AXML, resources, DEX, and signatures…")

            debugArtifact?.let { art ->
                val check = artifactVerifier.verifyApk(File(art.filePath))
                if (!check.isValid) {
                    failPipeline(currentStage, "Debug APK Verification Failed", check.reason)
                    return@withContext
                }
            }
            releaseArtifact?.let { art ->
                val check = artifactVerifier.verifyApk(File(art.filePath))
                if (!check.isValid) {
                    failPipeline(currentStage, "Release APK Verification Failed", check.reason)
                    return@withContext
                }
            }

            appendLog("Saved signed APKs inside folder: ${outputFolder.absolutePath}")
            val durationMs = System.currentTimeMillis() - startTime
            val persistedLogPath = activeBuildLogFile?.takeIf { it.isFile }?.absolutePath

            // Copy BUILD_LOG.txt into output folder as well
            activeBuildLogFile?.takeIf { it.isFile }?.let { logFile ->
                runCatching { logFile.copyTo(File(outputFolder, "BUILD_LOG.txt"), overwrite = true) }
            }

            val buildResult = BuildResult(
                jobId = jobId,
                sourceZipName = selectedZip.displayName,
                projectInfo = projectInfo,
                debugApk = debugArtifact,
                releaseApk = releaseArtifact,
                releaseAab = aabArtifact,
                buildDurationMs = durationMs,
                logLines = _snapshot.value.logs,
                outputFolderPath = outputFolder.absolutePath,
                logFilePath = persistedLogPath,
                releaseDexFallbackWarning = compileResult.releaseDexWarning,
                aabWarning = finalAabWarning
            )

            File(outputFolder, "BUILD_INFO.txt").writeText(
                ResultBundlePackager.buildBuildInfoText(buildResult),
                StandardCharsets.UTF_8
            )

            updateStage(
                stage = BuildStage.SIGNATURE_VERIFICATION,
                status = StageStatus.DONE,
                detail = "Verified $signedSummary in ${durationMs}ms",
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
        } catch (t: Throwable) {
            val detail = inProcessCompiler.extractRootCauseSummary(t)
            appendLog("[CRASH] ${inProcessCompiler.formatThrowableDetail(t)}")
            failPipeline(
                stage = currentStage,
                headline = "${currentStage.label} Failed",
                errorMessage = detail
            )
        } finally {
            // Reclaim temporary extraction/compilation workspace so repeated phone builds don't fill storage.
            // Signed APKs, AAB, BUILD_INFO.txt, BUILD_LOG.txt, and logs/ remain intact inside outputFolder.
            runCatching { workZip.delete() }
            runCatching { extractedDir.deleteRecursively() }
            runCatching { compileWorkDir.deleteRecursively() }
            runCatching { aarExtractDir.deleteRecursively() }
        }
    }

    private fun failPipeline(
        stage: BuildStage,
        headline: String,
        errorMessage: String
    ) {
        appendLog("ERROR [$stage]: $errorMessage")
        val logPath = activeBuildLogFile?.takeIf { it.isFile }?.absolutePath
        if (logPath != null) {
            appendLog("Full diagnostic log saved to: $logPath")
        }
        updateStage(
            stage = stage,
            status = StageStatus.FAILED,
            detail = errorMessage.take(180)
        )
        _snapshot.update { current ->
            current.copy(
                statusState = BuildStatusState.Failed(
                    stage = stage,
                    headline = headline,
                    errorMessage = errorMessage,
                    logFilePath = logPath
                )
            )
        }
    }

    private fun updateStage(
        stage: BuildStage,
        status: StageStatus,
        detail: String = "",
        progress: Float? = null
    ) {
        _snapshot.update { current ->
            val updatedStages = current.stages.map { item ->
                if (item.stage == stage) {
                    item.copy(
                        status = status,
                        detail = detail.ifBlank { item.detail },
                        progressFraction = progress ?: item.progressFraction
                    )
                } else {
                    item
                }
            }
            val nextStatus = if (status == StageStatus.ACTIVE && current.statusState is BuildStatusState.Running) {
                BuildStatusState.Running(stage, detail.ifBlank { stage.label })
            } else {
                current.statusState
            }
            current.copy(stages = updatedStages, statusState = nextStatus)
        }
    }

    private fun appendLog(line: String) {
        activeBuildLogFile?.let { file ->
            runCatching {
                FileOutputStream(file, true).use { fos ->
                    fos.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                }
            }
        }
        _snapshot.update { current ->
            val next = if (current.logs.size >= MAX_IN_MEMORY_LOG_LINES) {
                current.logs.drop(current.logs.size - MAX_IN_MEMORY_LOG_LINES + 1) + line
            } else {
                current.logs + line
            }
            current.copy(logs = next)
        }
    }

    private fun cleanupOldBuildLogs(keepCount: Int) {
        runCatching {
            val root = File(context.filesDir, "build_logs")
            if (!root.isDirectory) return
            val dirs = root.listFiles()?.filter { it.isDirectory }.orEmpty()
                .sortedByDescending { it.lastModified() }
            dirs.drop(keepCount).forEach { it.deleteRecursively() }
        }
    }

    private fun cleanupOldBuilds(keepCount: Int, activeJobId: String) {
        runCatching {
            val root = File(context.filesDir, "builds")
            if (!root.isDirectory) return
            val dirs = root.listFiles()
                ?.filter { it.isDirectory && it.name != activeJobId }
                .orEmpty()
                .sortedByDescending { it.lastModified() }
            dirs.drop(keepCount).forEach { it.deleteRecursively() }
        }
    }

    private fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val MAX_IN_MEMORY_LOG_LINES = 800
    }
}
