package com.example

import com.example.engine.compiler.InProcessAndroidCompiler
import com.example.engine.signing.LocalSigningKeyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CompilerFixesUnitTest {

    @Test
    fun `extractPrimaryError returns exception header and deepest cause instead of stack trace tail`() {
        val compiler = InProcessAndroidCompiler()
        val fakeStackTrace = """
            java.lang.IllegalStateException: Compiler frontend crashed
                at org.jetbrains.kotlin.cli.jvm.K2JVMCompiler.doExecute(K2JVMCompiler.kt:120)
                at java.base/java.lang.Thread.run(Thread.java:833)
            Caused by: java.lang.StackOverflowError: AST recursion depth exceeded
                at org.jetbrains.kotlin.resolve.Calls.resolve(Calls.kt:44)
                ... 12 more
        """.trimIndent()

        val result = compiler.extractPrimaryError(fakeStackTrace, "fallback")
        assertTrue("Expected outer exception in '$result'", result.contains("IllegalStateException"))
        assertTrue("Expected deepest root cause in '$result'", result.contains("StackOverflowError"))
        assertFalse("Must not return trailing '... 12 more' line", result.trim() == "... 12 more")
        assertFalse("Must not return trailing Thread.run line", result.contains("Thread.run"))
    }

    @Test
    fun `extractPrimaryError prefers kotlin and ecj error lines over stack frames`() {
        val compiler = InProcessAndroidCompiler()
        val kotlinDiag = """
            info: starting compilation
            src/Main.kt:12:5: error: unresolved reference: fooBar
            at java.base/java.lang.Thread.run(Thread.java:833)
        """.trimIndent()

        val result = compiler.extractPrimaryError(kotlinDiag, "fallback")
        assertEquals("src/Main.kt:12:5: error: unresolved reference: fooBar", result)
    }

    @Test
    fun `runOnLargeStackThread runs on dedicated compiler thread and propagates errors`() {
        val compiler = InProcessAndroidCompiler()
        val logs = mutableListOf<String>()
        val callerThread = Thread.currentThread()

        val workerThread = compiler.runOnLargeStackThread(
            threadName = "test-kotlinc-256m",
            onLogLine = { logs.add(it) }
        ) {
            Thread.currentThread()
        }

        assertTrue("Must run on a separate thread", workerThread !== callerThread)
        assertEquals("test-kotlinc-256m", workerThread.name)
        assertTrue(
            "Expected stack size log mentioning MB stack, got: $logs",
            logs.any { it.contains("MB stack") }
        )

        val root = IllegalArgumentException("real underlying failure")
        val wrapped = RuntimeException("wrapper failure", root)
        try {
            compiler.runOnLargeStackThread<Unit>("test-throw", onLogLine = {}) {
                throw wrapped
            }
            fail("Expected wrapped RuntimeException to be propagated")
        } catch (ex: RuntimeException) {
            val summary = compiler.extractRootCauseSummary(ex)
            assertTrue(summary.contains("wrapper failure"))
            assertTrue(summary.contains("real underlying failure"))
        }
    }

    @Test
    fun `compiler log preview limit is 120 lines`() {
        assertEquals(120, InProcessAndroidCompiler.COMPILER_LOG_PREVIEW_LINES)
    }

    @Test
    fun `signing key manager caches and reuses exact same upload keystore`() {
        val tempDir = Files.createTempDirectory("zip2apk_ks_test").toFile()
        try {
            val manager = LocalSigningKeyManager()
            val jksFile = File(tempDir, "zip2apk_upload.jks")

            val first = manager.ensureLocalUploadJks(jksFile)
            assertFalse("First call must generate a new keystore", first.reusedExisting)
            assertTrue(jksFile.isFile && jksFile.length() > 0L)

            val second = manager.ensureLocalUploadJks(jksFile)
            assertTrue("Second call must reuse cached keystore", second.reusedExisting)
            assertEquals(
                "Cached keystore SHA-256 fingerprint must stay identical for updates",
                first.sha256Fingerprint,
                second.sha256Fingerprint
            )
            assertEquals(first.alias, second.alias)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `github workflow omits setup-android, builds AAB, and caches upload keystore`() {
        val candidates = listOf(
            File("../.github/workflows/android-build.yml"),
            File(".github/workflows/android-build.yml")
        )
        val workflow = candidates.firstOrNull { it.isFile }
            ?: error("Missing .github/workflows/android-build.yml")
        val text = workflow.readText(Charsets.UTF_8)

        assertFalse(
            "Workflow must not use crashing android-actions/setup-android step",
            text.lines().any { !it.trimStart().startsWith("#") && it.contains("setup-android") }
        )
        assertTrue("Workflow must build Release AAB", text.contains(":app:bundleRelease"))
        assertTrue("Workflow must build Release APK", text.contains(":app:assembleRelease"))
        assertTrue("Workflow must cache upload keystore", text.contains("actions/cache/restore@v4") && text.contains("actions/cache/save@v4"))
        assertTrue("Workflow must persist my-upload-key.jks", text.contains("my-upload-key.jks"))
        assertFalse("Workflow must not contain hardcoded default password zip2apk-ci-pass", text.contains("zip2apk-ci-pass"))
        assertTrue("Workflow must check AAB 200 MB base module limit", text.contains("200") && text.contains("AAB_MB"))
    }

    @Test
    fun `analyzer detects jvmTarget from kotlinOptions, JvmTarget enum, and compileOptions`() {
        val analyzer = com.example.engine.analyzer.AndroidProjectAnalyzer()
        assertEquals(
            "17",
            analyzer.extractJvmTarget("""kotlinOptions { jvmTarget = "17" }""")
        )
        assertEquals(
            "21",
            analyzer.extractJvmTarget("""kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_21) } }""")
        )
        assertEquals(
            "1.8",
            analyzer.extractJvmTarget("""compileOptions { sourceCompatibility = JavaVersion.VERSION_1_8 }""")
        )
        assertEquals(
            "11",
            analyzer.extractJvmTarget("""compileOptions { targetCompatibility = JavaVersion.VERSION_11 }""")
        )
    }

    @Test
    fun `compiler normalizes jvmTarget and builds matching ECJ level flag`() {
        val compiler = InProcessAndroidCompiler()
        assertEquals("1.8", compiler.normalizeJvmTarget("8"))
        assertEquals("1.8", compiler.normalizeJvmTarget("JVM_1_8"))
        assertEquals("17", compiler.normalizeJvmTarget("17"))
        assertEquals("21", compiler.normalizeJvmTarget("JVM_21"))
        assertEquals("11", compiler.normalizeJvmTarget(null))
        assertEquals("-17", compiler.toEcjLevelFlag("17"))
        assertEquals("-1.8", compiler.toEcjLevelFlag("1.8"))
    }

    @Test
    fun `BuildConfig source disables constant inlining for distinct debug and release APKs`() {
        val compiler = InProcessAndroidCompiler()
        val debugSrc = compiler.buildBuildConfigSource("com.demo", "com.demo", isDebug = true, 1, "1.0")
        val releaseSrc = compiler.buildBuildConfigSource("com.demo", "com.demo", isDebug = false, 1, "1.0")

        assertTrue(debugSrc.contains("""Boolean.parseBoolean("true")"""))
        assertTrue(debugSrc.contains("""new String("debug")"""))
        assertTrue(releaseSrc.contains("""Boolean.parseBoolean("false")"""))
        assertTrue(releaseSrc.contains("""new String("release")"""))
    }

    @Test
    fun `compose compiler plugin prefers exact project kotlin version and flags fallback mismatch`() {
        val tempDir = Files.createTempDirectory("zip2apk_compose_test").toFile()
        try {
            val base = File(tempDir, "org/jetbrains/kotlin/kotlin-compose-compiler-plugin-embeddable")
            File(base, "2.4.21").apply { mkdirs(); File(this, "plugin-2.4.21.jar").writeText("jar") }
            File(base, "2.0.21").apply { mkdirs(); File(this, "plugin-2.0.21.jar").writeText("jar") }

            val compiler = InProcessAndroidCompiler()
            val exact = compiler.findComposeCompilerPlugin(tempDir, "2.0.21")!!
            assertEquals("2.0.21", exact.version)
            assertFalse(exact.isFallbackMismatch)

            val fallback = compiler.findComposeCompilerPlugin(tempDir, "1.9.24")!!
            assertEquals("2.4.21", fallback.version)
            assertTrue(fallback.isFallbackMismatch)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `extractRootCauseSummary includes heap usage details for OutOfMemoryError`() {
        val compiler = InProcessAndroidCompiler()
        val wrapped = RuntimeException("DEX step aborted", OutOfMemoryError("Java heap space"))
        val summary = compiler.extractRootCauseSummary(wrapped)
        assertTrue("Expected OutOfMemoryError in '$summary'", summary.contains("OutOfMemoryError"))
        assertTrue("Expected heap MB hint in '$summary'", summary.contains("heap ") && summary.contains("MB"))
    }

    @Test
    fun `repo removes legacy output folders while preserving sample-kotlin-app zip`() {
        val rootDir = File("..").takeIf { File(it, "settings.gradle.kts").isFile } ?: File(".")
        assertFalse("APK_Outputs should be removed", File(rootDir, "APK_Outputs").exists())
        assertFalse("ZIP2APK_Builder_Final_Outputs should be removed", File(rootDir, "ZIP2APK_Builder_Final_Outputs").exists())
        assertFalse("sample_build_verification should be removed", File(rootDir, "sample_build_verification").exists())
        assertTrue("sample-kotlin-app.zip must be preserved", File(rootDir, "sample-kotlin-app.zip").isFile)
    }

    @Test
    fun `local AAB builder generates valid structure and PKCS7 signature verified by jarsigner`() {
        val tempDir = Files.createTempDirectory("zip2apk_aab_test").toFile()
        try {
            val protoZip = File(tempDir, "resources_proto.apk")
            java.util.zip.ZipOutputStream(protoZip.outputStream()).use { zos ->
                mapOf(
                    "AndroidManifest.xml" to "proto-manifest-bytes".toByteArray(),
                    "resources.pb" to "proto-resources-bytes".toByteArray(),
                    "res/values/strings_very_long_entry_name_to_verify_rfc_72_byte_line_wrapping_in_manifest.xml" to "xml".toByteArray()
                ).forEach { (name, bytes) ->
                    zos.putNextEntry(java.util.zip.ZipEntry(name))
                    zos.write(bytes)
                    zos.closeEntry()
                }
            }
            val fakeDex = File(tempDir, "classes.dex").apply { writeBytes(ByteArray(512) { 0x64 }) }
            val signingMgr = LocalSigningKeyManager()
            val identity = signingMgr.ensureLocalUploadJks(File(tempDir, "upload.jks"))
            val signedAab = File(tempDir, "app-release-signed.aab")

            val builder = com.example.engine.aab.LocalAabBuilder()
            val sigResult = builder.buildAndSignAab(
                protoResourcesZip = protoZip,
                dexFiles = listOf(fakeDex),
                assetsDirs = emptyList(),
                jniLibDirs = emptyList(),
                outputSignedAab = signedAab,
                identity = identity,
                tempDir = File(tempDir, "tmp")
            )
            assertTrue(sigResult.signed)

            val verify = com.example.engine.gradle.ArtifactVerifier().verifyAab(signedAab)
            assertTrue("Expected valid AAB: ${verify.reason}", verify.isValid)

            // Verify with real OpenJDK jarsigner when available in the build environment
            val jarsignerBin = listOf(
                File(System.getProperty("java.home") ?: "", "bin/jarsigner"),
                File("/usr/bin/jarsigner")
            ).firstOrNull { it.canExecute() }
            if (jarsignerBin != null) {
                val proc = ProcessBuilder(jarsignerBin.absolutePath, "-verify", "-strict", signedAab.absolutePath)
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().readText()
                val code = proc.waitFor()
                assertTrue("jarsigner -verify failed (code=$code): $out", out.contains("jar verified", ignoreCase = true))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `buildOutputsFolderName uses applicationId last segment and falls back to source zip name`() {
        val baseInfo = com.example.model.DetectedProjectInfo(
            projectType = com.example.model.ProjectType.KOTLIN_ANDROID_GRADLE,
            projectRootPath = "/tmp/app",
            appModuleName = "app",
            applicationId = "com.demo.myapp",
            namespace = "com.demo.ns",
            minSdk = 24,
            targetSdk = 34,
            compileSdk = 34,
            versionName = "1.0",
            versionCode = 1,
            kotlinFileCount = 1,
            javaFileCount = 0,
            xmlResourceCount = 1,
            localLibCount = 0,
            gradleWrapperVersion = "8.9",
            agpVersion = "8.6.0",
            kotlinPluginVersion = "2.0.21",
            usesCompose = false,
            modules = listOf("app"),
            declaredDependencies = emptyList(),
            manifestPermissions = emptyList(),
            warnings = emptyList()
        )
        val aabOnly = com.example.model.BuildArtifact(
            fileName = "app-release-signed.aab",
            filePath = "/tmp/app-release-signed.aab",
            sizeBytes = 1024L,
            sha256 = "abc",
            variant = com.example.model.ArtifactVariant.RELEASE_AAB,
            isSigned = true,
            signatureVerified = true,
            signatureScheme = "JAR PKCS#7 (SHA256withRSA)"
        )
        val withAppId = com.example.model.BuildResult(
            jobId = "j1",
            sourceZipName = "MyKotlinApp.zip",
            projectInfo = baseInfo,
            debugApk = null,
            releaseApk = null,
            releaseAab = aabOnly,
            buildDurationMs = 100L,
            logLines = emptyList()
        )
        assertEquals(
            "myapp_APK_Outputs",
            com.example.engine.build.ResultBundlePackager.buildOutputsFolderName(withAppId)
        )
        assertTrue(withAppId.hasAnyOutput)
        assertEquals(null, withAppId.primaryApk)
        assertEquals(aabOnly, withAppId.primaryArtifact)

        val fallback = withAppId.copy(projectInfo = baseInfo.copy(applicationId = null, namespace = null))
        assertEquals(
            "MyKotlinApp_APK_Outputs",
            com.example.engine.build.ResultBundlePackager.buildOutputsFolderName(fallback)
        )
    }
}
