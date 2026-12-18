package com.example.engine.build

import java.io.File
import org.json.JSONObject

class GradleProjectParser {

  fun inspectProject(projectRoot: File): ProjectInspection {
    val modules = discoverModules(projectRoot)
    val topoOrder = topologicalSort(modules)
    val appModule =
      modules.firstOrNull { it.isAppModule }
        ?: modules.firstOrNull()
        ?: GradleModuleInfo(
          path = ":app",
          directory = File(projectRoot, "app").takeIf { it.exists() } ?: projectRoot,
          isAppModule = true,
          namespace = "com.example.generated",
          dependencies = emptyList(),
          declaredLibraries = emptyList(),
        )

    val appBuildFile = findBuildGradle(appModule.directory)
    val appBuildText = appBuildFile?.readText().orEmpty()
    val manifestFile = File(appModule.directory, "src/main/AndroidManifest.xml")
    val manifestText = if (manifestFile.exists()) manifestFile.readText() else ""

    val applicationId =
      extractStringProperty(appBuildText, "applicationId")
        ?: extractXmlAttribute(manifestText, "package")
        ?: appModule.namespace
    val versionCode = extractIntProperty(appBuildText, "versionCode") ?: 1
    val versionName = extractStringProperty(appBuildText, "versionName") ?: "1.0"
    val minSdk = extractIntProperty(appBuildText, "minSdk") ?: 24
    val targetSdk = extractIntProperty(appBuildText, "targetSdk") ?: 36

    val flavorDimensions = parseFlavorDimensions(appBuildText)
    val flavors = parseProductFlavors(appBuildText, flavorDimensions)
    val variants = buildVariants(applicationId, versionName, flavors)

    val blockingIssues = mutableListOf<GuardrailIssue>()
    val warnings = mutableListOf<String>()

    // Scan all files for NDK/CMake and custom Gradle tasks
    scanGuardrails(projectRoot, modules, blockingIssues, warnings)

    // Scan Firebase & google-services.json
    val allDeclaredLibs = modules.flatMap { it.declaredLibraries }.distinct()
    val hasFirebasePlugin =
      appBuildText.contains("com.google.gms.google-services") ||
        appBuildText.contains("google.services") ||
        allDeclaredLibs.any { it.contains("firebase", ignoreCase = true) }

    val googleServicesFile =
      listOf(
          File(appModule.directory, "google-services.json"),
          File(projectRoot, "google-services.json"),
        )
        .firstOrNull { it.exists() }

    val parsedGoogleServices =
      googleServicesFile?.let { parseGoogleServicesJson(it, applicationId) }
    val packageMatches =
      parsedGoogleServices?.let {
        it.packageName == applicationId ||
          variants.any { v -> v.effectiveApplicationId == it.packageName }
      } ?: false

    if (hasFirebasePlugin && googleServicesFile == null) {
      blockingIssues.add(
        GuardrailIssue(
          code = "MISSING_GOOGLE_SERVICES_JSON",
          title = "Firebase google-services.json missing",
          message =
            "Project applies com.google.gms.google-services or Firebase dependencies, but google-services.json was not found in ${appModule.path}/. Add google-services.json from Firebase Console or remove the plugin.",
          filePath = appBuildFile?.relativeTo(projectRoot)?.path ?: "app/build.gradle.kts",
          lineNumber = 1,
          blocking = true,
        )
      )
    } else if (hasFirebasePlugin && parsedGoogleServices == null) {
      blockingIssues.add(
        GuardrailIssue(
          code = "INVALID_GOOGLE_SERVICES_JSON",
          title = "Invalid google-services.json",
          message =
            "google-services.json exists but could not be parsed (missing project_info or client[].client_info.mobilesdk_app_id).",
          filePath = googleServicesFile?.relativeTo(projectRoot)?.path ?: "google-services.json",
          lineNumber = 1,
          blocking = true,
        )
      )
    } else if (hasFirebasePlugin && parsedGoogleServices != null && !packageMatches) {
      blockingIssues.add(
        GuardrailIssue(
          code = "FIREBASE_PACKAGE_MISMATCH",
          title = "Firebase package_name mismatch",
          message =
            "google-services.json defines package '${parsedGoogleServices.packageName}', which does not match applicationId '$applicationId'.",
          filePath = googleServicesFile?.relativeTo(projectRoot)?.path ?: "google-services.json",
          lineNumber = 1,
          blocking = true,
        )
      )
    }

    val detectedAnnotations = detectAnnotationsInSources(projectRoot)
    val proguardFile = File(appModule.directory, "proguard-rules.pro")
    val proguardRulesText = if (proguardFile.exists()) proguardFile.readText() else ""

    val projectName =
      extractSettingsRootName(projectRoot)
        ?: extractXmlStringResource(appModule.directory, "app_name")
        ?: projectRoot.name

    return ProjectInspection(
      projectName = projectName,
      applicationId = applicationId,
      versionCode = versionCode,
      versionName = versionName,
      minSdk = minSdk,
      targetSdk = targetSdk,
      modules = modules,
      topologicalBuildOrder = topoOrder,
      flavorDimensions = flavorDimensions,
      flavors = flavors,
      variants = variants,
      hasFirebasePlugin = hasFirebasePlugin,
      hasGoogleServicesJson = googleServicesFile != null,
      googleServicesConfig = parsedGoogleServices,
      googleServicesPackageMatch = packageMatches,
      detectedAnnotations = detectedAnnotations,
      detectedLibraries = allDeclaredLibs,
      blockingIssues = blockingIssues,
      warnings = warnings,
      proguardRulesText = proguardRulesText,
    )
  }

