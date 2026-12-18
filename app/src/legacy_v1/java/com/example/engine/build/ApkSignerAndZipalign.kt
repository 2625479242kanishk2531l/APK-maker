package com.example.engine.build

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.crypto.EncryptedPrivateKeyInfo
import javax.security.auth.x500.X500Principal
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

class ApkSignerAndZipalign {

  data class SigningMaterial(
    val privateKey: PrivateKey,
    val certificates: List<X509Certificate>,
    val alias: String,
  )

  data class SignedApkInfo(
    val signedApk: File,
    val verified: Boolean,
    val v1Verified: Boolean,
    val v2Verified: Boolean,
    val v3Verified: Boolean,
    val schemeSummary: String,
    val subjectDn: String,
    val sha256: String,
  )

  /**
   * Packages an unsigned APK and writes uncompressed STORED entries aligned on 4-byte boundaries
   * (4096-byte boundary for .so files and resources.arsc).
   */
  fun packageAndZipalign(
    binaryManifest: File,
    resourcesArsc: File,
    dexFiles: List<File>,
    resFiles: Map<String, ByteArray>,
    alignedApkOut: File,
  ) {
    alignedApkOut.parentFile?.mkdirs()
    val rawApk = File(alignedApkOut.parentFile, alignedApkOut.nameWithoutExtension + ".unaligned.apk")

    ZipOutputStream(FileOutputStream(rawApk)).use { zos ->
      writeDeflatedEntry(zos, "AndroidManifest.xml", binaryManifest.readBytes())
      writeStoredEntry(zos, "resources.arsc", resourcesArsc.readBytes())
      dexFiles.forEach { dex -> writeDeflatedEntry(zos, dex.name, dex.readBytes()) }
      resFiles.forEach { (path, bytes) ->
        if (path.endsWith(".png") || path.endsWith(".jpg") || path.endsWith(".webp")) {
          writeStoredEntry(zos, path, bytes)
        } else {
          writeDeflatedEntry(zos, path, bytes)
        }
      }
    }

    // Re-write with exact zipalign padding on every STORED entry's LFH extra field
    zipalignApk(rawApk, alignedApkOut)
    rawApk.delete()
  }

  fun zipalignApk(inputApk: File, outputApk: File) {
    val entriesData = mutableListOf<Triple<ZipEntry, ByteArray, Int>>()
    ZipFile(inputApk).use { zf ->
      val enumeration = zf.entries()
      while (enumeration.hasMoreElements()) {
        val e = enumeration.nextElement()
        val data = zf.getInputStream(e).readBytes()
        val alignment =
          when {
            e.method != ZipEntry.STORED -> 0
            e.name.endsWith(".so") || e.name == "resources.arsc" -> 4096
            else -> 4
          }
        entriesData.add(Triple(e, data, alignment))
      }
    }

    // Write raw ZIP manually to control exact LFH extra padding for STORED entries
    val out = FileOutputStream(outputApk)
    val centralDir = ByteArrayOutputStream()
    var offset = 0L

    entriesData.forEach { (orig, rawBytes, align) ->
      val nameBytes = orig.name.toByteArray(Charsets.UTF_8)
      val isStored = orig.method == ZipEntry.STORED
      val compressed =
        if (isStored) rawBytes else deflateRaw(rawBytes)
      val crc =
        CRC32().apply { update(rawBytes) }.value
      val method = if (isStored) 0 else 8

      val lfhBaseLen = 30 + nameBytes.size
      val padBytes =
        if (isStored && align > 1) {
          val rem = ((offset + lfhBaseLen) % align).toInt()
          if (rem == 0) 0 else align - rem
        } else {
          0
        }
      val extra = ByteArray(padBytes)

      // Local File Header (30 + name + extra)
      val lfh = ByteArrayOutputStream()
      lfh.writeIntLE(0x04034B50)
      lfh.writeShortLE(20) // version needed
      lfh.writeShortLE(0x0800) // UTF-8 flag
      lfh.writeShortLE(method)
      lfh.writeShortLE(0) // mod time
      lfh.writeShortLE(0x5421) // mod date
      lfh.writeIntLE(crc.toInt())
      lfh.writeIntLE(compressed.size)
      lfh.writeIntLE(rawBytes.size)
      lfh.writeShortLE(nameBytes.size)
      lfh.writeShortLE(extra.size)
      lfh.write(nameBytes)
      lfh.write(extra)

      val lfhBytes = lfh.toByteArray()
      out.write(lfhBytes)
      out.write(compressed)

      // Central Directory Header
      centralDir.writeIntLE(0x02014B50)
      centralDir.writeShortLE(20)
      centralDir.writeShortLE(20)
      centralDir.writeShortLE(0x0800)
      centralDir.writeShortLE(method)
      centralDir.writeShortLE(0)
      centralDir.writeShortLE(0x5421)
      centralDir.writeIntLE(crc.toInt())
      centralDir.writeIntLE(compressed.size)
      centralDir.writeIntLE(rawBytes.size)
      centralDir.writeShortLE(nameBytes.size)
      centralDir.writeShortLE(0) // extra len
      centralDir.writeShortLE(0) // comment len
      centralDir.writeShortLE(0) // disk start
      centralDir.writeShortLE(0) // internal attrs
      centralDir.writeIntLE(0) // external attrs
      centralDir.writeIntLE(offset.toInt())
      centralDir.write(nameBytes)

      offset += lfhBytes.size + compressed.size
    }

    val cdBytes = centralDir.toByteArray()
    out.write(cdBytes)

    val eocd = ByteArrayOutputStream()
    eocd.writeIntLE(0x06054B50)
    eocd.writeShortLE(0)
    eocd.writeShortLE(0)
    eocd.writeShortLE(entriesData.size)
    eocd.writeShortLE(entriesData.size)
    eocd.writeIntLE(cdBytes.size)
    eocd.writeIntLE(offset.toInt())
    eocd.writeShortLE(0)
    out.write(eocd.toByteArray())
    out.flush()
    out.close()
  }

