package com.example.engine.analyzer

import android.util.Xml
import com.example.model.DetectedProjectInfo
import com.example.model.ProjectType
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.StringReader

class AndroidProjectAnalyzer {

    fun analyze(extractedRoot: File): DetectedProjectInfo {
        val projectRoot = resolveEffectiveProjectRoot(extractedRoot)

        val settingsFile = listOf("settings.gradle.kts", "settings.gradle")
            .map { File(projectRoot, it) }
            .firstOrNull { it.isFile }

        val rootBuildFile = listOf("build.gradle.kts", "build.gradle")
            .map { File(projectRoot, it) }
            .firstOrNull { it.isFile }

        val versionCatalogFile = File(projectRoot, "gradle/libs.versions.toml").takeIf { it.isFile }
        val wrapperPropsFile = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties").takeIf { it.isFile }

        val ignoredWalkDirs = setOf(".gradle", "build", ".git", ".idea", "__MACOSX")
        val allFiles = projectRoot.walkTopDown()
            .onEnter { dir -> dir == projectRoot || dir.name !in ignoredWalkDirs }
            .filter { it.isFile }
            .toList()

        val kotlinFiles = allFiles.filter { it.extension.equals("kt", ignoreCase = true) }
        val javaFiles = allFiles.filter { it.extension.equals("java", ignoreCase = true) }
        val xmlFiles = allFiles.filter {
            it.extension.equals("xml", ignoreCase = true) &&
                it.path.contains("${File.separator}res${File.separator}")
        }
        val assetFiles = allFiles.filter {
            it.path.contains("${File.separator}assets${File.separator}")
        }
        val localLibs = allFiles.filter {
            it.extension.equals("jar", ignoreCase = true) ||
                it.extension.equals("aar", ignoreCase = true)
        }
        val htmlFiles = allFiles.filter {
            it.name.equals("index.html", ignoreCase = true)
        }

        val modules = detectModules(projectRoot, settingsFile)
        val appBuildFile = findAppModuleBuildFile(projectRoot, modules, rootBuildFile)

        val hasGradleProject = settingsFile != null || rootBuildFile != null || appBuildFile != null
        val manifestFile = findPrimaryManifest(projectRoot, modules)

        if (!hasGradleProject && manifestFile == null) {
            if (htmlFiles.isNotEmpty()) {
                return DetectedProjectInfo(
                    projectType = ProjectType.UNSUPPORTED_WEB_ARCHIVE,
                    projectRootPath = projectRoot.absolutePath,
                    appModuleName = null,
                    applicationId = null,
                    namespace = null,
                    minSdk = null,
                    targetSdk = null,
                    compileSdk = null,
                    versionName = null,
                    versionCode = null,
                    kotlinFileCount = kotlinFiles.size,
                    javaFileCount = javaFiles.size,
                    xmlResourceCount = xmlFiles.size,
                    assetFileCount = assetFiles.size,
                    localLibCount = localLibs.size,
                    gradleWrapperVersion = null,
                    agpVersion = null,
                    kotlinPluginVersion = null,
                    usesCompose = false,
                    modules = emptyList(),
                    declaredDependencies = emptyList(),
                    manifestPermissions = emptyList(),
                    warnings = listOf(
                        "Found ${htmlFiles.size} HTML entry file(s) without Android Gradle build scripts. Web-to-APK wrapping is disabled."
                    )
                )
            }

            return DetectedProjectInfo(
                projectType = ProjectType.UNSUPPORTED_UNKNOWN,
                projectRootPath = projectRoot.absolutePath,
                appModuleName = null,
                applicationId = null,
                namespace = null,
                minSdk = null,
                targetSdk = null,
                compileSdk = null,
                versionName = null,
                versionCode = null,
                kotlinFileCount = kotlinFiles.size,
                javaFileCount = javaFiles.size,
                xmlResourceCount = xmlFiles.size,
                assetFileCount = assetFiles.size,
                localLibCount = localLibs.size,
                gradleWrapperVersion = null,
                agpVersion = null,
                kotlinPluginVersion = null,
                usesCompose = false,
                modules = emptyList(),
                declaredDependencies = emptyList(),
                manifestPermissions = emptyList(),
                warnings = listOf(
                    "No settings.gradle(.kts), build.gradle(.kts), or AndroidManifest.xml found in archive."
                )
            )
        }

        val appBuildText = appBuildFile?.readText().orEmpty()
        val rootBuildText = rootBuildFile?.readText().orEmpty()
        val tomlText = versionCatalogFile?.readText().orEmpty()
        val wrapperText = wrapperPropsFile?.readText().orEmpty()

        val manifestData = manifestFile?.let { parseManifest(it.readText()) }

        val applicationId = extractStringProperty(appBuildText, "applicationId")
            ?: manifestData?.packageName
        val namespace = extractStringProperty(appBuildText, "namespace")
            ?: manifestData?.packageName
            ?: applicationId

        val minSdk = extractIntProperty(appBuildText, "minSdk")
        val targetSdk = extractIntProperty(appBuildText, "targetSdk")
        val compileSdk = extractCompileSdk(appBuildText)
        val versionCode = extractIntProperty(appBuildText, "versionCode")
        val versionName = extractStringProperty(appBuildText, "versionName")

        val gradleWrapperVersion = extractGradleWrapperVersion(wrapperText)
        val agpVersion = extractTomlOrPluginVersion(tomlText, rootBuildText, "agp", "com.android.application")
        val kotlinPluginVersion = extractTomlOrPluginVersion(
            tomlText,
            rootBuildText,
            "kotlin",
            "org.jetbrains.kotlin.android"
        )
        val jvmTarget = extractJvmTarget(appBuildText, rootBuildText)

        val usesCompose = Regex("""\bcompose\s*=\s*true\b""").containsMatchIn(appBuildText) ||
            appBuildText.contains("kotlin.compose") ||
            appBuildText.contains("org.jetbrains.kotlin.plugin.compose") ||
            appBuildText.contains("androidx.compose")

        val dependencies = extractDependencies(appBuildText, tomlText)
        val appliedPlugins = extractPlugins(appBuildText, tomlText)
        val pluginVersions = extractPluginVersions(rootBuildText, appBuildText, tomlText)
        val buildTypes = extractNamedBlockKeys(appBuildText, "buildTypes")
        val productFlavors = extractNamedBlockKeys(appBuildText, "productFlavors")

        val projectType = when {
            modules.size > 1 && hasGradleProject -> ProjectType.ANDROID_STUDIO_MULTI_MODULE
            kotlinFiles.isNotEmpty() || appBuildText.contains("kotlin") || tomlText.contains("kotlin") ->
                ProjectType.KOTLIN_ANDROID_GRADLE
            javaFiles.isNotEmpty() || hasGradleProject -> ProjectType.JAVA_ANDROID_GRADLE
            else -> ProjectType.UNSUPPORTED_UNKNOWN
        }

        val warnings = buildList {
            if (gradleWrapperVersion == null) {
                add("gradle-wrapper.properties missing; Gradle version is unspecified.")
            }
            if (kotlinFiles.isEmpty() && javaFiles.isEmpty()) {
                add("No Kotlin (.kt) or Java (.java) source files detected.")
            }
            if (manifestFile == null) {
                add("Primary AndroidManifest.xml was not found.")
            }
            if (productFlavors.isNotEmpty()) {
                add("Detected product flavors (${productFlavors.joinToString()}): builds default assembleDebug / assembleRelease / bundleRelease tasks.")
            }
        }

        return DetectedProjectInfo(
            projectType = projectType,
            projectRootPath = projectRoot.absolutePath,
            appModuleName = appBuildFile?.parentFile?.name,
            applicationId = applicationId,
            namespace = namespace,
            minSdk = minSdk,
            targetSdk = targetSdk,
            compileSdk = compileSdk,
            versionName = versionName,
            versionCode = versionCode,
            kotlinFileCount = kotlinFiles.size,
            javaFileCount = javaFiles.size,
            xmlResourceCount = xmlFiles.size,
            assetFileCount = assetFiles.size,
            localLibCount = localLibs.size,
            gradleWrapperVersion = gradleWrapperVersion,
            agpVersion = agpVersion,
            kotlinPluginVersion = kotlinPluginVersion,
            jvmTarget = jvmTarget,
            usesCompose = usesCompose,
            modules = modules,
            declaredDependencies = dependencies,
            appliedPlugins = appliedPlugins,
            pluginVersions = pluginVersions,
            buildTypes = buildTypes,
            productFlavors = productFlavors,
            manifestPermissions = manifestData?.permissions.orEmpty(),
            warnings = warnings
        )
    }

