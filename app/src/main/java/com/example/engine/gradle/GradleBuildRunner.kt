package com.example.engine.gradle

import com.example.engine.toolchain.LocalToolchainManager
import com.example.model.BuildStage
import com.example.model.DetectedProjectInfo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

class GradleBuildRunner(
    private val offlineDependencyResolver: OfflineDependencyResolver = OfflineDependencyResolver()
) {
    data class GradleExecutionResult(
        val success: Boolean,
        val exitCode: Int,
        val debugApkFile: File?,
        val releaseApkFile: File?,
        val missingDependencyDetail: String?,
        val errorSummary: String?,
        val outputLines: List<String>
    )

    suspend fun executeOfflineBuild(
        projectInfo: DetectedProjectInfo,
        toolchainPaths: LocalToolchainManager.ResolvedToolchainPaths,
        workDir: File,
        gradleUserHome: File,
        tasks: List<String>,
        maxHeapMb: Int = 512,
        onStageHint: (BuildStage, String) -> Unit,
        onLogLine: (String) -> Unit
    ): GradleExecutionResult {
        val javaExec = toolchainPaths.javaExecutable
            ?: return failure("No executable Android Bionic OpenJDK runtime available.")
        val gradleHome = toolchainPaths.gradleHomeDir
            ?: return failure("Complete Gradle distribution directory is missing.")
        val m2Repo = toolchainPaths.m2RepositoryDir
            ?: return failure("Offline m2repository cache is missing.")
        val sdkRoot = toolchainPaths.androidSdkRootDir
            ?: return failure("Android SDK platforms/android.jar directory is missing.")

        // Pre-flight verification of Java runtime, Gradle core libs, SDK android.jar, and Gradle user home
        val javaRuns = runCatching {
            val probe = ProcessBuilder(javaExec.absolutePath, "-version")
                .redirectErrorStream(true)
                .start()
            val ok = probe.waitFor(4, TimeUnit.SECONDS) && probe.exitValue() == 0
            if (!probe.isAlive.not()) probe.destroyForcibly()
            ok
        }.getOrDefault(false)
        if (!javaRuns) {
            return failure("Java executable '${javaExec.absolutePath}' failed pre-flight '-version' check.")
        }

        val gradleLibs = File(gradleHome, "lib").listFiles().orEmpty()
        val launcherJar = gradleLibs.firstOrNull {
            it.isFile && it.name.startsWith("gradle-launcher-") && it.extension == "jar"
        } ?: return failure("gradle-launcher-*.jar not found in ${gradleHome.absolutePath}/lib.")
        if (gradleLibs.none { it.isFile && it.name.startsWith("gradle-core-") && it.extension == "jar" }) {
            return failure("Incomplete Gradle distribution: gradle-core-*.jar missing in ${gradleHome.absolutePath}/lib.")
        }

        val hasAndroidJar = File(sdkRoot, "platforms").walkTopDown()
            .any { it.isFile && it.name == "android.jar" }
        if (!hasAndroidJar) {
            return failure("ANDROID_HOME '${sdkRoot.absolutePath}' missing platforms/android-*/android.jar.")
        }

        val projectRoot = File(projectInfo.projectRootPath)
        val initScript = offlineDependencyResolver.writeOfflineInitScript(
            initScriptFile = File(workDir, "offline-init.gradle"),
            m2RepositoryDir = m2Repo,
            aapt2Executable = toolchainPaths.aapt2Executable
        )

        File(gradleUserHome, "caches").mkdirs()

        val clampedHeapMb = maxHeapMb.coerceIn(384, 2048)
        val command = mutableListOf(
            javaExec.absolutePath,
            "-Xmx${clampedHeapMb}m",
            "-Dorg.gradle.daemon=false",
            "-Duser.home=${gradleUserHome.absolutePath}",
            "-classpath",
            launcherJar.absolutePath,
            "org.gradle.launcher.GradleMain",
            "--offline",
            "--no-daemon",
            "--console=plain",
            "--init-script",
            initScript.absolutePath
        ).apply {
            addAll(tasks)
        }

        val pb = ProcessBuilder(command)
            .directory(projectRoot)
            .redirectErrorStream(true)

        val javaHome = javaExec.parentFile?.parentFile?.absolutePath ?: ""
        pb.environment()["JAVA_HOME"] = javaHome
        pb.environment()["ANDROID_HOME"] = sdkRoot.absolutePath
        pb.environment()["ANDROID_SDK_ROOT"] = sdkRoot.absolutePath
        pb.environment()["GRADLE_USER_HOME"] = gradleUserHome.absolutePath

        val capturedLines = mutableListOf<String>()
        var missingDep: String? = null
        var process: Process? = null

        return try {
            currentCoroutineContext().ensureActive()
            process = pb.start()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val line = reader.readLine() ?: break
                    capturedLines.add(line)
                    onLogLine(line)
                    classifyGradleOutputLine(line, onStageHint)
                    if (line.contains("Could not resolve", ignoreCase = true) ||
                        line.contains("No cached version of", ignoreCase = true) ||
                        line.contains("not available in offline mode", ignoreCase = true)
                    ) {
                        missingDep = line.trim()
                    }
                }
            }

            val finished = process.waitFor(10, TimeUnit.MINUTES)
            if (!finished) {
                process.destroyForcibly()
                return GradleExecutionResult(
                    success = false,
                    exitCode = -1,
                    debugApkFile = null,
                    releaseApkFile = null,
                    missingDependencyDetail = missingDep,
                    errorSummary = "Gradle build timed out after 10 minutes.",
                    outputLines = capturedLines
                )
            }

            val exitCode = process.exitValue()
            if (exitCode != 0) {
                val failureIdx = capturedLines.indexOfFirst {
                    it.contains("FAILURE:", ignoreCase = true) ||
                        it.contains("What went wrong", ignoreCase = true)
                }
                val errLine = when {
                    failureIdx >= 0 -> capturedLines.drop(failureIdx).take(20).joinToString("\n")
                    else -> capturedLines.firstOrNull {
                        it.contains("error:", ignoreCase = true) ||
                            it.startsWith("e: ")
                    } ?: capturedLines.takeLast(12).joinToString("\n")
                }
                return GradleExecutionResult(
                    success = false,
                    exitCode = exitCode,
                    debugApkFile = null,
                    releaseApkFile = null,
                    missingDependencyDetail = missingDep,
                    errorSummary = missingDep ?: errLine,
                    outputLines = capturedLines
                )
            }

            val moduleDir = File(projectRoot, projectInfo.appModuleName ?: "app")
            val debugApk = findArtifact(File(moduleDir, "build/outputs/apk/debug"), ".apk")
            val releaseApk = findArtifact(File(moduleDir, "build/outputs/apk/release"), ".apk")

            GradleExecutionResult(
                success = true,
                exitCode = 0,
                debugApkFile = debugApk,
                releaseApkFile = releaseApk,
                missingDependencyDetail = null,
                errorSummary = null,
                outputLines = capturedLines
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            process?.destroyForcibly()
            throw ce
        } catch (t: Throwable) {
            process?.destroyForcibly()
            val errorMsg = if (t is OutOfMemoryError) {
                val rt = Runtime.getRuntime()
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
                val maxMb = rt.maxMemory() / (1024L * 1024L)
                "Out of memory while running Gradle build (heap ${usedMb} MB / ${maxMb} MB)."
            } else {
                "Failed to invoke Gradle process: ${t.message ?: t::class.java.simpleName}"
            }
            GradleExecutionResult(
                success = false,
                exitCode = -1,
                debugApkFile = null,
                releaseApkFile = null,
                missingDependencyDetail = missingDep,
                errorSummary = errorMsg,
                outputLines = capturedLines
            )
        }
    }

    private fun classifyGradleOutputLine(
        line: String,
        onStageHint: (BuildStage, String) -> Unit
    ) {
        if (!line.startsWith("> Task ")) return
        val task = line.removePrefix("> Task ").trim()
        when {
            task.contains("Resources", ignoreCase = true) || task.contains("Manifest", ignoreCase = true) ->
                onStageHint(BuildStage.RESOURCE_COMPILATION, task)
            task.contains("Kotlin", ignoreCase = true) || task.contains("JavaWithJavac", ignoreCase = true) ->
                onStageHint(BuildStage.KOTLIN_JAVA_COMPILATION, task)
            task.contains("dex", ignoreCase = true) ->
                onStageHint(BuildStage.DEX_GENERATION, task)
            task.contains("package", ignoreCase = true) ->
                onStageHint(BuildStage.APK_PACKAGING, task)
        }
    }

    private fun findArtifact(dir: File, extension: String): File? {
        if (!dir.isDirectory) return null
        return dir.walkTopDown()
            .firstOrNull { it.isFile && it.name.endsWith(extension, ignoreCase = true) }
    }

    private fun failure(message: String) = GradleExecutionResult(
        success = false,
        exitCode = -1,
        debugApkFile = null,
        releaseApkFile = null,
        missingDependencyDetail = null,
        errorSummary = message,
        outputLines = listOf(message)
    )
}
