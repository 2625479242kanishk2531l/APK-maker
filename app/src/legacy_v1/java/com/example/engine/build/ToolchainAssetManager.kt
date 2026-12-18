package com.example.engine.build

import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import org.json.JSONObject

class ToolchainAssetManager(private val context: Context) {

  data class UnpackResult(
    val sdkJar: File?,
    val libraryZips: Map<String, File>,
    val verifiedPacks: List<PackVerificationStatus>,
    val availableLibraries: Set<String>,
  )

  fun readPackManifestStatuses(): List<PackVerificationStatus> {
    return runCatching {
        val manifestJson =
          context.assets.open("PACK_MANIFEST.json").bufferedReader().use { it.readText() }
        val root = JSONObject(manifestJson)
        val packs = root.getJSONArray("packs")
        val shaSums = readSha256Sums()
        buildList {
          for (i in 0 until packs.length()) {
            val pack = packs.getJSONObject(i)
            val id = pack.getString("id")
            val title = pack.getString("title")
            val chunksArr = pack.getJSONArray("chunks")
            val libsArr = pack.getJSONArray("libraries")
            val libs = buildList {
              for (j in 0 until libsArr.length()) add(libsArr.getString(j))
            }
            var totalBytes = 0L
            var allChunksVerified = true
            for (c in 0 until chunksArr.length()) {
              val chunkObj = chunksArr.getJSONObject(c)
              val fileName = chunkObj.getString("file")
              val expectedSha = shaSums[fileName] ?: chunkObj.getString("sha256")
              totalBytes += chunkObj.getLong("sizeBytes")
              val actualSha = computeAssetSha256(fileName)
              if (actualSha == null || !actualSha.equals(expectedSha, ignoreCase = true)) {
                allChunksVerified = false
              }
            }
            add(
              PackVerificationStatus(
                id = id,
                title = title,
                chunkCount = chunksArr.length(),
                totalBytes = totalBytes,
                verified = allChunksVerified,
                libraries = libs,
                sha256Preview = pack.getString("reassembledSha256").take(16),
              )
            )
          }
        }
      }
      .getOrElse { emptyList() }
  }

  fun unpackAndVerify(workDir: File, onLog: (String) -> Unit = {}): UnpackResult {
    val toolchainDir = File(workDir, "toolchain").apply { mkdirs() }
    val manifestText =
      context.assets.open("PACK_MANIFEST.json").bufferedReader().use { it.readText() }
    val shaSums = readSha256Sums()
    val root = JSONObject(manifestText)
    val packs = root.getJSONArray("packs")

    var sdkJar: File? = null
    val libraryZips = linkedMapOf<String, File>()
    val statuses = mutableListOf<PackVerificationStatus>()
    val availableLibraries = linkedSetOf<String>()

    for (i in 0 until packs.length()) {
      val pack = packs.getJSONObject(i)
      val id = pack.getString("id")
      val title = pack.getString("title")
      val reassembleTo = pack.getString("reassembleTo")
      val expectedFullSha = pack.getString("reassembledSha256")
      val chunksArr = pack.getJSONArray("chunks")
      val libsArr = pack.getJSONArray("libraries")
      val libs = buildList {
        for (j in 0 until libsArr.length()) add(libsArr.getString(j))
      }

      val targetFile = File(toolchainDir, reassembleTo).apply { parentFile?.mkdirs() }
      val digest = MessageDigest.getInstance("SHA-256")
      var totalBytes = 0L
      var chunksOk = true

      FileOutputStream(targetFile).use { fos ->
        val buffer = ByteArray(64 * 1024)
        for (c in 0 until chunksArr.length()) {
          val chunkObj = chunksArr.getJSONObject(c)
          val chunkFile = chunkObj.getString("file")
          val expectedChunkSha = shaSums[chunkFile] ?: chunkObj.getString("sha256")
          val chunkDigest = MessageDigest.getInstance("SHA-256")
          context.assets.open(chunkFile).use { input ->
            while (true) {
              val read = input.read(buffer)
              if (read <= 0) break
              fos.write(buffer, 0, read)
              digest.update(buffer, 0, read)
              chunkDigest.update(buffer, 0, read)
              totalBytes += read
            }
          }
          val actualChunkSha = chunkDigest.digest().toHex()
          if (!actualChunkSha.equals(expectedChunkSha, ignoreCase = true)) {
            chunksOk = false
            throw IllegalStateException(
              "Toolchain chunk SHA-256 mismatch for $chunkFile (expected $expectedChunkSha, got $actualChunkSha)"
            )
          }
        }
      }

      val actualFullSha = digest.digest().toHex()
      val fullOk = chunksOk && actualFullSha.equals(expectedFullSha, ignoreCase = true)
      if (!fullOk) {
        throw IllegalStateException(
          "Reassembled pack $id failed SHA-256 check (expected $expectedFullSha, got $actualFullSha)"
        )
      }

      if (id == "01_sdk") {
        sdkJar = targetFile
      } else {
        libraryZips[id] = targetFile
      }
      availableLibraries.addAll(libs)
      onLog("Verified pack [$id] $title (${chunksArr.length()} chunk(s), ${totalBytes / 1024} KB)")
      statuses.add(
        PackVerificationStatus(
          id = id,
          title = title,
          chunkCount = chunksArr.length(),
          totalBytes = totalBytes,
          verified = true,
          libraries = libs,
          sha256Preview = expectedFullSha.take(16),
        )
      )
    }

    return UnpackResult(
      sdkJar = sdkJar,
      libraryZips = libraryZips,
      verifiedPacks = statuses,
      availableLibraries = availableLibraries,
    )
  }