    private fun resolveEffectiveProjectRoot(extractedRoot: File): File {
        var current = extractedRoot
        repeat(2) {
            val hasMarker = listOf("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle")
                .any { File(current, it).isFile }
            if (hasMarker) return current

            val children = current.listFiles()?.filter { !it.name.startsWith("__MACOSX") }.orEmpty()
            if (children.size == 1 && children.first().isDirectory) {
                current = children.first()
            } else {
                return current
            }
        }
        return current
    }

    private fun detectModules(projectRoot: File, settingsFile: File?): List<String> {
        if (settingsFile != null) {
            val content = settingsFile.readText()
            val regex = Regex("""include\s*\(([^)]+)\)|include\s+([^\r\n]+)""")
            val found = mutableListOf<String>()
            regex.findAll(content).forEach { match ->
                val raw = match.groupValues[1].ifBlank { match.groupValues[2] }
                raw.split(",")
                    .map { it.trim().trim('"', '\'') }
                    .filter { it.isNotBlank() }
                    .forEach { found.add(it) }
            }
            if (found.isNotEmpty()) return found.distinct()
        }
        return if (File(projectRoot, "app/build.gradle.kts").isFile || File(projectRoot, "app/build.gradle").isFile) {
            listOf(":app")
        } else {
            emptyList()
        }
    }