  private fun discoverModules(projectRoot: File): List<GradleModuleInfo> {
    val settingsFile =
      listOf(File(projectRoot, "settings.gradle.kts"), File(projectRoot, "settings.gradle"))
        .firstOrNull { it.exists() }
    val includedPaths = linkedSetOf<String>()

    if (settingsFile != null) {
      val content = settingsFile.readText()
      val includeRegex = Regex("""include\s*\(([^)]+)\)|include\s+([^\n\r]+)""")
      includeRegex.findAll(content).forEach { match ->
        val block = match.groupValues[1].ifBlank { match.groupValues[2] }
        Regex("""["'](:[^"']+)["']""").findAll(block).forEach { item ->
          includedPaths.add(item.groupValues[1])
        }
      }
    }

    if (includedPaths.isEmpty()) {
      val appDir = File(projectRoot, "app")
      if (appDir.exists()) {
        includedPaths.add(":app")
      } else {
        includedPaths.add(":")
      }
    }

    return includedPaths.map { modPath ->
      val rel = modPath.trimStart(':').replace(':', '/')
      val modDir = if (rel.isEmpty()) projectRoot else File(projectRoot, rel)
      val buildFile = findBuildGradle(modDir)
      val text = buildFile?.readText().orEmpty()
      val isApp =
        text.contains("com.android.application") ||
          text.contains("libs.plugins.android.application") ||
          modPath == ":app"
      val ns =
        extractStringProperty(text, "namespace")
          ?: extractStringProperty(text, "applicationId")
          ?: "com.example.${modPath.trimStart(':').replace(':', '.').ifEmpty { "app" }}"
      val projDeps =
        Regex("""project\s*\(\s*["'](:[^"']+)["']\s*\)""")
          .findAll(text)
          .map { it.groupValues[1] }
          .distinct()
          .toList()
      val libs = extractDeclaredLibraries(text)
      GradleModuleInfo(
        path = modPath,
        directory = modDir,
        isAppModule = isApp,
        namespace = ns,
        dependencies = projDeps,
        declaredLibraries = libs,
      )
    }
  }

  fun topologicalSort(modules: List<GradleModuleInfo>): List<String> {
    val byPath = modules.associateBy { it.path }
    val inDegree = modules.associate { it.path to 0 }.toMutableMap()
    val dependents = modules.associate { it.path to mutableListOf<String>() }.toMutableMap()

    for (m in modules) {
      for (dep in m.dependencies) {
        if (byPath.containsKey(dep)) {
          inDegree[m.path] = (inDegree[m.path] ?: 0) + 1
          dependents[dep]?.add(m.path)
        }
      }
    }

    val queue = ArrayDeque(inDegree.filterValues { it == 0 }.keys.sorted())
    val order = mutableListOf<String>()
    while (queue.isNotEmpty()) {
      val cur = queue.removeFirst()
      order.add(cur)
      for (next in dependents[cur].orEmpty().sorted()) {
        val updated = (inDegree[next] ?: 1) - 1
        inDegree[next] = updated
        if (updated == 0) queue.addLast(next)
      }
    }

    if (order.size != modules.size) {
      val stuck = modules.map { it.path }.filterNot { it in order }
      throw IllegalStateException("Circular multi-module dependency detected involving: $stuck")
    }
    return order
  }