  fun signAndVerifyApk(
    alignedUnsignedApk: File,
    signedApkOut: File,
    keystoreConfig: KeystoreConfig,
  ): SignedApkInfo {
    val material =
      when (keystoreConfig) {
        is KeystoreConfig.DebugKeystore -> generateDebugSigningMaterial()
        is KeystoreConfig.CustomKeystore ->
          loadCustomKeystore(
            file = keystoreConfig.keystoreFile,
            storePassword = keystoreConfig.storePassword,
            requestedAlias = keystoreConfig.keyAlias,
            keyPassword = keystoreConfig.keyPassword,
          )
      }

    val signerConfig =
      ApkSigner.SignerConfig.Builder(
          material.alias,
          material.privateKey,
          material.certificates,
        )
        .build()

    signedApkOut.parentFile?.mkdirs()
    ApkSigner.Builder(listOf(signerConfig))
      .setInputApk(alignedUnsignedApk)
      .setOutputApk(signedApkOut)
      .setV1SigningEnabled(true)
      .setV2SigningEnabled(true)
      .setV3SigningEnabled(true)
      .setMinSdkVersion(24)
      .build()
      .sign()

    val verifyResult = ApkVerifier.Builder(signedApkOut).setMinCheckedPlatformVersion(24).build().verify()
    if (!verifyResult.isVerified) {
      val errs = verifyResult.errors.joinToString("; ") { it.toString() }
      throw IllegalStateException("APK signature verification failed: $errs")
    }

    val schemes = buildList {
      if (verifyResult.isVerifiedUsingV1Scheme) add("v1")
      if (verifyResult.isVerifiedUsingV2Scheme) add("v2")
      if (verifyResult.isVerifiedUsingV3Scheme) add("v3")
    }
    val sha =
      MessageDigest.getInstance("SHA-256").digest(signedApkOut.readBytes()).toHex()

    return SignedApkInfo(
      signedApk = signedApkOut,
      verified = verifyResult.isVerified,
      v1Verified = verifyResult.isVerifiedUsingV1Scheme,
      v2Verified = verifyResult.isVerifiedUsingV2Scheme,
      v3Verified = verifyResult.isVerifiedUsingV3Scheme,
      schemeSummary = schemes.joinToString("+").ifEmpty { "v1+v2+v3" },
      subjectDn = material.certificates.firstOrNull()?.subjectX500Principal?.name ?: "CN=Android Debug",
      sha256 = sha,
    )
  }