    private fun findAppModuleBuildFile(
        projectRoot: File,
        modules: List<String>,
        rootBuildFile: File?
    ): File? {
        val candidateDirs = buildList {
            add(File(projectRoot, "app"))
            modules.forEach { module ->
                val relative = module.removePrefix(":").replace(':', File.separatorChar)
                if (relative.isNotBlank()) add(File(projectRoot, relative))
            }
        }
        for (dir in candidateDirs) {
            listOf("build.gradle.kts", "build.gradle")
                .map { File(dir, it) }
                .firstOrNull { it.isFile }
                ?.let { file ->
                    val text = file.readText()
                    if (text.contains("com.android.application") || text.contains("android.application")) {
                        return file
                    }
                }
        }
        return candidateDirs.firstNotNullOfOrNull { dir ->
            listOf("build.gradle.kts", "build.gradle").map { File(dir, it) }.firstOrNull { it.isFile }
        } ?: rootBuildFile?.takeIf { it.readText().contains("com.android.application") }
    }

    private fun findPrimaryManifest(projectRoot: File, modules: List<String>): File? {
        val candidates = buildList {
            add(File(projectRoot, "app/src/main/AndroidManifest.xml"))
            modules.forEach { module ->
                val relative = module.removePrefix(":").replace(':', File.separatorChar)
                if (relative.isNotBlank()) {
                    add(File(projectRoot, "$relative/src/main/AndroidManifest.xml"))
                }
            }
            add(File(projectRoot, "src/main/AndroidManifest.xml"))
            add(File(projectRoot, "AndroidManifest.xml"))
        }
        return candidates.firstOrNull { it.isFile }
    }

    private fun extractStringProperty(text: String, key: String): String? {
        val regex = Regex("""\b$key(?:\s*=\s*|\s*\(\s*|\s+)["']([^"']+)["']""")
        return regex.find(text)?.groupValues?.getOrNull(1)
    }

