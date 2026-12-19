package com.example.engine.compiler

import com.android.tools.r8.CompilationMode
import com.android.tools.r8.D8
import com.android.tools.r8.D8Command
import com.android.tools.r8.Diagnostic
import com.android.tools.r8.DiagnosticsHandler
import com.android.tools.r8.OutputMode
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.model.BuildOptions
import com.example.model.BuildStage
import com.example.model.DetectedProjectInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.eclipse.jdt.internal.compiler.batch.Main
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.PrintStream
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Pure on-device offline compiler pipeline:
 * AAPT2 (nativeLibraryDir Bionic/static ELF) -> K2JVMCompiler (Kotlin) -> ECJ (Java) -> D8 (DEX)
 * -> 4-byte aligned Debug & Release APKs.
 */
class InProcessAndroidCompiler {

    companion object {
        /** Target stack size for K2JVMCompiler and Eclipse ECJ threads (256 MB). */
        const val COMPILER_STACK_SIZE_BYTES = 256L * 1024L * 1024L
        private val FALLBACK_STACK_SIZES_BYTES = longArrayOf(
            COMPILER_STACK_SIZE_BYTES,
            64L * 1024L * 1024L,
            16L * 1024L * 1024L
        )
        const val COMPILER_LOG_PREVIEW_LINES = 120
        const val BUNDLED_COMPOSE_PLUGIN_VERSION = "2.4.21"
        const val DEFAULT_JVM_TARGET = "11"
    }

    internal data class ComposePluginMatch(
        val jar: File,
        val version: String,
        val isFallbackMismatch: Boolean
    )

    data class NativeCompilationResult(
        val success: Boolean,
        val failedStage: BuildStage? = null,
        val errorMessage: String? = null,
        val unsignedDebugApk: File? = null,
        val unsignedReleaseApk: File? = null,
        val unsignedReleaseAab: File? = null,
        val compilerLogFiles: Map<String, File> = emptyMap(),
        val usedDebugDexFallbackForRelease: Boolean = false,
        val releaseDexWarning: String? = null,
        val aabWarning: String? = null
    )