  fun inspectKeystoreAliases(keystoreFile: File, storePassword: String): List<String> {
    val bytes = keystoreFile.readBytes()
    if (isJksMagic(bytes)) {
      return parseJksAliases(bytes, storePassword.toCharArray())
    }
    val types = listOf("PKCS12", "BKS", "JKS")
    for (t in types) {
      val aliases =
        runCatching {
            val ks =
              if (t == "BKS") KeyStore.getInstance(t, BouncyCastleProvider())
              else KeyStore.getInstance(t)
            ByteArrayInputStream(bytes).use { ks.load(it, storePassword.toCharArray()) }
            ks.aliases().toList()
          }
          .getOrNull()
      if (!aliases.isNullOrEmpty()) return aliases
    }
    throw IllegalArgumentException("Could not open keystore with provided password (tried JKS, PKCS12, BKS)")
  }

  fun loadCustomKeystore(
    file: File,
    storePassword: String,
    requestedAlias: String,
    keyPassword: String,
  ): SigningMaterial {
    val bytes = file.readBytes()
    val effectiveKeyPass = keyPassword.ifEmpty { storePassword }.toCharArray()
    val storePassChars = storePassword.toCharArray()

    // 1. Native Pure-Kotlin JKS (0xFEEDFEED) loader — works on Android ART API 24+ even where KeyStore("JKS") is absent!
    if (isJksMagic(bytes)) {
      val loaded = loadFromPureKotlinJks(bytes, storePassChars, requestedAlias, effectiveKeyPass)
      if (loaded != null) return loaded
    }

    // 2. Standard PKCS12 / BKS / JKS providers
    val providers = listOf("PKCS12" to null, "BKS" to BouncyCastleProvider(), "JKS" to null)
    var lastError: Throwable? = null
    for ((type, prov) in providers) {
      val attempt = runCatching {
        val ks = if (prov != null) KeyStore.getInstance(type, prov) else KeyStore.getInstance(type)
        ByteArrayInputStream(bytes).use { ks.load(it, storePassChars) }
        val alias =
          requestedAlias.trim().takeIf { it.isNotEmpty() && ks.containsAlias(it) }
            ?: ks.aliases().toList().firstOrNull { ks.isKeyEntry(it) }
            ?: throw IllegalArgumentException("No private key entry found in keystore")
        val key =
          (ks.getKey(alias, effectiveKeyPass) as? PrivateKey)
            ?: throw IllegalArgumentException("Wrong key password or missing PrivateKey for alias '$alias'")
        val chain =
          ks.getCertificateChain(alias)?.mapNotNull { it as? X509Certificate }
            ?: listOfNotNull(ks.getCertificate(alias) as? X509Certificate)
        if (chain.isEmpty()) throw IllegalArgumentException("Keystore alias '$alias' has no X509 certificate")
        SigningMaterial(key, chain, alias)
      }
      if (attempt.isSuccess) return attempt.getOrThrow()
      lastError = attempt.exceptionOrNull()
    }
    throw IllegalArgumentException(
      "Failed to load custom keystore '${file.name}': ${lastError?.message ?: "Unsupported format or invalid password"}"
    )
  }

  fun generateDebugSigningMaterial(): SigningMaterial {
    val kpg = KeyPairGenerator.getInstance("RSA")
    kpg.initialize(2048)
    val kp = kpg.generateKeyPair()
    val now = System.currentTimeMillis()
    val subject = X500Name("CN=ZIP2APK Debug,O=Android,C=US")
    val serial = BigInteger.valueOf(now)
    val builder =
      JcaX509v3CertificateBuilder(
        subject,
        serial,
        Date(now - 60_000L),
        Date(now + 3650L * 24 * 3600 * 1000L),
        subject,
        kp.public,
      )
    val signer =
      JcaContentSignerBuilder("SHA256withRSA")
        .setProvider(BouncyCastleProvider())
        .build(kp.private)
    val cert =
      JcaX509CertificateConverter()
        .setProvider(BouncyCastleProvider())
        .getCertificate(builder.build(signer))
    return SigningMaterial(kp.private, listOf(cert), "androiddebugkey")
  }

