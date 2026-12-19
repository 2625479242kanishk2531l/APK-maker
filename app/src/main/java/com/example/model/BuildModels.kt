package com.example.model

enum class BuildStage(val order: Int, val label: String) {
    ZIP_VALIDATION(1, "ZIP validation"),
    EXTRACTION(2, "Extraction"),
    PROJECT_ANALYSIS(3, "Project analysis"),
    TOOLCHAIN_PREPARATION(4, "Toolchain preparation"),
    DEPENDENCY_RESOLUTION(5, "Dependency resolution"),
    RESOURCE_COMPILATION(6, "Resource compilation"),
    KOTLIN_JAVA_COMPILATION(7, "Kotlin/Java compilation"),
    DEX_GENERATION(8, "DEX generation"),
    APK_PACKAGING(9, "APK packaging"),
    APK_SIGNING(10, "APK signing"),
    SIGNATURE_VERIFICATION(11, "Signature verification")
}

enum class StageStatus {
    PENDING,
    ACTIVE,
    DONE,
    SKIPPED,
    BLOCKED,
    FAILED
}

data class StageProgress(
    val stage: BuildStage,
    val status: StageStatus = StageStatus.PENDING,
    val detail: String = "",
    val processedCount: Long = 0L,
    val totalCount: Long? = null,
    val progressFraction: Float? = null
)

data class SelectedZipInfo(
    val uriString: String,
    val displayName: String,
    val sizeBytes: Long
)

data class BuildOptions(
    val buildDebugApk: Boolean = true,
    val buildReleaseApk: Boolean = true,
    val buildReleaseAab: Boolean = true,
    val reuseSavedSigningKey: Boolean = true
)

enum class ProjectType(val title: String, val isSupportedNativeAndroid: Boolean) {
    KOTLIN_ANDROID_GRADLE("Kotlin Android Gradle Project", true),
    JAVA_ANDROID_GRADLE("Java Android Gradle Project", true),
    ANDROID_STUDIO_MULTI_MODULE("Android Studio Multi-Module Project", true),
    UNSUPPORTED_WEB_ARCHIVE("Web / HTML Archive (Unsupported)", false),
    UNSUPPORTED_UNKNOWN("Unsupported Archive Structure", false)
}

data class DetectedProjectInfo(
    val projectType: ProjectType,
    val projectRootPath: String,
    val appModuleName: String?,
    val applicationId: String?,
    val namespace: String?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val compileSdk: Int?,
    val versionName: String?,
    val versionCode: Int?,
    val kotlinFileCount: Int,
    val javaFileCount: Int,
    val xmlResourceCount: Int,
    val assetFileCount: Int = 0,
    val localLibCount: Int,
    val gradleWrapperVersion: String?,
    val agpVersion: String?,
    val kotlinPluginVersion: String?,
    val jvmTarget: String? = null,
    val usesCompose: Boolean,
    val modules: List<String>,
    val declaredDependencies: List<String>,
    val appliedPlugins: List<String> = emptyList(),
    val pluginVersions: Map<String, String> = emptyMap(),
    val buildTypes: List<String> = emptyList(),
    val productFlavors: List<String> = emptyList(),
    val manifestPermissions: List<String>,
    val warnings: List<String>
)

enum class ComponentStatus {
    READY,
    MISSING,
    BLOCKED_BY_SANDBOX,
    INCOMPATIBLE_ABI,
    CORRUPTED_OR_INVALID
}

enum class ToolchainComponentKind {
    ELF_BINARY,
    JAR_TOOL,
    ANDROID_PLATFORM,
    DIRECTORY_TREE,
    KEYSTORE,
    IN_PROCESS_LIBRARY
}

data class ManifestComponentSpec(
    val id: String,
    val name: String,
    val version: String,
    val relativePath: String,
    val expectedSha256: String?,
    val kind: ToolchainComponentKind,
    val requiredEntryName: String? = null
)

data class ToolchainPackManifest(
    val schemaVersion: Int,
    val packVersion: String,
    val supportedAbis: List<String>,
    val minAndroidApi: Int,
    val components: List<ManifestComponentSpec>
)

data class ToolchainComponent(
    val id: String,
    val name: String,
    val category: String,
    val requiredFor: String,
    val status: ComponentStatus,
    val resolvedPath: String?,
    val version: String? = null,
    val abi: String? = null,
    val sha256Verified: Boolean = false,
    val executionTested: Boolean = false,
    val detail: String
)

data class DeviceCapabilities(
    val supportedAbis: List<String>,
    val androidApiLevel: Int,
    val availableRamMb: Long,
    val totalRamMb: Long,
    val freeStorageMb: Long,
    val nativeLibDir: String,
    val toolchainDir: String,
    val enforcesNoExecInAppData: Boolean
)

data class ToolchainAssessment(
    val device: DeviceCapabilities,
    val packManifest: ToolchainPackManifest?,
    val manifestValidationError: String?,
    val components: List<ToolchainComponent>,
    val isReadyForNativeCompilation: Boolean,
    val blockerTitle: String?,
    val blockerReason: String?,
    val architecturalNotes: List<String>
)

enum class ArtifactVariant(val label: String) {
    DEBUG_APK("Debug APK"),
    RELEASE_APK("Release APK"),
    RELEASE_AAB("Release AAB")
}

data class BuildArtifact(
    val fileName: String,
    val filePath: String,
    val sizeBytes: Long,
    val sha256: String,
    val variant: ArtifactVariant,
    val isSigned: Boolean,
    val signatureVerified: Boolean = false,
    val signatureScheme: String?,
    val signerSha256: String? = null
)

data class BuildResult(
    val jobId: String,
    val sourceZipName: String,
    val projectInfo: DetectedProjectInfo,
    val debugApk: BuildArtifact?,
    val releaseApk: BuildArtifact?,
    val releaseAab: BuildArtifact? = null,
    val buildDurationMs: Long,
    val logLines: List<String>,
    val outputFolderPath: String? = null,
    val logFilePath: String? = null,
    val releaseDexFallbackWarning: String? = null,
    val aabWarning: String? = null
) {
    val primaryApk: BuildArtifact?
        get() = releaseApk ?: debugApk

    val primaryArtifact: BuildArtifact?
        get() = releaseApk ?: debugApk ?: releaseAab

    val hasAnyOutput: Boolean
        get() = debugApk != null || releaseApk != null || releaseAab != null
}

sealed interface InstallStatus {
    data object Idle : InstallStatus
    data class PermissionRequired(val message: String) : InstallStatus
    data class Preparing(val fileName: String) : InstallStatus
    data class PendingUserConfirmation(val fileName: String) : InstallStatus
    data class Succeeded(val fileName: String) : InstallStatus
    data class Cancelled(val fileName: String) : InstallStatus
    data class Failed(val fileName: String, val reason: String) : InstallStatus
}

sealed interface BuildStatusState {
    data object Idle : BuildStatusState

    data class Running(
        val currentStage: BuildStage,
        val statusHeadline: String
    ) : BuildStatusState

    data class Blocked(
        val stage: BuildStage,
        val headline: String,
        val explanation: String,
        val detectedProject: DetectedProjectInfo?,
        val toolchainAssessment: ToolchainAssessment
    ) : BuildStatusState

    data class Failed(
        val stage: BuildStage,
        val headline: String,
        val errorMessage: String,
        val logFilePath: String? = null
    ) : BuildStatusState

    data class Succeeded(
        val result: BuildResult
    ) : BuildStatusState
}

fun defaultStageList(): List<StageProgress> =
    BuildStage.entries.map { StageProgress(stage = it, status = StageStatus.PENDING) }
