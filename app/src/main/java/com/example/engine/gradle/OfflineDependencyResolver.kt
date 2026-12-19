package com.example.engine.gradle

import android.util.Xml
import com.example.model.DetectedProjectInfo
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.StringReader

class OfflineDependencyResolver {

    data class OfflineResolutionResult(
        val isResolved: Boolean,
        val resolvedDependencies: List<String>,
        val missingDependencies: List<String>,
        val unsupportedPlugins: List<String>,
        val summary: String
    )

    companion object {
        private val UNSUPPORTED_OFFLINE_PLUGINS = setOf(
            "com.google.gms.google-services",
            "com.google.firebase.crashlytics",
            "com.google.firebase.firebase-perf",
            "com.google.android.libraries.mapsplatform.secrets-gradle-plugin"
        )
    }

    fun verifyOfflineDependencies(
        projectInfo: DetectedProjectInfo,
        m2RepositoryDir: File?
    ): OfflineResolutionResult {
        val unsupported = projectInfo.appliedPlugins.filter { it in UNSUPPORTED_OFFLINE_PLUGINS }
        if (unsupported.isNotEmpty()) {
            return OfflineResolutionResult(
                isResolved = false,
                resolvedDependencies = emptyList(),
                missingDependencies = emptyList(),
                unsupportedPlugins = unsupported,
                summary = "Unsupported offline Gradle plugin(s): ${unsupported.joinToString(", ")}"
            )
        }

        if (m2RepositoryDir == null || !m2RepositoryDir.isDirectory) {
            return OfflineResolutionResult(
                isResolved = false,
                resolvedDependencies = emptyList(),
                missingDependencies = projectInfo.declaredDependencies.ifEmpty {
                    listOf("com.android.tools.build:gradle")
                },
                unsupportedPlugins = emptyList(),
                summary = "Offline Maven repository (m2repository) is not installed."
            )
        }

        val resolved = linkedSetOf<String>()
        val resolvedGa = mutableSetOf<String>()
        val missing = linkedSetOf<String>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()

        projectInfo.agpVersion?.let { agpVer ->
            queue.add("com.android.tools.build:gradle:$agpVer")
        }
        projectInfo.pluginVersions.forEach { (pluginId, version) ->
            queue.add("$pluginId:$pluginId.gradle.plugin:$version")
        }
        queue.addAll(projectInfo.declaredDependencies)

        while (queue.isNotEmpty() && visited.size < 1000) {
            val coord = queue.removeFirst()
            if (!visited.add(coord)) continue

            val parts = coord.split(":")
            if (parts.size < 2) continue
            val group = parts[0]
            val artifact = parts[1]
            if ("$group:$artifact" in resolvedGa) continue

            val exactDir = if (parts.size >= 3) {
                File(m2RepositoryDir, "${group.replace('.', '/')}/$artifact/${parts[2]}").takeIf {
                    inspectArtifactDir(it).isComplete
                }
            } else null
            val versionDir = exactDir ?: findAnyVersionDir(m2RepositoryDir, group, artifact)

            if (versionDir != null) {
                val ver = versionDir.name
                val status = inspectArtifactDir(versionDir)
                resolved.add("$group:$artifact:$ver")
                resolvedGa.add("$group:$artifact")
                val transDeps = status.moduleFile?.let { parseModuleAndroidDependencies(it) }.orEmpty()
                    .ifEmpty { status.pomFile?.let { parsePomCompileRuntimeDeps(it, group, ver) }.orEmpty() }
                transDeps.forEach { trans ->
                    if (trans !in visited) queue.add(trans)
                }
            } else {
                missing.add(if (parts.size == 2) "$coord (version unspecified / not cached)" else coord)
            }
        }

        val isResolved = missing.isEmpty()
        val summary = if (isResolved) {
            "Verified ${resolved.size} offline Maven artifact(s) including transitive POM dependencies."
        } else {
            val preview = missing.take(10).joinToString(", ")
            val more = if (missing.size > 10) " (+${missing.size - 10} more)" else ""
            "Missing ${missing.size} artifact(s) not found in bundled offline m2repository: $preview$more"
        }

        return OfflineResolutionResult(
            isResolved = isResolved,
            resolvedDependencies = resolved.toList(),
            missingDependencies = missing.toList(),
            unsupportedPlugins = emptyList(),
            summary = summary
        )
    }

