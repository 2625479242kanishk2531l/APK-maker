package com.example.engine.signing

import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Properties
import java.util.TimeZone

/**
 * Pure-JVM / Android-ART compatible ASN.1 DER X.509 v3 self-signed certificate generator
 * and automatic local .jks keystore manager (stored in PKCS#12 format with .jks extension,
 * compatible with Android ART, Java 9+ keytool, apksigner, and Gradle).
 */
class LocalSigningKeyManager {

    data class LocalSigningIdentity(
        val keystoreFile: File,
        val alias: String,
        val privateKey: PrivateKey,
        val certificate: X509Certificate,
        val sha256Fingerprint: String,
        val reusedExisting: Boolean = false
    )

    fun ensureLocalUploadJks(
        keystoreFile: File,
        alias: String = DEFAULT_ALIAS,
        forceRegenerate: Boolean = false
    ): LocalSigningIdentity {
        val parentDir = keystoreFile.parentFile ?: File(".")
        parentDir.mkdirs()
        val configFile = File(parentDir, "${keystoreFile.nameWithoutExtension}_config.properties")
        val password = loadOrCreateStorePassword(configFile)

        if (!forceRegenerate && keystoreFile.isFile && keystoreFile.length() > 0L) {
            val loaded = loadExistingKeystoreIdentity(keystoreFile, alias, password)
            if (loaded != null) {
                return loaded
            }
            // Keep a backup of the unreadable file instead of silently erasing user identity
            val backupFile = File(parentDir, "${keystoreFile.name}.corrupt_${System.currentTimeMillis()}")
            runCatching { keystoreFile.copyTo(backupFile, overwrite = true) }
        }

        val ks = KeyStore.getInstance("PKCS12")
        val keyPairGenerator = KeyPairGenerator.getInstance("RSA")
        keyPairGenerator.initialize(2048)
        val keyPair = keyPairGenerator.generateKeyPair()
        val cert = createSelfSignedCertificate(keyPair, commonName = "ZIP2APK Local Upload Signer")

        ks.load(null, password)
        ks.setKeyEntry(alias, keyPair.private, password, arrayOf(cert))

        val tempFile = File(parentDir, "${keystoreFile.name}.tmp_${System.nanoTime()}")
        tempFile.outputStream().use { ks.store(it, password) }
        if (!tempFile.renameTo(keystoreFile)) {
            tempFile.copyTo(keystoreFile, overwrite = true)
            tempFile.delete()
        }

        return LocalSigningIdentity(
            keystoreFile = keystoreFile,
            alias = alias,
            privateKey = keyPair.private,
            certificate = cert,
            sha256Fingerprint = sha256Hex(cert.encoded),
            reusedExisting = false
        )
    }

    private fun loadExistingKeystoreIdentity(
        keystoreFile: File,
        alias: String,
        password: CharArray
    ): LocalSigningIdentity? {
        for (storeType in listOf("PKCS12", "JKS")) {
            val loaded = runCatching {
                val ks = KeyStore.getInstance(storeType)
                keystoreFile.inputStream().use { ks.load(it, password) }
                val effectiveAlias = if (ks.containsAlias(alias)) {
                    alias
                } else {
                    ks.aliases().toList().firstOrNull { ks.isKeyEntry(it) } ?: return@runCatching null
                }
                val key = ks.getKey(effectiveAlias, password) as? PrivateKey ?: return@runCatching null
                val cert = ks.getCertificate(effectiveAlias) as? X509Certificate ?: return@runCatching null
                LocalSigningIdentity(
                    keystoreFile = keystoreFile,
                    alias = effectiveAlias,
                    privateKey = key,
                    certificate = cert,
                    sha256Fingerprint = sha256Hex(cert.encoded),
                    reusedExisting = true
                )
            }.getOrNull()
            if (loaded != null) return loaded
        }
        return null
    }

    private fun loadOrCreateStorePassword(configFile: File): CharArray {
        val props = Properties()
        if (configFile.isFile) {
            runCatching {
                configFile.inputStream().use { props.load(it) }
                props.getProperty("store_secret")?.takeIf { it.length >= 16 }?.let {
                    return it.toCharArray()
                }
            }
        }
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val random = SecureRandom()
        val generated = CharArray(24) { alphabet[random.nextInt(alphabet.length)] }
        props.setProperty("store_secret", String(generated))
        val tmpCfg = File(configFile.parentFile ?: File("."), "${configFile.name}.tmp_${System.nanoTime()}")
        tmpCfg.outputStream().use { props.store(it, "App-private local JKS configuration") }
        if (!tmpCfg.renameTo(configFile)) {
            tmpCfg.copyTo(configFile, overwrite = true)
            tmpCfg.delete()
        }
        return generated
    }

    fun createSelfSignedCertificate(keyPair: KeyPair, commonName: String): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 60_000L)
        val notAfter = Date(now + 1000L * 60L * 60L * 24L * 365L * 25L) // 25 years

        val serial = BigInteger(64, SecureRandom()).abs().max(BigInteger.ONE)

        val sha256WithRsaOid = derOid(intArrayOf(1, 2, 840, 113549, 1, 1, 11))
        val sigAlgId = derSequence(sha256WithRsaOid + derNull())

        val cnOid = derOid(intArrayOf(2, 5, 4, 3))
        val nameAttr = derSequence(cnOid + derUtf8String(commonName))
        val rdn = derSet(nameAttr)
        val subjectAndIssuer = derSequence(rdn)

        val validity = derSequence(derUtcTime(notBefore) + derUtcTime(notAfter))
        val spki = keyPair.public.encoded

        val versionExplicit0 = derExplicitTag(0, derInteger(BigInteger.valueOf(2)))

        val tbsCertificate = derSequence(
            versionExplicit0 +
                derInteger(serial) +
                sigAlgId +
                subjectAndIssuer +
                validity +
                subjectAndIssuer +
                spki
        )

        val signer = Signature.getInstance("SHA256withRSA")
        signer.initSign(keyPair.private)
        signer.update(tbsCertificate)
        val signatureBytes = signer.sign()

        val fullCertDer = derSequence(
            tbsCertificate +
                sigAlgId +
                derBitString(signatureBytes)
        )

        val certFactory = CertificateFactory.getInstance("X.509")
        return certFactory.generateCertificate(fullCertDer.inputStream()) as X509Certificate
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString(":") { "%02X".format(it) }
    }

    private fun derSequence(content: ByteArray): ByteArray = derWrap(0x30, content)

    private fun derSet(content: ByteArray): ByteArray = derWrap(0x31, content)

    private fun derExplicitTag(tagNumber: Int, content: ByteArray): ByteArray =
        derWrap(0xA0 or tagNumber, content)

    private fun derInteger(value: BigInteger): ByteArray = derWrap(0x02, value.toByteArray())

    private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)

    private fun derBitString(bytes: ByteArray): ByteArray =
        derWrap(0x03, byteArrayOf(0x00) + bytes)

    private fun derUtf8String(text: String): ByteArray =
        derWrap(0x0C, text.toByteArray(StandardCharsets.UTF_8))

    private fun derUtcTime(date: Date): ByteArray {
        val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return derWrap(0x17, fmt.format(date).toByteArray(StandardCharsets.US_ASCII))
    }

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
                    val b = stack[j] or if (j > 0) 0x80 else 0
                    out.write(b)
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

    companion object {
        const val DEFAULT_ALIAS = "upload"
    }
}
