# legacy_v1 — code carried over from the OLD zip2apk-builder.zip

This folder is NOT compiled (Gradle does not register `legacy_v1` as a source set).
It keeps the old version's unique files so nothing is lost, without breaking the new engine.

Why not compiled directly: the old code lives in package `com.example.engine.build` and defines
`BuildStage`, `BuildResult`, etc., which clash by name with the new `com.example.model.*` classes.
To use a file, move it out, change its package/imports to the new model, then build.

Contents
- data/history/*        Room build-history DAO/entity/database (needs room-runtime/ktx + ksp room-compiler enabled in app/build.gradle.kts)
- service/BuildForegroundService.kt   foreground service (needs FOREGROUND_SERVICE* + POST_NOTIFICATIONS permissions and <service> in the manifest)
- engine/build/AnnotationProcessorEngine.kt   heuristic (regex) Room/Hilt/Moshi stub generator, NOT real KSP/kapt
- engine/build/{GradleProjectParser,SampleProjectGenerator,BinaryResourceCompiler,BytecodeAndDexEngine,ApkSignerAndZipalign,ToolchainAssetManager}.kt
- engine/build/LocalBuildEngine.old.kt, ui/MainViewModel.kt, ui/screens/{BuildStudio,Configure,History}Screen.kt   old UI/engine for reference
- assets/PACK_MANIFEST.json, SHA256SUMS.txt   old pack manifest (many listed chunks were 0-byte in the old zip)
- libs.versions.old.toml   old version catalog (newer composeBom 2026.06.01, bouncycastle 1.79)