  fun collectDeviceDiagnostics(): DeviceDiagnostics {
    val (totalRamMb, availRamMb) = readProcMemInfo(context)
    val runtime = Runtime.getRuntime()
    val jvmMaxMb = runtime.maxMemory() / (1024 * 1024)
    val jvmUsedMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024 * 1024)
    val largeHeap = (context.applicationInfo.flags and ApplicationInfo.FLAG_LARGE_HEAP) != 0
    val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
    val isArm64 = abis.any { it.contains("arm64", ignoreCase = true) }

    val nativeAapt2 = locateHostOrNativeAapt2(context)
    val packStatuses = readPackManifestStatuses()
    val allLibs = packStatuses.flatMap { it.libraries }
    val composeOk =
      packStatuses.any { it.id == "03_compose_runtime_ui" && it.verified } &&
        packStatuses.any { it.id == "04_compose_foundation" && it.verified } &&
        packStatuses.any { it.id == "05_compose_material3_icons" && it.verified } &&
        allLibs.any { it.contains("compose.ui") } &&
        allLibs.any { it.contains("compose.foundation") } &&
        allLibs.any { it.contains("compose.material3") }

    val netRoomOk =
      packStatuses.any { it.id == "07_network_retrofit_okhttp" && it.verified } &&
        packStatuses.any { it.id == "08_room_dagger_hilt" && it.verified } &&
        allLibs.any { it.contains("retrofit") } &&
        allLibs.any { it.contains("okhttp") } &&
        allLibs.any { it.contains("room") }

    return DeviceDiagnostics(
      totalRamMb = totalRamMb,
      availableRamMb = availRamMb,
      jvmMaxHeapMb = jvmMaxMb,
      jvmUsedHeapMb = jvmUsedMb,
      largeHeapEnabled = largeHeap,
      supportedAbis = abis,
      isArm64 = isArm64,
      nativeAapt2Available = nativeAapt2 != null,
      nativeAapt2Source = nativeAapt2?.absolutePath ?: "Pure-Kotlin Binary AXML/ARSC Compiler",
      resourceCompilerMode =
        if (nativeAapt2 != null) "Native AAPT2 + Pure-Kotlin Fallback"
        else "Pure-Kotlin Binary AXML/ARSC Compiler",
      dexEngineMode =
        if (locateHostD8Jar() != null) "Host D8/R8 + Embedded Pure-Kotlin DEX Writer"
        else "Embedded Pure-Kotlin Bytecode/R8-Shrink & DEX Writer",
      packStatuses = packStatuses,
      composeLibrariesVerified = composeOk,
      networkAndRoomLibrariesVerified = netRoomOk,
    )
  }

  private fun readSha256Sums(): Map<String, String> {
    return runCatching {
        context.assets.open("SHA256SUMS.txt").bufferedReader().useLines { lines ->
          lines
            .mapNotNull { line ->
              val parts = line.trim().split(Regex("\\s+"))
              if (parts.size >= 2) parts[1] to parts[0] else null
            }
            .toMap()
        }
      }
      .getOrElse { emptyMap() }
  }

  private fun computeAssetSha256(assetName: String): String? {
    return runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(32 * 1024)
        context.assets.open(assetName).use { input ->
          while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
          }
        }
        digest.digest().toHex()
      }
      .getOrNull()
  }

  companion object {
    fun readProcMemInfo(context: Context): Pair<Long, Long> {
      val memFile = File("/proc/meminfo")
      if (memFile.exists() && memFile.canRead()) {
        var totalKb = 0L
        var availKb = 0L
        runCatching {
          memFile.forEachLine { line ->
            when {
              line.startsWith("MemTotal:") ->
                totalKb = line.filter(Char::isDigit).toLongOrNull() ?: 0L
              line.startsWith("MemAvailable:") ->
                availKb = line.filter(Char::isDigit).toLongOrNull() ?: 0L
            }
          }
        }
        if (totalKb > 0L) {
          return (totalKb / 1024L) to (availKb / 1024L)
        }
      }
      val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
      val mi = ActivityManager.MemoryInfo()
      am?.getMemoryInfo(mi)
      return (mi.totalMem / (1024L * 1024L)) to (mi.availMem / (1024L * 1024L))
    }

    fun locateHostOrNativeAapt2(context: Context): File? {
      val nativeDirPath = context.applicationInfo?.nativeLibraryDir
      if (!nativeDirPath.isNullOrBlank()) {
        val bundled = File(nativeDirPath, "libaapt2.so")
        if (bundled.exists() && bundled.canExecute()) return bundled
      }
      val osName = System.getProperty("os.name").orEmpty().lowercase()
      val osArch = System.getProperty("os.arch").orEmpty().lowercase()
      val isHostLinux = osName.contains("linux") && !osArch.contains("aarch64") && !osArch.contains("arm")
      if (isHostLinux) {
        val sdkRoot = System.getenv("ANDROID_SDK_ROOT") ?: "/opt/android/sdk"
        val candidates = listOf(
          File("$sdkRoot/build-tools/37.0.0/aapt2"),
          File("$sdkRoot/build-tools/36.0.0/aapt2"),
        )
        candidates.firstOrNull { it.exists() && it.canExecute() }?.let { return it }
      }
      return null
    }

    fun locateHostD8Jar(): File? {
      val osName = System.getProperty("os.name").orEmpty().lowercase()
      val osArch = System.getProperty("os.arch").orEmpty().lowercase()
      if (!osName.contains("linux") || osArch.contains("arm") || osArch.contains("aarch64")) {
        return null
      }
      val sdkRoot = System.getenv("ANDROID_SDK_ROOT") ?: "/opt/android/sdk"
      return listOf(
        File("$sdkRoot/build-tools/37.0.0/lib/d8.jar"),
        File("$sdkRoot/build-tools/36.0.0/lib/d8.jar"),
      ).firstOrNull { it.exists() }
    }
  }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