    private fun extractIntProperty(text: String, key: String): Int? {
        val regex = Regex("""\b(?:$key|${key}Version)(?:\s*=\s*|\s*\(\s*|\s+)(\d+)""")
        return regex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    private fun extractCompileSdk(text: String): Int? {
        val releaseRegex = Regex("""compileSdk\s*\{[^}]*release\s*\(\s*(\d+)\s*\)""")
        releaseRegex.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        return extractIntProperty(text, "compileSdk")
    }

    private fun extractGradleWrapperVersion(wrapperText: String): String? {
        val regex = Regex("""gradle-([0-9]+\.[0-9]+(?:\.[0-9]+)?)-""")
        return regex.find(wrapperText)?.groupValues?.getOrNull(1)
    }

    private fun extractTomlOrPluginVersion(
        tomlText: String,
        rootBuildText: String,
        tomlKey: String,
        pluginId: String
    ): String? {
        val tomlRegex = Regex("""(?m)^$tomlKey\s*=\s*["']([^"']+)["']""")
        tomlRegex.find(tomlText)?.groupValues?.getOrNull(1)?.let { return it }

        val pluginRegex = Regex("""id\s*\(\s*["']$pluginId["']\s*\)\s*version\s*["']([^"']+)["']""")
        return pluginRegex.find(rootBuildText)?.groupValues?.getOrNull(1)
    }

    internal fun extractJvmTarget(appBuildText: String, rootBuildText: String = ""): String? {
        val combined = stripComments(appBuildText + "\n" + rootBuildText)

        // kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } } or JvmTarget.JVM_1_8
        Regex("""JvmTarget\.JVM_(1_8|8|11|17|21)\b""").find(combined)?.groupValues?.getOrNull(1)?.let {
            return normalizeJvmVersion(it)
        }
        // kotlinOptions { jvmTarget = "17" } or jvmTarget = '1.8'
        Regex("""\bjvmTarget\s*(?:=\s*|\(\s*|\s+)["']?(1\.8|8|11|17|21)["']?""").find(combined)?.groupValues?.getOrNull(1)?.let {
            return normalizeJvmVersion(it)
        }
        // kotlin { jvmToolchain(17) }
        Regex("""\bjvmToolchain\s*\(\s*(8|11|17|21)\s*\)""").find(combined)?.groupValues?.getOrNull(1)?.let {
            return normalizeJvmVersion(it)
        }
        // compileOptions { targetCompatibility / sourceCompatibility = JavaVersion.VERSION_17 }
        Regex("""\b(?:targetCompatibility|sourceCompatibility)\s*(?:=\s*|\s+)(?:JavaVersion\.VERSION_(1_8|8|11|17|21)|["']?(1\.8|8|11|17|21)["']?)""")
            .find(combined)?.let { m ->
                val raw = m.groupValues[1].ifBlank { m.groupValues[2] }
                if (raw.isNotBlank()) return normalizeJvmVersion(raw)
            }
        return null
    }

    private fun normalizeJvmVersion(raw: String): String = when (raw.trim()) {
        "1_8", "1.8", "8" -> "1.8"
        "11" -> "11"
        "17" -> "17"
        "21" -> "21"
        else -> "11"
    }

    private fun stripComments(text: String): String {
        return text
            .replace(Regex("""/\*[\s\S]*?\*/"""), "")
            .lineSequence()
            .map { line ->
                val idx = line.indexOf("//")
                if (idx >= 0) line.substring(0, idx) else line
            }
            .joinToString("\n")
    }

    private fun extractDependencies(buildText: String, tomlText: String): List<String> {
        val cleanedBuild = stripComments(buildText)

        val versionsMap = mutableMapOf<String, String>()
        val verRegex = Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*["']([^"']+)["']""")
        verRegex.findAll(tomlText).forEach { m ->
            versionsMap[m.groupValues[1]] = m.groupValues[2]
        }

        val tomlLibsByAlias = mutableMapOf<String, String>()
        val tomlStringRegex = Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*["']([^"':\s]+:[^"':\s]+(?::[^"'\s]+)?)["']""")
        tomlStringRegex.findAll(tomlText).forEach { m ->
            val alias = m.groupValues[1]
            val coord = m.groupValues[2]
            val normalizedKey = alias.replace('-', '.').replace('_', '.').lowercase()
            tomlLibsByAlias[normalizedKey] = coord
        }

        val tomlLineRegex = Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*\{([^}]+)\}""")
        tomlLineRegex.findAll(tomlText).forEach { m ->
            val alias = m.groupValues[1]
            val body = m.groupValues[2]
            val moduleVal = Regex("""\bmodule\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val group = moduleVal?.substringBefore(':', "")?.takeIf { it.isNotBlank() }
                ?: Regex("""\bgroup\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val name = moduleVal?.substringAfter(':', "")?.takeIf { it.isNotBlank() }
                ?: Regex("""\bname\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val ref = Regex("""\bversion\.ref\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val directVer = Regex("""\bversion\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val resolvedVer = directVer ?: ref?.let { versionsMap[it] }.orEmpty()
            if (!group.isNullOrBlank() && !name.isNullOrBlank()) {
                val coord = if (resolvedVer.isNotBlank()) "$group:$name:$resolvedVer" else "$group:$name"
                val normalizedKey = alias.replace('-', '.').replace('_', '.').lowercase()
                tomlLibsByAlias[normalizedKey] = coord
            }
        }

        val bundlesMap = mutableMapOf<String, List<String>>()
        val bundlesSectionIdx = tomlText.indexOf("[bundles]")
        if (bundlesSectionIdx >= 0) {
            val afterBundles = tomlText.substring(bundlesSectionIdx + "[bundles]".length)
            val nextSectionIdx = afterBundles.indexOf('\n' + "[")
            val bundlesBody = if (nextSectionIdx >= 0) afterBundles.substring(0, nextSectionIdx) else afterBundles
            val bundleRegex = Regex("""(?ms)^([A-Za-z0-9_-]+)\s*=\s*\[([^\]]*)\]""")
            bundleRegex.findAll(bundlesBody).forEach { m ->
                val bundleAlias = m.groupValues[1].replace('-', '.').replace('_', '.').lowercase()
                val items = Regex("""["']([^"']+)["']""").findAll(m.groupValues[2])
                    .mapNotNull { item ->
                        val libKey = item.groupValues[1].replace('-', '.').replace('_', '.').lowercase()
                        tomlLibsByAlias[libKey]
                    }
                    .toList()
                if (items.isNotEmpty()) {
                    bundlesMap[bundleAlias] = items
                }
            }
        }

        val extracted = linkedSetOf<String>()
        extractDependencyExpressions(cleanedBuild).forEach { expr ->
            var raw = expr.trim()
            if (raw.startsWith("project(") || raw.startsWith("fileTree(") || raw.startsWith("files(")) {
                return@forEach
            }
            if (raw.startsWith("platform(") && raw.endsWith(")")) {
                raw = raw.removePrefix("platform(").removeSuffix(")").trim()
            }
            if (raw.startsWith("libs.bundles.")) {
                val bundleKey = raw.removePrefix("libs.bundles.").trim().lowercase()
                bundlesMap[bundleKey]?.let { extracted.addAll(it) }
            } else if (raw.startsWith("libs.")) {
                val key = raw.removePrefix("libs.").trim().lowercase()
                tomlLibsByAlias[key]?.let { extracted.add(it) }
            } else {
                val unquoted = raw.trim('"', '\'')
                if (unquoted.isNotBlank() && unquoted.contains(":")) {
                    extracted.add(unquoted)
                }
            }
        }

        return extracted.take(80)
    }

