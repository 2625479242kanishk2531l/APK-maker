package com.example.engine.build

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class LocalBuildEngine(
  private val context: Context,
  private val assetManager: ToolchainAssetManager = ToolchainAssetManager(context),
  private val parser: GradleProjectParser = GradleProjectParser(),
  private val annotationProcessor: AnnotationProcessorEngine = AnnotationProcessorEngine(),
  private val resourceCompiler: BinaryResourceCompiler = BinaryResourceCompiler(),
  private val bytecodeAndDexEngine: BytecodeAndDexEngine = BytecodeAndDexEngine(),
  private val apkSigner: ApkSignerAndZipalign = ApkSignerAndZipalign(),
  private val bundlePackager: ResultBundlePackager = ResultBundlePackager(),
) {

  suspend fun inspectZip(zipFile: File, scratchDir: File): ProjectInspection =
    withContext(Dispatchers.IO) {
      val inspectRoot = File(scratchDir, "inspect_${System.currentTimeMillis()}").apply { mkdirs() }
      try {
        unzipSafely(zipFile, inspectRoot)
        val projectRoot = resolveProjectRoot(inspectRoot)
        parser.inspectProject(projectRoot)
      } finally {
        inspectRoot.deleteRecursively()
      }
    }

  suspend fun runBuild(
    request: BuildRequest,
    onProgress: (BuildProgressEvent) -> Unit,
  ): BuildResult {
    val startMs = System.currentTimeMillis()
    val logs = java.util.Collections.synchronizedList(mutableListOf<String>())
    val buildId = "build_${startMs}"
    val workDir = File(context.cacheDir, buildId).apply { mkdirs() }
    val currentStageRef = java.util.concurrent.atomic.AtomicReference(BuildStage.EXTRACT_INSPECT)

    return try {
      withContext(Dispatchers.IO) {
        fun emit(stage: BuildStage, msg: String) {
          currentStageRef.set(stage)
          val line = "[${stage.number}/${BuildStage.entries.size} ${stage.title}] $msg"
          logs.add(line)
          onProgress(
            BuildProgressEvent(
              stage = stage,
              stageIndex = stage.number,
              message = msg,
              logLine = line,
              fraction = stage.number.toFloat() / BuildStage.entries.size.toFloat(),
            )
          )
          coroutineContext.ensureActive()
        }

        try {
        // Stage 1: Extract & Inspect
        coroutineContext.ensureActive()
        val srcRoot = File(workDir, "src_project").apply { mkdirs() }
        val (totalRam, availRam) = ToolchainAssetManager.readProcMemInfo(context)
        emit(
          BuildStage.EXTRACT_INSPECT,
          "Extracting ${request.sourceZipFile.name} (RAM ${availRam}/${totalRam} MB)",
        )
        unzipSafely(request.sourceZipFile, srcRoot)
        val projectRoot = resolveProjectRoot(srcRoot)
        val inspection = parser.inspectProject(projectRoot)
        emit(
          BuildStage.EXTRACT_INSPECT,
          "Found ${inspection.modules.size} module(s), ${inspection.variants.size} variant(s), base appId=${inspection.applicationId}",
        )

        // Stage 2: Guardrails
        coroutineContext.ensureActive()
        emit(BuildStage.VALIDATE_GUARDRAILS, "Checking NDK/CMake, custom Gradle tasks, and Firebase")
        if (inspection.blockingIssues.isNotEmpty()) {
          val first = inspection.blockingIssues.first()
          val detail =
            inspection.blockingIssues.joinToString("\n") { issue ->
              "• [${issue.code}] ${issue.title} (${issue.filePath}:${issue.lineNumber}): ${issue.message}"
            }
          throw IllegalStateException("Project validation failed:\n$detail")
        }
        inspection.warnings.forEach { w -> emit(BuildStage.VALIDATE_GUARDRAILS, "Warning: $w") }

        // Stage 3: Multi-Module & Variant Resolution
        coroutineContext.ensureActive()
        val variant =
          inspection.variants.firstOrNull { it.name.equals(request.selectedVariant, true) }
            ?: inspection.variants.firstOrNull { it.buildType == request.buildType }
            ?: BuildVariantInfo(
              name = request.buildType.id,
              flavorName = null,
              buildType = request.buildType,
              effectiveApplicationId = inspection.applicationId,
              effectiveVersionName = inspection.versionName,
            )
        val flavorObj = inspection.flavors.firstOrNull { it.name == variant.flavorName }
        val modulesToBuild =
          if (request.multiModuleEnabled) {
            inspection.topologicalBuildOrder.mapNotNull { path ->
              inspection.modules.firstOrNull { it.path == path }
            }
          } else {
            listOfNotNull(inspection.modules.firstOrNull { it.isAppModule } ?: inspection.modules.firstOrNull())
          }
        emit(
          BuildStage.RESOLVE_GRAPH_VARIANTS,
          "Variant=${variant.name} (${variant.effectiveApplicationId}), build order=${modulesToBuild.joinToString(" -> ") { it.path }}",
        )

        // Stage 4: Unpack & Verify Offline Toolchain
        coroutineContext.ensureActive()
        emit(BuildStage.UNPACK_TOOLCHAIN, "Reassembling & SHA-256 verifying offline SDK & library packs")
        val unpacked =
          assetManager.unpackAndVerify(workDir) { logMsg ->
            logs.add("  $logMsg")
          }
        emit(
          BuildStage.UNPACK_TOOLCHAIN,
          "Verified ${unpacked.verifiedPacks.size} pack(s), ${unpacked.availableLibraries.size} offline library coordinate(s)",
        )

        // Stage 5: Firebase & BuildConfig Codegen
        coroutineContext.ensureActive()
        val genRoot = File(workDir, "generated").apply { mkdirs() }
        val appModule = modulesToBuild.lastOrNull { it.isAppModule } ?: modulesToBuild.last()
        val buildConfigFile =
          writeBuildConfigJava(
            outDir = genRoot,
            namespace = appModule.namespace,
            applicationId = variant.effectiveApplicationId,
            buildType = variant.buildType.id,
            flavorName = flavorObj?.name.orEmpty(),
            versionCode = inspection.versionCode,
            versionName = variant.effectiveVersionName,
            extraFields = flavorObj?.buildConfigFields.orEmpty(),
          )
        val extraResDir = File(workDir, "generated_res").apply { mkdirs() }
        inspection.googleServicesConfig?.let { gs ->
          writeGoogleServicesXml(extraResDir, gs)
          emit(
            BuildStage.FIREBASE_AND_BUILD_CONFIG,
            "Generated BuildConfig + google_services.xml for project '${gs.projectId}'",
          )
        }
          ?: emit(
            BuildStage.FIREBASE_AND_BUILD_CONFIG,
            "Generated BuildConfig.java (${variant.effectiveApplicationId})",
          )

        // Stage 6: KSP / KAPT Annotation Processing
        coroutineContext.ensureActive()
        val kspGeneratedFiles = mutableListOf<File>()
        if (request.kspEnabled) {
          val kspOutDir = File(genRoot, "ksp").apply { mkdirs() }
          var roomCount = 0
          var hiltCount = 0
          modulesToBuild.forEach { mod ->
            coroutineContext.ensureActive()
            val modSources = collectModuleSources(mod, flavorObj?.name, variant.buildType.id)
            val kspOut = annotationProcessor.processModule(mod, modSources, kspOutDir)
            kspGeneratedFiles.addAll(kspOut.generatedFiles)
            roomCount += kspOut.processedRoomEntities + kspOut.processedRoomDaos
            hiltCount += kspOut.processedHiltComponents
            kspOut.logs.forEach { logs.add("  $it") }
          }
          emit(
            BuildStage.ANNOTATION_PROCESSING,
            "KSP generated ${kspGeneratedFiles.size} file(s) (Room symbols=$roomCount, Hilt/Dagger=$hiltCount)",
          )
        } else {
          emit(BuildStage.ANNOTATION_PROCESSING, "KSP/KAPT processing skipped (disabled by user)")
        }

        // Stage 7: Manifest Merger & Resource Compilation
        coroutineContext.ensureActive()
        val resOutDir = File(workDir, "res_compiled").apply { mkdirs() }
        val manifestFiles =
          modulesToBuild
            .reversed()
            .map { File(it.directory, "src/main/AndroidManifest.xml") }
            .filter { it.exists() }
        val resDirs = buildList {
          add(extraResDir)
          modulesToBuild.forEach { mod ->
            add(File(mod.directory, "src/main/res"))
            flavorObj?.name?.let { fl -> add(File(mod.directory, "src/$fl/res")) }
            add(File(mod.directory, "src/${variant.buildType.id}/res"))
          }
        }
        val nativeAapt2 = ToolchainAssetManager.locateHostOrNativeAapt2(context)
        val resResult =
          resourceCompiler.compileAndLink(
            appNamespace = appModule.namespace,
            applicationId = variant.effectiveApplicationId,
            versionCode = inspection.versionCode,
            versionName = variant.effectiveVersionName,
            minSdk = inspection.minSdk,
            targetSdk = inspection.targetSdk,
            manifestFiles = manifestFiles,
            resDirs = resDirs,
            outDir = resOutDir,
            nativeAapt2 = nativeAapt2,
            sdkJar = unpacked.sdkJar,
            onLog = { logs.add("  $it") },
          )
        emit(
          BuildStage.COMPILE_RESOURCES,
          "Compiled ${resResult.resourceCount} resource(s) (${if (resResult.usedNativeAapt2) "native aapt2" else "Pure-Kotlin AXML/ARSC"})",
        )

        // Stage 8: Compile Kotlin & Java Modules
        coroutineContext.ensureActive()
        val allSources = buildList {
          add(buildConfigFile)
          add(resResult.rJavaFile)
          addAll(kspGeneratedFiles)
          modulesToBuild.forEach { mod ->
            addAll(collectModuleSources(mod, flavorObj?.name, variant.buildType.id))
          }
        }
        val classesDir = File(workDir, "classes").apply { mkdirs() }
        val classpath = buildList {
          unpacked.sdkJar?.let { add(it) }
          addAll(unpacked.libraryZips.values)
        }
        val compileRes =
          bytecodeAndDexEngine.compileSources(
            sourceFiles = allSources,
            classpathJars = classpath,
            classesOutDir = classesDir,
            onLog = { logs.add("  $it") },
          )
        emit(
          BuildStage.COMPILE_SOURCES,
          "Compiled ${compileRes.classFiles.size} class(es) across ${modulesToBuild.size} module(s)",
        )

        // Stage 9: DEX Conversion & R8 Shrink/Minify
        coroutineContext.ensureActive()
        val dexDir = File(workDir, "dex").apply { mkdirs() }
        val effectiveR8 =
          request.r8ShrinkEnabled && request.buildType == BuildTypeOption.RELEASE
        val combinedProguard =
          (inspection.proguardRulesText + "\n" + request.customProguardRules).trim()
        val dexRes =
          bytecodeAndDexEngine.dexAndShrink(
            classFiles = compileRes.classFiles,
            classesRootDir = compileRes.classesDir,
            sdkJar = unpacked.sdkJar,
            r8Enabled = effectiveR8,
            proguardRules = combinedProguard,
            manifestXml = resResult.mergedManifestXml.readText(),
            outDir = dexDir,
            onLog = { logs.add("  $it") },
          )
        emit(
          BuildStage.DEX_AND_R8_SHRINK,
          if (effectiveR8) {
            "R8 shrunk ${dexRes.preShrinkBytes} -> ${dexRes.postShrinkBytes} B (${dexRes.dexFiles.size} dex)"
          } else {
            "DEX ready (${dexRes.dexFiles.size} dex, ${dexRes.postShrinkBytes} B)"
          },
        )

        // Stage 10: Package & Zipalign APK
        coroutineContext.ensureActive()
        val safeProjName =
          inspection.projectName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "App" }
        val alignedApk = File(workDir, "${safeProjName}-${variant.name}-aligned.apk")
        apkSigner.packageAndZipalign(
          binaryManifest = resResult.binaryManifestFile,
          resourcesArsc = resResult.resourcesArscFile,
          dexFiles = dexRes.dexFiles,
          resFiles = resResult.compiledResFiles,
          alignedApkOut = alignedApk,
        )
        emit(
          BuildStage.PACKAGE_ZIPALIGN,
          "Packaged & zipaligned APK (${alignedApk.length() / 1024} KB, 4/4096-byte aligned)",
        )

        // Stage 11: Sign (v1+v2+v3) & Bundle APK-Only Outputs
        coroutineContext.ensureActive()
        request.outputDirectory.mkdirs()
        val finalSignedApk =
          File(request.outputDirectory, "${safeProjName}-${variant.name}-signed.apk")
        val signedInfo =
          apkSigner.signAndVerifyApk(
            alignedUnsignedApk = alignedApk,
            signedApkOut = finalSignedApk,
            keystoreConfig = request.keystoreConfig,
          )
        val durationMs = System.currentTimeMillis() - startMs
        val bundled =
          bundlePackager.packageOutputs(
            projectName = inspection.projectName,
            applicationId = variant.effectiveApplicationId,
            variantName = variant.name,
            signedApk = finalSignedApk,
            mappingFile = dexRes.mappingFile,
            r8Enabled = effectiveR8,
            kspEnabled = request.kspEnabled,
            modulesBuilt = modulesToBuild.size,
            generatedKspFiles = kspGeneratedFiles.size,
            signatureScheme = signedInfo.schemeSummary,
            signerSubject = signedInfo.subjectDn,
            durationMs = durationMs,
            logs = logs,
            outputDir = request.outputDirectory,
          )
        emit(
          BuildStage.SIGN_AND_BUNDLE,
          "Signed (${signedInfo.schemeSummary}) & verified ${finalSignedApk.name} (${finalSignedApk.length() / 1024} KB)",
        )

        BuildResult.Success(
          projectName = inspection.projectName,
          applicationId = variant.effectiveApplicationId,
          variantName = variant.name,
          signedApkFile = finalSignedApk,
          outputBundleZip = bundled.bundleZipFile,
          reportFile = bundled.reportJsonFile,
          mappingFile = dexRes.mappingFile?.takeIf { it.exists() }?.let { mf ->
            val copied = File(request.outputDirectory, "${safeProjName}-${variant.name}-mapping.txt")
            mf.copyTo(copied, overwrite = true)
            copied
          },
          apkSizeBytes = finalSignedApk.length(),
          preShrinkBytes = dexRes.preShrinkBytes,
          postShrinkBytes = dexRes.postShrinkBytes,
          sha256Apk = signedInfo.sha256,
          signatureScheme = signedInfo.schemeSummary,
          signerSubject = signedInfo.subjectDn,
          durationMs = System.currentTimeMillis() - startMs,
          modulesBuilt = modulesToBuild.size,
          generatedKspFiles = kspGeneratedFiles.size,
          logs = logs.toList(),
        )
        } catch (ce: CancellationException) {
          throw ce
        } catch (t: Throwable) {
          val msg = t.message ?: t::class.java.simpleName
          val failedAt = currentStageRef.get()
          logs.add("ERROR at ${failedAt.title}: $msg")
          BuildResult.Failed(
            projectName = request.projectName,
            variantName = request.selectedVariant,
            failedStage = failedAt,
            errorMessage = msg,
            durationMs = System.currentTimeMillis() - startMs,
            logs = logs.toList(),
          )
        } finally {
          workDir.deleteRecursively()
        }
      }
    } catch (_: CancellationException) {
      val cancelledAt = currentStageRef.get()
      logs.add("Build cancelled by user at stage ${cancelledAt.title}")
      workDir.deleteRecursively()
      BuildResult.Cancelled(
        projectName = request.projectName,
        variantName = request.selectedVariant,
        cancelledAtStage = cancelledAt,
        durationMs = System.currentTimeMillis() - startMs,
        logs = logs.toList(),
      )
    }
  }

  private fun unzipSafely(zipFile: File, destDir: File) {
    val canonicalDest = destDir.canonicalPath + File.separator
    ZipInputStream(zipFile.inputStream().buffered()).use { zis ->
      val buf = ByteArray(32 * 1024)
      while (true) {
        val entry = zis.nextEntry ?: break
        val outFile = File(destDir, entry.name)
        val canonicalOut = outFile.canonicalPath
        if (!canonicalOut.startsWith(canonicalDest) && canonicalOut != destDir.canonicalPath) {
          throw SecurityException("Blocked zip-slip entry: ${entry.name}")
        }
        if (entry.isDirectory) {
          outFile.mkdirs()
        } else {
          outFile.parentFile?.mkdirs()
          FileOutputStream(outFile).use { fos ->
            while (true) {
              val n = zis.read(buf)
              if (n <= 0) break
              fos.write(buf, 0, n)
            }
          }
        }
        zis.closeEntry()
      }
    }
  }

  private fun resolveProjectRoot(extractDir: File): File {
    val hasDirectGradle =
      File(extractDir, "settings.gradle.kts").exists() ||
        File(extractDir, "settings.gradle").exists() ||
        File(extractDir, "app").exists()
    if (hasDirectGradle) return extractDir
    val dirs = extractDir.listFiles { f -> f.isDirectory && !f.name.startsWith("__MACOSX") }
    if (dirs != null && dirs.size == 1) return dirs[0]
    return extractDir
  }

  private fun collectModuleSources(
    module: GradleModuleInfo,
    flavorName: String?,
    buildType: String,
  ): List<File> {
    val srcRoots = buildList {
      add(File(module.directory, "src/main/java"))
      add(File(module.directory, "src/main/kotlin"))
      flavorName?.let {
        add(File(module.directory, "src/$it/java"))
        add(File(module.directory, "src/$it/kotlin"))
      }
      add(File(module.directory, "src/$buildType/java"))
      add(File(module.directory, "src/$buildType/kotlin"))
    }
    return srcRoots
      .filter { it.exists() }
      .flatMap { root ->
        root.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
      }
  }

  private fun writeBuildConfigJava(
    outDir: File,
    namespace: String,
    applicationId: String,
    buildType: String,
    flavorName: String,
    versionCode: Int,
    versionName: String,
    extraFields: Map<String, Pair<String, String>>,
  ): File {
    val pkgDir = File(outDir, "buildconfig/${namespace.replace('.', '/')}").apply { mkdirs() }
    val f = File(pkgDir, "BuildConfig.java")
    val isDebug = buildType.equals("debug", ignoreCase = true)
    val extraLines =
      extraFields.entries.joinToString("\n") { (name, typeVal) ->
        "    public static final ${typeVal.first} $name = ${typeVal.second};"
      }
    f.writeText(
      """
      package $namespace;

      public final class BuildConfig {
          public static final boolean DEBUG = $isDebug;
          public static final String APPLICATION_ID = "$applicationId";
          public static final String BUILD_TYPE = "$buildType";
          public static final String FLAVOR = "$flavorName";
          public static final int VERSION_CODE = $versionCode;
          public static final String VERSION_NAME = "$versionName";
      $extraLines
      }
      """.trimIndent()
    )
    return f
  }

  private fun writeGoogleServicesXml(resDir: File, gs: GoogleServicesConfig): File {
    val valuesDir = File(resDir, "values").apply { mkdirs() }
    val file = File(valuesDir, "google_services.xml")
    file.writeText(
      """
      <?xml version="1.0" encoding="utf-8"?>
      <resources>
          <string name="google_app_id" translatable="false">${gs.mobilesdkAppId}</string>
          <string name="project_id" translatable="false">${gs.projectId}</string>
          <string name="gcm_defaultSenderId" translatable="false">${gs.projectNumber}</string>
          <string name="google_api_key" translatable="false">${gs.apiKey}</string>
          <string name="google_storage_bucket" translatable="false">${gs.storageBucket}</string>
          <string name="default_web_client_id" translatable="false">${gs.defaultWebClientId}</string>
      </resources>
      """.trimIndent()
    )
    return file
  }
}
