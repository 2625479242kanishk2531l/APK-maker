package com.example.engine.build

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object SampleProjectGenerator {

  fun createSampleZip(kind: SampleProjectKind, destZip: File): File {
    destZip.parentFile?.mkdirs()
    val files =
      when (kind) {
        SampleProjectKind.KOTLIN_BASIC -> buildBasicKotlinProject()
        SampleProjectKind.COMPOSE_MATERIAL3 -> buildComposeProject()
        SampleProjectKind.MULTI_MODULE_ROOM_HILT -> buildMultiModuleRoomHiltProject()
      }
    ZipOutputStream(FileOutputStream(destZip)).use { zos ->
      files.forEach { (path, content) ->
        zos.putNextEntry(ZipEntry(path))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
      }
    }
    return destZip
  }

  private fun buildBasicKotlinProject(): Map<String, String> =
    linkedMapOf(
      "settings.gradle.kts" to
        """
        rootProject.name = "SampleKotlin"
        include(":app")
        """.trimIndent(),
      "app/build.gradle.kts" to
        """
        plugins {
            id("com.android.application")
        }
        android {
            namespace = "com.sample.kotlinapp"
            compileSdk = 36
            defaultConfig {
                applicationId = "com.sample.kotlinapp"
                minSdk = 24
                targetSdk = 36
                versionCode = 1
                versionName = "1.0"
            }
            flavorDimensions += "tier"
            productFlavors {
                create("free") {
                    dimension = "tier"
                    applicationIdSuffix = ".free"
                    versionNameSuffix = "-free"
                    buildConfigField("boolean", "IS_PRO", "false")
                }
                create("pro") {
                    dimension = "tier"
                    applicationIdSuffix = ".pro"
                    versionNameSuffix = "-pro"
                    buildConfigField("boolean", "IS_PRO", "true")
                }
            }
        }
        """.trimIndent(),
      "app/proguard-rules.pro" to
        """
        -keep class com.sample.kotlinapp.MainActivity { *; }
        """.trimIndent(),
      "app/src/main/AndroidManifest.xml" to
        """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="com.sample.kotlinapp">
            <application android:label="@string/app_name">
                <activity android:name=".MainActivity" android:exported="true">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                    </intent-filter>
                </activity>
            </application>
        </manifest>
        """.trimIndent(),
      "app/src/main/res/values/strings.xml" to
        """
        <resources>
            <string name="app_name">Sample Kotlin</string>
        </resources>
        """.trimIndent(),
      "app/src/main/java/com/sample/kotlinapp/MainActivity.kt" to
        """
        package com.sample.kotlinapp

        import android.app.Activity
        import android.os.Bundle

        class MainActivity : Activity() {
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
            }
        }

        class UnusedDebugHelper {
            fun ping(): String = "unused"
        }
        """.trimIndent(),
    )

  private fun buildComposeProject(): Map<String, String> =
    linkedMapOf(
      "settings.gradle.kts" to
        """
        rootProject.name = "ComposeShowcase"
        include(":app")
        """.trimIndent(),
      "app/build.gradle.kts" to
        """
        plugins {
            id("com.android.application")
            id("org.jetbrains.kotlin.plugin.compose")
        }
        android {
            namespace = "com.sample.composeapp"
            compileSdk = 36
            defaultConfig {
                applicationId = "com.sample.composeapp"
                minSdk = 24
                targetSdk = 36
                versionCode = 2
                versionName = "1.2.0"
            }
        }
        dependencies {
            implementation("androidx.compose.ui:ui:1.7.2")
            implementation("androidx.compose.foundation:foundation:1.7.2")
            implementation("androidx.compose.material3:material3:1.4.0")
            implementation("androidx.compose.runtime:runtime:1.7.2")
            implementation("androidx.activity:activity-compose:1.10.1")
        }
        """.trimIndent(),
      "app/proguard-rules.pro" to "-keep class com.sample.composeapp.** { *; }",
      "app/src/main/AndroidManifest.xml" to
        """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="com.sample.composeapp">
            <application android:label="@string/app_name">
                <activity android:name=".MainActivity" android:exported="true">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                    </intent-filter>
                </activity>
            </application>
        </manifest>
        """.trimIndent(),
      "app/src/main/res/values/strings.xml" to
        """
        <resources>
            <string name="app_name">Compose Showcase</string>
        </resources>
        """.trimIndent(),
      "app/src/main/java/com/sample/composeapp/MainActivity.kt" to
        """
        package com.sample.composeapp

        import android.app.Activity
        import android.os.Bundle

        class MainActivity : Activity() {
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
            }
        }
        """.trimIndent(),
    )

  private fun buildMultiModuleRoomHiltProject(): Map<String, String> =
    linkedMapOf(
      "settings.gradle.kts" to
        """
        rootProject.name = "MultiModuleNotes"
        include(":app", ":core:model", ":feature:notes")
        """.trimIndent(),
      "core/model/build.gradle.kts" to
        """
        plugins { id("com.android.library") }
        android { namespace = "com.sample.notes.core.model" }
        dependencies {
            implementation("androidx.room:room-common-jvm:2.7.0")
        }
        """.trimIndent(),
      "core/model/src/main/java/com/sample/notes/core/model/NoteEntity.kt" to
        """
        package com.sample.notes.core.model

        @Entity(tableName = "notes")
        data class NoteEntity(
            val id: Long,
            val title: String
        )
        """.trimIndent(),
      "feature/notes/build.gradle.kts" to
        """
        plugins { id("com.android.library") }
        android { namespace = "com.sample.notes.feature" }
        dependencies {
            implementation(project(":core:model"))
            implementation("androidx.room:room-runtime:2.7.0")
            implementation("com.squareup.retrofit2:retrofit:2.12.0")
            implementation("com.squareup.okhttp3:okhttp:4.12.0")
        }
        """.trimIndent(),
      "feature/notes/src/main/java/com/sample/notes/feature/NotesDao.kt" to
        """
        package com.sample.notes.feature

        @Dao
        interface NotesDao {
            @Query("SELECT * FROM notes ORDER BY id DESC")
            fun loadAll(): List<String>
        }

        @Database
        abstract class NotesDatabase {
            abstract fun notesDao(): NotesDao
        }
        """.trimIndent(),
      "app/build.gradle.kts" to
        """
        plugins {
            id("com.android.application")
            id("com.google.gms.google-services")
        }
        android {
            namespace = "com.sample.multinotes"
            defaultConfig {
                applicationId = "com.sample.multinotes"
                minSdk = 24
                targetSdk = 36
                versionCode = 3
                versionName = "2.0.0"
            }
            flavorDimensions += "env"
            productFlavors {
                create("staging") {
                    dimension = "env"
                    applicationIdSuffix = ".staging"
                    versionNameSuffix = "-staging"
                    buildConfigField("String", "API_ENV", "\"staging\"")
                }
                create("prod") {
                    dimension = "env"
                    buildConfigField("String", "API_ENV", "\"prod\"")
                }
            }
        }
        dependencies {
            implementation(project(":core:model"))
            implementation(project(":feature:notes"))
            implementation("com.google.dagger:dagger:2.57.2")
        }
        """.trimIndent(),
      "app/google-services.json" to
        """
        {
          "project_info": {
            "project_number": "1234567890",
            "project_id": "sample-multinotes",
            "storage_bucket": "sample-multinotes.appspot.com"
          },
          "client": [
            {
              "client_info": {
                "mobilesdk_app_id": "1:1234567890:android:abcdef123456",
                "android_client_info": {
                  "package_name": "com.sample.multinotes"
                }
              },
              "api_key": [{ "current_key": "SAMPLE-PUBLIC-CLIENT-ID-KEY" }]
            }
          ]
        }
        """.trimIndent(),
      "app/proguard-rules.pro" to
        """
        -keep class com.sample.multinotes.MainActivity { *; }
        -keep class com.sample.multinotes.NotesApp { *; }
        """.trimIndent(),
      "app/src/main/AndroidManifest.xml" to
        """
        <?xml version="1.0" encoding="utf-8"?>
        <manifest xmlns:android="http://schemas.android.com/apk/res/android"
            package="com.sample.multinotes">
            <application android:name=".NotesApp" android:label="@string/app_name">
                <activity android:name=".MainActivity" android:exported="true">
                    <intent-filter>
                        <action android:name="android.intent.action.MAIN" />
                        <category android:name="android.intent.category.LAUNCHER" />
                    </intent-filter>
                </activity>
            </application>
        </manifest>
        """.trimIndent(),
      "app/src/main/res/values/strings.xml" to
        """
        <resources>
            <string name="app_name">MultiNotes</string>
        </resources>
        """.trimIndent(),
      "app/src/main/java/com/sample/multinotes/NotesApp.kt" to
        """
        package com.sample.multinotes

        import android.app.Application

        @HiltAndroidApp
        class NotesApp : Application()

        @Module
        object NetworkModule {
            @Provides
            fun provideBaseUrl(): String = "https://api.example.com"
        }
        """.trimIndent(),
      "app/src/main/java/com/sample/multinotes/MainActivity.kt" to
        """
        package com.sample.multinotes

        import android.app.Activity
        import android.os.Bundle

        @AndroidEntryPoint
        class MainActivity : Activity() {
            override fun onCreate(savedInstanceState: Bundle?) {
                super.onCreate(savedInstanceState)
            }
        }
        """.trimIndent(),
    )
}