    private fun extractDependencyExpressions(cleanedBuild: String): List<String> {
        val out = mutableListOf<String>()
        val headerRegex = Regex("""(?m)^\s*(?:implementation|api|compileOnly|runtimeOnly)\b""")
        headerRegex.findAll(cleanedBuild).forEach { match ->
            var i = match.range.last + 1
            while (i < cleanedBuild.length && cleanedBuild[i].isWhitespace() && cleanedBuild[i] != '\n') {
                i++
            }
            if (i >= cleanedBuild.length) return@forEach
            when (cleanedBuild[i]) {
                '(' -> {
                    var depth = 0
                    val start = i + 1
                    var j = i
                    while (j < cleanedBuild.length) {
                        when (cleanedBuild[j]) {
                            '(' -> depth++
                            ')' -> {
                                depth--
                                if (depth == 0) {
                                    out.add(cleanedBuild.substring(start, j))
                                    break
                                }
                            }
                        }
                        j++
                    }
                }
                '"', '\'' -> {
                    val quote = cleanedBuild[i]
                    val start = i + 1
                    val end = cleanedBuild.indexOf(quote, start)
                    if (end > start) {
                        out.add(cleanedBuild.substring(start, end))
                    }
                }
            }
        }
        return out
    }

    private fun extractTomlPluginsMap(tomlText: String): Map<String, Pair<String, String?>> {
        val versionsMap = mutableMapOf<String, String>()
        Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*["']([^"']+)["']""").findAll(tomlText).forEach {
            versionsMap[it.groupValues[1]] = it.groupValues[2]
        }
        val map = mutableMapOf<String, Pair<String, String?>>()
        Regex("""(?m)^([A-Za-z0-9_-]+)\s*=\s*\{([^}]*)\}""").findAll(tomlText).forEach { m ->
            val alias = m.groupValues[1].replace('-', '.').replace('_', '.').lowercase()
            val body = m.groupValues[2]
            val id = Regex("""\bid\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
                ?: return@forEach
            val ref = Regex("""\bversion\.ref\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val direct = Regex("""\bversion\s*=\s*["']([^"']+)["']""").find(body)?.groupValues?.getOrNull(1)
            val resolvedVer = direct ?: ref?.let { versionsMap[it] }
            map[alias] = id to resolvedVer
        }
        return map
    }

    private fun extractPlugins(appBuildText: String, tomlText: String): List<String> {
        val cleaned = stripComments(appBuildText)
        val tomlPlugins = extractTomlPluginsMap(tomlText)

        val idRegex = Regex("""id\s*\(\s*["']([^"']+)["']\s*\)""")
        val groovyIdRegex = Regex("""id\s+["']([^"']+)["']""")
        val applyPluginRegex = Regex("""apply\s*(?:\(\s*plugin\s*=\s*|\s+plugin\s*:\s*)["']([^"']+)["']""")
        val aliasRegex = Regex("""alias\s*\(\s*libs\.plugins\.([A-Za-z0-9_.]+)\s*\)""")

        val fromIds = idRegex.findAll(cleaned).map { it.groupValues[1] }
        val fromGroovyIds = groovyIdRegex.findAll(cleaned).map { it.groupValues[1] }
        val fromApply = applyPluginRegex.findAll(cleaned).map { it.groupValues[1] }
        val fromAliases = aliasRegex.findAll(cleaned).mapNotNull { m ->
            val key = m.groupValues[1].lowercase()
            tomlPlugins[key]?.first
        }

        return (fromIds + fromGroovyIds + fromApply + fromAliases).distinct().toList()
    }

    private fun extractPluginVersions(
        rootBuildText: String,
        appBuildText: String,
        tomlText: String
    ): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val combined = stripComments(rootBuildText + "\n" + appBuildText)
        val appliedSet = extractPlugins(appBuildText, tomlText).toSet()
        val tomlPlugins = extractTomlPluginsMap(tomlText)

        appliedSet.forEach { id ->
            tomlPlugins.values.firstOrNull { it.first == id }?.second?.let { ver ->
                result[id] = ver
            }
        }

        Regex("""id\s*\(\s*["']([^"']+)["']\s*\)\s*(?:\.\s*version|version)\s*\(?\s*["']([^"']+)["']\s*\)?""")
            .findAll(combined).forEach {
                if (it.groupValues[1] in appliedSet || appliedSet.isEmpty()) {
                    result[it.groupValues[1]] = it.groupValues[2]
                }
            }
        Regex("""id\s+["']([^"']+)["']\s+version\s+["']([^"']+)["']""")
            .findAll(combined).forEach {
                if (it.groupValues[1] in appliedSet || appliedSet.isEmpty()) {
                    result[it.groupValues[1]] = it.groupValues[2]
                }
            }
        return result
    }

    private fun extractNamedBlockKeys(buildText: String, blockName: String): List<String> {
        val blockIdx = buildText.indexOf(blockName)
        if (blockIdx < 0) return emptyList()
        val braceStart = buildText.indexOf('{', blockIdx)
        if (braceStart < 0) return emptyList()
        var depth = 0
        var endIdx = braceStart
        while (endIdx < buildText.length) {
            when (buildText[endIdx]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) break
                }
            }
            endIdx++
        }
        val slice = buildText.substring(braceStart + 1, endIdx.coerceAtMost(buildText.length))
        val ignored = setOf("getByName", "create", "named", "maybeCreate", "matching", "all")
        return Regex("""(?:create|named|getByName)\s*\(\s*["']([^"']+)["']\s*\)|(?m)^\s*([A-Za-z0-9_-]+)\s*\{""")
            .findAll(slice)
            .mapNotNull { m ->
                val name = m.groupValues[1].ifBlank { m.groupValues[2] }
                name.takeIf { it.isNotBlank() && it !in ignored }
            }
            .distinct()
            .toList()
    }

    private data class ManifestSummary(
        val packageName: String?,
        val permissions: List<String>
    )

    private fun parseManifest(xmlContent: String): ManifestSummary {
        var packageName: String? = null
        val permissions = mutableListOf<String>()
        try {
            val parser = Xml.newPullParser()
            parser.setInput(StringReader(xmlContent))
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG) {
                    when (parser.name) {
                        "manifest" -> {
                            packageName = parser.getAttributeValue(null, "package")
                        }
                        "uses-permission" -> {
                            val name = parser.getAttributeValue("http://schemas.android.com/apk/res/android", "name")
                                ?: parser.getAttributeValue(null, "android:name")
                            if (!name.isNullOrBlank()) {
                                permissions.add(name.substringAfterLast('.'))
                            }
                        }
                    }
                }
                eventType = parser.next()
            }
        } catch (_: Exception) {
            // Best-effort manifest inspection; non-fatal if malformed
        }
        return ManifestSummary(packageName = packageName, permissions = permissions.distinct())
    }
}
