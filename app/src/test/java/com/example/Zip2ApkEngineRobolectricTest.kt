package com.example

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.build.LocalBuildEngine
import com.example.engine.build.ResultBundlePackager
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.gradle.OfflineDependencyResolver
import com.example.engine.install.ApkInstallerManager
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.toolchain.ElfBinaryInspector
import com.example.engine.toolchain.LocalToolchainManager
import com.example.engine.toolchain.ToolchainPackManifestParser
import com.example.engine.zip.SecureZipProcessor
import com.example.engine.zip.ZipSecurityException
import com.example.model.ArtifactVariant
import com.example.model.BuildArtifact
import com.example.model.BuildResult
import com.example.model.BuildStage
import com.example.model.BuildStatusState
import com.example.model.ComponentStatus
import com.example.model.DetectedProjectInfo
import com.example.model.InstallStatus
import com.example.model.ProjectType
import com.example.model.SelectedZipInfo
import com.example.model.StageStatus
import com.example.ui.Zip2ApkUiState
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ResultScreen
import com.example.ui.theme.Zip2ApkTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Zip2ApkEngineRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun `secure zip processor blocks zip slip traversal`() {
        val processor = SecureZipProcessor()
        val zipBytes = createZipBytes(
            "../../evil.txt" to "pwned".toByteArray(),
            "app/build.gradle.kts" to "android {}".toByteArray()
        )
        val tempZip = File(context.cacheDir, "zipslip_test.zip")
        val destDir = File(context.cacheDir, "zipslip_out")
        try {
            processor.copyAndValidateStream(ByteArrayInputStream(zipBytes), tempZip)
            fail("Expected ZipSecurityException.ZipSlipDetected during validation")
        } catch (expected: ZipSecurityException.ZipSlipDetected) {
            assertTrue(expected.message!!.contains("evil.txt"))
        } finally {
            tempZip.delete()
            destDir.deleteRecursively()
        }
    }

    @Test
    fun `secure zip processor rejects non zip payload`() {
        val processor = SecureZipProcessor()
        val badBytes = "NOT_A_ZIP_ARCHIVE".toByteArray()
        val tempZip = File(context.cacheDir, "bad_test.zip")
        try {
            processor.copyAndValidateStream(ByteArrayInputStream(badBytes), tempZip)
            fail("Expected InvalidArchive exception")
        } catch (expected: ZipSecurityException.InvalidArchive) {
            assertTrue(expected.message!!.contains("ZIP"))
        } finally {
            tempZip.delete()
        }
    }

    @Test
    fun `analyzer detects kotlin compose plugins version catalog deps and rejects web zip`() {
        val processor = SecureZipProcessor()
        val analyzer = AndroidProjectAnalyzer()

        val kotlinProjectBytes = createZipBytes(
            "MyApp/settings.gradle.kts" to """include(":app")""".toByteArray(),
            "MyApp/gradle/libs.versions.toml" to """
                [versions]
                coreKtx = "1.15.0"
                [libraries]
                androidx-core-ktx = { group = "androidx.core", name = "core-ktx", version.ref = "coreKtx" }
            """.trimIndent().toByteArray(),
            "MyApp/gradle/wrapper/gradle-wrapper.properties" to
                "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.11.1-bin.zip".toByteArray(),
            "MyApp/app/build.gradle.kts" to """
                plugins {
                    id("com.android.application") version "8.8.0"
                    id("org.jetbrains.kotlin.android") version "2.1.0"
                }
                android {
                    namespace = "com.demo.notes"
                    compileSdk = 35
                    defaultConfig {
                        applicationId = "com.demo.notes"
                        minSdk = 24
                        targetSdk = 35
                    }
                    buildFeatures { compose = true }
                    buildTypes {
                        release { isMinifyEnabled = true }
                        create("staging") { initWith(getByName("debug")) }
                    }
                    flavorDimensions += "tier"
                    productFlavors {
                        create("free") { dimension = "tier" }
                        create("pro") { dimension = "tier" }
                    }
                }
                dependencies {
                    implementation(libs.androidx.core.ktx)
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
                }
            """.trimIndent().toByteArray(),
            "MyApp/app/src/main/AndroidManifest.xml" to """
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <uses-permission android:name="android.permission.CAMERA" />
                    <application android:label="Notes" />
                </manifest>
            """.trimIndent().toByteArray(),
            "MyApp/app/src/main/assets/sample.json" to """{"offline":true}""".toByteArray(),
            "MyApp/app/src/main/java/com/demo/notes/MainActivity.kt" to
                "package com.demo.notes\nclass MainActivity".toByteArray()
        )

        val kotlinZip = File(context.cacheDir, "kotlin_proj.zip")
        val kotlinOut = File(context.cacheDir, "kotlin_proj_out")
        processor.copyAndValidateStream(ByteArrayInputStream(kotlinProjectBytes), kotlinZip)
        val summary = processor.extractSafely(kotlinZip, kotlinOut)
        val info = analyzer.analyze(summary.extractedRoot)

        assertEquals(ProjectType.KOTLIN_ANDROID_GRADLE, info.projectType)
        assertTrue(info.projectType.isSupportedNativeAndroid)
        assertEquals("com.demo.notes", info.applicationId)
        assertEquals(24, info.minSdk)
        assertEquals(35, info.targetSdk)
        assertEquals(1, info.kotlinFileCount)
        assertEquals(1, info.assetFileCount)
        assertTrue(info.usesCompose)
        assertEquals("8.11.1", info.gradleWrapperVersion)
        assertTrue(info.appliedPlugins.contains("com.android.application"))
        assertEquals("8.8.0", info.pluginVersions["com.android.application"])
        assertEquals("2.1.0", info.pluginVersions["org.jetbrains.kotlin.android"])
        assertTrue(info.buildTypes.containsAll(listOf("release", "staging")))
        assertTrue(info.productFlavors.containsAll(listOf("free", "pro")))
        assertTrue(info.declaredDependencies.contains("androidx.core:core-ktx:1.15.0"))
        assertTrue(info.declaredDependencies.contains("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0"))
        assertTrue(info.manifestPermissions.contains("CAMERA"))

        kotlinZip.delete()
        kotlinOut.deleteRecursively()

        val webBytes = createZipBytes(
            "index.html" to "<html><body>Hello</body></html>".toByteArray(),
            "app.js" to "console.log('hi');".toByteArray()
        )
        val webZip = File(context.cacheDir, "web_proj.zip")
        val webOut = File(context.cacheDir, "web_proj_out")
        processor.copyAndValidateStream(ByteArrayInputStream(webBytes), webZip)
        val webSummary = processor.extractSafely(webZip, webOut)
        val webInfo = analyzer.analyze(webSummary.extractedRoot)

        assertEquals(ProjectType.UNSUPPORTED_WEB_ARCHIVE, webInfo.projectType)
        assertFalse(webInfo.projectType.isSupportedNativeAndroid)

        webZip.delete()
        webOut.deleteRecursively()
    }

    @Test
    fun `toolchain manifest parser validates schema and rejects malformed json`() {
        val parser = ToolchainPackManifestParser()
        val sampleSha = "a".repeat(64)
        val valid = parser.parseJson(
            """
            {
              "schemaVersion": 1,
              "packVersion": "2026.12.1",
              "supportedAbis": ["arm64-v8a"],
              "minAndroidApi": 24,
              "components": [
                {
                  "id": "d8_r8",
                  "name": "D8",
                  "version": "8.8.0",
                  "relativePath": "build-tools/d8.jar",
                  "sha256": "$sampleSha",
                  "kind": "JAR_TOOL",
                  "requiredEntry": "com/android/tools/r8/D8.class"
                }
              ]
            }
            """.trimIndent()
        )
        assertEquals("2026.12.1", valid.packVersion)
        assertEquals(listOf("arm64-v8a"), valid.supportedAbis)
        assertEquals(1, valid.components.size)

        val badResult = runCatching {
            parser.parseJson("""{"schemaVersion": 0, "components": []}""")
        }
        assertTrue(badResult.isFailure)

        val badShaResult = runCatching {
            parser.parseJson(
                """
                {
                  "schemaVersion": 1,
                  "packVersion": "1.0",
                  "supportedAbis": ["arm64-v8a"],
                  "components": [{"id":"d8","relativePath":"d8.jar","sha256":"deadbeef"}]
                }
                """.trimIndent()
            )
        }
        assertTrue(badShaResult.isFailure)
    }

    @Test
    fun `elf inspector rejects desktop glibc binary and accepts android bionic elf`() {
        val inspector = ElfBinaryInspector()
        val glibcFile = File(context.cacheDir, "glibc_java").apply {
            writeBytes(buildElfBinary(eMachine = 183, interp = "/lib/ld-linux-aarch64.so.1"))
        }
        val bionicFile = File(context.cacheDir, "bionic_java").apply {
            writeBytes(buildElfBinary(eMachine = 183, interp = "/system/bin/linker64"))
        }
        try {
            val glibcInfo = inspector.inspect(glibcFile)
            assertTrue(glibcInfo.isValidElf)
            assertEquals("arm64-v8a", glibcInfo.abiName)
            assertFalse(glibcInfo.isAndroidBionicCompatible)
            assertTrue(glibcInfo.errorReason!!.contains("glibc"))

            val bionicInfo = inspector.inspect(bionicFile)
            assertTrue(bionicInfo.isValidElf)
            assertEquals("arm64-v8a", bionicInfo.abiName)
            assertTrue(bionicInfo.isAndroidBionicCompatible)
        } finally {
            glibcFile.delete()
            bionicFile.delete()
        }
    }

    @Test
    fun `toolchain manager marks corrupted sha256 or glibc binary as invalid never ready`() {
        val manager = LocalToolchainManager(context)
        val root = manager.toolchainRootDir
        root.deleteRecursively()
        root.mkdirs()

        try {
            val aapt2 = File(root, "build-tools/aapt2").apply {
                parentFile?.mkdirs()
                writeBytes(buildElfBinary(eMachine = 183, interp = "/lib/ld-linux-aarch64.so.1"))
            }
            val d8 = File(root, "build-tools/d8.jar").apply {
                writeBytes(createZipBytes("com/android/tools/r8/D8.class" to byteArrayOf(1, 2, 3)))
            }
            val supportedAbi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            File(root, "manifest.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "packVersion": "1.0.0",
                  "supportedAbis": ["$supportedAbi"],
                  "minAndroidApi": 24,
                  "components": [
                    {
                      "id": "aapt2",
                      "name": "AAPT2",
                      "version": "35.0.0",
                      "relativePath": "build-tools/aapt2",
                      "kind": "ELF_BINARY"
                    },
                    {
                      "id": "d8_r8",
                      "name": "D8",
                      "version": "8.8.0",
                      "relativePath": "build-tools/d8.jar",
                      "sha256": "0000000000000000000000000000000000000000000000000000000000000000",
                      "kind": "JAR_TOOL",
                      "requiredEntry": "com/android/tools/r8/D8.class"
                    }
                  ]
                }
                """.trimIndent()
            )
            assertTrue(aapt2.isFile && d8.isFile)

            val assessment = manager.inspectEnvironment(initializeKeystore = true)
            assertFalse(assessment.isReadyForNativeCompilation)
            val aapt2Comp = assessment.components.first { it.id == "aapt2" }
            val d8Comp = assessment.components.first { it.id == "d8_r8" }
            assertEquals(ComponentStatus.INCOMPATIBLE_ABI, aapt2Comp.status)
            assertEquals(ComponentStatus.CORRUPTED_OR_INVALID, d8Comp.status)
            val apksigComp = assessment.components.first { it.id == "apksigner" }
            assertEquals(ComponentStatus.READY, apksigComp.status)

            // Also verify that valid JAR files do NOT falsely claim READY when JDK cannot execute
            File(root, "manifest.json").delete()
            val noManifestAssessment = manager.inspectEnvironment(initializeKeystore = true)
            val d8NoExec = noManifestAssessment.components.first { it.id == "d8_r8" }
            assertEquals(ComponentStatus.BLOCKED_BY_SANDBOX, d8NoExec.status)
            assertFalse(d8NoExec.executionTested)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `toolchain manifest validatePackDirectory rejects corrupted component sha256 before install`() {
        val parser = ToolchainPackManifestParser()
        val packDir = File(context.cacheDir, "pack_validation_test").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val d8File = File(packDir, "build-tools/d8.jar").apply {
                parentFile?.mkdirs()
                writeBytes(createZipBytes("com/android/tools/r8/D8.class" to byteArrayOf(1, 2, 3)))
            }
            val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
            File(packDir, "manifest.json").writeText(
                """
                {
                  "schemaVersion": 1,
                  "packVersion": "1.0.0",
                  "supportedAbis": ["$abi"],
                  "minAndroidApi": 24,
                  "components": [
                    {
                      "id": "d8_r8",
                      "name": "D8",
                      "version": "36.0.0",
                      "relativePath": "build-tools/d8.jar",
                      "sha256": "${"f".repeat(64)}",
                      "kind": "JAR_TOOL",
                      "requiredEntry": "com/android/tools/r8/D8.class"
                    }
                  ]
                }
                """.trimIndent()
            )
            assertTrue(d8File.isFile)
            val err = runCatching {
                parser.validatePackDirectory(packDir, listOf(abi), 36)
            }
            assertTrue(err.isFailure)
            assertTrue(err.exceptionOrNull()!!.message!!.contains("SHA-256 mismatch"))
        } finally {
            packDir.deleteRecursively()
        }
    }

    @Test
    fun `offline dependency resolver verifies transitive pom deps and generates pluginManagement init script`() {
        val resolver = OfflineDependencyResolver()
        val m2Dir = File(context.cacheDir, "test_m2").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val depDir = File(m2Dir, "androidx/core/core-ktx/1.15.0").apply { mkdirs() }
            File(depDir, "core-ktx-1.15.0.pom").writeText(
                """
                <project>
                  <modelVersion>4.0.0</modelVersion>
                  <groupId>androidx.core</groupId>
                  <artifactId>core-ktx</artifactId>
                  <version>1.15.0</version>
                  <dependencies>
                    <dependency>
                      <groupId>org.jetbrains.kotlin</groupId>
                      <artifactId>kotlin-stdlib</artifactId>
                      <version>2.1.0</version>
                      <scope>compile</scope>
                    </dependency>
                  </dependencies>
                </project>
                """.trimIndent()
            )
            File(depDir, "core-ktx-1.15.0.aar").writeBytes(byteArrayOf(1, 2, 3))

            val agpDir = File(m2Dir, "com/android/tools/build/gradle/8.8.0").apply { mkdirs() }
            File(agpDir, "gradle-8.8.0.pom").writeText("<project/>")
            File(agpDir, "gradle-8.8.0.jar").writeBytes(byteArrayOf(1, 2, 3))

            val resolvedProject = sampleProjectInfo(
                agpVersion = "8.8.0",
                appliedPlugins = listOf("com.android.application"),
                declaredDependencies = listOf("androidx.core:core-ktx:1.15.0")
            )

            // Transitive kotlin-stdlib:2.1.0 is initially missing -> MUST fail!
            val missingTransitive = resolver.verifyOfflineDependencies(resolvedProject, m2Dir)
            assertFalse(missingTransitive.isResolved)
            assertTrue(missingTransitive.missingDependencies.contains("org.jetbrains.kotlin:kotlin-stdlib:2.1.0"))

            // Populate transitive dependency in m2repository -> MUST pass!
            val stdlibDir = File(m2Dir, "org/jetbrains/kotlin/kotlin-stdlib/2.1.0").apply { mkdirs() }
            File(stdlibDir, "kotlin-stdlib-2.1.0.pom").writeText("<project/>")
            File(stdlibDir, "kotlin-stdlib-2.1.0.jar").writeBytes(byteArrayOf(1, 2, 3))

            val okResult = resolver.verifyOfflineDependencies(resolvedProject, m2Dir)
            assertTrue(okResult.isResolved)
            assertEquals(3, okResult.resolvedDependencies.size)

            val initFile = File(context.cacheDir, "offline-init-test.gradle")
            resolver.writeOfflineInitScript(initFile, m2Dir, null)
            val initText = initFile.readText()
            assertTrue(initText.contains("settings.pluginManagement"))
            assertTrue(initText.contains("settings.dependencyResolutionManagement"))
            initFile.delete()

            val onlinePluginProject = resolvedProject.copy(
                appliedPlugins = listOf("com.android.application", "com.google.gms.google-services")
            )
            val pluginBlockedResult = resolver.verifyOfflineDependencies(onlinePluginProject, m2Dir)
            assertFalse(pluginBlockedResult.isResolved)
            assertTrue(pluginBlockedResult.unsupportedPlugins.contains("com.google.gms.google-services"))

            // Verify plugin marker POM check (.gradle.plugin-<ver>.pom without JAR)
            val markerDir = File(m2Dir, "org/jetbrains/kotlin/android/org.jetbrains.kotlin.android.gradle.plugin/2.1.0").apply {
                mkdirs()
            }
            File(markerDir, "org.jetbrains.kotlin.android.gradle.plugin-2.1.0.pom").writeText(
                """
                <project>
                  <groupId>org.jetbrains.kotlin.android</groupId>
                  <artifactId>org.jetbrains.kotlin.android.gradle.plugin</artifactId>
                  <version>2.1.0</version>
                  <packaging>pom</packaging>
                  <dependencies>
                    <dependency>
                      <groupId>org.jetbrains.kotlin</groupId>
                      <artifactId>kotlin-stdlib</artifactId>
                      <version>2.1.0</version>
                    </dependency>
                  </dependencies>
                </project>
                """.trimIndent()
            )
            val markerProject = resolvedProject.copy(
                pluginVersions = mapOf("org.jetbrains.kotlin.android" to "2.1.0")
            )
            val markerOk = resolver.verifyOfflineDependencies(markerProject, m2Dir)
            assertTrue(markerOk.isResolved)
            assertTrue(markerOk.resolvedDependencies.contains("org.jetbrains.kotlin.android:org.jetbrains.kotlin.android.gradle.plugin:2.1.0"))
        } finally {
            m2Dir.deleteRecursively()
        }
    }

    @Test
    fun `build engine importToolchainPack commits valid pack and rolls back tampered pack without overwriting existing dir`() = runBlocking {
        val manager = LocalToolchainManager(context)
        manager.toolchainRootDir.deleteRecursively()
        val engine = LocalBuildEngine(context)

        val validJarBytes = createZipBytes(
            "android/app/Activity.class" to byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()),
            "android/os/Build.class" to byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte())
        )
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(validJarBytes)
            .joinToString("") { "%02x".format(it) }
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64-v8a"
        val validManifest = """
            {
              "schemaVersion": 1,
              "packVersion": "2026.12.1",
              "supportedAbis": ["$abi"],
              "minAndroidApi": 24,
              "components": [
                {
                  "id": "android_sdk",
                  "name": "Android SDK Platform",
                  "version": "android-36",
                  "relativePath": "platforms/android-36/android.jar",
                  "sha256": "$digest",
                  "kind": "ANDROID_PLATFORM",
                  "requiredEntry": "android/app/Activity.class"
                }
              ]
            }
        """.trimIndent().toByteArray()

        val validPackZip = File(context.cacheDir, "valid_toolchain_pack.zip").apply {
            writeBytes(
                createZipBytes(
                    "manifest.json" to validManifest,
                    "platforms/android-36/android.jar" to validJarBytes
                )
            )
        }
        val badPackZip = File(context.cacheDir, "tampered_toolchain_pack.zip").apply {
            writeBytes(
                createZipBytes(
                    "manifest.json" to validManifest,
                    "platforms/android-36/android.jar" to createZipBytes("android/app/Activity.class" to byteArrayOf(1))
                )
            )
        }

        try {
            val importOk = engine.importToolchainPack(Uri.fromFile(validPackZip))
            assertTrue(importOk.isSuccess)
            val sdkComp = importOk.getOrThrow().components.first { it.id == "android_sdk" }
            assertEquals(ComponentStatus.READY, sdkComp.status)
            assertTrue(sdkComp.sha256Verified)

            // Importing a tampered pack MUST fail and MUST NOT overwrite the already-installed valid android.jar
            val importFail = engine.importToolchainPack(Uri.fromFile(badPackZip))
            assertTrue(importFail.isFailure)
            val preserved = File(manager.toolchainRootDir, "platforms/android-36/android.jar")
            assertTrue(preserved.isFile)
            assertEquals(digest, manager.computeFileSha256(preserved))
        } finally {
            validPackZip.delete()
            badPackZip.delete()
            manager.toolchainRootDir.deleteRecursively()
        }
    }

    @Test
    fun `gradle build runner preflight fails cleanly when java executable cannot run`() = runBlocking {
        val runner = com.example.engine.gradle.GradleBuildRunner()
        val fakeJava = File(context.cacheDir, "not_executable_java").apply { writeText("invalid") }
        val workDir = File(context.cacheDir, "runner_work").apply { mkdirs() }
        try {
            val result = runner.executeOfflineBuild(
                projectInfo = sampleProjectInfo(),
                toolchainPaths = LocalToolchainManager.ResolvedToolchainPaths(
                    javaExecutable = fakeJava,
                    gradleHomeDir = workDir,
                    m2RepositoryDir = workDir,
                    androidSdkRootDir = workDir,
                    aapt2Executable = null,
                    zipalignExecutable = null
                ),
                workDir = workDir,
                gradleUserHome = File(workDir, "ghome"),
                tasks = listOf(":app:assembleDebug"),
                onStageHint = { _, _ -> },
                onLogLine = {}
            )
            assertFalse(result.success)
            val errSummary = result.errorSummary!!
            assertTrue(errSummary.contains("pre-flight") || errSummary.contains("failed"))
        } finally {
            fakeJava.delete()
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `artifact verifier rejects dummy zip and accepts structurally valid apk`() {
        val verifier = ArtifactVerifier()
        val fakeApk = File(context.cacheDir, "fake.apk").apply {
            writeBytes(createZipBytes("hello.txt" to ByteArray(256) { 0x41 }))
        }
        val validApk = File(context.cacheDir, "valid.apk").apply {
            writeBytes(createMinimalValidApkBytes())
        }
        try {
            assertFalse(verifier.verifyApk(fakeApk).isValid)

            val apkOk = verifier.verifyApk(validApk)
            assertTrue(apkOk.reason, apkOk.isValid)
            assertEquals(1, apkOk.dexCount)
        } finally {
            fakeApk.delete()
            validApk.delete()
        }
    }

    @Test
    fun `local apk signer signs with jks verifies signature and rejects tampered apk`() {
        val keyManager = LocalSigningKeyManager()
        val apkSigner = LocalApkSigner()
        val jksFile = File(context.cacheDir, "apksig_test.jks")
        val configFile = File(context.cacheDir, "apksig_test_config.properties")
        val unsignedApk = File(context.cacheDir, "unsigned_input.apk").apply {
            writeBytes(createMinimalValidApkBytes())
        }
        val signedApk = File(context.cacheDir, "signed_output.apk")

        jksFile.delete()
        configFile.delete()
        signedApk.delete()
        try {
            val identity = keyManager.ensureLocalUploadJks(jksFile)
            val signResult = apkSigner.signAndVerifyApk(
                inputApk = unsignedApk,
                outputSignedApk = signedApk,
                identity = identity,
                minSdkVersion = 24
            )
            assertTrue("Expected apksig verification to pass: ${signResult.errors}", signResult.verified)
            assertNotNull(signResult.signerSha256)
            assertEquals(identity.sha256Fingerprint, signResult.signerSha256)
            assertTrue(ArtifactVerifier().verifyApk(signedApk).isValid)

            // Mutate payload bytes inside the signed APK and verify ApkVerifier rejects tampering
            val bytes = signedApk.readBytes()
            bytes[bytes.size / 3] = (bytes[bytes.size / 3].toInt() xor 0xFF).toByte()
            signedApk.writeBytes(bytes)

            val tamperedCheck = apkSigner.verifySignedApk(signedApk)
            assertFalse("Tampered APK must fail signature verification", tamperedCheck.verified)
        } finally {
            jksFile.delete()
            configFile.delete()
            unsignedApk.delete()
            signedApk.delete()
        }
    }

    @Test
    fun `apk installer manager rejects unverified apk and flags missing install permission`() {
        val installer = ApkInstallerManager(context)
        val apkFile = File(context.cacheDir, "install_check.apk").apply {
            writeBytes(createMinimalValidApkBytes())
        }
        try {
            val unverified = BuildArtifact(
                fileName = "install_check.apk",
                filePath = apkFile.absolutePath,
                sizeBytes = apkFile.length(),
                sha256 = "abc",
                variant = ArtifactVariant.RELEASE_APK,
                isSigned = false,
                signatureVerified = false,
                signatureScheme = null
            )
            installer.installApk(unverified) {}
            assertTrue(installer.installStatus.value is InstallStatus.Failed)

            // Robolectric PackageManager on API 36: explicit false for unknown-sources check
            val shadowPm = Shadows.shadowOf(context.packageManager)
            shadowPm.setCanRequestPackageInstalls(false)

            val verifiedArtifact = unverified.copy(isSigned = true, signatureVerified = true)
            installer.installApk(verifiedArtifact) {}
            assertTrue(installer.installStatus.value is InstallStatus.PermissionRequired)

            val settingsIntent = installer.createUnknownAppSourcesSettingsIntent()
            assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, settingsIntent.action)
            assertFalse(installer.launchInstalledApp("com.nonexistent.demo.app"))
        } finally {
            installer.dispose()
            apkFile.delete()
        }
    }

    @Test
    fun `local signing key manager auto configures verifiable jks keystore`() {
        val manager = LocalSigningKeyManager()
        val jksFile = File(context.cacheDir, "test_keystore.jks")
        val configFile = File(context.cacheDir, "test_keystore_config.properties")
        jksFile.delete()
        configFile.delete()
        try {
            val identity = manager.ensureLocalUploadJks(jksFile)
            assertTrue(jksFile.exists() && jksFile.length() > 0L)
            assertTrue(configFile.exists())
            assertEquals("upload", identity.alias)
            identity.certificate.verify(identity.certificate.publicKey)
            assertTrue(identity.sha256Fingerprint.isNotBlank())
        } finally {
            jksFile.delete()
            configFile.delete()
        }
    }

    @Test
    fun `result bundle packager places signed apks inside apk outputs folder in zip`() {
        val apkFile = File(context.cacheDir, "sample-release.apk").apply { writeText("APK_BYTES") }
        val debugFile = File(context.cacheDir, "sample-debug.apk").apply { writeText("DEBUG_BYTES") }
        val zipOut = File(context.cacheDir, "bundle_out.zip")
        try {
            val result = BuildResult(
                jobId = "job1",
                sourceZipName = "MyKotlinApp.zip",
                projectInfo = sampleProjectInfo(),
                debugApk = BuildArtifact(
                    fileName = "sample-debug.apk",
                    filePath = debugFile.absolutePath,
                    sizeBytes = debugFile.length(),
                    sha256 = "def",
                    variant = ArtifactVariant.DEBUG_APK,
                    isSigned = true,
                    signatureVerified = true,
                    signatureScheme = "Verified APK Signature Scheme (v2+v3)"
                ),
                releaseApk = BuildArtifact(
                    fileName = "sample-release.apk",
                    filePath = apkFile.absolutePath,
                    sizeBytes = apkFile.length(),
                    sha256 = "abc",
                    variant = ArtifactVariant.RELEASE_APK,
                    isSigned = true,
                    signatureVerified = true,
                    signatureScheme = "Verified APK Signature Scheme (v2+v3)"
                ),
                buildDurationMs = 1000L,
                logLines = emptyList()
            )
            ResultBundlePackager().createOutputsFolderZip(result, zipOut)
            assertTrue(zipOut.exists())
            val entries = mutableListOf<String>()
            ZipInputStream(zipOut.inputStream()).use { zis ->
                var e = zis.nextEntry
                while (e != null) {
                    entries.add(e.name)
                    e = zis.nextEntry
                }
            }
            assertTrue(entries.any { it == "myapp_APK_Outputs/" })
            assertTrue(entries.any { it == "myapp_APK_Outputs/sample-release.apk" })
            assertTrue(entries.any { it == "myapp_APK_Outputs/sample-debug.apk" })
            assertTrue(entries.any { it == "myapp_APK_Outputs/BUILD_INFO.txt" })
            assertTrue(entries.none { it.endsWith(".aab") })
        } finally {
            apkFile.delete()
            debugFile.delete()
            zipOut.delete()
        }
    }

    @Test
    fun `build engine executes real inspection and blocks honestly when compiler binaries are absent`() = runBlocking {
        val kotlinProjectBytes = createZipBytes(
            "settings.gradle.kts" to """include(":app")""".toByteArray(),
            "app/build.gradle.kts" to """
                plugins { id("com.android.application") }
                android {
                    compileSdk = 35
                    defaultConfig { applicationId = "com.test.offline"; minSdk = 24; targetSdk = 35 }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """<manifest><application /></manifest>""".toByteArray(),
            "app/src/main/java/com/test/offline/App.kt" to "package com.test.offline\nfun main() {}".toByteArray()
        )
        val inputZip = File(context.cacheDir, "engine_input.zip")
        inputZip.writeBytes(kotlinProjectBytes)

        try {
            val engine = LocalBuildEngine(context)
            engine.runBuild(
                SelectedZipInfo(
                    uriString = Uri.fromFile(inputZip).toString(),
                    displayName = "engine_input.zip",
                    sizeBytes = inputZip.length()
                )
            )
            val snap = engine.snapshot.value
            assertTrue(snap.statusState is BuildStatusState.Blocked)
            val blocked = snap.statusState as BuildStatusState.Blocked
            assertEquals(BuildStage.TOOLCHAIN_PREPARATION, blocked.stage)
            assertFalse(blocked.toolchainAssessment.isReadyForNativeCompilation)
        } finally {
            inputZip.delete()
        }
    }

    @Test
    fun `build engine compiles sample kotlin android project end to end into signed apks offline`() = runBlocking {
        val jniCandidates = listOf(
            File("src/main/jniLibs/x86_64"),
            File("app/src/main/jniLibs/x86_64")
        )
        val x86JniDir = jniCandidates.firstOrNull { File(it, "libaapt2.so").isFile }
            ?: error("Test precondition missing: x86_64/libaapt2.so not found")

        val signingMgr = LocalSigningKeyManager()
        val toolchainMgr = LocalToolchainManager(
            context = context,
            signingKeyManager = signingMgr,
            nativeLibDirOverride = x86JniDir
        )
        toolchainMgr.toolchainRootDir.deleteRecursively()

        val projectZipBytes = createZipBytes(
            "settings.gradle.kts" to """
                pluginManagement { repositories { google(); mavenCentral() } }
                dependencyResolutionManagement { repositories { google(); mavenCentral() } }
                rootProject.name = "OfflineSmoke"
                include(":app")
            """.trimIndent().toByteArray(),
            "build.gradle.kts" to """
                plugins {
                    id("com.android.application") version "8.8.0" apply false
                    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
                }
            """.trimIndent().toByteArray(),
            "app/build.gradle.kts" to """
                plugins {
                    id("com.android.application")
                    id("org.jetbrains.kotlin.android")
                }
                android {
                    namespace = "com.demo.offlinesmoke"
                    compileSdk = 35
                    defaultConfig {
                        applicationId = "com.demo.offlinesmoke"
                        minSdk = 24
                        targetSdk = 35
                        versionCode = 1
                        versionName = "1.0"
                    }
                }
                dependencies {
                    implementation("androidx.core:core-ktx:1.18.0")
                    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to """
                <resources>
                    <string name="app_name">OfflineSmoke</string>
                    <string name="greeting">Compiled completely offline!</string>
                </resources>
            """.trimIndent().toByteArray(),
            "app/src/main/res/layout/activity_main.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                    android:layout_width="match_parent"
                    android:layout_height="match_parent"
                    android:orientation="vertical">
                    <TextView
                        android:id="@+id/titleView"
                        android:layout_width="wrap_content"
                        android:layout_height="wrap_content"
                        android:text="@string/greeting" />
                </LinearLayout>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/offlinesmoke/MainActivity.kt" to """
                package com.demo.offlinesmoke

                import android.app.Activity
                import android.os.Bundle
                import android.widget.TextView

                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        setContentView(R.layout.activity_main)
                        val label = findViewById<TextView>(R.id.titleView)
                        label.text = getString(R.string.greeting) + " (" + BuildConfig.APPLICATION_ID + ")"
                    }
                }
            """.trimIndent().toByteArray()
        )

        val inputZip = File(context.cacheDir, "offline_smoke_proj.zip").apply {
            writeBytes(projectZipBytes)
        }
        val outZip = File(context.cacheDir, "offline_smoke_outputs.zip")

        val previousAbis = android.os.Build.SUPPORTED_ABIS
        org.robolectric.util.ReflectionHelpers.setStaticField(
            android.os.Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("x86_64", "arm64-v8a")
        )
        try {
            val engine = LocalBuildEngine(
                context = context,
                signingKeyManager = signingMgr,
                toolchainManager = toolchainMgr
            )
            engine.runBuild(
                SelectedZipInfo(
                    uriString = Uri.fromFile(inputZip).toString(),
                    displayName = "offline_smoke_proj.zip",
                    sizeBytes = inputZip.length()
                )
            )
            val snap = engine.snapshot.value
            val logs = snap.logs.joinToString("\n")
            assertTrue("Expected Succeeded but got ${snap.statusState}\nLogs:\n$logs", snap.statusState is BuildStatusState.Succeeded)

            val succeeded = snap.statusState as BuildStatusState.Succeeded
            val result = succeeded.result
            assertNotNull("Expected Debug APK", result.debugApk)
            assertNotNull("Expected Release APK", result.releaseApk)

            assertEquals(11, snap.stages.size)
            snap.stages.forEach { stage ->
                assertEquals("Stage ${stage.stage} should be DONE", StageStatus.DONE, stage.status)
            }

            val verifier = ArtifactVerifier()
            val signer = LocalApkSigner()

            val debugFile = File(result.debugApk!!.filePath)
            assertTrue(debugFile.isFile && debugFile.length() > 10_000L)
            assertTrue(verifier.verifyApk(debugFile).isValid)
            assertTrue(signer.verifySignedApk(debugFile).verified)

            val releaseFile = File(result.releaseApk!!.filePath)
            assertTrue(releaseFile.isFile && releaseFile.length() > 10_000L)
            assertTrue(verifier.verifyApk(releaseFile).isValid)
            assertTrue(signer.verifySignedApk(releaseFile).verified)

            assertNotNull("Expected Release AAB", result.releaseAab)
            val aabFile = File(result.releaseAab!!.filePath)
            assertTrue(aabFile.isFile && aabFile.length() > 10_000L)
            assertTrue(verifier.verifyAab(aabFile).isValid)

            val outDir = File(result.outputFolderPath!!)
            assertTrue(outDir.listFiles()?.any { it.name.endsWith("-release-signed.aab") } == true)

            ResultBundlePackager().createOutputsFolderZip(result, outZip)
            assertTrue(outZip.isFile && outZip.length() > 20_000L)
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build::class.java,
                "SUPPORTED_ABIS",
                previousAbis
            )
            inputZip.delete()
            outZip.delete()
            toolchainMgr.toolchainRootDir.deleteRecursively()
        }
    }

    @Test
    fun `build engine compiles compose bom sample kotlin app zip end to end offline`() = runBlocking {
        val sampleZipFile = listOf(
            File("../sample-kotlin-app.zip"),
            File("sample-kotlin-app.zip")
        ).firstOrNull { it.isFile } ?: error("sample-kotlin-app.zip not found")

        val jniCandidates = listOf(
            File("src/main/jniLibs/x86_64"),
            File("app/src/main/jniLibs/x86_64")
        )
        val x86JniDir = jniCandidates.firstOrNull { File(it, "libaapt2.so").isFile }
            ?: error("Test precondition missing: x86_64/libaapt2.so not found")

        val signingMgr = LocalSigningKeyManager()
        val toolchainMgr = LocalToolchainManager(
            context = context,
            signingKeyManager = signingMgr,
            nativeLibDirOverride = x86JniDir
        )
        toolchainMgr.toolchainRootDir.deleteRecursively()

        val previousAbis = android.os.Build.SUPPORTED_ABIS
        org.robolectric.util.ReflectionHelpers.setStaticField(
            android.os.Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("x86_64", "arm64-v8a")
        )
        try {
            val engine = LocalBuildEngine(
                context = context,
                signingKeyManager = signingMgr,
                toolchainManager = toolchainMgr
            )
            engine.runBuild(
                SelectedZipInfo(
                    uriString = Uri.fromFile(sampleZipFile).toString(),
                    displayName = sampleZipFile.name,
                    sizeBytes = sampleZipFile.length()
                )
            )
            val snap = engine.snapshot.value
            val logs = snap.logs.joinToString("\n")
            assertTrue("Expected Succeeded for sample-kotlin-app.zip but got ${snap.statusState}\nLogs:\n$logs", snap.statusState is BuildStatusState.Succeeded)

            val succeeded = snap.statusState as BuildStatusState.Succeeded
            val result = succeeded.result
            assertNotNull(result.debugApk)
            assertNotNull(result.releaseApk)

            val verifier = ArtifactVerifier()
            val signer = LocalApkSigner()
            val debugFile = File(result.debugApk!!.filePath)
            val relFile = File(result.releaseApk!!.filePath)
            assertTrue(verifier.verifyApk(debugFile).isValid)
            assertTrue(signer.verifySignedApk(debugFile).verified)
            assertTrue(verifier.verifyApk(relFile).isValid)
            assertTrue(signer.verifySignedApk(relFile).verified)
            assertNotNull("Expected Release AAB", result.releaseAab)
            val aabFile = File(result.releaseAab!!.filePath)
            assertTrue(aabFile.isFile && aabFile.length() > 10_000L)
            val aabCheck = verifier.verifyAab(aabFile)
            assertTrue("Expected valid AAB: ${aabCheck.reason}", aabCheck.isValid)
            assertTrue("Expected signed Debug APK log", logs.contains("Signed & verified Debug APK:"))
            assertTrue("Expected signed Release APK log", logs.contains("Signed & verified Release APK:"))
            assertTrue("Expected signed Release AAB log", logs.contains("Signed & verified AAB bundle:"))
            assertTrue("Expected output folder log", logs.contains("Saved signed APKs inside folder:"))

            val folderFiles = File(result.outputFolderPath!!).listFiles().orEmpty()
            assertTrue("Expected signed .aab in output folder", folderFiles.any { it.name.endsWith("-release-signed.aab") })

            if (System.getProperty("zip2apk.exportSample") == "true") {
                val outDir = listOf(
                    File("../sample_build_verification"),
                    File("sample_build_verification")
                ).firstOrNull { it.parentFile?.isDirectory == true } ?: File("sample_build_verification")
                outDir.mkdirs()
                debugFile.copyTo(File(outDir, "SampleKotlinApp-debug-signed.apk"), overwrite = true)
                relFile.copyTo(File(outDir, "SampleKotlinApp-release-signed.apk"), overwrite = true)
                aabFile.copyTo(File(outDir, "SampleKotlinApp-release-signed.aab"), overwrite = true)
                File(outDir, "gradle_sample_build.log").writeText(logs)
            }
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build::class.java,
                "SUPPORTED_ABIS",
                previousAbis
            )
            toolchainMgr.toolchainRootDir.deleteRecursively()
        }
    }

    @Test
    fun `build engine compiles real jetpack compose app with version catalog into output folder`() = runBlocking {
        val jniCandidates = listOf(
            File("src/main/jniLibs/x86_64"),
            File("app/src/main/jniLibs/x86_64")
        )
        val x86JniDir = jniCandidates.firstOrNull { File(it, "libaapt2.so").isFile }
            ?: error("Test precondition missing: x86_64/libaapt2.so not found")

        val signingMgr = LocalSigningKeyManager()
        val toolchainMgr = LocalToolchainManager(
            context = context,
            signingKeyManager = signingMgr,
            nativeLibDirOverride = x86JniDir
        )
        toolchainMgr.toolchainRootDir.deleteRecursively()

        val composeZipBytes = createZipBytes(
            "settings.gradle.kts" to """
                rootProject.name = "ComposeHello"
                include(":app")
            """.trimIndent().toByteArray(),
            "gradle/libs.versions.toml" to """
                [versions]
                coreKtx = "1.18.0"
                activityCompose = "1.10.1"
                composeBom = "2024.09.00"
                junit = "4.13.2"

                [libraries]
                androidx-core-ktx = { group = "androidx.core", name = "core-ktx", version.ref = "coreKtx" }
                androidx-activity-compose = { group = "androidx.activity", name = "activity-compose", version.ref = "activityCompose" }
                androidx-compose-bom = { group = "androidx.compose", name = "compose-bom", version.ref = "composeBom" }
                androidx-compose-material3 = { group = "androidx.compose.material3", name = "material3" }
                junit = { group = "junit", name = "junit", version.ref = "junit" }
            """.trimIndent().toByteArray(),
            "app/build.gradle.kts" to """
                plugins {
                    id("com.android.application")
                    id("org.jetbrains.kotlin.plugin.compose")
                }
                android {
                    namespace = "com.demo.composehello"
                    compileSdk = 36
                    defaultConfig {
                        applicationId = "com.demo.composehello"
                        minSdk = 26
                        targetSdk = 36
                        versionCode = 1
                        versionName = "1.0"
                    }
                    buildFeatures { compose = true }
                }
                dependencies {
                    implementation(libs.androidx.core.ktx)
                    implementation(libs.androidx.activity.compose)
                    implementation(platform(libs.androidx.compose.bom))
                    implementation(libs.androidx.compose.material3)
                    testImplementation(libs.junit)
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="ComposeHello">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/composehello/MainActivity.kt" to """
                package com.demo.composehello

                import android.os.Bundle
                import androidx.activity.ComponentActivity
                import androidx.activity.compose.setContent
                import androidx.compose.material3.MaterialTheme
                import androidx.compose.material3.Surface
                import androidx.compose.material3.Text

                class MainActivity : ComponentActivity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        setContent {
                            MaterialTheme {
                                Surface {
                                    Text(text = "Hello Compose Offline")
                                }
                            }
                        }
                    }
                }
            """.trimIndent().toByteArray()
        )

        val inputZip = File(context.cacheDir, "compose_hello_proj.zip").apply { writeBytes(composeZipBytes) }
        val previousAbis = android.os.Build.SUPPORTED_ABIS
        org.robolectric.util.ReflectionHelpers.setStaticField(
            android.os.Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("x86_64", "arm64-v8a")
        )
        try {
            val engine = LocalBuildEngine(
                context = context,
                signingKeyManager = signingMgr,
                toolchainManager = toolchainMgr
            )
            engine.runBuild(
                SelectedZipInfo(
                    uriString = Uri.fromFile(inputZip).toString(),
                    displayName = "compose_hello_proj.zip",
                    sizeBytes = inputZip.length()
                )
            )
            val snap = engine.snapshot.value
            val logs = snap.logs.joinToString("\n")
            assertTrue("Expected Compose build to succeed but got ${snap.statusState}\nLogs:\n$logs", snap.statusState is BuildStatusState.Succeeded)
            assertTrue("Expected Compose signed APK log", logs.contains("Signed & verified Release APK:"))
            val result = (snap.statusState as BuildStatusState.Succeeded).result
            assertNotNull(result.outputFolderPath)
            val folder = File(result.outputFolderPath!!)
            assertTrue("Expected output folder to exist", folder.isDirectory)
            assertTrue(
                "Expected signed APK inside output folder",
                folder.listFiles()?.any { it.name.endsWith("-signed.apk") && it.length() > 10_000L } == true
            )
            if (System.getProperty("zip2apk.exportSample") == "true") {
                val outDir = listOf(
                    File("../sample_build_verification"),
                    File("sample_build_verification")
                ).firstOrNull { it.parentFile?.isDirectory == true } ?: File("sample_build_verification")
                outDir.mkdirs()
                result.releaseApk?.let {
                    File(it.filePath).copyTo(File(outDir, "ComposeHello-release-signed.apk"), overwrite = true)
                }
                File(outDir, "compose_sample_build.log").writeText(logs)
                File(toolchainMgr.toolchainRootDir, "manifest.json")
                    .takeIf { it.isFile }
                    ?.copyTo(File(outDir, "toolchain_manifest.json"), overwrite = true)
            }
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build::class.java,
                "SUPPORTED_ABIS",
                previousAbis
            )
            inputZip.delete()
            toolchainMgr.toolchainRootDir.deleteRecursively()
        }
    }

    @Test
    fun `split bundled assets unpack compose plugin tooling and extended icons offline`() {
        val jniCandidates = listOf(
            File("src/main/jniLibs/x86_64"),
            File("app/src/main/jniLibs/x86_64")
        )
        val x86JniDir = jniCandidates.firstOrNull { File(it, "libaapt2.so").isFile }
            ?: error("Test precondition missing: x86_64/libaapt2.so not found")

        val toolchainMgr = LocalToolchainManager(
            context = context,
            nativeLibDirOverride = x86JniDir
        )
        toolchainMgr.toolchainRootDir.deleteRecursively()
        try {
            val previousAbis = android.os.Build.SUPPORTED_ABIS
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build::class.java,
                "SUPPORTED_ABIS",
                arrayOf("x86_64", "arm64-v8a")
            )
            try {
                val assessment = toolchainMgr.inspectEnvironment(initializeKeystore = true)
                assertTrue(assessment.isReadyForNativeCompilation)
                assertEquals("2026.12.5-embedded", assessment.packManifest?.packVersion)
                assertTrue("RAM probe should not be 0 MB when /proc/meminfo is present", assessment.device.totalRamMb > 0L)

                val assetFiles = listOf(File("src/main/assets"), File("app/src/main/assets"))
                    .firstOrNull { it.isDirectory }
                    ?.listFiles()
                    .orEmpty()
                    .filter { it.name.startsWith("toolchain_pack_") && it.name.endsWith(".zip") }
                assertTrue("Expected numbered _01.._NN toolchain packs", assetFiles.size >= 10)
                assetFiles.forEach { pack ->
                    assertTrue("${pack.name} exceeded 12 MB export-safe cap (${pack.length()} bytes)", pack.length() <= 12L * 1024L * 1024L)
                }

                val reassembledJar = File(toolchainMgr.toolchainRootDir, "platforms/android-36/android.jar")
                assertTrue("android.jar should be reassembled from .partNN files", reassembledJar.isFile && reassembledJar.length() > 25_000_000L)
                assertTrue(
                    "Split .partNN files must be cleaned up after reassembly",
                    toolchainMgr.toolchainRootDir.walkTopDown().none { it.name.contains(".part") }
                )

                val m2Dir = File(toolchainMgr.toolchainRootDir, "m2repository")
                val composeProject = sampleProjectInfo(
                    agpVersion = null,
                    declaredDependencies = listOf(
                        "androidx.compose:compose-bom:2024.09.00",
                        "androidx.compose.material3:material3",
                        "androidx.compose.material:material-icons-extended",
                        "androidx.compose.ui:ui-tooling"
                    )
                )
                val resolved = OfflineDependencyResolver().verifyOfflineDependencies(composeProject, m2Dir)
                assertTrue("Expected full Compose offline resolution: ${resolved.summary}", resolved.isResolved)
                assertTrue(resolved.resolvedDependencies.any { it.startsWith("androidx.compose.runtime:runtime:") })
                assertTrue(resolved.resolvedDependencies.any { it.startsWith("androidx.compose.material3:material3:") })
                assertTrue(resolved.resolvedDependencies.any { it.startsWith("androidx.compose.material:material-icons-extended") })
                assertTrue(
                    File(
                        m2Dir,
                        "org/jetbrains/kotlin/kotlin-compose-compiler-plugin-embeddable/2.4.21/kotlin-compose-compiler-plugin-embeddable-2.4.21.jar"
                    ).isFile
                )
            } finally {
                org.robolectric.util.ReflectionHelpers.setStaticField(
                    android.os.Build::class.java,
                    "SUPPORTED_ABIS",
                    previousAbis
                )
            }
        } finally {
            toolchainMgr.toolchainRootDir.deleteRecursively()
        }
    }

    @Test
    fun `artcompat stubs satisfy remapped compiler references cleanly`() {
        val memBean = com.example.artcompat.management.ManagementFactory.getMemoryMXBean()
        assertNotNull(memBean.getHeapMemoryUsage())
        assertNotNull(com.example.artcompat.management.ManagementFactory.getThreadMXBean().getAllThreadIds())
        assertNotNull(com.example.artcompat.management.ManagementFactory.getRuntimeMXBean())
        assertEquals("myProp", com.example.artcompat.beans.Introspector.decapitalize("MyProp"))
        assertEquals("URL", com.example.artcompat.beans.Introspector.decapitalize("URL"))

        val sw = java.io.StringWriter()
        val xmlOut = com.example.artcompat.xml.stream.XMLOutputFactory.newInstance()
            .createXMLStreamWriter(sw)
        xmlOut.writeStartDocument()
        xmlOut.writeStartElement("root")
        xmlOut.writeAttribute("k", "v")
        xmlOut.writeEndElement()
        xmlOut.writeEndDocument()
        xmlOut.close()
        assertTrue(sw.toString().contains("<root k=\"v\"/>") || sw.toString().contains("<root k=\"v\">"))

        val seen = mutableListOf<String>()
        com.example.artcompat.swing.text.html.parser.ParserDelegator().parse(
            java.io.StringReader("<p>Hello</p>"),
            object : com.example.artcompat.swing.text.html.HTMLEditorKit.ParserCallback() {
                override fun handleText(data: CharArray?, pos: Int) {
                    if (data != null) seen.add(String(data))
                }
            },
            true
        )
        assertEquals(listOf("Hello"), seen)
    }

    @Test
    fun `patched kotlin compiler art jar has zero unpatched desktop class references`() {
        val jarFile = listOf(
            File("build/art_compat/kotlin-compiler-embeddable-art-2.4.21.jar"),
            File("app/build/art_compat/kotlin-compiler-embeddable-art-2.4.21.jar")
        ).firstOrNull { it.isFile } ?: error("Patched ART compiler jar not found")

        val forbiddenPrefixes = listOf(
            "java/lang/management/",
            "javax/management/",
            "javax/swing/",
            "java/awt/",
            "javax/xml/stream/"
        )
        val hits = mutableListOf<String>()
        java.util.zip.ZipFile(jarFile).use { zf ->
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                if (!e.name.endsWith(".class") || e.name == "module-info.class") continue
                val bytes = zf.getInputStream(e).use { it.readBytes() }
                for (clsName in extractConstantPoolClassNames(bytes)) {
                    if (forbiddenPrefixes.any { clsName.contains(it) } || clsName == "java/beans/Introspector") {
                        hits.add("${e.name}:$clsName")
                    }
                }
            }
        }
        assertTrue("Unpatched CONSTANT_Class desktop references found: ${hits.take(10)}", hits.isEmpty())
    }

    private fun extractConstantPoolClassNames(bytes: ByteArray): List<String> {
        if (bytes.size < 12) return emptyList()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val cpCount = buf.getShort(8).toInt() and 0xFFFF
        var pos = 10
        val utf8s = HashMap<Int, String>()
        val classIdxs = mutableListOf<Int>()
        var i = 1
        while (i < cpCount && pos < bytes.size) {
            val tag = bytes[pos++].toInt() and 0xFF
            when (tag) {
                1 -> {
                    val len = buf.getShort(pos).toInt() and 0xFFFF
                    pos += 2
                    utf8s[i] = String(bytes, pos, len, Charsets.UTF_8)
                    pos += len
                }
                3, 4 -> pos += 4
                5, 6 -> {
                    pos += 8
                    i++
                }
                7 -> {
                    classIdxs.add(buf.getShort(pos).toInt() and 0xFFFF)
                    pos += 2
                }
                8, 16, 19, 20 -> pos += 2
                9, 10, 11, 12, 17, 18 -> pos += 4
                15 -> pos += 3
                else -> break
            }
            i++
        }
        return classIdxs.mapNotNull { utf8s[it] }
    }

    @Test
    fun `analyzer ignores build dirs and parses multiline deps and alias plugins`() {
        val processor = SecureZipProcessor()
        val analyzer = AndroidProjectAnalyzer()
        val zipBytes = createZipBytes(
            "settings.gradle.kts" to """include(":app")""".toByteArray(),
            "gradle/libs.versions.toml" to """
                [versions]
                agp = "8.8.0"
                kotlin = "2.1.0"
                composeBom = "2024.09.00"
                [libraries]
                androidx-compose-bom = "androidx.compose:compose-bom:2024.09.00"
                androidx-core-ktx = "androidx.core:core-ktx:1.18.0"
                [plugins]
                android-application = { id = "com.android.application", version.ref = "agp" }
                kotlin-compose = { id = "org.jetbrains.kotlin.plugin.compose", version.ref = "kotlin" }
            """.trimIndent().toByteArray(),
            "app/build/generated/FakeR.kt" to "package fake\nobject R".toByteArray(),
            ".gradle/cache.jar" to byteArrayOf(1, 2, 3),
            "app/build.gradle.kts" to """
                plugins {
                    alias(libs.plugins.android.application)
                    alias(libs.plugins.kotlin.compose)
                }
                android {
                    namespace = "com.demo.multidep"
                    compileSdk = 35
                    defaultConfig {
                        applicationId = "com.demo.multidep"
                        minSdk = 26
                        targetSdk = 35
                    }
                }
                dependencies {
                    implementation(
                        platform(libs.androidx.compose.bom)
                    )
                    implementation(libs.androidx.core.ktx)
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """<manifest><application /></manifest>""".toByteArray(),
            "app/src/main/java/com/demo/multidep/MainActivity.kt" to "package com.demo.multidep\nclass MainActivity".toByteArray()
        )
        val tmpZip = File(context.cacheDir, "multidep_test.zip")
        val tmpOut = File(context.cacheDir, "multidep_out")
        try {
            processor.copyAndValidateStream(ByteArrayInputStream(zipBytes), tmpZip)
            val summary = processor.extractSafely(tmpZip, tmpOut)
            val info = analyzer.analyze(summary.extractedRoot)

            assertEquals(1, info.kotlinFileCount)
            assertEquals(0, info.localLibCount)
            assertTrue(info.usesCompose)
            assertTrue(info.appliedPlugins.containsAll(listOf("com.android.application", "org.jetbrains.kotlin.plugin.compose")))
            assertEquals("8.8.0", info.pluginVersions["com.android.application"])
            assertTrue(info.declaredDependencies.contains("androidx.compose:compose-bom:2024.09.00"))
            assertTrue(info.declaredDependencies.contains("androidx.core:core-ktx:1.18.0"))
        } finally {
            tmpZip.delete()
            tmpOut.deleteRecursively()
        }
    }

    @Test
    fun `home screen displays required controls and disabled start button initially`() {
        composeRule.setContent {
            Zip2ApkTheme {
                HomeScreen(
                    uiState = Zip2ApkUiState(),
                    onSelectZipClick = {},
                    onClearZipClick = {},
                    onStartApkClick = {},
                    onOpenResultClick = {},
                    onOpenDiagnosticsClick = {},
                    onSnackbarDismissed = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("ZIP2APK Builder").assertIsDisplayed()
        composeRule.onNodeWithTag("select_zip_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("start_apk_button").performScrollTo().assertIsDisplayed().assertIsNotEnabled()
        composeRule.onNodeWithTag("build_progress_section").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("build_status_section").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("result_section").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `result screen displays apk filename size install and export buttons`() {
        val sampleApk = BuildArtifact(
            fileName = "demo-release.apk",
            filePath = "/tmp/demo-release.apk",
            sizeBytes = 2_450_000L,
            sha256 = "abcdef0123456789",
            variant = ArtifactVariant.RELEASE_APK,
            isSigned = true,
            signatureVerified = true,
            signatureScheme = "Verified APK Signature Scheme (v1+v2+v3)",
            signerSha256 = "AA:BB:CC"
        )
        val debugApk = sampleApk.copy(
            fileName = "demo-debug.apk",
            variant = ArtifactVariant.DEBUG_APK
        )
        val result = BuildResult(
            jobId = "ab12cd34",
            sourceZipName = "demo-kotlin-app.zip",
            projectInfo = sampleProjectInfo(),
            debugApk = debugApk,
            releaseApk = sampleApk,
            buildDurationMs = 4200L,
            logLines = emptyList()
        )

        composeRule.setContent {
            Zip2ApkTheme {
                ResultScreen(
                    buildResult = result,
                    installStatus = InstallStatus.PermissionRequired("Allow install unknown apps."),
                    onBackClick = {},
                    onInstallApk = {},
                    onOpenInstallSettings = {},
                    onDownloadArtifact = {},
                    onDownloadOutputsZip = {},
                    onShareArtifact = {},
                    onShareOutputsZip = {},
                    onBuildAgainClick = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("result_apk_filename").assertIsDisplayed()
        composeRule.onNodeWithTag("result_apk_size").assertIsDisplayed()
        composeRule.onNodeWithTag("install_apk_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("install_status_card").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("open_install_settings_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("download_apk_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("download_debug_apk_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("download_release_apk_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("download_aab_button").assertDoesNotExist()
        composeRule.onNodeWithTag("download_bundle_zip_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("share_apk_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("share_outputs_zip_button").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("build_again_button").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `result screen shows launch installed app button when install succeeds`() {
        val sampleApk = BuildArtifact(
            fileName = "demo-release.apk",
            filePath = "/tmp/demo-release.apk",
            sizeBytes = 2_450_000L,
            sha256 = "abcdef0123456789",
            variant = ArtifactVariant.RELEASE_APK,
            isSigned = true,
            signatureVerified = true,
            signatureScheme = "Verified APK Signature Scheme (v1+v2+v3)"
        )
        val result = BuildResult(
            jobId = "ab12cd34",
            sourceZipName = "demo-kotlin-app.zip",
            projectInfo = sampleProjectInfo(),
            debugApk = sampleApk,
            releaseApk = null,
            buildDurationMs = 2100L,
            logLines = emptyList()
        )
        var launchedPkg: String? = null

        composeRule.setContent {
            Zip2ApkTheme {
                ResultScreen(
                    buildResult = result,
                    installStatus = InstallStatus.Succeeded("demo-release.apk"),
                    onBackClick = {},
                    onLaunchInstalledApp = { pkg -> launchedPkg = pkg },
                    onDownloadArtifact = {},
                    onDownloadOutputsZip = {},
                    onShareArtifact = {},
                    onShareOutputsZip = {},
                    onBuildAgainClick = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("launch_installed_app_button")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        assertEquals("com.demo.myapp", launchedPkg)
    }

    private fun sampleProjectInfo(
        agpVersion: String? = "8.8.0",
        appliedPlugins: List<String> = emptyList(),
        declaredDependencies: List<String> = emptyList()
    ) = DetectedProjectInfo(
        projectType = ProjectType.KOTLIN_ANDROID_GRADLE,
        projectRootPath = "/tmp/src",
        appModuleName = "app",
        applicationId = "com.demo.myapp",
        namespace = "com.demo.myapp",
        minSdk = 24,
        targetSdk = 35,
        compileSdk = 35,
        versionName = "1.0",
        versionCode = 1,
        kotlinFileCount = 4,
        javaFileCount = 0,
        xmlResourceCount = 3,
        localLibCount = 0,
        gradleWrapperVersion = "8.11.1",
        agpVersion = agpVersion,
        kotlinPluginVersion = "2.1.0",
        usesCompose = true,
        modules = listOf(":app"),
        appliedPlugins = appliedPlugins,
        declaredDependencies = declaredDependencies,
        manifestPermissions = emptyList(),
        warnings = emptyList()
    )

    private fun createZipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    private fun createMinimalValidApkBytes(): ByteArray {
        val axml = buildMinimalBinaryManifestXml(minSdkVersion = 24)
        val arsc = ByteArray(64) { 0x02 }
        val dex = "dex\n035\u0000".toByteArray(Charsets.US_ASCII) + ByteArray(64)
        return createZipBytes(
            "AndroidManifest.xml" to axml,
            "resources.arsc" to arsc,
            "classes.dex" to dex
        )
    }

    private fun buildMinimalBinaryManifestXml(minSdkVersion: Int): ByteArray {
        val strings = listOf(
            "android",
            "http://schemas.android.com/apk/res/android",
            "minSdkVersion",
            "manifest",
            "uses-sdk"
        )
        val stringDataOut = ByteArrayOutputStream()
        val offsets = IntArray(strings.size)
        for (i in strings.indices) {
            offsets[i] = stringDataOut.size()
            val utf8 = strings[i].toByteArray(Charsets.UTF_8)
            stringDataOut.write(strings[i].length)
            stringDataOut.write(utf8.size)
            stringDataOut.write(utf8)
            stringDataOut.write(0)
        }
        while (stringDataOut.size() % 4 != 0) {
            stringDataOut.write(0)
        }
        val stringData = stringDataOut.toByteArray()
        val spHeaderSize = 28
        val spOffsetsSize = strings.size * 4
        val spSize = spHeaderSize + spOffsetsSize + stringData.size

        val resMapSize = 8 + 3 * 4
        val manifestStartSize = 16 + 20
        val usesSdkStartSize = 16 + 20 + 20
        val endElementSize = 24
        val totalSize = 8 + spSize + resMapSize + manifestStartSize + usesSdkStartSize + endElementSize * 2

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)

        // RES_XML_TYPE header
        buf.putShort(0x0003)
        buf.putShort(8)
        buf.putInt(totalSize)

        // RES_STRING_POOL_TYPE
        buf.putShort(0x0001)
        buf.putShort(spHeaderSize.toShort())
        buf.putInt(spSize)
        buf.putInt(strings.size)
        buf.putInt(0) // styleCount
        buf.putInt(0x0100) // UTF8_FLAG
        buf.putInt(spHeaderSize + spOffsetsSize)
        buf.putInt(0) // stylesStart
        offsets.forEach { buf.putInt(it) }
        buf.put(stringData)

        // RES_XML_RESOURCE_MAP_TYPE (index 2 -> android:minSdkVersion 0x0101020c)
        buf.putShort(0x0180)
        buf.putShort(8)
        buf.putInt(resMapSize)
        buf.putInt(0)
        buf.putInt(0)
        buf.putInt(0x0101020c)

        // <manifest>
        buf.putShort(0x0102)
        buf.putShort(16)
        buf.putInt(manifestStartSize)
        buf.putInt(1)
        buf.putInt(-1)
        buf.putInt(-1)
        buf.putInt(3)
        buf.putShort(20)
        buf.putShort(20)
        buf.putShort(0)
        buf.putShort(0)
        buf.putShort(0)
        buf.putShort(0)

        // <uses-sdk android:minSdkVersion="24">
        buf.putShort(0x0102)
        buf.putShort(16)
        buf.putInt(usesSdkStartSize)
        buf.putInt(2)
        buf.putInt(-1)
        buf.putInt(-1)
        buf.putInt(4)
        buf.putShort(20)
        buf.putShort(20)
        buf.putShort(1)
        buf.putShort(0)
        buf.putShort(0)
        buf.putShort(0)
        // Attribute: minSdkVersion
        buf.putInt(1)
        buf.putInt(2)
        buf.putInt(-1)
        buf.putShort(8)
        buf.put(0.toByte())
        buf.put(0x10.toByte()) // TYPE_INT_DEC
        buf.putInt(minSdkVersion)

        // </uses-sdk>
        buf.putShort(0x0103)
        buf.putShort(16)
        buf.putInt(endElementSize)
        buf.putInt(2)
        buf.putInt(-1)
        buf.putInt(-1)
        buf.putInt(4)

        // </manifest>
        buf.putShort(0x0103)
        buf.putShort(16)
        buf.putInt(endElementSize)
        buf.putInt(3)
        buf.putInt(-1)
        buf.putInt(-1)
        buf.putInt(3)

        return buf.array()
    }

    private fun buildElfBinary(eMachine: Int, interp: String): ByteArray {
        val interpBytes = interp.toByteArray(Charsets.UTF_8) + byteArrayOf(0)
        val elfHeaderSize = 64
        val phEntrySize = 56
        val interpOffset = elfHeaderSize + phEntrySize
        val totalSize = interpOffset + interpBytes.size

        val buf = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
        // e_ident
        buf.put(0, 0x7F.toByte())
        buf.put(1, 'E'.code.toByte())
        buf.put(2, 'L'.code.toByte())
        buf.put(3, 'F'.code.toByte())
        buf.put(4, 2.toByte()) // ELFCLASS64
        buf.put(5, 1.toByte()) // ELFDATA2LSB
        buf.put(6, 1.toByte()) // EV_CURRENT
        // e_type, e_machine, e_version
        buf.putShort(16, 3.toShort()) // ET_DYN
        buf.putShort(18, eMachine.toShort())
        buf.putInt(20, 1)
        // e_phoff, e_ehsize, e_phentsize, e_phnum
        buf.putLong(32, elfHeaderSize.toLong())
        buf.putShort(52, elfHeaderSize.toShort())
        buf.putShort(54, phEntrySize.toShort())
        buf.putShort(56, 1.toShort())

        // Program header: PT_INTERP = 3
        val phBase = elfHeaderSize
        buf.putInt(phBase + 0, 3)
        buf.putInt(phBase + 4, 4) // PF_R
        buf.putLong(phBase + 8, interpOffset.toLong())
        buf.putLong(phBase + 32, interpBytes.size.toLong())
        buf.putLong(phBase + 40, interpBytes.size.toLong())

        for (i in interpBytes.indices) {
            buf.put(interpOffset + i, interpBytes[i])
        }
        return buf.array()
    }
}