  private fun parseFlavorDimensions(buildText: String): List<String> {
    val dims = mutableListOf<String>()
    val regex = Regex("""flavorDimensions\s*\+?=\s*listOf\(([^)]+)\)|flavorDimensions\s+([^\n\r]+)""")
    regex.findAll(buildText).forEach { match ->
      val raw = match.groupValues[1].ifBlank { match.groupValues[2] }
      Regex("""["']([^"']+)["']""").findAll(raw).forEach { dims.add(it.groupValues[1]) }
    }
    return dims.distinct()
  }

  private fun parseProductFlavors(
    buildText: String,
    dimensions: List<String>,
  ): List<BuildFlavor> {
    val block = extractBracedBlock(buildText, "productFlavors") ?: return emptyList()
    val flavors = mutableListOf<BuildFlavor>()
    val entryRegex = Regex("""(?:create\(\s*["']([A-Za-z0-9_]+)["']\s*\)|([A-Za-z0-9_]+))\s*\{""")
    var idx = 0
    while (idx < block.length) {
      val match = entryRegex.find(block, idx) ?: break
      val name = match.groupValues[1].ifBlank { match.groupValues[2] }
      val innerStart = match.range.last + 1
      val innerEnd = findMatchingBrace(block, innerStart - 1)
      if (innerEnd <= innerStart) break
      val body = block.substring(innerStart, innerEnd)
      val dim = extractStringProperty(body, "dimension") ?: dimensions.firstOrNull() ?: "tier"
      val appIdSuffix = extractStringProperty(body, "applicationIdSuffix").orEmpty()
      val verSuffix = extractStringProperty(body, "versionNameSuffix").orEmpty()
      val fields = parseBuildConfigFields(body)
      flavors.add(
        BuildFlavor(
          name = name,
          dimension = dim,
          applicationIdSuffix = appIdSuffix,
          versionNameSuffix = verSuffix,
          buildConfigFields = fields,
        )
      )
      idx = innerEnd + 1
    }
    return flavors
  }

  private fun buildVariants(
    baseAppId: String,
    baseVersionName: String,
    flavors: List<BuildFlavor>,
  ): List<BuildVariantInfo> {
    val buildTypes = listOf(BuildTypeOption.DEBUG, BuildTypeOption.RELEASE)
    if (flavors.isEmpty()) {
      return buildTypes.map { bt ->
        BuildVariantInfo(
          name = bt.id,
          flavorName = null,
          buildType = bt,
          effectiveApplicationId =
            if (bt == BuildTypeOption.DEBUG) baseAppId else baseAppId,
          effectiveVersionName = baseVersionName,
        )
      }
    }
    return flavors.flatMap { flavor ->
      buildTypes.map { bt ->
        val capBt = bt.id.replaceFirstChar { it.uppercaseChar() }
        BuildVariantInfo(
          name = "${flavor.name}$capBt",
          flavorName = flavor.name,
          buildType = bt,
          effectiveApplicationId = baseAppId + flavor.applicationIdSuffix,
          effectiveVersionName = baseVersionName + flavor.versionNameSuffix,
        )
      }
    }
  }