    /**
     * Generates a strict offline init script that redirects pluginManagement,
     * dependencyResolutionManagement, buildscript, and project repositories to the
     * local m2repository without breaking plugin DSL resolution.
     */
    fun writeOfflineInitScript(
        initScriptFile: File,
        m2RepositoryDir: File,
        aapt2Executable: File?
    ): File {
        val repoUri = m2RepositoryDir.toURI().toString()
        val script = buildString {
            appendLine("gradle.settingsEvaluated { settings ->")
            appendLine("    settings.pluginManagement {")
            appendLine("        repositories {")
            appendLine("            clear()")
            appendLine("            maven { url = uri(\"$repoUri\") }")
            appendLine("        }")
            appendLine("    }")
            appendLine("    settings.dependencyResolutionManagement {")
            appendLine("        repositories {")
            appendLine("            clear()")
            appendLine("            maven { url = uri(\"$repoUri\") }")
            appendLine("        }")
            appendLine("    }")
            appendLine("}")
            appendLine("gradle.projectsLoaded {")
            appendLine("    rootProject.allprojects { proj ->")
            appendLine("        proj.buildscript.repositories {")
            appendLine("            clear()")
            appendLine("            maven { url = uri(\"$repoUri\") }")
            appendLine("        }")
            if (aapt2Executable != null) {
                appendLine("        proj.extensions.extraProperties.set(\"android.aapt2FromMavenOverride\", \"${aapt2Executable.absolutePath}\")")
            }
            appendLine("    }")
            appendLine("}")
        }
        initScriptFile.parentFile?.mkdirs()
        initScriptFile.writeText(script, Charsets.UTF_8)
        return initScriptFile
    }

    private data class ArtifactDirInspection(
        val isComplete: Boolean,
        val pomFile: File?,
        val moduleFile: File?
    )

    private fun inspectArtifactDir(dir: File): ArtifactDirInspection {
        if (!dir.isDirectory) return ArtifactDirInspection(false, null, null)
        val files = dir.listFiles().orEmpty()
        val pom = files.firstOrNull { it.extension == "pom" }
        val mod = files.firstOrNull { it.extension == "module" }
        val hasDescriptor = pom != null || mod != null
        val isPomPackaging = pom?.let { isPomOnlyPackaging(it) } == true
        val hasModuleRedirect = mod != null && hasModuleAvailableAtRedirect(mod)
        val hasBinary = isPomPackaging || hasModuleRedirect || files.any {
            (it.extension == "jar" || it.extension == "aar") &&
                !it.name.endsWith("-sources.jar") &&
                !it.name.endsWith("-javadoc.jar")
        }
        return ArtifactDirInspection(hasDescriptor && hasBinary, pom, mod)
    }

    private fun isPomOnlyPackaging(pomFile: File): Boolean {
        if (pomFile.name.contains(".gradle.plugin-")) return true
        return runCatching {
            pomFile.readText(Charsets.UTF_8).contains("<packaging>pom</packaging>")
        }.getOrDefault(false)
    }

    private fun findAnyVersionDir(m2Root: File, group: String, artifact: String): File? {
        val dir = File(m2Root, "${group.replace('.', '/')}/$artifact")
        if (!dir.isDirectory) return null
        return dir.listFiles()
            ?.sortedWith { a, b -> compareVersionsDesc(a.name, b.name) }
            ?.firstOrNull { verDir ->
                inspectArtifactDir(verDir).isComplete
            }
    }