    suspend fun compileProject(
        projectInfo: DetectedProjectInfo,
        dependencyBundle: OfflineDependencyResolver.InProcessDependencyBundle,
        androidJar: File,
        aapt2Executable: File,
        zipalignExecutable: File?,
        workDir: File,
        options: BuildOptions,
        onStageStart: (BuildStage, String) -> Unit,
        onStageDone: (BuildStage, String) -> Unit,
        onLogLine: (String) -> Unit,
        m2RepositoryDir: File? = null,
        persistentLogsDir: File? = null
    ): NativeCompilationResult {
        val projectRoot = File(projectInfo.projectRootPath)
        val moduleDir = projectInfo.appModuleName?.let { File(projectRoot, it) } ?: File(projectRoot, "app")
        val compileRoot = File(workDir, "native_compile").apply {
            deleteRecursively()
            mkdirs()
        }
        val logsDir = (persistentLogsDir ?: File(compileRoot, "logs")).apply { mkdirs() }
        val savedLogFiles = linkedMapOf<String, File>()

        val effectiveNamespace = projectInfo.namespace
            ?: projectInfo.applicationId
            ?: "com.example.compiled"
        val effectiveAppId = projectInfo.applicationId ?: effectiveNamespace
        val minSdk = (projectInfo.minSdk ?: 24).coerceAtLeast(21)
        val targetSdk = (projectInfo.targetSdk ?: 35).coerceAtLeast(minSdk)
        val effectiveJvmTarget = normalizeJvmTarget(projectInfo.jvmTarget)
        val effectiveEcjLevel = toEcjLevelFlag(effectiveJvmTarget)
        onLogLine("Compiler target: jvm-target=$effectiveJvmTarget (project config: ${projectInfo.jvmTarget ?: "unspecified, default 11"})")

        // Stage 6: Resource Compilation via AAPT2
        onStageStart(BuildStage.RESOURCE_COMPILATION, "Compiling XML resources and AndroidManifest.xml with AAPT2…")
        val resFlatDir = File(compileRoot, "res_flat").apply { mkdirs() }
        val genJavaDir = File(compileRoot, "gen_src").apply { mkdirs() }
        val resourcesApk = File(compileRoot, "resources.apk")
        val aapt2LogBuilder = StringBuilder()

        val manifestFile = listOf(
            File(moduleDir, "src/main/AndroidManifest.xml"),
            File(projectRoot, "src/main/AndroidManifest.xml"),
            File(projectRoot, "AndroidManifest.xml")
        ).firstOrNull { it.isFile }
            ?: return failure(
                BuildStage.RESOURCE_COMPILATION,
                "Primary AndroidManifest.xml not found.",
                savedLogFiles
            )

        val stagedManifest = File(compileRoot, "AndroidManifest_staged.xml")
        prepareStagedManifest(manifestFile, stagedManifest, effectiveNamespace, effectiveAppId)

        val compiledResArchives = mutableListOf<File>()
        val extraPackages = linkedSetOf<String>()

        // Compile AAR resources first (overlays)
        dependencyBundle.aarResources.forEachIndexed { index, aarRes ->
            currentCoroutineContext().ensureActive()
            if (!aarRes.packageName.isNullOrBlank()) {
                extraPackages.add(aarRes.packageName)
            }
            val aarFlatZip = File(resFlatDir, "aar_$index.zip")
            val (ok, log) = runExec(
                aapt2Executable,
                listOf("compile", "--dir", aarRes.resDir.absolutePath, "-o", aarFlatZip.absolutePath),
                compileRoot
            )
            if (log.isNotBlank()) aapt2LogBuilder.appendLine("--- aar_$index ---").appendLine(log)
            if (!ok) {
                val aaptLogFile = saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
                emitLogWithLimit("aapt2", log, aaptLogFile, onLogLine)
                return failure(
                    BuildStage.RESOURCE_COMPILATION,
                    "AAPT2 failed compiling AAR resources: ${extractPrimaryError(log, "AAPT2 error")}",
                    savedLogFiles
                )
            }
            if (aarFlatZip.isFile) compiledResArchives.add(aarFlatZip)
        }

        val extraModuleDirs = projectInfo.modules
            .map { mod -> File(projectRoot, mod.removePrefix(":").replace(':', File.separatorChar)) }
            .filter { it.isDirectory && it.canonicalPath != moduleDir.canonicalPath && it.canonicalPath != projectRoot.canonicalPath }

        // Compile sub-module res/ before app res/ so app resources override overlays
        extraModuleDirs.forEachIndexed { idx, subDir ->
            val subRes = File(subDir, "src/main/res")
            if (subRes.isDirectory && subRes.listFiles()?.isNotEmpty() == true) {
                currentCoroutineContext().ensureActive()
                val subFlatZip = File(resFlatDir, "submod_${idx}_res.zip")
                val (ok, log) = runExec(
                    aapt2Executable,
                    listOf("compile", "--dir", subRes.absolutePath, "-o", subFlatZip.absolutePath),
                    compileRoot
                )
                if (log.isNotBlank()) aapt2LogBuilder.appendLine("--- submod_${subDir.name} ---").appendLine(log)
                if (!ok) {
                    val aaptLogFile = saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
                    emitLogWithLimit("aapt2", log, aaptLogFile, onLogLine)
                    return failure(
                        BuildStage.RESOURCE_COMPILATION,
                        "AAPT2 compile failed in ${subDir.name}: ${extractPrimaryError(log, "AAPT2 error")}",
                        savedLogFiles
                    )
                }
                if (subFlatZip.isFile) compiledResArchives.add(subFlatZip)
            }
        }

        // Compile app res/
        val appResDir = listOf(
            File(moduleDir, "src/main/res"),
            File(projectRoot, "src/main/res")
        ).firstOrNull { it.isDirectory && it.listFiles()?.isNotEmpty() == true }

        if (appResDir != null) {
            currentCoroutineContext().ensureActive()
            val appFlatZip = File(resFlatDir, "app_res.zip")
            val (ok, log) = runExec(
                aapt2Executable,
                listOf("compile", "--dir", appResDir.absolutePath, "-o", appFlatZip.absolutePath),
                compileRoot
            )
            if (log.isNotBlank()) aapt2LogBuilder.appendLine("--- app_res ---").appendLine(log)
            if (!ok) {
                val aaptLogFile = saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
                emitLogWithLimit("aapt2", log, aaptLogFile, onLogLine)
                return failure(
                    BuildStage.RESOURCE_COMPILATION,
                    "AAPT2 compile failed: ${extractPrimaryError(log, "AAPT2 error")}",
                    savedLogFiles
                )
            }
            if (appFlatZip.isFile) compiledResArchives.add(appFlatZip)
        }

        // Link resources.apk + R.java
        val linkArgs = mutableListOf(
            "link",
            "-I", androidJar.absolutePath,
            "--manifest", stagedManifest.absolutePath,
            "-o", resourcesApk.absolutePath,
            "--java", genJavaDir.absolutePath,
            "--min-sdk-version", minSdk.toString(),
            "--target-sdk-version", targetSdk.toString(),
            "--version-code", (projectInfo.versionCode ?: 1).toString(),
            "--version-name", projectInfo.versionName ?: "1.0",
            "--auto-add-overlay"
        )
        extraPackages.remove(effectiveNamespace)
        extraPackages.remove(effectiveAppId)
        if (extraPackages.isNotEmpty()) {
            linkArgs.add("--extra-packages")
            linkArgs.add(extraPackages.joinToString(":"))
        }
        if (effectiveAppId != effectiveNamespace) {
            linkArgs.add("--rename-manifest-package")
            linkArgs.add(effectiveAppId)
            // Keep R.java in the source namespace so `R.xxx` references in app code still resolve.
            linkArgs.add("--custom-package")
            linkArgs.add(effectiveNamespace)
        }
        compiledResArchives.forEach { linkArgs.add(it.absolutePath) }

        currentCoroutineContext().ensureActive()
        val (linkOk, linkLog) = runExec(aapt2Executable, linkArgs, compileRoot)
        if (linkLog.isNotBlank()) aapt2LogBuilder.appendLine("--- aapt2 link ---").appendLine(linkLog)
        if (aapt2LogBuilder.isNotEmpty()) {
            saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
        }
        if (!linkOk || !resourcesApk.isFile) {
            val aaptLogFile = saveLogFile(logsDir, "aapt2.log", aapt2LogBuilder.toString(), savedLogFiles)
            emitLogWithLimit("aapt2-link", linkLog, aaptLogFile, onLogLine)
            return failure(
                BuildStage.RESOURCE_COMPILATION,
                "AAPT2 link failed: ${extractPrimaryError(linkLog, "unknown error")}",
                savedLogFiles
            )
        }
        onLogLine("AAPT2 linked resources.apk (${resourcesApk.length() / 1024} KB) and generated R.java")

        // Also link proto-format resources for real Android App Bundle (.aab) generation
        val resourcesProtoApk = File(compileRoot, "resources_proto.apk")
        var aabWarning: String? = null
        val protoLinkArgs = if (options.buildReleaseAab) {
            buildList {
                add("link")
                add("--proto-format")
                add("-I")
                add(androidJar.absolutePath)
                add("--manifest")
                add(stagedManifest.absolutePath)
                add("-o")
                add(resourcesProtoApk.absolutePath)
                add("--min-sdk-version")
                add(minSdk.toString())
                add("--target-sdk-version")
                add(targetSdk.toString())
                add("--version-code")
                add((projectInfo.versionCode ?: 1).toString())
                add("--version-name")
                add(projectInfo.versionName ?: "1.0")
                add("--auto-add-overlay")
                if (extraPackages.isNotEmpty()) {
                    add("--extra-packages")
                    add(extraPackages.joinToString(":"))
                }
                if (effectiveAppId != effectiveNamespace) {
                    add("--rename-manifest-package")
                    add(effectiveAppId)
                    add("--custom-package")
                    add(effectiveNamespace)
                }
                compiledResArchives.forEach { add(it.absolutePath) }
            }
        } else {
            emptyList()
        }
        val protoReady = if (options.buildReleaseAab) {
            currentCoroutineContext().ensureActive()
            val (pOk, pLog) = runExec(aapt2Executable, protoLinkArgs, compileRoot)
            if (pLog.isNotBlank()) {
                saveLogFile(logsDir, "aapt2_proto.log", pLog, savedLogFiles)
            }
            if (!pOk || !resourcesProtoApk.isFile) {
                val errDetail = extractPrimaryError(pLog, "aapt2 --proto-format failed")
                aabWarning = "AAB proto resource link failed: $errDetail"
                onLogLine("[aab-WARN] $aabWarning")
                false
            } else {
                onLogLine("AAPT2 linked proto-format resources_proto.apk (${resourcesProtoApk.length() / 1024} KB) for AAB")
                true
            }
        } else {
            false
        }
        onStageDone(BuildStage.RESOURCE_COMPILATION, "Compiled resources.arsc, R.java${if (protoReady) " & proto AAB resources" else ""} via AAPT2")

        // Generate non-inlined BuildConfig.java (shared compile placeholder; Debug & Release variants get
        // separate compiled BuildConfig.class files before D8 so BuildConfig.DEBUG & BUILD_TYPE stay accurate).
        val wantDebugApk = options.buildDebugApk || (!options.buildReleaseApk && !options.buildReleaseAab)
        val wantReleaseVariant = options.buildReleaseApk || options.buildReleaseAab
        val wantReleaseApk = options.buildReleaseApk
        val generatedBuildConfigFile = generateBuildConfigJava(
            genJavaDir = genJavaDir,
            namespace = effectiveNamespace,
            applicationId = effectiveAppId,
            isDebug = wantDebugApk,
            versionCode = projectInfo.versionCode ?: 1,
            versionName = projectInfo.versionName ?: "1.0"
        )

        // Stage 7: Kotlin & Java Compilation (on dedicated 256 MB stack thread)
        onStageStart(BuildStage.KOTLIN_JAVA_COMPILATION, "Compiling Kotlin (.kt) and Java (.java) sources on-device…")
        val classesDir = File(compileRoot, "classes").apply { mkdirs() }

        val srcRoots = buildList {
            add(File(moduleDir, "src/main/java"))
            add(File(moduleDir, "src/main/kotlin"))
            extraModuleDirs.forEach { subDir ->
                add(File(subDir, "src/main/java"))
                add(File(subDir, "src/main/kotlin"))
            }
            add(File(projectRoot, "src/main/java"))
            add(File(projectRoot, "src/main/kotlin"))
        }.filter { it.isDirectory }.distinctBy { it.canonicalPath }

        val kotlinFiles = srcRoots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension.equals("kt", ignoreCase = true) }.toList()
        }.distinctBy { it.canonicalPath }

        val userJavaFiles = srcRoots.flatMap { root ->
            root.walkTopDown().filter { it.isFile && it.extension.equals("java", ignoreCase = true) }.toList()
        }.distinctBy { it.canonicalPath }

        val generatedJavaFiles = genJavaDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("java", ignoreCase = true) }
            .toList()

        val allJavaFiles = (generatedJavaFiles + userJavaFiles).distinctBy { it.canonicalPath }
        val compileClasspath = (listOf(androidJar) + dependencyBundle.classpathJars).distinctBy { it.canonicalPath }

        // 7a. Kotlin Compiler (K2JVMCompiler on 256 MB stack thread)
        if (kotlinFiles.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            onLogLine("Running K2JVMCompiler on ${kotlinFiles.size} Kotlin source(s)…")
            val compilerTmp = File(compileRoot, "tmp").apply { mkdirs() }
            mapOf(
                "kotlin.environment.keepalive" to "false",
                "idea.use.native.fs.for.win" to "false",
                "jna.nosys" to "true",
                "jna.nounpack" to "true",
                "idea.ignore.disabled.plugins" to "true",
                "java.awt.headless" to "true",
                "kotlin.colors.enabled" to "false",
                "idea.io.use.nio2" to "true",
                "java.io.tmpdir" to compilerTmp.absolutePath,
                "idea.home.path" to compileRoot.absolutePath
            ).forEach { (k, v) -> runCatching { System.setProperty(k, v) } }
            val userHome = runCatching { System.getProperty("user.home") }.getOrNull()
            if (userHome.isNullOrBlank() || userHome == "/") {
                runCatching { System.setProperty("user.home", compileRoot.absolutePath) }
            }

            val kotlincOut = ByteArrayOutputStream()
            val composeMatch = if (projectInfo.usesCompose) {
                findComposeCompilerPlugin(m2RepositoryDir, projectInfo.kotlinPluginVersion)
            } else {
                null
            }
            val composePlugin = if (projectInfo.usesCompose) {
                composeMatch?.jar ?: createBundledComposeServiceJar(compilerTmp)
            } else {
                null
            }
            if (projectInfo.usesCompose) {
                if (composePlugin != null) {
                    if (composeMatch != null) {
                        onLogLine("Compose compiler plugin: ${composeMatch.jar.name} (version ${composeMatch.version})")
                        if (composeMatch.isFallbackMismatch) {
                            onLogLine(
                                "[compose-WARN] Project specifies Kotlin ${projectInfo.kotlinPluginVersion}, " +
                                    "but offline repo does not contain a matching Compose compiler plugin; " +
                                    "falling back to bundled version ${composeMatch.version}."
                            )
                        }
                    } else {
                        onLogLine("Compose compiler plugin: ${composePlugin.name} (bundled service jar)")
                        if (!projectInfo.kotlinPluginVersion.isNullOrBlank() &&
                            projectInfo.kotlinPluginVersion != BUNDLED_COMPOSE_PLUGIN_VERSION
                        ) {
                            onLogLine(
                                "[compose-WARN] Project specifies Kotlin ${projectInfo.kotlinPluginVersion}; " +
                                    "using bundled Compose plugin ($BUNDLED_COMPOSE_PLUGIN_VERSION)."
                            )
                        }
                    }
                } else {
                    return failure(
                        BuildStage.KOTLIN_JAVA_COMPILATION,
                        "Compose compiler plugin could not be initialized.",
                        savedLogFiles
                    )
                }
            }
            val kotlincArgs = mutableListOf(
                "-no-jdk",
                "-no-stdlib",
                "-jvm-target", effectiveJvmTarget,
                "-module-name", projectInfo.appModuleName ?: "app",
                "-classpath", compileClasspath.joinToString(File.pathSeparator),
                "-d", classesDir.absolutePath
            ).apply {
                composePlugin?.let { add("-Xplugin=${it.absolutePath}") }
                addAll(kotlinFiles.map { it.absolutePath })
                addAll(allJavaFiles.map { it.absolutePath })
            }

            val exitCode = try {
                runOnLargeStackThread(
                    threadName = "zip2apk-kotlinc-256m",
                    onLogLine = onLogLine
                ) {
                    PrintStream(kotlincOut, true, "UTF-8").use { ps ->
                        withCompilerClassLoader {
                            K2JVMCompiler().exec(ps, *kotlincArgs.toTypedArray())
                        }
                    }
                }
            } catch (t: Throwable) {
                val partialLog = kotlincOut.toString("UTF-8").trim()
                val fullTrace = formatThrowableDetail(t)
                val combinedLog = buildString {
                    if (partialLog.isNotBlank()) {
                        appendLine("=== kotlinc stdout/stderr ===")
                        appendLine(partialLog)
                        appendLine()
                    }
                    appendLine("=== Uncaught Exception / Root Cause ===")
                    appendLine(fullTrace)
                }
                val logFile = saveLogFile(logsDir, "kotlinc.log", combinedLog, savedLogFiles)
                val rootSummary = extractRootCauseSummary(t)
                emitLogWithLimit("kotlinc-error", combinedLog, logFile, onLogLine)
                onLogLine("Full Kotlin compiler log saved: ${logFile.absolutePath}")
                return failure(
                    BuildStage.KOTLIN_JAVA_COMPILATION,
                    "Kotlin compiler crashed on device: $rootSummary (full log: ${logFile.name})",
                    savedLogFiles
                )
            }

            val kotlincLog = kotlincOut.toString("UTF-8").trim()
            val kotlincLogFile = if (kotlincLog.isNotBlank()) {
                saveLogFile(logsDir, "kotlinc.log", kotlincLog, savedLogFiles)
            } else null

            if (kotlincLog.isNotBlank()) {
                emitLogWithLimit("kotlinc", kotlincLog, kotlincLogFile, onLogLine)
                onLogLine("Full Kotlin compiler log saved: ${kotlincLogFile?.absolutePath}")
            }
            if (exitCode.code != 0) {
                val primaryErr = extractPrimaryError(
                    kotlincLog,
                    "Kotlin compilation exited with ${exitCode.name}"
                )
                val suffix = kotlincLogFile?.let { " (full log: ${it.name})" }.orEmpty()
                return failure(
                    BuildStage.KOTLIN_JAVA_COMPILATION,
                    "$primaryErr$suffix",
                    savedLogFiles
                )
            }
        }

        // 7b. Java Compiler (Eclipse ECJ on 256 MB stack thread)
        if (allJavaFiles.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            onLogLine("Running Eclipse ECJ on ${allJavaFiles.size} Java source(s) (incl. R.java & BuildConfig.java)…")
            val ecjOut = StringWriter()
            val ecjErr = StringWriter()
            val javaCp = (listOf(androidJar, classesDir) + dependencyBundle.classpathJars).distinctBy { it.canonicalPath }
            val ecjArgs = mutableListOf(
                effectiveEcjLevel,
                "-nowarn",
                "-proc:none",
                "-encoding", "UTF-8",
                "-classpath", javaCp.joinToString(File.pathSeparator),
                "-d", classesDir.absolutePath
            ).apply {
                addAll(allJavaFiles.map { it.absolutePath })
            }

            val ecjOk = try {
                runOnLargeStackThread(
                    threadName = "zip2apk-ecj-256m",
                    onLogLine = onLogLine
                ) {
                    withCompilerClassLoader {
                        Main.compile(
                            ecjArgs.toTypedArray(),
                            PrintWriter(ecjOut),
                            PrintWriter(ecjErr),
                            null
                        )
                    }
                }
            } catch (t: Throwable) {
                val partialErr = buildString {
                    val outText = ecjOut.toString().trim()
                    val errText = ecjErr.toString().trim()
                    if (outText.isNotBlank()) appendLine("=== ecj stdout ===").appendLine(outText)
                    if (errText.isNotBlank()) appendLine("=== ecj stderr ===").appendLine(errText)
                    appendLine("=== Uncaught Exception / Root Cause ===")
                    appendLine(formatThrowableDetail(t))
                }
                val logFile = saveLogFile(logsDir, "ecj.log", partialErr, savedLogFiles)
                val rootSummary = extractRootCauseSummary(t)
                emitLogWithLimit("ecj-error", partialErr, logFile, onLogLine)
                onLogLine("Full ECJ compiler log saved: ${logFile.absolutePath}")
                return failure(
                    BuildStage.KOTLIN_JAVA_COMPILATION,
                    "Java ECJ compiler crashed on device: $rootSummary (full log: ${logFile.name})",
                    savedLogFiles
                )
            }

            val combinedEcj = buildString {
                val errText = ecjErr.toString().trim()
                val outText = ecjOut.toString().trim()
                if (errText.isNotBlank()) appendLine(errText)
                if (outText.isNotBlank()) {
                    if (isNotEmpty()) appendLine("--- stdout ---")
                    appendLine(outText)
                }
            }.trim()

            val ecjLogFile = if (combinedEcj.isNotBlank()) {
                saveLogFile(logsDir, "ecj.log", combinedEcj, savedLogFiles)
            } else null

            if (combinedEcj.isNotBlank()) {
                emitLogWithLimit("ecj", combinedEcj, ecjLogFile, onLogLine)
            }
            if (!ecjOk) {
                val primaryErr = extractPrimaryError(combinedEcj, "Java ECJ compilation failed.")
                val suffix = ecjLogFile?.let { " (full log: ${it.name})" }.orEmpty()
                return failure(
                    BuildStage.KOTLIN_JAVA_COMPILATION,
                    "$primaryErr$suffix",
                    savedLogFiles
                )
            }
        }

        val compiledClassFiles = classesDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("class", ignoreCase = true) }
            .toList()
        if (compiledClassFiles.isEmpty()) {
            return failure(
                BuildStage.KOTLIN_JAVA_COMPILATION,
                "No .class files produced by Kotlin/Java compilers.",
                savedLogFiles
            )
        }
        // Compile variant-specific BuildConfig.class files so Debug and Release APKs have accurate
        // BuildConfig.DEBUG and BuildConfig.BUILD_TYPE values instead of sharing one class.
        val buildConfigRelPath = "${effectiveNamespace.replace('.', File.separatorChar)}${File.separator}BuildConfig.class"
        val buildConfigInnerPrefix = "${effectiveNamespace.replace('.', File.separatorChar)}${File.separator}BuildConfig$"
        val baseCompiledClasses = if (generatedBuildConfigFile != null) {
            compiledClassFiles.filterNot { classFile ->
                val rel = classFile.relativeTo(classesDir).path
                rel == buildConfigRelPath || rel.startsWith(buildConfigInnerPrefix)
            }
        } else {
            compiledClassFiles
        }

        val debugBuildConfigClasses = if (generatedBuildConfigFile != null && wantDebugApk) {
            compileVariantBuildConfig(
                compileRoot = compileRoot,
                variantName = "debug",
                isDebug = true,
                namespace = effectiveNamespace,
                applicationId = effectiveAppId,
                versionCode = projectInfo.versionCode ?: 1,
                versionName = projectInfo.versionName ?: "1.0",
                ecjLevel = effectiveEcjLevel,
                androidJar = androidJar,
                onLogLine = onLogLine
            )
        } else emptyList()

        val releaseBuildConfigClasses = if (generatedBuildConfigFile != null && wantReleaseVariant) {
            compileVariantBuildConfig(
                compileRoot = compileRoot,
                variantName = "release",
                isDebug = false,
                namespace = effectiveNamespace,
                applicationId = effectiveAppId,
                versionCode = projectInfo.versionCode ?: 1,
                versionName = projectInfo.versionName ?: "1.0",
                ecjLevel = effectiveEcjLevel,
                androidJar = androidJar,
                onLogLine = onLogLine
            )
        } else emptyList()

        if (generatedBuildConfigFile != null) {
            val parts = buildList {
                if (debugBuildConfigClasses.isNotEmpty()) add("debug (DEBUG=true, BUILD_TYPE=debug)")
                if (releaseBuildConfigClasses.isNotEmpty()) add("release (DEBUG=false, BUILD_TYPE=release)")
            }
            if (parts.isNotEmpty()) {
                onLogLine("Variant BuildConfig.class prepared: ${parts.joinToString(" & ")}")
            }
        }

        onStageDone(BuildStage.KOTLIN_JAVA_COMPILATION, "Compiled ${compiledClassFiles.size} JVM .class file(s)")

        // Stage 8: DEX Generation via in-process D8
        System.gc()
        onStageStart(BuildStage.DEX_GENERATION, "Translating bytecode to classes.dex via in-process D8…")
        currentCoroutineContext().ensureActive()

        val dexDebugDir = File(compileRoot, "dex_debug").apply { mkdirs() }
        val sharedDepPaths: List<Path> = dependencyBundle.classpathJars.map { it.toPath() }
        val debugProgramPaths: List<Path> = (
            baseCompiledClasses.map { it.toPath() } +
                debugBuildConfigClasses.ifEmpty {
                    compiledClassFiles.filter {
                        val rel = it.relativeTo(classesDir).path
                        rel == buildConfigRelPath || rel.startsWith(buildConfigInnerPrefix)
                    }
                }.map { it.toPath() } +
                sharedDepPaths
            ).distinct()
        val releaseProgramPaths: List<Path> = (
            baseCompiledClasses.map { it.toPath() } +
                releaseBuildConfigClasses.ifEmpty {
                    compiledClassFiles.filter {
                        val rel = it.relativeTo(classesDir).path
                        rel == buildConfigRelPath || rel.startsWith(buildConfigInnerPrefix)
                    }
                }.map { it.toPath() } +
                sharedDepPaths
            ).distinct()

        val debugD8Errors = mutableListOf<String>()
        val debugDiagnosticsHandler = object : DiagnosticsHandler {
            override fun error(error: Diagnostic) {
                val msg = error.diagnosticMessage
                debugD8Errors.add(msg)
                onLogLine("[d8-debug-error] $msg")
            }

            override fun warning(warning: Diagnostic) {
                // Keep log concise
            }
        }

        try {
            val d8DebugCmd = D8Command.builder(debugDiagnosticsHandler)
                .setMinApiLevel(minSdk)
                .setMode(CompilationMode.DEBUG)
                .addLibraryFiles(androidJar.toPath())
                .addProgramFiles(debugProgramPaths)
                .setOutput(dexDebugDir.toPath(), OutputMode.DexIndexed)
                .build()
            withCompilerClassLoader {
                D8.run(d8DebugCmd)
            }
        } catch (t: Throwable) {
            val fullTrace = buildString {
                if (debugD8Errors.isNotEmpty()) {
                    appendLine("=== D8 Debug Diagnostics ===")
                    debugD8Errors.forEach { appendLine(it) }
                    appendLine()
                }
                appendLine("=== Exception / Root Cause ===")
                appendLine(formatThrowableDetail(t))
            }
            val d8LogFile = saveLogFile(logsDir, "d8_debug.log", fullTrace, savedLogFiles)
            val detail = debugD8Errors.firstOrNull() ?: extractRootCauseSummary(t)
            onLogLine("[d8-debug-error] $detail (full log: ${d8LogFile.absolutePath})")
            return failure(BuildStage.DEX_GENERATION, "D8 Debug DEX failed: $detail", savedLogFiles)
        }

        val debugDexFiles = dexDebugDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dex") }.orEmpty()
        if (debugDexFiles.isEmpty()) {
            return failure(
                BuildStage.DEX_GENERATION,
                "D8 finished without producing classes.dex.",
                savedLogFiles
            )
        }
        onLogLine("Generated ${debugDexFiles.size} Debug DEX file(s): ${debugDexFiles.joinToString { it.name }}")

        // Stage 9: APK Packaging & 4-byte alignment
        onStageStart(BuildStage.APK_PACKAGING, "Packaging unsigned APK & aligning ZIP entries…")
        currentCoroutineContext().ensureActive()

        val appAssetsDirs = buildList {
            listOf(File(moduleDir, "src/main/assets"), File(projectRoot, "src/main/assets"))
                .firstOrNull { it.isDirectory }
                ?.let { add(it) }
            addAll(dependencyBundle.aarAssetDirs)
        }
        val jniLibDirs = buildList {
            listOf(File(moduleDir, "src/main/jniLibs"), File(projectRoot, "src/main/jniLibs"))
                .firstOrNull { it.isDirectory }
                ?.let { add(it) }
            addAll(dependencyBundle.aarJniDirs)
        }

        val moduleName = projectInfo.appModuleName ?: "app"
        var unsignedDebugApk: File? = null
        var unsignedReleaseApk: File? = null
        var usedDebugDexFallbackForRelease = false
        var releaseDexWarning: String? = null

        if (wantDebugApk) {
            val rawApk = File(compileRoot, "$moduleName-debug-unaligned.apk")
            val alignedApk = File(compileRoot, "$moduleName-debug-unsigned.apk")
            assembleApkArchive(resourcesApk, debugDexFiles, appAssetsDirs, jniLibDirs, rawApk)
            alignApk(rawApk, alignedApk, zipalignExecutable)
            onLogLine("Packaged & 4-byte aligned Debug APK: ${alignedApk.name} (${alignedApk.length() / 1024} KB)")
            unsignedDebugApk = alignedApk
        }

        var unsignedReleaseAab: File? = null
        if (wantReleaseVariant) {
            val dexReleaseDir = File(compileRoot, "dex_release").apply { mkdirs() }
            val releaseD8Errors = mutableListOf<String>()
            val releaseD8Warnings = mutableListOf<String>()
            val releaseDiagnosticsHandler = object : DiagnosticsHandler {
                override fun error(error: Diagnostic) {
                    val msg = error.diagnosticMessage
                    releaseD8Errors.add(msg)
                    onLogLine("[d8-release-error] $msg")
                }

                override fun warning(warning: Diagnostic) {
                    releaseD8Warnings.add(warning.diagnosticMessage)
                }
            }

            val releaseDexOutcome = try {
                val cmd = D8Command.builder(releaseDiagnosticsHandler)
                    .setMinApiLevel(minSdk)
                    .setMode(CompilationMode.RELEASE)
                    .addLibraryFiles(androidJar.toPath())
                    .addProgramFiles(releaseProgramPaths)
                    .setOutput(dexReleaseDir.toPath(), OutputMode.DexIndexed)
                    .build()
                withCompilerClassLoader {
                    D8.run(cmd)
                }
                val produced = dexReleaseDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dex") }.orEmpty()
                if (produced.isEmpty()) {
                    val msg = "Release D8 exited without error but produced no classes*.dex files."
                    Result.failure<List<File>>(IllegalStateException(msg))
                } else {
                    Result.success(produced)
                }
            } catch (t: Throwable) {
                Result.failure(t)
            }

            val releaseDexFiles = releaseDexOutcome.getOrElse { err ->
                usedDebugDexFallbackForRelease = true
                val errSummary = releaseD8Errors.firstOrNull() ?: extractRootCauseSummary(err)
                val fullTrace = buildString {
                    appendLine("=== Release D8 Failure Details ===")
                    if (releaseD8Errors.isNotEmpty()) {
                        appendLine("Diagnostics errors:")
                        releaseD8Errors.forEach { appendLine("  - $it") }
                    }
                    if (releaseD8Warnings.isNotEmpty()) {
                        appendLine("Diagnostics warnings (${releaseD8Warnings.size}):")
                        releaseD8Warnings.take(40).forEach { appendLine("  - $it") }
                    }
                    appendLine()
                    appendLine("Exception / Root Cause:")
                    appendLine(formatThrowableDetail(err))
                }
                val relLogFile = saveLogFile(logsDir, "d8_release.log", fullTrace, savedLogFiles)
                val warningMsg = "Release DEX (D8 RELEASE mode) failed: $errSummary — fell back to Debug DEX (${debugDexFiles.size} file(s)). Full log: ${relLogFile.name}"
                releaseDexWarning = warningMsg
                onLogLine("[d8-release-ERROR] Release D8 failed: $errSummary")
                onLogLine("[d8-release-WARN] Using Debug DEX fallback (${debugDexFiles.joinToString { it.name }}) for Release APK/AAB. Full log saved: ${relLogFile.absolutePath}")
                debugDexFiles
            }

            if (!usedDebugDexFallbackForRelease) {
                onLogLine("Generated ${releaseDexFiles.size} Release DEX file(s): ${releaseDexFiles.joinToString { it.name }}")
            }

            if (wantReleaseApk) {
                val rawRel = File(compileRoot, "$moduleName-release-unaligned.apk")
                val alignedRel = File(compileRoot, "$moduleName-release-unsigned.apk")
                assembleApkArchive(resourcesApk, releaseDexFiles, appAssetsDirs, jniLibDirs, rawRel)
                alignApk(rawRel, alignedRel, zipalignExecutable)
                val modeTag = if (usedDebugDexFallbackForRelease) " (DEBUG DEX fallback!)" else ""
                onLogLine("Packaged & 4-byte aligned Release APK: ${alignedRel.name} (${alignedRel.length() / 1024} KB)$modeTag")
                unsignedReleaseApk = alignedRel
            }

            if (options.buildReleaseAab && protoReady && resourcesProtoApk.isFile) {
                val aabUnsignedFile = File(compileRoot, "$moduleName-release-unsigned.aab")
                try {
                    com.example.engine.aab.LocalAabBuilder().buildUnsignedAab(
                        protoResourcesZip = resourcesProtoApk,
                        dexFiles = releaseDexFiles,
                        assetsDirs = appAssetsDirs,
                        jniLibDirs = jniLibDirs,
                        outputUnsignedAab = aabUnsignedFile
                    )
                    onLogLine("Packaged unsigned Release AAB: ${aabUnsignedFile.name} (${aabUnsignedFile.length() / 1024} KB)")
                    unsignedReleaseAab = aabUnsignedFile
                    if (usedDebugDexFallbackForRelease && aabWarning == null) {
                        aabWarning = "Release AAB used Debug DEX fallback because D8 RELEASE mode failed (see d8_release.log)."
                    }
                } catch (t: Throwable) {
                    val detail = extractRootCauseSummary(t)
                    val aabLog = saveLogFile(logsDir, "aab.log", formatThrowableDetail(t), savedLogFiles)
                    aabWarning = "Release AAB packaging failed: $detail (full log: ${aabLog.name})"
                    onLogLine("[aab-ERROR] $aabWarning")
                }
            }
        }

        val dexStageDetail = if (usedDebugDexFallbackForRelease) {
            "Debug DEX (${debugDexFiles.size} file(s)); Release D8 failed — used Debug DEX fallback (see log)"
        } else {
            "Generated ${debugDexFiles.size} classes*.dex file(s)"
        }
        onStageDone(BuildStage.DEX_GENERATION, dexStageDetail)
        val pkgSummary = buildList {
            if (unsignedDebugApk != null) add("Debug APK")
            if (unsignedReleaseApk != null) add("Release APK")
            if (unsignedReleaseAab != null) add("Release AAB")
        }.joinToString(" + ").ifBlank { "APK archive" }
        onStageDone(BuildStage.APK_PACKAGING, "Packaged $pkgSummary")

        return NativeCompilationResult(
            success = true,
            unsignedDebugApk = unsignedDebugApk,
            unsignedReleaseApk = unsignedReleaseApk,
            unsignedReleaseAab = unsignedReleaseAab,
            compilerLogFiles = savedLogFiles,
            usedDebugDexFallbackForRelease = usedDebugDexFallbackForRelease,
            releaseDexWarning = releaseDexWarning,
            aabWarning = aabWarning
        )
    }

    /**
     * Executes [block] on a dedicated worker thread with a 256 MB stack (Android ART's default
     * worker stack is ~1 MB, which causes StackOverflowError in K2JVMCompiler and Eclipse ECJ).
     * Falls back to 64 MB -> 16 MB only if the OS refuses to reserve the virtual stack space.
     */
    internal fun <T> runOnLargeStackThread(
        threadName: String,
        preferredStackBytes: Long = COMPILER_STACK_SIZE_BYTES,
        onLogLine: (String) -> Unit = {},
        block: () -> T
    ): T {
        val sizesToTry = buildList {
            add(preferredStackBytes)
            FALLBACK_STACK_SIZES_BYTES.filter { it < preferredStackBytes }.forEach { add(it) }
        }
        val group = ThreadGroup("zip2apk-compiler-group")
        var lastOom: OutOfMemoryError? = null

        for (stackBytes in sizesToTry) {
            var outcome: T? = null
            var failure: Throwable? = null
            val worker = Thread(
                group,
                Runnable {
                    try {
                        outcome = block()
                    } catch (t: Throwable) {
                        failure = t
                    }
                },
                threadName,
                stackBytes
            )
            try {
                worker.start()
            } catch (oom: OutOfMemoryError) {
                lastOom = oom
                val requestedMb = stackBytes / (1024L * 1024L)
                onLogLine("[compiler-thread-WARN] Could not allocate ${requestedMb} MB thread stack (${oom.message ?: "OOM"}); trying smaller stack…")
                continue
            }
            val allocatedMb = stackBytes / (1024L * 1024L)
            onLogLine("Compiler thread '$threadName' started with ${allocatedMb} MB stack")
            worker.join()
            failure?.let { throw it }
            @Suppress("UNCHECKED_CAST")
            return outcome as T
        }

        throw lastOom ?: OutOfMemoryError("Unable to start compiler thread '$threadName'.")
    }

    private fun saveLogFile(
        logsDir: File,
        fileName: String,
        content: String,
        registry: MutableMap<String, File>
    ): File {
        logsDir.mkdirs()
        val file = File(logsDir, fileName)
        runCatching {
            file.writeText(content, StandardCharsets.UTF_8)
            registry[fileName] = file
        }
        return file
    }

    private fun emitLogWithLimit(
        tag: String,
        text: String,
        savedFile: File?,
        onLogLine: (String) -> Unit
    ) {
        val lines = text.lines()
        lines.take(COMPILER_LOG_PREVIEW_LINES).forEach { onLogLine("[$tag] $it") }
        if (lines.size > COMPILER_LOG_PREVIEW_LINES) {
            val remaining = lines.size - COMPILER_LOG_PREVIEW_LINES
            val fileNote = savedFile?.let { "; full log saved to ${it.absolutePath}" }.orEmpty()
            onLogLine("[$tag] ... ($remaining more line(s) not shown$fileNote)")
        }
    }

    internal fun formatOomDetail(t: Throwable): String? {
        val hasOom = buildThrowableChain(t).any { it is OutOfMemoryError }
        if (!hasOom) return null
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
        val maxMb = rt.maxMemory() / (1024L * 1024L)
        return "Low device memory (heap ${usedMb} MB / ${maxMb} MB). Close background apps and retry with a smaller project."
    }

    internal fun extractRootCauseSummary(t: Throwable): String {
        val chain = buildThrowableChain(t)
        val outer = chain.first()
        val root = chain.last()
        val outerDesc = "${outer::class.java.name}: ${outer.message ?: "(no message)"}"
        val base = if (root !== outer) {
            val rootDesc = "${root::class.java.name}: ${root.message ?: "(no message)"}"
            "$outerDesc | Root cause: $rootDesc"
        } else {
            outerDesc
        }
        val oomHint = formatOomDetail(t)
        return if (oomHint != null) "$base — $oomHint" else base
    }

    internal fun formatThrowableDetail(t: Throwable): String = buildString {
        formatOomDetail(t)?.let { appendLine("Memory: $it") }
        val chain = buildThrowableChain(t)
        chain.forEachIndexed { idx, ex ->
            if (idx > 0) append("Caused by: ")
            appendLine("${ex::class.java.name}: ${ex.message ?: "(no message)"}")
            val frameLimit = if (idx == chain.lastIndex) 20 else 10
            ex.stackTrace.take(frameLimit).forEach { frame ->
                appendLine("    at $frame")
            }
            if (ex.stackTrace.size > frameLimit) {
                appendLine("    ... (${ex.stackTrace.size - frameLimit} more frame(s))")
            }
        }
    }

    private fun buildThrowableChain(t: Throwable): List<Throwable> {
        val chain = mutableListOf<Throwable>()
        val seen = java.util.IdentityHashMap<Throwable, Boolean>()
        var current: Throwable? = t
        while (current != null && seen.put(current, true) == null && chain.size < 10) {
            chain.add(current)
            current = current.cause
        }
        return chain
    }

    /**
     * Picks the real diagnostic or exception header + deepest `Caused by:` instead of
     * returning the last line of a stack trace (e.g. `... 12 more` or `Thread.run`).
     */
    internal fun extractPrimaryError(logText: String, fallback: String): String {
        val nonBlank = logText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (nonBlank.isEmpty()) return fallback

        val errorDiagRegex = Regex("""(?<![A-Za-z0-9_])error:\s""", RegexOption.IGNORE_CASE)
        val compilerDiag = nonBlank.firstOrNull { line ->
            !line.startsWith("at ") &&
                !line.startsWith("Caused by:", ignoreCase = true) &&
                (errorDiagRegex.containsMatchIn(line) ||
                    line.startsWith("e: ") ||
                    Regex("""^\d+\.\s+ERROR\s+in\b""").containsMatchIn(line))
        }
        if (compilerDiag != null) return compilerDiag

        val exceptionHeader = nonBlank.firstOrNull { line ->
            !line.startsWith("at ") &&
                !line.startsWith("===") &&
                (line.contains("Exception") || line.contains("Error:") || line.contains("OutOfMemoryError") || line.contains("StackOverflowError"))
        }
        val deepestCause = nonBlank.lastOrNull { it.startsWith("Caused by:", ignoreCase = true) }
        if (exceptionHeader != null) {
            return if (deepestCause != null && deepestCause != exceptionHeader) {
                "$exceptionHeader | $deepestCause"
            } else {
                exceptionHeader
            }
        }

        // Fall back to the first meaningful non-stack-frame line instead of the trailing line
        return nonBlank.firstOrNull { !it.startsWith("at ") && !it.startsWith("... ") }
            ?: nonBlank.first()
    }

    private fun prepareStagedManifest(
        sourceManifest: File,
        destManifest: File,
        namespace: String,
        applicationId: String
    ) {
        var xml = sourceManifest.readText(StandardCharsets.UTF_8)
        // aapt2 does not resolve Gradle manifest placeholders, so do the common ones here.
        xml = xml.replace("\${applicationId}", applicationId)
            .replace("\${packageName}", applicationId)
        val hasManifestPkg = Regex("""<manifest\b[^>]*\bpackage\s*=""").containsMatchIn(xml)
        if (!hasManifestPkg) {
            xml = xml.replaceFirst("<manifest", "<manifest package=\"$namespace\"")
        }
        destManifest.writeText(xml, StandardCharsets.UTF_8)
    }

    internal fun normalizeJvmTarget(raw: String?): String = when (raw?.trim()?.removePrefix("JVM_")) {
        "1.8", "1_8", "8" -> "1.8"
        "11" -> "11"
        "17" -> "17"
        "21" -> "21"
        else -> DEFAULT_JVM_TARGET
    }

    internal fun toEcjLevelFlag(jvmTarget: String): String = when (normalizeJvmTarget(jvmTarget)) {
        "1.8" -> "-1.8"
        "11" -> "-11"
        "17" -> "-17"
        "21" -> "-21"
        else -> "-11"
    }

    internal fun findComposeCompilerPlugin(
        m2RepositoryDir: File?,
        preferredKotlinVersion: String? = null
    ): ComposePluginMatch? {
        val dir = m2RepositoryDir?.let {
            File(it, "org/jetbrains/kotlin/kotlin-compose-compiler-plugin-embeddable")
        } ?: return null
        val versionDirs = dir.listFiles().orEmpty().filter { it.isDirectory }
        if (versionDirs.isEmpty()) return null

        val preferred = preferredKotlinVersion?.trim()?.takeIf { it.isNotEmpty() }
        val preferredDir = preferred?.let { ver -> versionDirs.firstOrNull { it.name == ver } }
        val bundledDir = versionDirs.firstOrNull { it.name == BUNDLED_COMPOSE_PLUGIN_VERSION }
        val remaining = versionDirs
            .filter { it !== preferredDir && it !== bundledDir }
            .sortedByDescending { it.name }
        val orderedDirs = listOfNotNull(preferredDir, bundledDir) + remaining

        return orderedDirs.firstNotNullOfOrNull { ver ->
            val jar = ver.listFiles()?.firstOrNull {
                it.extension == "jar" && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar")
            } ?: return@firstNotNullOfOrNull null
            ComposePluginMatch(
                jar = jar,
                version = ver.name,
                isFallbackMismatch = preferred != null && ver.name != preferred
            )
        }
    }

    /**
     * Generates a lightweight service-descriptor JAR that delegates directly to the
     * Compose compiler plugin classes already bundled into this app's DEX classpath.
     */
    private fun createBundledComposeServiceJar(tmpDir: File): File? {
        return runCatching {
            Class.forName("androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar")
            val serviceJar = File(tmpDir, "bundled-compose-compiler-plugin.jar")
            val services = mapOf(
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CommandLineProcessor" to
                    "androidx.compose.compiler.plugins.kotlin.ComposeCommandLineProcessor\n",
                "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar" to
                    "androidx.compose.compiler.plugins.kotlin.ComposePluginRegistrar\n"
            )
            ZipOutputStream(FileOutputStream(serviceJar)).use { zos ->
                services.forEach { (path, content) ->
                    zos.putNextEntry(ZipEntry(path))
                    zos.write(content.toByteArray(StandardCharsets.UTF_8))
                    zos.closeEntry()
                }
            }
            serviceJar
        }.getOrNull()
    }

    private fun generateBuildConfigJava(
        genJavaDir: File,
        namespace: String,
        applicationId: String,
        isDebug: Boolean,
        versionCode: Int,
        versionName: String
    ): File? {
        val pkgDir = File(genJavaDir, namespace.replace('.', File.separatorChar)).apply { mkdirs() }
        val file = File(pkgDir, "BuildConfig.java")
        if (file.isFile) return null
        writeBuildConfigSource(
            targetFile = file,
            namespace = namespace,
            applicationId = applicationId,
            isDebug = isDebug,
            versionCode = versionCode,
            versionName = versionName
        )
        return file
    }

    internal fun buildBuildConfigSource(
        namespace: String,
        applicationId: String,
        isDebug: Boolean,
        versionCode: Int,
        versionName: String
    ): String {
        val escapedVersion = versionName.replace("\"", "\\\"")
        val escapedAppId = applicationId.replace("\"", "\\\"")
        val buildType = if (isDebug) "debug" else "release"
        // Use Boolean.parseBoolean(...) and new String(...) so neither K2JVMCompiler nor ECJ
        // constant-inlines DEBUG or BUILD_TYPE into callers; that lets Debug & Release APKs swap
        // variant-specific BuildConfig.class safely at DEX time.
        return """
            package $namespace;

            public final class BuildConfig {
              public static final boolean DEBUG = Boolean.parseBoolean("${if (isDebug) "true" else "false"}");
              public static final String APPLICATION_ID = "$escapedAppId";
              public static final String BUILD_TYPE = new String("$buildType");
              public static final int VERSION_CODE = $versionCode;
              public static final String VERSION_NAME = "$escapedVersion";
            }
        """.trimIndent()
    }

    private fun writeBuildConfigSource(
        targetFile: File,
        namespace: String,
        applicationId: String,
        isDebug: Boolean,
        versionCode: Int,
        versionName: String
    ) {
        targetFile.parentFile?.mkdirs()
        targetFile.writeText(
            buildBuildConfigSource(namespace, applicationId, isDebug, versionCode, versionName),
            StandardCharsets.UTF_8
        )
    }

    private fun compileVariantBuildConfig(
        compileRoot: File,
        variantName: String,
        isDebug: Boolean,
        namespace: String,
        applicationId: String,
        versionCode: Int,
        versionName: String,
        ecjLevel: String,
        androidJar: File,
        onLogLine: (String) -> Unit
    ): List<File> {
        val variantSrcDir = File(compileRoot, "gen_bc_$variantName").apply {
            deleteRecursively()
            mkdirs()
        }
        val variantOutDir = File(compileRoot, "classes_bc_$variantName").apply {
            deleteRecursively()
            mkdirs()
        }
        val pkgDir = File(variantSrcDir, namespace.replace('.', File.separatorChar)).apply { mkdirs() }
        val srcFile = File(pkgDir, "BuildConfig.java")
        writeBuildConfigSource(srcFile, namespace, applicationId, isDebug, versionCode, versionName)

        val outWriter = StringWriter()
        val errWriter = StringWriter()
        val ecjArgs = arrayOf(
            ecjLevel,
            "-nowarn",
            "-proc:none",
            "-encoding", "UTF-8",
            "-classpath", androidJar.absolutePath,
            "-d", variantOutDir.absolutePath,
            srcFile.absolutePath
        )
        val ok = try {
            runOnLargeStackThread("zip2apk-bc-$variantName", onLogLine = onLogLine) {
                withCompilerClassLoader {
                    Main.compile(ecjArgs, PrintWriter(outWriter), PrintWriter(errWriter), null)
                }
            }
        } catch (t: Throwable) {
            onLogLine("[buildconfig-WARN] Failed compiling $variantName BuildConfig.java: ${extractRootCauseSummary(t)}")
            false
        }
        if (!ok) {
            val detail = errWriter.toString().trim().ifBlank { outWriter.toString().trim() }
            onLogLine("[buildconfig-WARN] Variant $variantName BuildConfig.class compile failed: ${extractPrimaryError(detail, "ECJ error")}")
            return emptyList()
        }
        return variantOutDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("class", ignoreCase = true) }
            .toList()
    }

    private fun assembleApkArchive(
        resourcesApk: File,
        dexFiles: List<File>,
        assetsDirs: List<File>,
        jniLibDirs: List<File>,
        destApk: File
    ) {
        val written = HashSet<String>()
        ZipOutputStream(FileOutputStream(destApk)).use { zos ->
            ZipFile(resourcesApk).use { resZip ->
                val entries = resZip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory || !written.add(entry.name)) continue
                    val rawBytes = resZip.getInputStream(entry).use { it.readBytes() }
                    val storeUncompressed = entry.name == "resources.arsc" || entry.method == ZipEntry.STORED
                    writeZipBytes(zos, entry.name, rawBytes, storeUncompressed)
                }
            }

            for (dex in dexFiles.sortedBy { it.name }) {
                if (written.add(dex.name)) {
                    writeZipBytes(zos, dex.name, dex.readBytes(), compress = true)
                }
            }

            for (assetsDir in assetsDirs) {
                assetsDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = "assets/" + f.relativeTo(assetsDir).invariantSeparatorsPath
                    if (written.add(rel)) {
                        writeZipBytes(zos, rel, f.readBytes(), compress = true)
                    }
                }
            }

            for (jniDir in jniLibDirs) {
                jniDir.walkTopDown().filter { it.isFile && it.extension.equals("so", ignoreCase = true) }.forEach { f ->
                    val rel = "lib/" + f.relativeTo(jniDir).invariantSeparatorsPath
                    if (written.add(rel)) {
                        writeZipBytes(zos, rel, f.readBytes(), stored = true)
                    }
                }
            }
        }
    }

    private fun alignApk(rawApk: File, destApk: File, zipalignExecutable: File?) {
        if (zipalignExecutable != null && zipalignExecutable.canExecute()) {
            val (ok, _) = runExec(
                zipalignExecutable,
                listOf("-p", "-f", "4", rawApk.absolutePath, destApk.absolutePath),
                rawApk.parentFile ?: File(".")
            )
            if (ok && destApk.isFile && destApk.length() > 0L) {
                rawApk.delete()
                return
            }
        }
        rawApk.copyTo(destApk, overwrite = true)
        rawApk.delete()
    }

    private fun writeZipBytes(
        zos: ZipOutputStream,
        name: String,
        bytes: ByteArray,
        stored: Boolean = false,
        compress: Boolean = !stored
    ) {
        val entry = ZipEntry(name)
        if (stored || !compress) {
            entry.method = ZipEntry.STORED
            entry.size = bytes.size.toLong()
            entry.compressedSize = bytes.size.toLong()
            val crc = CRC32().apply { update(bytes) }
            entry.crc = crc.value
        } else {
            entry.method = ZipEntry.DEFLATED
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun runExec(binary: File, args: List<String>, workDir: File): Pair<Boolean, String> {
        return runCatching {
            val proc = ProcessBuilder(listOf(binary.absolutePath) + args)
                .directory(workDir)
                .redirectErrorStream(true)
                .start()
            val out = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(5, TimeUnit.MINUTES)
            if (!finished) {
                proc.destroyForcibly()
                return@runCatching false to "Process ${binary.name} timed out."
            }
            (proc.exitValue() == 0) to out
        }.getOrElse { err ->
            false to (err.message ?: "Execution failed")
        }
    }

    private inline fun <T> withCompilerClassLoader(block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        val target = InProcessAndroidCompiler::class.java.classLoader
        if (target != null) {
            thread.contextClassLoader = target
        }
        return try {
            block()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    private fun failure(
        stage: BuildStage,
        msg: String,
        logFiles: Map<String, File> = emptyMap()
    ) = NativeCompilationResult(
        success = false,
        failedStage = stage,
        errorMessage = msg,
        compilerLogFiles = logFiles
    )
}