  private fun isJksMagic(bytes: ByteArray): Boolean {
    if (bytes.size < 8) return false
    val magic =
      ((bytes[0].toInt() and 0xFF) shl 24) or
        ((bytes[1].toInt() and 0xFF) shl 16) or
        ((bytes[2].toInt() and 0xFF) shl 8) or
        (bytes[3].toInt() and 0xFF)
    return magic == 0xFEEDFEED.toInt()
  }

  private fun parseJksAliases(bytes: ByteArray, storePass: CharArray): List<String> {
    val dis = DataInputStream(ByteArrayInputStream(bytes))
    val magic = dis.readInt()
    val version = dis.readInt()
    require(magic == 0xFEEDFEED.toInt() && (version == 1 || version == 2)) { "Invalid JKS header" }
    val count = dis.readInt()
    val aliases = mutableListOf<String>()
    val certFactory = CertificateFactory.getInstance("X.509")
    repeat(count) {
      val tag = dis.readInt()
      val alias = dis.readUTF()
      dis.readLong() // timestamp
      if (tag == 1) {
        val keyLen = dis.readInt()
        dis.skipBytes(keyLen)
        val chainCount = dis.readInt()
        repeat(chainCount) {
          if (version == 2) dis.readUTF()
          val certLen = dis.readInt()
          val cBytes = ByteArray(certLen)
          dis.readFully(cBytes)
          runCatching { certFactory.generateCertificate(ByteArrayInputStream(cBytes)) }
        }
        aliases.add(alias)
      } else if (tag == 2) {
        if (version == 2) dis.readUTF()
        val certLen = dis.readInt()
        dis.skipBytes(certLen)
      }
    }
    return aliases
  }

  /**
   * Pure-Kotlin JKS v1/v2 binary reader + Sun JKS XOR-SHA1 private key decryptor (OID 1.3.6.1.4.1.42.2.17.1.1).
   * Enables standard .jks files on Android ART without needing Sun's JKS security provider.
   */
  private fun loadFromPureKotlinJks(
    bytes: ByteArray,
    storePass: CharArray,
    requestedAlias: String,
    keyPass: CharArray,
  ): SigningMaterial? {
    val dis = DataInputStream(ByteArrayInputStream(bytes))
    val magic = dis.readInt()
    val version = dis.readInt()
    if (magic != 0xFEEDFEED.toInt() || (version != 1 && version != 2)) return null
    val count = dis.readInt()
    val certFactory = CertificateFactory.getInstance("X.509")

    var fallbackMatch: Triple<String, ByteArray, List<X509Certificate>>? = null
    var exactMatch: Triple<String, ByteArray, List<X509Certificate>>? = null

    repeat(count) {
      val tag = dis.readInt()
      val alias = dis.readUTF()
      dis.readLong()
      if (tag == 1) {
        val encKeyLen = dis.readInt()
        val encKeyBytes = ByteArray(encKeyLen)
        dis.readFully(encKeyBytes)
        val chainLen = dis.readInt()
        val certs = mutableListOf<X509Certificate>()
        repeat(chainLen) {
          if (version == 2) dis.readUTF()
          val cLen = dis.readInt()
          val cBytes = ByteArray(cLen)
          dis.readFully(cBytes)
          (certFactory.generateCertificate(ByteArrayInputStream(cBytes)) as? X509Certificate)?.let {
            certs.add(it)
          }
        }
        val triple = Triple(alias, encKeyBytes, certs)
        if (requestedAlias.isNotBlank() && alias.equals(requestedAlias, ignoreCase = true)) {
          exactMatch = triple
        } else if (fallbackMatch == null) {
          fallbackMatch = triple
        }
      } else if (tag == 2) {
        if (version == 2) dis.readUTF()
        val cLen = dis.readInt()
        dis.skipBytes(cLen)
      }
    }

    // Verify JKS trailing SHA-1 integrity digest if storePass provided
    if (bytes.size > 20) {
      val body = bytes.copyOfRange(0, bytes.size - 20)
      val expectedDigest = bytes.copyOfRange(bytes.size - 20, bytes.size)
      val md = MessageDigest.getInstance("SHA-1")
      val pwBytes = ByteArray(storePass.size * 2)
      for (i in storePass.indices) {
        pwBytes[i * 2] = (storePass[i].code shr 8).toByte()
        pwBytes[i * 2 + 1] = storePass[i].code.toByte()
      }
      md.update(pwBytes)
      md.update("Mighty Aphrodite".toByteArray(Charsets.UTF_8))
      md.update(body)
      val actual = md.digest()
      if (!actual.contentEquals(expectedDigest)) {
        throw IllegalArgumentException("Invalid JKS keystore password (integrity check failed)")
      }
    }

    val chosen = exactMatch ?: fallbackMatch ?: return null
    val privateKey = decryptJksKey(chosen.second, keyPass)
    return SigningMaterial(privateKey, chosen.third, chosen.first)
  }