  private fun scanGuardrails(
    projectRoot: File,
    modules: List<GradleModuleInfo>,
    blockingIssues: MutableList<GuardrailIssue>,
    warnings: MutableList<String>,
  ) {
    // 1. Check CMakeLists.txt / Android.mk / native C/C++ sources
    projectRoot
      .walkTopDown()
      .filter { it.isFile }
      .forEach { file ->
        val rel = file.relativeTo(projectRoot).path
        if (file.name == "CMakeLists.txt" || file.name == "Android.mk" || file.name == "Application.mk") {
          blockingIssues.add(
            GuardrailIssue(
              code = "UNSUPPORTED_NDK_CMAKE",
              title = "NDK / C/C++ (${file.name}) not supported",
              message =
                "Found $rel. On-device APK builder cannot compile native C/C++ via NDK/CMake because the NDK toolchain exceeds mobile device storage and ABI limits.",
              filePath = rel,
              lineNumber = 1,
              blocking = true,
            )
          )
        } else if (file.extension.lowercase() in setOf("cpp", "cc", "cxx", "c")) {
          blockingIssues.add(
            GuardrailIssue(
              code = "UNSUPPORTED_NATIVE_CPP",
              title = "Native C/C++ source detected",
              message =
                "Found native file $rel. Remove externalNativeBuild/C++ sources or prebuild .so libraries outside the device.",
              filePath = rel,
              lineNumber = 1,
              blocking = true,
            )
          )
        }
      }

    // 2. Scan Gradle files for externalNativeBuild, ndkBuild, and custom Gradle tasks
    val gradleFiles =
      (listOfNotNull(
          File(projectRoot, "build.gradle").takeIf { it.exists() },
          File(projectRoot, "build.gradle.kts").takeIf { it.exists() },
        ) + modules.mapNotNull { findBuildGradle(it.directory) })
        .distinctBy { it.absolutePath }

    gradleFiles.forEach { gf ->
      val rel = gf.relativeTo(projectRoot).path
      gf.readLines().forEachIndexed { idx, line ->
        val trimmed = line.trim()
        if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
        val lineNo = idx + 1
        if (
          trimmed.contains("externalNativeBuild") ||
            trimmed.contains("ndkBuild") ||
            Regex("""\bcmake\s*\{""").containsMatchIn(trimmed)
        ) {
          blockingIssues.add(
            GuardrailIssue(
              code = "UNSUPPORTED_EXTERNAL_NATIVE_BUILD",
              title = "NDK externalNativeBuild block unsupported",
              message =
                "Detected '$trimmed' in $rel:$lineNo. NDK / CMake builds cannot execute on-device.",
              filePath = rel,
              lineNumber = lineNo,
              blocking = true,
            )
          )
        }
        if (
          Regex("""\btasks\.(register|create)\b|\b(doFirst|doLast)\s*\{""").containsMatchIn(trimmed)
        ) {
          blockingIssues.add(
            GuardrailIssue(
              code = "UNSUPPORTED_CUSTOM_GRADLE_TASK",
              title = "Custom Gradle task unsupported",
              message =
                "Detected custom Gradle task '$trimmed' in $rel:$lineNo. Standalone on-device compiler cannot execute arbitrary Gradle build tasks.",
              filePath = rel,
              lineNumber = lineNo,
              blocking = true,
            )
          )
        }
      }
    }

    if (modules.size > 4) {
      warnings.add("Large multi-module graph (${modules.size} modules) — monitor device RAM.")
    }
  }

  private fun parseGoogleServicesJson(
    file: File,
    fallbackPackage: String,
  ): GoogleServicesConfig? {
    return runCatching {
        val root = JSONObject(file.readText())
        val projectInfo = root.getJSONObject("project_info")
        val projectId = projectInfo.getString("project_id")
        val projectNumber = projectInfo.optString("project_number", "")
        val storageBucket = projectInfo.optString("storage_bucket", "")

        val clients = root.getJSONArray("client")
        if (clients.length() == 0) return null
        var chosen = clients.getJSONObject(0)
        for (i in 0 until clients.length()) {
          val candidate = clients.getJSONObject(i)
          val pkg =
            candidate
              .optJSONObject("client_info")
              ?.optJSONObject("android_client_info")
              ?.optString("package_name")
          if (pkg == fallbackPackage) {
            chosen = candidate
            break
          }
        }
        val clientInfo = chosen.getJSONObject("client_info")
        val mobilesdkAppId = clientInfo.getString("mobilesdk_app_id")
        val pkgName =
          clientInfo.getJSONObject("android_client_info").getString("package_name")
        val apiKey =
          chosen.optJSONArray("api_key")?.optJSONObject(0)?.optString("current_key").orEmpty()
        var webClientId = ""
        val oauthClients = chosen.optJSONArray("oauth_client")
        if (oauthClients != null) {
          for (i in 0 until oauthClients.length()) {
            val oc = oauthClients.getJSONObject(i)
            if (oc.optInt("client_type") == 3) {
              webClientId = oc.optString("client_id")
              break
            }
          }
        }

        GoogleServicesConfig(
          projectId = projectId,
          projectNumber = projectNumber,
          mobilesdkAppId = mobilesdkAppId,
          apiKey = apiKey,
          storageBucket = storageBucket,
          packageName = pkgName,
          defaultWebClientId = webClientId,
        )
      }
      .getOrNull()
  }

