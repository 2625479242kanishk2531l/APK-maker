package com.example.data.history

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "build_history")
data class BuildHistoryEntity(
  @PrimaryKey(autoGenerate = true) val id: Long = 0,
  val projectName: String,
  val applicationId: String,
  val variantName: String,
  val status: String,
  val apkFilePath: String?,
  val outputBundlePath: String?,
  val apkSizeBytes: Long,
  val durationMs: Long,
  val r8Enabled: Boolean,
  val kspEnabled: Boolean,
  val customKeystoreUsed: Boolean,
  val modulesCount: Int,
  val signatureScheme: String,
  val errorMessage: String?,
  val logSummary: String,
  val timestampMs: Long = System.currentTimeMillis(),
)
