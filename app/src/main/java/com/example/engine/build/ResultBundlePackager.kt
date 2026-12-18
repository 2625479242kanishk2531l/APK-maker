package com.example.engine.build

import com.example.model.BuildResult
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packages signed Debug/Release APKs and BUILD_INFO.txt inside a dedicated
 * `<project>_APK_Outputs/` folder inside an exportable ZIP archive.
 */
class ResultBundlePackager {

    fun createOutputsFolderZip(buildResult: BuildResult, destZipFile: File): File {
        val apks = listOfNotNull(buildResult.debugApk, buildResult.releaseApk)
            .distinctBy { it.fileName }
            .filter { File(it.filePath).isFile }

        require(apks.isNotEmpty()) { "No signed APK artifacts available to package." }

        val rawBase = buildResult.projectInfo.applicationId
            ?.substringAfterLast('.')
            ?.takeIf { it.isNotBlank() }
            ?: buildResult.projectInfo.namespace
                ?.substringAfterLast('.')
                ?.takeIf { it.isNotBlank() }
            ?: buildResult.sourceZipName.removeSuffix(".zip").ifBlank { "app" }

        val safeBase = rawBase.lowercase().replace(Regex("[^a-z0-9._-]"), "_")
        val folderName = "${safeBase}_APK_Outputs"

        destZipFile.parentFile?.mkdirs()
        if (destZipFile.exists()) {
            destZipFile.delete()
        }

        val buffer = ByteArray(16 * 1024)
        ZipOutputStream(FileOutputStream(destZipFile)).use { zos ->
            // Explicit directory entry so extractors always see the APK outputs folder
            zos.putNextEntry(ZipEntry("$folderName/"))
            zos.closeEntry()

            for (artifact in apks) {
                val file = File(artifact.filePath)
                zos.putNextEntry(ZipEntry("$folderName/${artifact.fileName}"))
                FileInputStream(file).use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        zos.write(buffer, 0, read)
                    }
                }
                zos.closeEntry()
            }

            val infoText = buildBuildInfoText(buildResult, apks)
            zos.putNextEntry(ZipEntry("$folderName/BUILD_INFO.txt"))
            zos.write(infoText.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        return destZipFile
    }

    companion object {
        fun buildBuildInfoText(
            buildResult: BuildResult,
            artifacts: List<com.example.model.BuildArtifact> = listOfNotNull(
                buildResult.debugApk,
                buildResult.releaseApk
            ).distinctBy { it.fileName }
        ): String = buildString {
            appendLine("ZIP2APK Builder - Signed APK Output Summary")
            appendLine("============================================")
            appendLine("Job ID         : ${buildResult.jobId}")
            appendLine("Source ZIP     : ${buildResult.sourceZipName}")
            appendLine("Project Type   : ${buildResult.projectInfo.projectType.title}")
            appendLine("Application ID : ${buildResult.projectInfo.applicationId ?: "N/A"}")
            appendLine("Namespace      : ${buildResult.projectInfo.namespace ?: "N/A"}")
            appendLine("Version        : ${buildResult.projectInfo.versionName ?: "1.0"} (code ${buildResult.projectInfo.versionCode ?: 1})")
            appendLine("Duration       : ${buildResult.buildDurationMs} ms")
            appendLine()
            appendLine("Signed APK Artifacts:")
            artifacts.forEach { art ->
                appendLine("- ${art.variant.label}: ${art.fileName}")
                appendLine("  Size      : ${formatBytes(art.sizeBytes)} (${art.sizeBytes} bytes)")
                appendLine("  SHA-256   : ${art.sha256}")
                appendLine("  Signed    : ${art.isSigned} (verified=${art.signatureVerified})")
                appendLine("  Scheme    : ${art.signatureScheme ?: "N/A"}")
                art.signerSha256?.let { appendLine("  SignerSHA : $it") }
            }
        }
    }
}
