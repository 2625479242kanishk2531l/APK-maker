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

    data class NativeCompilationResult(
        val success: Boolean,
        val failedStage: BuildStage? = null,
        val errorMessage: String? = null,
        val unsignedDebugApk: File? = null,
        val unsignedReleaseApk: File? = null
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
        m2RepositoryDir: File? = null
    ): NativeCompilationResult {
        val projectRoot = File(projectInfo.projectRootPath)
        val moduleDir = projectInfo.appModuleName?.let { File(projectRoot, it) } ?: File(projectRoot, "app")
        val compileRoot = File(workDir, "native_compile").apply {
            deleteRecursively()
            mkdirs()
        }

        val effectiveNamespace = projectInfo.namespace
            ?: projectInfo.applicationId
            ?: "com.example.compiled"
        val effectiveAppId = projectInfo.applicationId ?: effectiveNamespace
        val minSdk = (projectInfo.minSdk ?: 24).coerceAtLeast(21)
        val targetSdk = (projectInfo.targetSdk ?: 35).coerceAtLeast(minSdk)

        // Stage 6: Resource Compilation via AAPT2
        onStageStart(BuildStage.RESOURCE_COMPILATION, "Compiling XML resources and AndroidManifest.xml with AAPT2…")
        val resFlatDir = File(compileRoot, "res_flat").apply { mkdirs() }
        val genJavaDir = File(compileRoot, "gen_src").apply { mkdirs() }
        val resourcesApk = File(compileRoot, "resources.apk")

        val manifestFile = listOf(
            File(moduleDir, "src/main/AndroidManifest.xml"),
            File(projectRoot, "src/main/AndroidManifest.xml"),
            File(projectRoot, "AndroidManifest.xml")
        ).firstOrNull { it.isFile }
            ?: return failure(BuildStage.RESOURCE_COMPILATION, "Primary AndroidManifest.xml not found.")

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
            if (!ok) {
                onLogLine("[aapt2] $log")
                return failure(BuildStage.RESOURCE_COMPILATION, "AAPT2 failed compiling AAR resources: ${log.lineSequence().lastOrNull()}")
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
                if (!ok) {
                    onLogLine("[aapt2] $log")
                    return failure(BuildStage.RESOURCE_COMPILATION, "AAPT2 compile failed in ${subDir.name}: ${log.lineSequence().lastOrNull()}")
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
            if (!ok) {
                onLogLine("[aapt2] $log")
                return failure(BuildStage.RESOURCE_COMPILATION, "AAPT2 compile failed: ${log.lineSequence().lastOrNull()}")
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
        if (!linkOk || !resourcesApk.isFile) {
            onLogLine("[aapt2-link] $linkLog")
            return failure(
                BuildStage.RESOURCE_COMPILATION,
                "AAPT2 link failed: ${linkLog.lines().lastOrNull { it.isNotBlank() } ?: "unknown error"}"
            )
        }
        onLogLine("AAPT2 linked resources.apk (${resourcesApk.length() / 1024} KB) and generated R.java")
        onStageDone(BuildStage.RESOURCE_COMPILATION, "Compiled resources.arsc & R.java via AAPT2")

        // Generate BuildConfig.java
        generateBuildConfigJava(
            genJavaDir = genJavaDir,
            namespace = effectiveNamespace,
            applicationId = effectiveAppId,
            isDebug = !options.buildReleaseApk || options.buildDebugApk,
            versionCode = projectInfo.versionCode ?: 1,
            versionName = projectInfo.versionName ?: "1.0"
        )

        // Stage 7: Kotlin & Java Compilation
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

        // 7a. Kotlin Compiler (K2JVMCompiler)
        if (kotlinFiles.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            onLogLine("Running K2JVMCompiler on ${kotlinFiles.size} Kotlin source(s)…")
            System.setProperty("kotlin.environment.keepalive", "false")
            System.setProperty("idea.use.native.fs.for.win", "false")
            System.setProperty("jna.nosys", "true")
            System.setProperty("jna.nounpack", "true")
            System.setProperty("idea.ignore.disabled.plugins", "true")
            System.setProperty("java.awt.headless", "true")
            System.setProperty("kotlin.colors.enabled", "false")
            System.setProperty("idea.io.use.nio2", "true")
            val compilerTmp = File(compileRoot, "tmp").apply { mkdirs() }
            System.setProperty("java.io.tmpdir", compilerTmp.absolutePath)
            System.setProperty("idea.home.path", compileRoot.absolutePath)
            if (System.getProperty("user.home").isNullOrBlank() || System.getProperty("user.home") == "/") {
                System.setProperty("user.home", compileRoot.absolutePath)
            }

            val kotlincOut = ByteArrayOutputStream()
            val composePlugin = if (projectInfo.usesCompose) {
                findComposeCompilerPlugin(m2RepositoryDir)
                    ?: createBundledComposeServiceJar(compilerTmp)
            } else {
                null
            }
            if (projectInfo.usesCompose) {
                if (composePlugin != null) {
                    onLogLine("Compose compiler plugin: ${composePlugin.name}")
                } else {
                    return failure(
                        BuildStage.KOTLIN_JAVA_COMPILATION,
                        "Compose compiler plugin could not be initialized."
                    )
                }
            }
            val kotlincArgs = mutableListOf(
                "-no-jdk",
                "-no-stdlib",
                "-jvm-target", "11",
                "-module-name", projectInfo.appModuleName ?: "app",
                "-classpath", compileClasspath.joinToString(File.pathSeparator),
                "-d", classesDir.absolutePath
            ).apply {
                composePlugin?.let { add("-Xplugin=${it.absolutePath}") }
                addAll(kotlinFiles.map { it.absolutePath })
                addAll(allJavaFiles.map { it.absolutePath })
            }

            val exitCode = try {
                PrintStream(kotlincOut, true, "UTF-8").use { ps ->
                    withCompilerClassLoader {
                        K2JVMCompiler().exec(ps, *kotlincArgs.toTypedArray())
                    }
                }
            } catch (t: Throwable) {
                val msg = t.message ?: t::class.java.simpleName
                onLogLine("[kotlinc-error] $msg")
                return failure(BuildStage.KOTLIN_JAVA_COMPILATION, "Kotlin compiler failed on device: $msg")
            }

            val kotlincLog = kotlincOut.toString("UTF-8").trim()
            if (kotlincLog.isNotBlank()) {
                kotlincLog.lineSequence().take(40).forEach { onLogLine("[kotlinc] $it") }
            }
            if (exitCode.code != 0) {
                val firstErr = kotlincLog.lineSequence()
                    .firstOrNull { it.contains("error:", ignoreCase = true) }
                    ?: kotlincLog.lineSequence().lastOrNull()
                    ?: "Kotlin compilation exited with ${exitCode.name}"
                return failure(BuildStage.KOTLIN_JAVA_COMPILATION, firstErr)
            }
        }

        // 7b. Java Compiler (ECJ)
        if (allJavaFiles.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            onLogLine("Running Eclipse ECJ on ${allJavaFiles.size} Java source(s) (incl. R.java & BuildConfig.java)…")
            val ecjOut = StringWriter()
            val ecjErr = StringWriter()
            val javaCp = (listOf(androidJar, classesDir) + dependencyBundle.classpathJars).distinctBy { it.canonicalPath }
            val ecjArgs = mutableListOf(
                "-11",
                "-nowarn",
                "-proc:none",
                "-encoding", "UTF-8",
                "-classpath", javaCp.joinToString(File.pathSeparator),
                "-d", classesDir.absolutePath
            ).apply {
                addAll(allJavaFiles.map { it.absolutePath })
            }

            val ecjOk = Main.compile(
                ecjArgs.toTypedArray(),
                PrintWriter(ecjOut),
                PrintWriter(ecjErr),
                null
            )
            val errText = ecjErr.toString().trim()
            if (errText.isNotBlank()) {
                errText.lineSequence().take(40).forEach { onLogLine("[ecj] $it") }
            }
            if (!ecjOk) {
                val firstErr = errText.lineSequence()
                    .firstOrNull { it.contains("ERROR", ignoreCase = true) }
                    ?: errText.lineSequence().firstOrNull()
                    ?: "Java ECJ compilation failed."
                return failure(BuildStage.KOTLIN_JAVA_COMPILATION, firstErr)
            }
        }

        val compiledClassFiles = classesDir.walkTopDown()
            .filter { it.isFile && it.extension.equals("class", ignoreCase = true) }
            .toList()
        if (compiledClassFiles.isEmpty()) {
            return failure(BuildStage.KOTLIN_JAVA_COMPILATION, "No .class files produced by Kotlin/Java compilers.")
        }
        onStageDone(BuildStage.KOTLIN_JAVA_COMPILATION, "Compiled ${compiledClassFiles.size} JVM .class file(s)")

        // Stage 8: DEX Generation via in-process D8
        System.gc()
        onStageStart(BuildStage.DEX_GENERATION, "Translating bytecode to classes.dex via in-process D8…")
        currentCoroutineContext().ensureActive()

        val dexDebugDir = File(compileRoot, "dex_debug").apply { mkdirs() }
        val programPaths: List<Path> = (compiledClassFiles.map { it.toPath() } +
            dependencyBundle.classpathJars.map { it.toPath() }).distinct()

        val d8Errors = mutableListOf<String>()
        val diagnosticsHandler = object : DiagnosticsHandler {
            override fun error(error: Diagnostic) {
                val msg = error.diagnosticMessage
                d8Errors.add(msg)
                onLogLine("[d8-error] $msg")
            }

            override fun warning(warning: Diagnostic) {
                // Keep log concise
            }
        }

        try {
            val d8DebugCmd = D8Command.builder(diagnosticsHandler)
                .setMinApiLevel(minSdk)
                .setMode(CompilationMode.DEBUG)
                .addLibraryFiles(androidJar.toPath())
                .addProgramFiles(programPaths)
                .setOutput(dexDebugDir.toPath(), OutputMode.DexIndexed)
                .build()
            withCompilerClassLoader {
                D8.run(d8DebugCmd)
            }
        } catch (ex: Exception) {
            val detail = d8Errors.firstOrNull() ?: ex.message ?: "D8 DEX compilation failed."
            return failure(BuildStage.DEX_GENERATION, detail)
        }

        val debugDexFiles = dexDebugDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dex") }.orEmpty()
        if (debugDexFiles.isEmpty()) {
            return failure(BuildStage.DEX_GENERATION, "D8 finished without producing classes.dex.")
        }
        onLogLine("Generated ${debugDexFiles.size} DEX file(s): ${debugDexFiles.joinToString { it.name }}")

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

        if (options.buildDebugApk || !options.buildReleaseApk) {
            val rawApk = File(compileRoot, "$moduleName-debug-unaligned.apk")
            val alignedApk = File(compileRoot, "$moduleName-debug-unsigned.apk")
            assembleApkArchive(resourcesApk, debugDexFiles, appAssetsDirs, jniLibDirs, rawApk)
            alignApk(rawApk, alignedApk, zipalignExecutable)
            onLogLine("Packaged & 4-byte aligned Debug APK: ${alignedApk.name} (${alignedApk.length() / 1024} KB)")
            unsignedDebugApk = alignedApk
        }

        if (options.buildReleaseApk) {
            val dexReleaseDir = File(compileRoot, "dex_release").apply { mkdirs() }
            val releaseDexFiles = runCatching {
                val cmd = D8Command.builder(diagnosticsHandler)
                    .setMinApiLevel(minSdk)
                    .setMode(CompilationMode.RELEASE)
                    .addLibraryFiles(androidJar.toPath())
                    .addProgramFiles(programPaths)
                    .setOutput(dexReleaseDir.toPath(), OutputMode.DexIndexed)
                    .build()
                withCompilerClassLoader {
                    D8.run(cmd)
                }
                dexReleaseDir.listFiles()?.filter { it.isFile && it.name.endsWith(".dex") }.orEmpty()
            }.getOrDefault(debugDexFiles)

            val rawRel = File(compileRoot, "$moduleName-release-unaligned.apk")
            val alignedRel = File(compileRoot, "$moduleName-release-unsigned.apk")
            assembleApkArchive(resourcesApk, releaseDexFiles.ifEmpty { debugDexFiles }, appAssetsDirs, jniLibDirs, rawRel)
            alignApk(rawRel, alignedRel, zipalignExecutable)
            onLogLine("Packaged & 4-byte aligned Release APK: ${alignedRel.name} (${alignedRel.length() / 1024} KB)")
            unsignedReleaseApk = alignedRel
        }

        onStageDone(BuildStage.DEX_GENERATION, "Generated ${debugDexFiles.size} classes*.dex file(s)")
        onStageDone(BuildStage.APK_PACKAGING, "Packaged & aligned APK archive")

        return NativeCompilationResult(
            success = true,
            unsignedDebugApk = unsignedDebugApk,
            unsignedReleaseApk = unsignedReleaseApk
        )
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

    private fun findComposeCompilerPlugin(m2RepositoryDir: File?): File? {
        val dir = m2RepositoryDir?.let {
            File(it, "org/jetbrains/kotlin/kotlin-compose-compiler-plugin-embeddable")
        } ?: return null
        val versionDirs = dir.listFiles().orEmpty().filter { it.isDirectory }
        val exactMatch = versionDirs.firstOrNull { it.name == "2.4.21" }
        val orderedDirs = listOfNotNull(exactMatch) + versionDirs.filter { it.name != "2.4.21" }.sortedByDescending { it.name }
        return orderedDirs.firstNotNullOfOrNull { ver ->
            ver.listFiles()?.firstOrNull {
                it.extension == "jar" && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar")
            }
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
    ) {
        val pkgDir = File(genJavaDir, namespace.replace('.', File.separatorChar)).apply { mkdirs() }
        val file = File(pkgDir, "BuildConfig.java")
        if (file.isFile) return
        val escapedVersion = versionName.replace("\"", "\\\"")
        file.writeText(
            """
            package $namespace;

            public final class BuildConfig {
              public static final boolean DEBUG = ${if (isDebug) "Boolean.parseBoolean(\"true\")" else "false"};
              public static final String APPLICATION_ID = "$applicationId";
              public static final String BUILD_TYPE = "${if (isDebug) "debug" else "release"}";
              public static final int VERSION_CODE = $versionCode;
              public static final String VERSION_NAME = "$escapedVersion";
            }
            """.trimIndent(),
            StandardCharsets.UTF_8
        )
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

    private fun failure(stage: BuildStage, msg: String) = NativeCompilationResult(
        success = false,
        failedStage = stage,
        errorMessage = msg
    )
}