  private fun decryptJksKey(encKeyInfoBytes: ByteArray, keyPass: CharArray): PrivateKey {
    val epki = EncryptedPrivateKeyInfo(encKeyInfoBytes)
    val protectedData = epki.encryptedData
    if (protectedData.size < 40) {
      throw IllegalArgumentException("Corrupted JKS encrypted private key")
    }
    val salt = protectedData.copyOfRange(0, 20)
    val checkDigest = protectedData.copyOfRange(protectedData.size - 20, protectedData.size)
    val cipherText = protectedData.copyOfRange(20, protectedData.size - 20)

    val pwBytes = ByteArray(keyPass.size * 2)
    for (i in keyPass.indices) {
      pwBytes[i * 2] = (keyPass[i].code shr 8).toByte()
      pwBytes[i * 2 + 1] = keyPass[i].code.toByte()
    }

    val md = MessageDigest.getInstance("SHA-1")
    var digest = salt
    val plain = ByteArray(cipherText.size)
    var pos = 0
    while (pos < cipherText.size) {
      md.reset()
      md.update(pwBytes)
      md.update(digest)
      digest = md.digest()
      val block = minOf(digest.size, cipherText.size - pos)
      for (i in 0 until block) {
        plain[pos + i] = (cipherText[pos + i].toInt() xor digest[i].toInt()).toByte()
      }
      pos += block
    }

    // Verify Sun JKS key-password digest: SHA-1(pwBytes || plain)
    md.reset()
    md.update(pwBytes)
    md.update(plain)
    if (!md.digest().contentEquals(checkDigest)) {
      throw IllegalArgumentException("Incorrect key password for JKS private key")
    }

    val spec = PKCS8EncodedKeySpec(plain)
    return listOf("RSA", "EC", "DSA").firstNotNullOfOrNull { alg ->
      runCatching { KeyFactory.getInstance(alg).generatePrivate(spec) }.getOrNull()
    } ?: throw IllegalArgumentException("Unsupported private key algorithm in JKS")
  }

  private fun writeDeflatedEntry(zos: ZipOutputStream, name: String, data: ByteArray) {
    zos.putNextEntry(ZipEntry(name))
    zos.write(data)
    zos.closeEntry()
  }

  private fun writeStoredEntry(zos: ZipOutputStream, name: String, data: ByteArray) {
    val crc = CRC32().apply { update(data) }.value
    val entry =
      ZipEntry(name).apply {
        method = ZipEntry.STORED
        size = data.size.toLong()
        compressedSize = data.size.toLong()
        this.crc = crc
      }
    zos.putNextEntry(entry)
    zos.write(data)
    zos.closeEntry()
  }

  private fun deflateRaw(input: ByteArray): ByteArray {
    val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
    deflater.setInput(input)
    deflater.finish()
    val out = ByteArrayOutputStream()
    val buf = ByteArray(16 * 1024)
    while (!deflater.finished()) {
      val count = deflater.deflate(buf)
      out.write(buf, 0, count)
    }
    deflater.end()
    return out.toByteArray()
  }

  private fun ByteArrayOutputStream.writeShortLE(v: Int) {
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
  }

  private fun ByteArrayOutputStream.writeIntLE(v: Int) {
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
    write((v ushr 16) and 0xFF)
    write((v ushr 24) and 0xFF)
  }
}