    private fun compareVersionsDesc(v1: String, v2: String): Int {
        val p1 = v1.split('.', '-', '_')
        val p2 = v2.split('.', '-', '_')
        val max = maxOf(p1.size, p2.size)
        for (i in 0 until max) {
            val s1 = p1.getOrNull(i) ?: "0"
            val s2 = p2.getOrNull(i) ?: "0"
            val n1 = s1.toIntOrNull()
            val n2 = s2.toIntOrNull()
            val cmp = if (n1 != null && n2 != null) {
                n2.compareTo(n1)
            } else {
                s2.compareTo(s1)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun parsePomCompileRuntimeDeps(
        pomFile: File,
        projectGroup: String,
        projectVersion: String
    ): List<String> {
        val deps = mutableListOf<String>()
        val props = mutableMapOf(
            "project.groupId" to projectGroup,
            "project.version" to projectVersion
        )
        runCatching {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(pomFile.readText(Charsets.UTF_8)))
            var event = parser.eventType
            var currentTag = ""
            var inDependencies = false
            var inDependency = false
            var inDependencyManagement = false
            var inProperties = false

            var g: String? = null
            var a: String? = null
            var v: String? = null
            var scope: String? = null
            var optional: String? = null

            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        currentTag = parser.name
                        when (currentTag) {
                            "properties" -> inProperties = true
                            "dependencyManagement" -> inDependencyManagement = true
                            "dependencies" -> if (!inDependencyManagement) inDependencies = true
                            "dependency" -> if (inDependencies && !inDependencyManagement) {
                                inDependency = true
                                g = null; a = null; v = null; scope = null; optional = null
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val txt = parser.text?.trim().orEmpty()
                        if (txt.isNotBlank()) {
                            if (inProperties && currentTag != "properties") {
                                props[currentTag] = txt
                            } else if (inDependency) {
                                when (currentTag) {
                                    "groupId" -> g = txt
                                    "artifactId" -> a = txt
                                    "version" -> v = txt
                                    "scope" -> scope = txt
                                    "optional" -> optional = txt
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when (parser.name) {
                            "properties" -> inProperties = false
                            "dependencyManagement" -> inDependencyManagement = false
                            "dependencies" -> if (!inDependencyManagement) inDependencies = false
                            "dependency" -> if (inDependency) {
                                inDependency = false
                                val effScope = scope?.lowercase() ?: "compile"
                                val isOpt = optional.equals("true", ignoreCase = true)
                                if ((effScope == "compile" || effScope == "runtime") && !isOpt) {
                                    val rg = resolveProps(g, props)
                                    val ra = resolveProps(a, props)
                                    val rv = resolveProps(v, props)
                                    if (!rg.isNullOrBlank() && !ra.isNullOrBlank()) {
                                        if (!rv.isNullOrBlank() && !rv.contains("$")) {
                                            deps.add("$rg:$ra:$rv")
                                        } else {
                                            deps.add("$rg:$ra")
                                        }
                                    }
                                }
                            }
                        }
                        currentTag = ""
                    }
                }
                event = parser.next()
            }
        }
        return deps
    }

    private fun resolveProps(raw: String?, props: Map<String, String>): String? {
        var value = raw ?: return null
        val pattern = Regex("""\$\{([^}]+)\}""")
        value = pattern.replace(value) { match ->
            props[match.groupValues[1]] ?: match.value
        }
        return value
    }

    data class AarPackageResource(
        val packageName: String?,
        val resDir: File
    )

    data class InProcessDependencyBundle(
        val isResolved: Boolean,
        val resolvedCoordinates: List<String>,
        val missingCoordinates: List<String>,
        val unsupportedPlugins: List<String>,
        val classpathJars: List<File>,
        val aarResources: List<AarPackageResource>,
        val aarAssetDirs: List<File>,
        val aarJniDirs: List<File>,
        val summary: String
    )

    fun resolveForInProcessBuild(
        projectInfo: DetectedProjectInfo,
        m2RepositoryDir: File?,
        projectRootDir: File,
        aarExtractDir: File
    ): InProcessDependencyBundle {
        return try {
            resolveForInProcessBuildInternal(projectInfo, m2RepositoryDir, projectRootDir, aarExtractDir)
        } catch (t: Throwable) {
            val msg = if (t is OutOfMemoryError) {
                val rt = Runtime.getRuntime()
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
                val maxMb = rt.maxMemory() / (1024L * 1024L)
                "Out of memory while resolving offline dependencies (heap ${usedMb} MB / ${maxMb} MB)."
            } else {
                "Dependency resolution error: ${t.message ?: t::class.java.simpleName}"
            }
            InProcessDependencyBundle(
                isResolved = false,
                resolvedCoordinates = emptyList(),
                missingCoordinates = emptyList(),
                unsupportedPlugins = emptyList(),
                classpathJars = emptyList(),
                aarResources = emptyList(),
                aarAssetDirs = emptyList(),
                aarJniDirs = emptyList(),
                summary = msg
            )
        }
    }

    private fun resolveForInProcessBuildInternal(
        projectInfo: DetectedProjectInfo,
        m2RepositoryDir: File?,
        projectRootDir: File,
        aarExtractDir: File
    ): InProcessDependencyBundle {
        val inProcessBlockingPlugins = setOf(
            "com.google.firebase.crashlytics",
            "com.google.firebase.firebase-perf"
        )
        val unsupported = projectInfo.appliedPlugins.filter { it in inProcessBlockingPlugins }
        if (unsupported.isNotEmpty()) {
            return InProcessDependencyBundle(
                isResolved = false,
                resolvedCoordinates = emptyList(),
                missingCoordinates = emptyList(),
                unsupportedPlugins = unsupported,
                classpathJars = emptyList(),
                aarResources = emptyList(),
                aarAssetDirs = emptyList(),
                aarJniDirs = emptyList(),
                summary = "Unsupported offline Gradle plugin(s): ${unsupported.joinToString(", ")}"
            )
        }

        val classpathJars = linkedSetOf<File>()
        val aarResources = mutableListOf<AarPackageResource>()
        val aarAssetDirs = mutableListOf<File>()
        val aarJniDirs = mutableListOf<File>()

        val appModuleDir = projectInfo.appModuleName?.let { File(projectRootDir, it) } ?: File(projectRootDir, "app")
        listOf(File(appModuleDir, "libs"), File(projectRootDir, "libs"))
            .filter { it.isDirectory }
            .forEach { libsDir ->
                libsDir.listFiles().orEmpty().sortedBy { it.name }.forEach { lib ->
                    when {
                        lib.isFile && lib.extension.equals("jar", ignoreCase = true) -> classpathJars.add(lib)
                        lib.isFile && lib.extension.equals("aar", ignoreCase = true) -> {
                            extractAarToDir(lib, File(aarExtractDir, "local_${lib.nameWithoutExtension}"))?.let { info ->
                                classpathJars.addAll(info.jars)
                                info.resource?.let { aarResources.add(it) }
                                info.assetsDir?.let { aarAssetDirs.add(it) }
                                info.jniDir?.let { aarJniDirs.add(it) }
                            }
                        }
                    }
                }
            }

        if (m2RepositoryDir == null || !m2RepositoryDir.isDirectory) {
            return InProcessDependencyBundle(
                isResolved = projectInfo.declaredDependencies.isEmpty() && projectInfo.kotlinFileCount == 0,
                resolvedCoordinates = emptyList(),
                missingCoordinates = projectInfo.declaredDependencies,
                unsupportedPlugins = emptyList(),
                classpathJars = classpathJars.toList(),
                aarResources = aarResources,
                aarAssetDirs = aarAssetDirs,
                aarJniDirs = aarJniDirs,
                summary = "Offline Maven repository (m2repository) is not installed."
            )
        }

        val bomVersions = mutableMapOf<String, String>()
        val initialDeps = projectInfo.declaredDependencies
            .map { it.removePrefix("platform(").trim('"', '\'', ')', ' ') }
            .toMutableList()
        if (projectInfo.kotlinFileCount > 0 && initialDeps.none { it.startsWith("org.jetbrains.kotlin:kotlin-stdlib") }) {
            initialDeps.add("org.jetbrains.kotlin:kotlin-stdlib")
        }
        initialDeps.forEach { coord ->
            val parts = coord.split(":")
            if (parts.size >= 2) {
                val exactDir = if (parts.size >= 3) {
                    File(m2RepositoryDir, "${parts[0].replace('.', '/')}/${parts[1]}/${parts[2]}").takeIf { it.isDirectory }
                } else null
                val verDir = exactDir ?: findAnyVersionDir(m2RepositoryDir, parts[0], parts[1])
                val pom = verDir?.listFiles()?.firstOrNull { it.extension == "pom" }
                val isBom = pom != null && runCatching {
                    pom.readText(Charsets.UTF_8).contains("<packaging>pom</packaging>")
                }.getOrDefault(false)
                if (pom != null && isBom) {
                    parseBomManagedVersions(pom).forEach { (ga, v) -> bomVersions.putIfAbsent(ga, v) }
                }
            }
        }

        val resolved = linkedSetOf<String>()
        val resolvedGa = mutableSetOf<String>()
        val missing = linkedSetOf<String>()
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        initialDeps.forEach { coord ->
            val parts = coord.split(":")
            val normalized = if (parts.size == 2 && "${parts[0]}:${parts[1]}" in bomVersions) {
                "${parts[0]}:${parts[1]}:${bomVersions["${parts[0]}:${parts[1]}"]}"
            } else {
                coord
            }
            queue.add(normalized)
        }

        while (queue.isNotEmpty() && visited.size < 1000) {
            val coord = queue.removeFirst()
            if (!visited.add(coord)) continue
            val parts = coord.split(":")
            if (parts.size < 2) continue
            val group = parts[0]
            val artifact = parts[1]
            if ("$group:$artifact" in resolvedGa) continue

            val exactDir = if (parts.size >= 3) {
                File(m2RepositoryDir, "${group.replace('.', '/')}/$artifact/${parts[2]}").takeIf {
                    inspectArtifactDir(it).isComplete
                }
            } else null
            val versionDir = exactDir ?: findAnyVersionDir(m2RepositoryDir, group, artifact)

            if (versionDir == null) {
                missing.add(coord)
                continue
            }

            val ver = versionDir.name
            val files = versionDir.listFiles().orEmpty()
            val moduleFile = files.firstOrNull { it.extension == "module" }
            val pomFile = files.firstOrNull { it.extension == "pom" }
            val jarFile = files.firstOrNull { it.extension == "jar" && !it.name.endsWith("-sources.jar") && !it.name.endsWith("-javadoc.jar") }
            val aarFile = files.firstOrNull { it.extension == "aar" }

            var handledBinary = false
            if (jarFile != null) {
                classpathJars.add(jarFile)
                handledBinary = true
            }
            if (aarFile != null) {
                val safeDirName = "${group}_${artifact}_$ver".replace(Regex("[^A-Za-z0-9._-]"), "_")
                val extracted = extractAarToDir(aarFile, File(aarExtractDir, safeDirName))
                if (extracted != null) {
                    classpathJars.addAll(extracted.jars)
                    extracted.resource?.let { aarResources.add(it) }
                    extracted.assetsDir?.let { aarAssetDirs.add(it) }
                    extracted.jniDir?.let { aarJniDirs.add(it) }
                    handledBinary = true
                }
            }

            val moduleDeps = moduleFile?.let { parseModuleAndroidDependencies(it) }.orEmpty()
            if (!handledBinary && moduleFile != null && hasModuleAvailableAtRedirect(moduleFile)) {
                handledBinary = true
            }
            if (!handledBinary && pomFile != null && isPomOnlyPackaging(pomFile)) {
                handledBinary = true
            }

            if (handledBinary) {
                resolved.add("$group:$artifact:$ver")
                resolvedGa.add("$group:$artifact")
                val transDeps = if (moduleDeps.isNotEmpty()) {
                    moduleDeps
                } else {
                    pomFile?.let { parsePomCompileRuntimeDeps(it, group, ver) }.orEmpty()
                }
                transDeps.forEach { trans ->
                    val tParts = trans.split(":")
                    val finalCoord = if (tParts.size == 2 && "${tParts[0]}:${tParts[1]}" in bomVersions) {
                        "${tParts[0]}:${tParts[1]}:${bomVersions["${tParts[0]}:${tParts[1]}"]}"
                    } else {
                        trans
                    }
                    if (finalCoord !in visited) queue.add(finalCoord)
                }
            } else {
                missing.add(coord)
            }
        }

        val ok = missing.isEmpty()
        val summary = if (ok) {
            "Resolved ${resolved.size} offline artifact(s), ${classpathJars.size} JAR(s), ${aarResources.size} AAR resource package(s)."
        } else {
            val preview = missing.take(10).joinToString(", ")
            val more = if (missing.size > 10) " (+${missing.size - 10} more)" else ""
            "Missing ${missing.size} artifact(s) not found in bundled offline m2repository: $preview$more"
        }

        return InProcessDependencyBundle(
            isResolved = ok,
            resolvedCoordinates = resolved.toList(),
            missingCoordinates = missing.toList(),
            unsupportedPlugins = emptyList(),
            classpathJars = classpathJars.toList(),
            aarResources = aarResources,
            aarAssetDirs = aarAssetDirs,
            aarJniDirs = aarJniDirs,
            summary = summary
        )
    }

    private data class ExtractedAarContents(
        val jars: List<File>,
        val resource: AarPackageResource?,
        val assetsDir: File?,
        val jniDir: File?
    )

    private fun extractAarToDir(aarFile: File, destDir: File): ExtractedAarContents? {
        if (!aarFile.isFile) return null
        val doneMarker = File(destDir, ".extracted_ok")
        if (!doneMarker.isFile) {
            destDir.deleteRecursively()
            destDir.mkdirs()
            runCatching {
                java.util.zip.ZipFile(aarFile).use { zf ->
                    val destCanonical = destDir.canonicalPath + File.separator
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val outFile = File(destDir, entry.name)
                        if (!outFile.canonicalPath.startsWith(destCanonical)) continue
                        outFile.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { input ->
                            outFile.outputStream().use { output ->
                                input.copyTo(output, bufferSize = 16 * 1024)
                            }
                        }
                    }
                }
                doneMarker.writeText("ok")
            }.onFailure { err ->
                if (err is OutOfMemoryError) throw err
                destDir.deleteRecursively()
                return null
            }
        }

        val jars = buildList {
            File(destDir, "classes.jar").takeIf { it.isFile }?.let { add(it) }
            File(destDir, "libs").takeIf { it.isDirectory }?.listFiles()
                ?.filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }
                ?.forEach { add(it) }
        }
        val manifestFile = File(destDir, "AndroidManifest.xml").takeIf { it.isFile }
        val pkgName = manifestFile?.let { extractPackageFromXml(it.readText(Charsets.UTF_8)) }
        val resDir = File(destDir, "res").takeIf { it.isDirectory && it.listFiles()?.isNotEmpty() == true }
        val assets = File(destDir, "assets").takeIf { it.isDirectory && it.listFiles()?.isNotEmpty() == true }
        val jni = File(destDir, "jni").takeIf { it.isDirectory && it.listFiles()?.isNotEmpty() == true }

        return ExtractedAarContents(
            jars = jars,
            resource = resDir?.let { AarPackageResource(packageName = pkgName, resDir = it) },
            assetsDir = assets,
            jniDir = jni
        )
    }

    private fun extractPackageFromXml(xmlText: String): String? {
        return Regex("""\bpackage\s*=\s*["']([^"']+)["']""")
            .find(xmlText)?.groupValues?.getOrNull(1)
    }

    private fun parseBomManagedVersions(pomFile: File): Map<String, String> {
        val result = mutableMapOf<String, String>()
        runCatching {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(pomFile.readText(Charsets.UTF_8)))
            var event = parser.eventType
            var inDepMgmt = false
            var inDep = false
            var tag = ""
            var g: String? = null
            var a: String? = null
            var v: String? = null
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        tag = parser.name
                        if (tag == "dependencyManagement") inDepMgmt = true
                        else if (tag == "dependency" && inDepMgmt) {
                            inDep = true
                            g = null; a = null; v = null
                        }
                    }
                    XmlPullParser.TEXT -> if (inDep) {
                        val t = parser.text?.trim().orEmpty()
                        when (tag) {
                            "groupId" -> g = t
                            "artifactId" -> a = t
                            "version" -> v = t
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        when (parser.name) {
                            "dependencyManagement" -> inDepMgmt = false
                            "dependency" -> if (inDep) {
                                inDep = false
                                val rg = g
                                val ra = a
                                val rv = v
                                if (!rg.isNullOrBlank() && !ra.isNullOrBlank() && !rv.isNullOrBlank() && !rv.contains("$")) {
                                    result["$rg:$ra"] = rv
                                }
                            }
                        }
                        tag = ""
                    }
                }
                event = parser.next()
            }
        }
        return result
    }

    private fun selectAndroidModuleVariants(moduleFile: File): List<org.json.JSONObject> {
        return runCatching {
            val json = org.json.JSONObject(moduleFile.readText(Charsets.UTF_8))
            val variants = json.optJSONArray("variants") ?: return@runCatching emptyList()
            val allVariants = (0 until variants.length()).mapNotNull { variants.optJSONObject(it) }
            val androidJvmVariants = allVariants.filter { variant ->
                val attrs = variant.optJSONObject("attributes")
                val category = attrs?.optString("org.gradle.category").orEmpty()
                val usage = attrs?.optString("org.gradle.usage").orEmpty()
                val platform = attrs?.optString("org.jetbrains.kotlin.platform.type").orEmpty()
                category != "documentation" &&
                    platform == "androidJvm" &&
                    (usage == "java-runtime" || usage == "java-api")
            }
            androidJvmVariants.ifEmpty {
                allVariants.filter { variant ->
                    val attrs = variant.optJSONObject("attributes")
                    val category = attrs?.optString("org.gradle.category").orEmpty()
                    val usage = attrs?.optString("org.gradle.usage").orEmpty()
                    val platform = attrs?.optString("org.jetbrains.kotlin.platform.type").orEmpty()
                    category != "documentation" &&
                        category != "platform" &&
                        (platform.isBlank() || platform == "androidJvm" || platform == "jvm") &&
                        (usage == "java-runtime" || usage == "java-api")
                }
            }.ifEmpty {
                allVariants.filter { variant ->
                    val attrs = variant.optJSONObject("attributes")
                    val category = attrs?.optString("org.gradle.category").orEmpty()
                    category == "library"
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun hasModuleAvailableAtRedirect(moduleFile: File): Boolean {
        return selectAndroidModuleVariants(moduleFile).any { variant ->
            val avail = variant.optJSONObject("available-at") ?: return@any false
            avail.optString("group").isNotBlank() &&
                avail.optString("module").isNotBlank() &&
                avail.optString("version").isNotBlank()
        }
    }

    private fun parseModuleAndroidDependencies(moduleFile: File): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            val selectedVariants = selectAndroidModuleVariants(moduleFile)
            for (variant in selectedVariants) {
                variant.optJSONObject("available-at")?.let { avail ->
                    val g = avail.optString("group")
                    val m = avail.optString("module")
                    val v = avail.optString("version")
                    if (g.isNotBlank() && m.isNotBlank() && v.isNotBlank()) {
                        out.add("$g:$m:$v")
                    }
                }
                val deps = variant.optJSONArray("dependencies")
                if (deps != null) {
                    for (j in 0 until deps.length()) {
                        val dep = deps.optJSONObject(j) ?: continue
                        val g = dep.optString("group")
                        val m = dep.optString("module")
                        val verObj = dep.optJSONObject("version")
                        val v = verObj?.optString("requires").orEmpty()
                            .ifBlank { verObj?.optString("strictly").orEmpty() }
                            .ifBlank { verObj?.optString("prefers").orEmpty() }
                        if (g.isNotBlank() && m.isNotBlank()) {
                            out.add(if (v.isNotBlank()) "$g:$m:$v" else "$g:$m")
                        }
                    }
                }
            }
        }
        return out.distinct()
    }
}
