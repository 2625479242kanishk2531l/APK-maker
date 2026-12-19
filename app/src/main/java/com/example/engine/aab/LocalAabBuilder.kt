package com.example.engine.aab

import com.example.engine.signing.LocalSigningKeyManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Pure on-device offline Android App Bundle (.aab) packager and RFC 5652 / PKCS#7 JAR signer.
 *
 * Uses proto-format resources produced by `aapt2 link --proto-format`, Release DEX bytecode from
 * D8, app assets and native libraries, a valid binary protobuf `BundleConfig.pb`, and standard
 * JAR signing (`META-INF/MANIFEST.MF`, `META-INF/<ALIAS>.SF`, `META-INF/<ALIAS>.RSA`) compatible
 * with JDK `jarsigner -verify`, `bundletool`, and Google Play Console.
 */
class LocalAabBuilder {

    data class AabSignResult(
        val signed: Boolean,
        val signatureScheme: String,
        val signerSha256: String?
    )

    /**
     * Packages a complete unsigned `.aab` from proto-format AAPT2 output + DEX + assets + jniLibs.
     */
    fun buildUnsignedAab(
        protoResourcesZip: File,
        dexFiles: List<File>,
        assetsDirs: List<File>,
        jniLibDirs: List<File>,
        outputUnsignedAab: File
    ) {
        require(protoResourcesZip.isFile) {
            "Proto-format resources archive not found: ${protoResourcesZip.absolutePath}"
        }
        require(dexFiles.isNotEmpty()) {
            "At least one compiled DEX file is required to build an AAB."
        }
        outputUnsignedAab.parentFile?.mkdirs()

        val written = HashSet<String>()
        ZipOutputStream(FileOutputStream(outputUnsignedAab)).use { zos ->
            // 1. Root BundleConfig.pb (valid proto3 binary)
            val bundleConfigBytes = buildBundleConfigPb()
            writeEntry(zos, "BundleConfig.pb", bundleConfigBytes, written)

            // 2. Proto-format base module manifest, resources.pb, and res/**
            ZipFile(protoResourcesZip).use { resZip ->
                val entries = resZip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val norm = entry.name.replace('\\', '/')
                    if (norm.startsWith("/") || norm.split('/').any { it == ".." }) continue
                    val targetPath = when {
                        norm == "AndroidManifest.xml" -> "base/manifest/AndroidManifest.xml"
                        norm == "resources.pb" -> "base/resources.pb"
                        norm.startsWith("res/") -> "base/$norm"
                        norm.startsWith("assets/") -> "base/$norm"
                        norm.startsWith("lib/") -> "base/$norm"
                        else -> "base/root/$norm"
                    }
                    val bytes = resZip.getInputStream(entry).use { it.readBytes() }
                    writeEntry(zos, targetPath, bytes, written)
                }
            }

            // 3. Base DEX files (base/dex/classes.dex, classes2.dex, ...)
            for (dex in dexFiles.sortedBy { it.name }) {
                writeEntry(zos, "base/dex/${dex.name}", dex.readBytes(), written)
            }

            // 4. App + AAR assets (base/assets/**)
            for (assetsDir in assetsDirs) {
                assetsDir.walkTopDown().filter { it.isFile }.forEach { f ->
                    val rel = "base/assets/" + f.relativeTo(assetsDir).invariantSeparatorsPath
                    writeEntry(zos, rel, f.readBytes(), written)
                }
            }

            // 5. Native libraries (base/lib/<abi>/*.so)
            for (jniDir in jniLibDirs) {
                jniDir.walkTopDown()
                    .filter { it.isFile && it.extension.equals("so", ignoreCase = true) }
                    .forEach { f ->
                        val rel = "base/lib/" + f.relativeTo(jniDir).invariantSeparatorsPath
                        writeEntry(zos, rel, f.readBytes(), written)
                    }
            }
        }
    }

    /**
     * Signs an `.aab` using JAR signature scheme v1 with SHA-256 digests and a detached RFC 5652 /
     * PKCS#7 `SignedData` block (`META-INF/<ALIAS>.RSA`), directly verifiable by `jarsigner -verify`.
     */
    fun signAab(
        unsignedAab: File,
        outputSignedAab: File,
        identity: LocalSigningKeyManager.LocalSigningIdentity
    ): AabSignResult {
        require(unsignedAab.isFile) { "Unsigned AAB not found: ${unsignedAab.absolutePath}" }
        outputSignedAab.parentFile?.mkdirs()

        val sigBaseName = sanitizeSigFileName(identity.alias)
        val manifestSections = linkedMapOf<String, ByteArray>()
        val entryPayloadCache = linkedMapOf<String, ByteArray>()

        // Copy payloads while computing SHA-256 digests for MANIFEST.MF
        ZipFile(unsignedAab).use { zf ->
            val entries = zf.entries().toList().filter { !it.isDirectory }
                .filterNot { isExistingSignatureEntry(it.name) }
                .sortedBy { it.name }

            for (entry in entries) {
                val bytes = zf.getInputStream(entry).use { it.readBytes() }
                val b64Sha = base64Sha256(bytes)
                val section = buildString {
                    append(wrapManifestLine("Name: ${entry.name}"))
                    append("\r\n")
                    append(wrapManifestLine("SHA-256-Digest: $b64Sha"))
                    append("\r\n\r\n")
                }.toByteArray(StandardCharsets.UTF_8)
                manifestSections[entry.name] = section
                entryPayloadCache[entry.name] = bytes
            }
        }

        // Build META-INF/MANIFEST.MF
        val manifestOut = ByteArrayOutputStream()
        manifestOut.write(
            "Manifest-Version: 1.0\r\nCreated-By: ZIP2APK Builder\r\n\r\n"
                .toByteArray(StandardCharsets.UTF_8)
        )
        manifestSections.values.forEach { manifestOut.write(it) }
        val manifestBytes = manifestOut.toByteArray()

        // Build META-INF/<ALIAS>.SF
        val sfOut = ByteArrayOutputStream()
        val manifestDigestB64 = base64Sha256(manifestBytes)
        sfOut.write(
            (
                "Signature-Version: 1.0\r\n" +
                    "Created-By: ZIP2APK Builder\r\n" +
                    "SHA-256-Digest-Manifest: $manifestDigestB64\r\n\r\n"
                ).toByteArray(StandardCharsets.UTF_8)
        )
        for ((name, sectionBytes) in manifestSections) {
            val sectionDigestB64 = base64Sha256(sectionBytes)
            val sfSection = buildString {
                append(wrapManifestLine("Name: $name"))
                append("\r\n")
                append(wrapManifestLine("SHA-256-Digest: $sectionDigestB64"))
                append("\r\n\r\n")
            }.toByteArray(StandardCharsets.UTF_8)
            sfOut.write(sfSection)
        }
        val sfBytes = sfOut.toByteArray()

        // Build META-INF/<ALIAS>.RSA (detached PKCS#7 / CMS SignedData over sfBytes)
        val rsaBytes = buildPkcs7SignatureBlock(sfBytes, identity)

        val written = HashSet<String>()
        ZipOutputStream(FileOutputStream(outputSignedAab)).use { zos ->
            writeEntry(zos, "META-INF/MANIFEST.MF", manifestBytes, written)
            writeEntry(zos, "META-INF/$sigBaseName.SF", sfBytes, written)
            writeEntry(zos, "META-INF/$sigBaseName.RSA", rsaBytes, written)
            for ((name, bytes) in entryPayloadCache) {
                writeEntry(zos, name, bytes, written)
            }
        }

        val certSha = MessageDigest.getInstance("SHA-256")
            .digest(identity.certificate.encoded)
            .joinToString(":") { "%02X".format(it) }

        return AabSignResult(
            signed = true,
            signatureScheme = "JAR Signed AAB (SHA256withRSA / PKCS#7)",
            signerSha256 = certSha
        )
    }

    /**
     * Convenience method to build and sign a Release `.aab` in one call.
     */
    fun buildAndSignAab(
        protoResourcesZip: File,
        dexFiles: List<File>,
        assetsDirs: List<File>,
        jniLibDirs: List<File>,
        outputSignedAab: File,
        identity: LocalSigningKeyManager.LocalSigningIdentity,
        tempDir: File
    ): AabSignResult {
        tempDir.mkdirs()
        val unsignedAab = File(tempDir, "${outputSignedAab.nameWithoutExtension}-unsigned.aab")
        return try {
            buildUnsignedAab(protoResourcesZip, dexFiles, assetsDirs, jniLibDirs, unsignedAab)
            signAab(unsignedAab, outputSignedAab, identity)
        } finally {
            unsignedAab.delete()
        }
    }

    /**
     * Encodes a valid binary protobuf `android.bundle.BundleConfig`:
     *   bundletool { version = "1.17.1" }
     *   optimizations { splits_config { split_dimension: ABI, SCREEN_DENSITY, LANGUAGE } }
     *   compression { uncompressed_glob: ["**.3[gG]2", "**.arsc", "**.flac", "**.png", "**.webp"] }
     */
    internal fun buildBundleConfigPb(): ByteArray {
        val bundletoolMsg = protoBytesField(1, "1.17.1".toByteArray(StandardCharsets.UTF_8))

        val splitsConfig = ByteArrayOutputStream().apply {
            // SplitDimension.Value: ABI=1, SCREEN_DENSITY=2, LANGUAGE=3
            listOf(1, 2, 3).forEach { dim ->
                val splitDimMsg = protoVarintField(1, dim.toLong())
                write(protoBytesField(1, splitDimMsg))
            }
        }.toByteArray()
        val optimizationsMsg = protoBytesField(1, splitsConfig)

        val compressionMsg = ByteArrayOutputStream().apply {
            listOf("**.arsc", "**.png", "**.webp", "**.jpg", "**.mp3", "**.ogg").forEach { glob ->
                write(protoBytesField(1, glob.toByteArray(StandardCharsets.UTF_8)))
            }
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(protoBytesField(1, bundletoolMsg))
            write(protoBytesField(2, optimizationsMsg))
            write(protoBytesField(3, compressionMsg))
        }.toByteArray()
    }

    private fun buildPkcs7SignatureBlock(
        sfBytes: ByteArray,
        identity: LocalSigningKeyManager.LocalSigningIdentity
    ): ByteArray {
        val sig = Signature.getInstance("SHA256withRSA")
        sig.initSign(identity.privateKey)
        sig.update(sfBytes)
        val rawSignature = sig.sign()

        val oidSignedData = derOid(intArrayOf(1, 2, 840, 113549, 1, 7, 2))
        val oidData = derOid(intArrayOf(1, 2, 840, 113549, 1, 7, 1))
        val oidSha256 = derOid(intArrayOf(2, 16, 840, 1, 101, 3, 4, 2, 1))
        val oidRsaEncryption = derOid(intArrayOf(1, 2, 840, 113549, 1, 1, 1))

        val sha256AlgId = derSequence(oidSha256 + derNull())
        val rsaAlgId = derSequence(oidRsaEncryption + derNull())

        val issuerDer = identity.certificate.issuerX500Principal.encoded
        val serialDer = derInteger(identity.certificate.serialNumber)
        val issuerAndSerial = derSequence(issuerDer + serialDer)

        val signerInfo = derSequence(
            derInteger(BigInteger.ONE) + // version 1
                issuerAndSerial +
                sha256AlgId +
                rsaAlgId +
                derOctetString(rawSignature)
        )

        val signedData = derSequence(
            derInteger(BigInteger.ONE) + // version 1
                derSet(sha256AlgId) + // digestAlgorithms
                derSequence(oidData) + // encapContentInfo (detached)
                derWrap(0xA0, identity.certificate.encoded) + // [0] IMPLICIT certificates
                derSet(signerInfo) // signerInfos
        )

        return derSequence(
            oidSignedData +
                derWrap(0xA0, signedData) // [0] EXPLICIT SignedData
        )
    }

    private fun isExistingSignatureEntry(name: String): Boolean {
        val upper = name.uppercase()
        return upper == "META-INF/MANIFEST.MF" ||
            (upper.startsWith("META-INF/") && (upper.endsWith(".SF") || upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC")))
    }

    private fun sanitizeSigFileName(alias: String): String {
        val cleaned = alias.uppercase().replace(Regex("[^A-Z0-9_-]"), "").take(8)
        return cleaned.ifBlank { "UPLOAD" }
    }

    private fun base64Sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return Base64.getEncoder().encodeToString(digest)
    }

    private fun wrapManifestLine(line: String): String {
        val utf8 = line.toByteArray(StandardCharsets.UTF_8)
        if (utf8.size <= 72) return line
        val sb = StringBuilder()
        var lineBytes = 0
        var first = true
        for (ch in line) {
            val chBytes = ch.toString().toByteArray(StandardCharsets.UTF_8).size
            val limit = if (first) 72 else 71
            if (lineBytes + chBytes > limit) {
                sb.append("\r\n ")
                lineBytes = 0
                first = false
            }
            sb.append(ch)
            lineBytes += chBytes
        }
        return sb.toString()
    }

    private fun writeEntry(
        zos: ZipOutputStream,
        path: String,
        bytes: ByteArray,
        written: MutableSet<String>
    ) {
        if (!written.add(path)) return
        val entry = ZipEntry(path).apply {
            method = ZipEntry.DEFLATED
        }
        zos.putNextEntry(entry)
        zos.write(bytes)
        zos.closeEntry()
    }

    // --- Minimal proto3 wire helpers ---
    private fun protoVarint(value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var v = value
        while (true) {
            if ((v and 0x7FL.inv()) == 0L) {
                out.write(v.toInt())
                break
            } else {
                out.write(((v.toInt() and 0x7F) or 0x80))
                v = v ushr 7
            }
        }
        return out.toByteArray()
    }

    private fun protoVarintField(fieldNumber: Int, value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(protoVarint(((fieldNumber shl 3) or 0).toLong()))
        out.write(protoVarint(value))
        return out.toByteArray()
    }

    private fun protoBytesField(fieldNumber: Int, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(protoVarint(((fieldNumber shl 3) or 2).toLong()))
        out.write(protoVarint(data.size.toLong()))
        out.write(data)
        return out.toByteArray()
    }

    // --- Minimal ASN.1 DER helpers ---
    private fun derSequence(content: ByteArray): ByteArray = derWrap(0x30, content)
    private fun derSet(content: ByteArray): ByteArray = derWrap(0x31, content)
    private fun derOctetString(content: ByteArray): ByteArray = derWrap(0x04, content)
    private fun derInteger(value: BigInteger): ByteArray = derWrap(0x02, value.toByteArray())
    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derOid(nodes: IntArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(nodes[0] * 40 + nodes[1])
        for (i in 2 until nodes.size) {
            var value = nodes[i]
            if (value == 0) {
                out.write(0)
            } else {
                val stack = mutableListOf<Int>()
                while (value > 0) {
                    stack.add(value and 0x7F)
                    value = value ushr 7
                }
                for (j in stack.indices.reversed()) {
                    out.write(stack[j] or if (j > 0) 0x80 else 0)
                }
            }
        }
        return derWrap(0x06, out.toByteArray())
    }

    private fun derWrap(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        if (len < 128) {
            out.write(len)
        } else {
            val lenBytes = mutableListOf<Byte>()
            var rem = len
            while (rem > 0) {
                lenBytes.add((rem and 0xFF).toByte())
                rem = rem ushr 8
            }
            out.write(0x80 or lenBytes.size)
            for (i in lenBytes.indices.reversed()) {
                out.write(lenBytes[i].toInt() and 0xFF)
            }
        }
        out.write(content)
        return out.toByteArray()
    }
}
