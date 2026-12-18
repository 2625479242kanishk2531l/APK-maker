package com.example.engine.build

import java.io.File

enum class BuildStage(val number: Int, val title: String, val detail: String) {
  EXTRACT_INSPECT(1, "Extract & Inspect", "Unzipping archive and indexing project tree"),
  VALIDATE_GUARDRAILS(2, "Validate Guardrails", "Checking NDK/CMake, custom tasks, and Firebase config"),
  RESOLVE_GRAPH_VARIANTS(3, "Modules & Variants", "Resolving multi-module DAG and product flavors"),
  UNPACK_TOOLCHAIN(4, "Offline Toolchain", "Verifying SHA-256 chunked SDK & library packs"),
  FIREBASE_AND_BUILD_CONFIG(5, "Firebase & BuildConfig", "Generating google_services.xml and BuildConfig"),
  ANNOTATION_PROCESSING(6, "KSP / KAPT Codegen", "Processing Room, Hilt/Dagger, and Moshi annotations"),
  COMPILE_RESOURCES(7, "Manifest & Resources", "Merging manifests, compiling binary XML & resources.arsc"),
  COMPILE_SOURCES(8, "Compile Sources", "Compiling Kotlin and Java modules to JVM bytecode"),
  DEX_AND_R8_SHRINK(9, "DEX & R8 Shrink", "Running ProGuard/R8 tree-shaking and DEX conversion"),
  PACKAGE_ZIPALIGN(10, "Package & Zipalign", "Building APK archive and aligning 4/4096-byte boundaries"),
  SIGN_AND_BUNDLE(11, "Sign v1+v2+v3 & Output", "Signing APK with apksig, verifying, and bundling outputs"),
}

enum class BuildTypeOption(val id: String, val label: String) {
  DEBUG("debug", "Debug"),
  RELEASE("release", "Release"),
}

enum class SampleProjectKind(val title: String, val subtitle: String) {
  KOTLIN_BASIC("Sample Kotlin App", "Single-module Kotlin Activity with free/pro flavors"),
  COMPOSE_MATERIAL3("Sample Compose App", "Jetpack Compose UI, Material 3, Foundation & Icons"),
  MULTI_MODULE_ROOM_HILT(
    "Multi-Module + Room + Hilt",
    ":app + :core:model + :feature:notes, Room DAO, Hilt & google-services.json",
  ),
}

sealed class KeystoreConfig {
  data object DebugKeystore : KeystoreConfig()

  data class CustomKeystore(
    val keystoreFile: File,
    val storePassword: String,
    val keyAlias: String,
    val keyPassword: String,
  ) : KeystoreConfig()
}

data class BuildFlavor(
  val name: String,
  val dimension: String = "tier",
  val applicationIdSuffix: String = "",
  val versionNameSuffix: String = "",
  val buildConfigFields: Map<String, Pair<String, String>> = emptyMap(),
)

data class BuildVariantInfo(
  val name: String,
  val flavorName: String?,
  val buildType: BuildTypeOption,
  val effectiveApplicationId: String,
  val effectiveVersionName: String,
)

data class GradleModuleInfo(
  val path: String,
  val directory: File,
  val isAppModule: Boolean,
  val namespace: String,
  val dependencies: List<String>,
  val declaredLibraries: List<String>,
)

data class GuardrailIssue(
  val code: String,
  val title: String,
  val message: String,
  val filePath: String,
  val lineNumber: Int,
  val blocking: Boolean = true,
)

data class GoogleServicesConfig(
  val projectId: String,
  val projectNumber: String,
  val mobilesdkAppId: String,
  val apiKey: String,
  val storageBucket: String,
  val packageName: String,
  val defaultWebClientId: String = "",
)

data class ProjectInspection(
  val projectName: String,
  val applicationId: String,
  val versionCode: Int,
  val versionName: String,
  val minSdk: Int,
  val targetSdk: Int,
  val modules: List<GradleModuleInfo>,
  val topologicalBuildOrder: List<String>,
  val flavorDimensions: List<String>,
  val flavors: List<BuildFlavor>,
  val variants: List<BuildVariantInfo>,
  val hasFirebasePlugin: Boolean,
  val hasGoogleServicesJson: Boolean,
  val googleServicesConfig: GoogleServicesConfig?,
  val googleServicesPackageMatch: Boolean,
  val detectedAnnotations: List<String>,
  val detectedLibraries: List<String>,
  val blockingIssues: List<GuardrailIssue>,
  val warnings: List<String>,
  val proguardRulesText: String,
)

data class BuildRequest(
  val projectName: String,
  val sourceZipFile: File,
  val selectedVariant: String,
  val buildType: BuildTypeOption,
  val r8ShrinkEnabled: Boolean,
  val customProguardRules: String,
  val kspEnabled: Boolean,
  val multiModuleEnabled: Boolean,
  val keystoreConfig: KeystoreConfig,
  val outputDirectory: File,
)

data class BuildProgressEvent(
  val stage: BuildStage,
  val stageIndex: Int,
  val totalStages: Int = BuildStage.entries.size,
  val message: String,
  val logLine: String,
  val fraction: Float,
)

sealed class BuildResult {
  data class Success(
    val projectName: String,
    val applicationId: String,
    val variantName: String,
    val signedApkFile: File,
    val outputBundleZip: File,
    val reportFile: File,
    val mappingFile: File?,
    val apkSizeBytes: Long,
    val preShrinkBytes: Long,
    val postShrinkBytes: Long,
    val sha256Apk: String,
    val signatureScheme: String,
    val signerSubject: String,
    val durationMs: Long,
    val modulesBuilt: Int,
    val generatedKspFiles: Int,
    val logs: List<String>,
  ) : BuildResult()

  data class Failed(
    val projectName: String,
    val variantName: String,
    val failedStage: BuildStage,
    val errorMessage: String,
    val durationMs: Long,
    val logs: List<String>,
  ) : BuildResult()

  data class Cancelled(
    val projectName: String,
    val variantName: String,
    val cancelledAtStage: BuildStage,
    val durationMs: Long,
    val logs: List<String>,
  ) : BuildResult()
}

data class PackVerificationStatus(
  val id: String,
  val title: String,
  val chunkCount: Int,
  val totalBytes: Long,
  val verified: Boolean,
  val libraries: List<String>,
  val sha256Preview: String,
)

data class DeviceDiagnostics(
  val totalRamMb: Long,
  val availableRamMb: Long,
  val jvmMaxHeapMb: Long,
  val jvmUsedHeapMb: Long,
  val largeHeapEnabled: Boolean,
  val supportedAbis: List<String>,
  val isArm64: Boolean,
  val nativeAapt2Available: Boolean,
  val nativeAapt2Source: String,
  val resourceCompilerMode: String,
  val dexEngineMode: String,
  val packStatuses: List<PackVerificationStatus>,
  val composeLibrariesVerified: Boolean,
  val networkAndRoomLibrariesVerified: Boolean,
)
