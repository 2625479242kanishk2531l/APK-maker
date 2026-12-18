package com.example.engine.toolchain

import com.example.model.ManifestComponentSpec
import com.example.model.ToolchainComponentKind
import com.example.model.ToolchainPackManifest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

class ToolchainPackManifestParser {

    fun parse(manifestFile: File): Result<ToolchainPackManifest> = runCatching {
        require(manifestFile.isFile) { "Toolchain manifest.json not found." }
        parseJson(manifestFile.readText(Charsets.UTF_8))
    }

    fun parseJson(jsonText: String): ToolchainPackManifest {
        val root = JSONObject(jsonText)
        val schemaVersion = root.optInt("schemaVersion", 0)
        require(schemaVersion >= 1) { "Invalid or missing manifest schemaVersion." }

        val packVersion = root.optString("packVersion").takeIf { it.isNotBlank() }
            ?: error("Missing packVersion in toolchain manifest.json.")

        val abis = root.optJSONArray("supportedAbis")?.toStringList().orEmpty()
        require(abis.isNotEmpty()) { "manifest.json must declare at least one supportedAbi." }

        val minAndroidApi = root.optInt("minAndroidApi", 24)
        val componentsJson = root.optJSONArray("components")
            ?: error("manifest.json missing components array.")
        require(componentsJson.length() > 0) { "manifest.json components array must not be empty." }

        val specs = buildList {
            for (i in 0 until componentsJson.length()) {
                val obj = componentsJson.getJSONObject(i)
                val id = obj.getString("id").trim()
                require(id.isNotBlank()) { "Component at index $i has blank id." }

                val name = obj.optString("name", id)
                val version = obj.optString("version", "unknown")
                val relativePath = obj.getString("relativePath").trim()
                require(isSafeRelativePath(relativePath)) {
                    "Unsafe relativePath '$relativePath' for component '$id'."
                }

                val sha256 = obj.optString("sha256").trim().takeIf { it.isNotBlank() }
                if (sha256 != null) {
                    require(sha256.matches(Regex("[0-9a-fA-F]{64}"))) {
                        "Invalid SHA-256 format for component '$id'."
                    }
                }

                val requiredEntry = obj.optString("requiredEntry").trim().takeIf { it.isNotBlank() }
                val kind = when (obj.optString("kind").uppercase()) {
                    "ELF_BINARY" -> ToolchainComponentKind.ELF_BINARY
                    "JAR_TOOL" -> ToolchainComponentKind.JAR_TOOL
                    "ANDROID_PLATFORM" -> ToolchainComponentKind.ANDROID_PLATFORM
                    "DIRECTORY_TREE" -> ToolchainComponentKind.DIRECTORY_TREE
                    "KEYSTORE" -> ToolchainComponentKind.KEYSTORE
                    else -> ToolchainComponentKind.DIRECTORY_TREE
                }
                add(
                    ManifestComponentSpec(
                        id = id,
                        name = name,
                        version = version,
                        relativePath = relativePath,
                        expectedSha256 = sha256,
                        kind = kind,
                        requiredEntryName = requiredEntry
                    )
                )
            }
        }

        return ToolchainPackManifest(
            schemaVersion = schemaVersion,
            packVersion = packVersion,
            supportedAbis = abis,
            minAndroidApi = minAndroidApi,
            components = specs
        )
    }

    /**
     * Strictly validates an unpacked toolchain pack directory BEFORE it is committed into app-private storage:
     * - Verifies manifest.json existence & schema
     * - Checks ABI overlap and minimum Android API level
     * - Ensures every declared component exists on disk, passes SHA-256 verification (for file components),
     *   and passes ELF ABI/Bionic or ZIP entry verification.
     */
    fun validatePackDirectory(
        packRoot: File,
        deviceAbis: List<String>,
        deviceApiLevel: Int,
        elfInspector: ElfBinaryInspector = ElfBinaryInspector()
    ): ToolchainPackManifest {
        val manifestFile = File(packRoot, "manifest.json")
        val manifest = parse(manifestFile).getOrThrow()

        require(manifest.supportedAbis.any { it in deviceAbis }) {
            "Toolchain pack ABIs ${manifest.supportedAbis} do not match device ABIs $deviceAbis."
        }
        require(deviceApiLevel >= manifest.minAndroidApi) {
            "Toolchain pack requires Android API ${manifest.minAndroidApi}+ (device is API $deviceApiLevel)."
        }

        val packCanonical = packRoot.canonicalPath
        for (spec in manifest.components) {
            val target = File(packRoot, spec.relativePath)
            require(target.canonicalPath.startsWith(packCanonical)) {
                "Component '${spec.id}' escapes toolchain directory."
            }
            require(target.exists()) {
                "Manifest component '${spec.id}' missing at '${spec.relativePath}'."
            }

            if (spec.kind == ToolchainComponentKind.DIRECTORY_TREE) {
                require(target.isDirectory && (target.listFiles()?.isNotEmpty() == true)) {
                    "Directory component '${spec.id}' is empty or not a directory."
                }
            } else {
                require(target.isFile && target.length() > 0L) {
                    "Component '${spec.id}' file is empty or missing at '${spec.relativePath}'."
                }
                val expectedSha = spec.expectedSha256
                    ?: error("Manifest component '${spec.id}' is missing required sha256 checksum.")
                val actualSha = computeSha256(target)
                require(actualSha.equals(expectedSha, ignoreCase = true)) {
                    "SHA-256 mismatch for '${spec.id}' (${spec.relativePath}): expected $expectedSha, got $actualSha."
                }
                if (spec.kind == ToolchainComponentKind.ELF_BINARY) {
                    val elf = elfInspector.inspect(target)
                    require(elf.isValidElf && elf.isAndroidBionicCompatible) {
                        elf.errorReason ?: "Component '${spec.id}' is not an Android Bionic ELF binary."
                    }
                    require(elf.abiName == null || elf.abiName in deviceAbis) {
                        "Binary '${spec.id}' has ABI '${elf.abiName}' incompatible with $deviceAbis."
                    }
                }
                spec.requiredEntryName?.let { entryName ->
                    val present = runCatching {
                        ZipFile(target).use { zf -> zf.getEntry(entryName) != null }
                    }.getOrDefault(false)
                    require(present) {
                        "Archive '${spec.relativePath}' missing required entry '$entryName'."
                    }
                }
            }
        }

        return manifest
    }

    private fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank() || path.startsWith("/") || path.startsWith("\\")) return false
        val segments = path.split('/', '\\')
        return segments.none { it == ".." || it == "." || it.isBlank() }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                val read = fis.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun JSONArray.toStringList(): List<String> = buildList {
        for (i in 0 until length()) {
            val v = optString(i)
            if (v.isNotBlank()) add(v)
        }
    }
}
