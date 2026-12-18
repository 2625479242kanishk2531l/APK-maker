package com.example.engine.signing

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import java.io.File
import java.security.MessageDigest

/**
 * Signs APKs using official AOSP apksig (v1 JAR + v2 + v3 APK Signature Schemes)
 * and cryptographically verifies the resulting signed APK via ApkVerifier.
 */
class LocalApkSigner {

    data class SigningVerificationResult(
        val verified: Boolean,
        val schemeSummary: String,
        val signerSha256: String?,
        val errors: List<String>
    )

    fun signAndVerifyApk(
        inputApk: File,
        outputSignedApk: File,
        identity: LocalSigningKeyManager.LocalSigningIdentity,
        minSdkVersion: Int = 24
    ): SigningVerificationResult {
        require(inputApk.isFile) { "Input APK does not exist: ${inputApk.absolutePath}" }
        outputSignedApk.parentFile?.mkdirs()

        val signerConfig = ApkSigner.SignerConfig.Builder(
            identity.alias,
            identity.privateKey,
            listOf(identity.certificate)
        ).build()

        ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(inputApk)
            .setOutputApk(outputSignedApk)
            .setMinSdkVersion(minSdkVersion)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setCreatedBy("ZIP2APK Builder")
            .build()
            .sign()

        return verifySignedApk(outputSignedApk)
    }

    fun verifySignedApk(apkFile: File): SigningVerificationResult {
        if (!apkFile.isFile) {
            return SigningVerificationResult(
                verified = false,
                schemeSummary = "Unsigned",
                signerSha256 = null,
                errors = listOf("Signed APK file not found.")
            )
        }

        val verifierResult = ApkVerifier.Builder(apkFile)
            .build()
            .verify()

        val schemes = buildList {
            if (verifierResult.isVerifiedUsingV1Scheme) add("v1")
            if (verifierResult.isVerifiedUsingV2Scheme) add("v2")
            if (verifierResult.isVerifiedUsingV3Scheme) add("v3")
        }

        val certSha = verifierResult.signerCertificates.firstOrNull()?.encoded?.let { der ->
            MessageDigest.getInstance("SHA-256").digest(der).joinToString(":") { "%02X".format(it) }
        }

        val errors = verifierResult.errors.map { it.toString() }
        val verified = verifierResult.isVerified && errors.isEmpty()

        val schemeSummary = if (verified && schemes.isNotEmpty()) {
            "Verified APK Signature Scheme (${schemes.joinToString("+")})"
        } else if (schemes.isNotEmpty()) {
            "Signature check failed (${schemes.joinToString("+")})"
        } else {
            "Unverified / Unsigned"
        }

        return SigningVerificationResult(
            verified = verified,
            schemeSummary = schemeSummary,
            signerSha256 = certSha,
            errors = errors
        )
    }
}
