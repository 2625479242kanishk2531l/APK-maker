package com.example.engine.gradle

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile

/**
 * Verifies real APK archive structures so renamed ZIPs or dummy files
 * are never treated as valid Android build outputs.
 */
class ArtifactVerifier {

    data class VerificationOutcome(
        val isValid: Boolean,
        val reason: String,
        val dexCount: Int = 0
    )

    fun verifyApk(apkFile: File): VerificationOutcome {
        if (!apkFile.isFile || apkFile.length() < 128L) {
            return VerificationOutcome(false, "APK file is missing or empty.")
        }

        return runCatching {
            ZipFile(apkFile).use { zf ->
                val manifestEntry = zf.getEntry("AndroidManifest.xml")
                    ?: return@use VerificationOutcome(false, "APK missing AndroidManifest.xml.")

                // Verify binary AXML magic header (RES_XML_TYPE = 0x0003)
                val header = ByteArray(4)
                val readBytes = zf.getInputStream(manifestEntry).use { it.read(header) }
                if (readBytes < 4) {
                    return@use VerificationOutcome(false, "APK AndroidManifest.xml is truncated.")
                }
                val chunkType = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt() and 0xFFFF
                if (chunkType != 0x0003) {
                    return@use VerificationOutcome(
                        false,
                        "AndroidManifest.xml is not compiled binary AXML (chunk 0x${chunkType.toString(16)})."
                    )
                }

                val hasResources = zf.getEntry("resources.arsc") != null ||
                    zf.entries().asSequence().any { it.name.startsWith("res/") }
                if (!hasResources) {
                    return@use VerificationOutcome(false, "APK missing compiled resources.arsc / res/.")
                }

                val dexCount = zf.entries().asSequence().count {
                    it.name.matches(Regex("""classes\d*\.dex"""))
                }
                if (dexCount == 0) {
                    return@use VerificationOutcome(false, "APK missing compiled classes.dex bytecode.")
                }

                VerificationOutcome(
                    isValid = true,
                    reason = "Verified binary AndroidManifest.xml, resources, and $dexCount DEX file(s).",
                    dexCount = dexCount
                )
            }
        }.getOrElse { err ->
            VerificationOutcome(false, "APK verification failed: ${err.message}")
        }
    }

    /**
     * Verifies real Android App Bundle (.aab) structure: BundleConfig.pb, base/manifest/AndroidManifest.xml,
     * base/resources.pb, base/dex/classes*.dex, and JAR signature files under META-INF/.
     */
    fun verifyAab(aabFile: File): VerificationOutcome {
        if (!aabFile.isFile || aabFile.length() < 256L) {
            return VerificationOutcome(false, "AAB file is missing or empty.")
        }

        return runCatching {
            ZipFile(aabFile).use { zf ->
                if (zf.getEntry("BundleConfig.pb") == null) {
                    return@use VerificationOutcome(false, "AAB missing BundleConfig.pb.")
                }
                val manifestEntry = zf.getEntry("base/manifest/AndroidManifest.xml")
                    ?: return@use VerificationOutcome(false, "AAB missing base/manifest/AndroidManifest.xml.")
                if (manifestEntry.size == 0L) {
                    return@use VerificationOutcome(false, "AAB base/manifest/AndroidManifest.xml is empty.")
                }
                if (zf.getEntry("base/resources.pb") == null) {
                    return@use VerificationOutcome(false, "AAB missing base/resources.pb.")
                }

                val entries = zf.entries().asSequence().map { it.name }.toList()
                val dexCount = entries.count { it.matches(Regex("""base/dex/classes\d*\.dex""")) }
                if (dexCount == 0) {
                    return@use VerificationOutcome(false, "AAB missing base/dex/classes.dex bytecode.")
                }

                val hasManifestMf = entries.any { it.equals("META-INF/MANIFEST.MF", ignoreCase = true) }
                val hasSf = entries.any { it.uppercase().startsWith("META-INF/") && it.uppercase().endsWith(".SF") }
                val hasSigBlock = entries.any {
                    val u = it.uppercase()
                    u.startsWith("META-INF/") && (u.endsWith(".RSA") || u.endsWith(".DSA") || u.endsWith(".EC"))
                }
                if (!hasManifestMf || !hasSf || !hasSigBlock) {
                    return@use VerificationOutcome(
                        false,
                        "AAB is missing JAR signature entries (MANIFEST.MF / .SF / .RSA)."
                    )
                }

                VerificationOutcome(
                    isValid = true,
                    reason = "Verified BundleConfig.pb, proto manifest, resources.pb, $dexCount DEX file(s), and JAR signature.",
                    dexCount = dexCount
                )
            }
        }.getOrElse { err ->
            VerificationOutcome(false, "AAB verification failed: ${err.message}")
        }
    }
}