  private fun detectAnnotationsInSources(projectRoot: File): List<String> {
    val markers =
      listOf(
        "@Entity",
        "@Dao",
        "@Database",
        "@HiltAndroidApp",
        "@AndroidEntryPoint",
        "@Module",
        "@Provides",
        "@Inject",
        "@JsonClass",
        "@Composable",
      )
    val found = linkedSetOf<String>()
    projectRoot
      .walkTopDown()
      .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
      .forEach { file ->
        val txt = file.readText()
        markers.forEach { m -> if (txt.contains(m)) found.add(m) }
      }
    return found.toList()
  }

  private fun extractDeclaredLibraries(buildText: String): List<String> {
    val libs = linkedSetOf<String>()
    val patterns =
      listOf(
        "compose",
        "material3",
        "foundation",
        "retrofit",
        "okhttp",
        "room",
        "hilt",
        "dagger",
        "moshi",
        "coroutines",
        "firebase",
        "ksp",
        "kapt",
      )
    Regex("""["']([a-zA-Z0-9._-]+:[a-zA-Z0-9._-]+(?::[a-zA-Z0-9._-]+)?)["']""")
      .findAll(buildText)
      .forEach { libs.add(it.groupValues[1]) }
    Regex("""libs\.[a-zA-Z0-9._-]+""").findAll(buildText).forEach { libs.add(it.value) }
    patterns.forEach { key ->
      if (buildText.contains(key, ignoreCase = true) && libs.none { it.contains(key, true) }) {
        libs.add(key)
      }
    }
    return libs.toList()
  }

  private fun parseBuildConfigFields(body: String): Map<String, Pair<String, String>> {
    val map = linkedMapOf<String, Pair<String, String>>()
    val regex =
      Regex("""buildConfigField\s*\(?\s*["']([^"']+)["']\s*,\s*["']([^"']+)["']\s*,\s*["'](.+?)["']\s*\)?""")
    regex.findAll(body).forEach { m ->
      map[m.groupValues[2]] = m.groupValues[1] to m.groupValues[3]
    }
    return map
  }

  private fun extractSettingsRootName(projectRoot: File): String? {
    val f =
      listOf(File(projectRoot, "settings.gradle.kts"), File(projectRoot, "settings.gradle"))
        .firstOrNull { it.exists() } ?: return null
    return extractStringProperty(f.readText(), "rootProject.name")
  }

  private fun extractXmlStringResource(moduleDir: File, key: String): String? {
    val f = File(moduleDir, "src/main/res/values/strings.xml")
    if (!f.exists()) return null
    val m = Regex("""<string\s+name="$key"[^>]*>([^<]+)</string>""").find(f.readText())
    return m?.groupValues?.get(1)?.trim()
  }

  private fun findBuildGradle(dir: File): File? =
    listOf(File(dir, "build.gradle.kts"), File(dir, "build.gradle")).firstOrNull { it.exists() }

  private fun extractStringProperty(text: String, key: String): String? {
    val escaped = Regex.escape(key)
    val regex = Regex("""$escaped\s*(?:=|\s)\s*["']([^"']+)["']""")
    return regex.find(text)?.groupValues?.get(1)
  }

  private fun extractIntProperty(text: String, key: String): Int? {
    val regex = Regex("""\b${Regex.escape(key)}\s*(?:=|\s)\s*(\d+)""")
    return regex.find(text)?.groupValues?.get(1)?.toIntOrNull()
  }

  private fun extractXmlAttribute(xml: String, attr: String): String? {
    val regex = Regex("""\b${Regex.escape(attr)}\s*=\s*["']([^"']+)["']""")
    return regex.find(xml)?.groupValues?.get(1)
  }

  private fun extractBracedBlock(text: String, blockName: String): String? {
    val idx = Regex("""\b${Regex.escape(blockName)}\s*\{""").find(text)?.range?.last ?: return null
    val end = findMatchingBrace(text, idx)
    return if (end > idx) text.substring(idx + 1, end) else null
  }

  private fun findMatchingBrace(text: String, openIndex: Int): Int {
    if (openIndex < 0 || openIndex >= text.length || text[openIndex] != '{') return -1
    var depth = 0
    for (i in openIndex until text.length) {
      when (text[i]) {
        '{' -> depth++
        '}' -> {
          depth--
          if (depth == 0) return i
        }
      }
    }
    return -1
  }
}
