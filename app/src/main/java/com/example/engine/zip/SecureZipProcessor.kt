package com.example.engine.zip

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.example.model.SelectedZipInfo
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

sealed class ZipSecurityException(message: String, cause: Throwable? = null) :
    Exception(message, cause) {
    class InvalidArchive(message: String, cause: Throwable? = null) :
        ZipSecurityException(message, cause)

    class ZipSlipDetected(entryName: String) :
        ZipSecurityException("Blocked unsafe ZIP entry attempting path traversal: $entryName")

    class QuotaExceeded(message: String) : ZipSecurityException(message)
}

data class ZipValidationResult(
    val sizeBytes: Long,
    val sha256: String,
    val entryCount: Int,
    val hasZipEntries: Boolean
)

data class ZipExtractionSummary(
    val extractedRoot: File,
    val fileCount: Int,
    val directoryCount: Int,
    val totalBytesWritten: Long
)

class SecureZipProcessor(
    private val maxEntryCount: Int = DEFAULT_MAX_ENTRY_COUNT,
    private val maxTotalUncompressedBytes: Long = DEFAULT_MAX_UNCOMPRESSED_BYTES,
    private val maxCompressionRatio: Long = DEFAULT_MAX_COMPRESSION_RATIO
) {
    companion object {
        const val DEFAULT_MAX_ENTRY_COUNT = 25_000
        const val DEFAULT_MAX_UNCOMPRESSED_BYTES = 512L * 1024L * 1024L // 512 MB
        const val DEFAULT_MAX_COMPRESSION_RATIO = 120L
        private const val RATIO_CHECK_THRESHOLD_BYTES = 1024L * 1024L // 1 MB
        private const val BUFFER_SIZE = 16 * 1024

        private val ZIP_LOCAL_HEADER = byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        private val ZIP_EMPTY_HEADER = byteArrayOf(0x50, 0x4B, 0x05, 0x06)
        private val ZIP_SPANNED_HEADER = byteArrayOf(0x50, 0x4B, 0x07, 0x08)
    }

    fun queryUriMetadata(contentResolver: ContentResolver, uri: Uri): SelectedZipInfo {
        var displayName = "project.zip"
        var sizeBytes = -1L

        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) {
                    cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let {
                        displayName = it
                    }
                }
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    sizeBytes = cursor.getLong(sizeIndex)
                }
            }
        }

        if (sizeBytes < 0L) {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length >= 0L) sizeBytes = afd.length
            }
        }

        return SelectedZipInfo(
            uriString = uri.toString(),
            displayName = displayName,
            sizeBytes = sizeBytes.coerceAtLeast(0L)
        )
    }

    fun copyAndValidateFromUri(
        contentResolver: ContentResolver,
        uri: Uri,
        destArchiveFile: File,
        expectedTotalBytes: Long?,
        onBytesRead: (bytesRead: Long, totalBytes: Long?) -> Unit = { _, _ -> }
    ): ZipValidationResult {
        val input = contentResolver.openInputStream(uri)
            ?: throw ZipSecurityException.InvalidArchive("Unable to open selected ZIP stream.")
        return input.use { stream ->
            copyAndValidateStream(
                inputStream = stream,
                destArchiveFile = destArchiveFile,
                expectedTotalBytes = expectedTotalBytes,
                onBytesRead = onBytesRead
            )
        }
    }

    fun copyAndValidateStream(
        inputStream: InputStream,
        destArchiveFile: File,
        expectedTotalBytes: Long? = null,
        onBytesRead: (bytesRead: Long, totalBytes: Long?) -> Unit = { _, _ -> }
    ): ZipValidationResult {
        destArchiveFile.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(BUFFER_SIZE)
        var totalRead = 0L
        var headerChecked = false

        FileOutputStream(destArchiveFile).use { out ->
            val buffered = BufferedInputStream(inputStream, BUFFER_SIZE)
            while (true) {
                val read = buffered.read(buffer)
                if (read <= 0) break
                if (!headerChecked) {
                    if (read < 4 || !isValidZipMagic(buffer)) {
                        throw ZipSecurityException.InvalidArchive(
                            "File does not begin with a valid ZIP signature (PK)."
                        )
                    }
                    headerChecked = true
                }
                digest.update(buffer, 0, read)
                out.write(buffer, 0, read)
                totalRead += read
                if (totalRead > maxTotalUncompressedBytes) {
                    throw ZipSecurityException.QuotaExceeded(
                        "ZIP archive exceeds maximum allowed size (${maxTotalUncompressedBytes / (1024 * 1024)} MB)."
                    )
                }
                onBytesRead(totalRead, expectedTotalBytes)
            }
        }

        if (!headerChecked || totalRead == 0L) {
            destArchiveFile.delete()
            throw ZipSecurityException.InvalidArchive("The selected ZIP file is empty.")
        }

        val entryCount = verifyArchiveIntegrity(destArchiveFile)
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        return ZipValidationResult(
            sizeBytes = totalRead,
            sha256 = sha256,
            entryCount = entryCount,
            hasZipEntries = entryCount > 0
        )
    }

    fun extractSafely(
        archiveFile: File,
        destinationDir: File,
        totalEntriesHint: Int? = null,
        onEntryExtracted: (entriesDone: Int, bytesWritten: Long, entryName: String) -> Unit = { _, _, _ -> }
    ): ZipExtractionSummary {
        if (destinationDir.exists()) {
            destinationDir.deleteRecursively()
        }
        if (!destinationDir.mkdirs() && !destinationDir.isDirectory) {
            throw ZipSecurityException.InvalidArchive("Cannot create extraction workspace.")
        }

        val destCanonicalRoot = destinationDir.canonicalFile
        val rootPrefix = destCanonicalRoot.path + File.separator

        var entryCount = 0
        var fileCount = 0
        var directoryCount = 0
        var totalBytesWritten = 0L
        val buffer = ByteArray(BUFFER_SIZE)

        try {
            ZipInputStream(BufferedInputStream(FileInputStream(archiveFile), BUFFER_SIZE)).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    entryCount++
                    if (entryCount > maxEntryCount) {
                        throw ZipSecurityException.QuotaExceeded(
                            "ZIP contains too many entries (limit: $maxEntryCount)."
                        )
                    }

                    val normalizedName = validateEntryName(entry.name)
                    val outFile = File(destCanonicalRoot, normalizedName).canonicalFile

                    if (outFile.path != destCanonicalRoot.path && !outFile.path.startsWith(rootPrefix)) {
                        throw ZipSecurityException.ZipSlipDetected(entry.name)
                    }

                    if (entry.isDirectory) {
                        if (!outFile.exists() && !outFile.mkdirs()) {
                            throw ZipSecurityException.InvalidArchive("Failed to create directory: $normalizedName")
                        }
                        directoryCount++
                    } else {
                        val parent = outFile.parentFile
                        if (parent != null && !parent.exists() && !parent.mkdirs()) {
                            throw ZipSecurityException.InvalidArchive("Failed to create parent directory for: $normalizedName")
                        }

                        var entryBytesWritten = 0L
                        FileOutputStream(outFile).use { fos ->
                            while (true) {
                                val read = zis.read(buffer)
                                if (read <= 0) break
                                totalBytesWritten += read
                                entryBytesWritten += read

                                if (totalBytesWritten > maxTotalUncompressedBytes) {
                                    throw ZipSecurityException.QuotaExceeded(
                                        "Extracted content exceeds ${maxTotalUncompressedBytes / (1024 * 1024)} MB safety limit."
                                    )
                                }

                                val compressedSize = entry.compressedSize
                                if (compressedSize > 0L && entryBytesWritten > RATIO_CHECK_THRESHOLD_BYTES) {
                                    val ratio = entryBytesWritten / compressedSize
                                    if (ratio > maxCompressionRatio) {
                                        throw ZipSecurityException.QuotaExceeded(
                                            "Suspicious compression ratio (${ratio}x) detected in ${entry.name}."
                                        )
                                    }
                                }
                                fos.write(buffer, 0, read)
                            }
                        }
                        fileCount++
                    }

                    onEntryExtracted(
                        entryCount,
                        totalBytesWritten,
                        if (totalEntriesHint != null) normalizedName else entry.name
                    )
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (sec: ZipSecurityException) {
            destinationDir.deleteRecursively()
            throw sec
        } catch (zipEx: ZipException) {
            destinationDir.deleteRecursively()
            throw ZipSecurityException.InvalidArchive(
                "Corrupted ZIP archive: ${zipEx.message ?: "malformed entry"}",
                zipEx
            )
        } catch (t: Throwable) {
            destinationDir.deleteRecursively()
            val detail = if (t is OutOfMemoryError) {
                val rt = Runtime.getRuntime()
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
                val maxMb = rt.maxMemory() / (1024L * 1024L)
                "Out of memory while extracting ZIP (heap ${usedMb} MB / ${maxMb} MB). Close background apps and retry."
            } else {
                "Failed to extract ZIP archive: ${t.message ?: t::class.java.simpleName}"
            }
            throw ZipSecurityException.InvalidArchive(detail, t)
        }

        if (fileCount == 0) {
            destinationDir.deleteRecursively()
            throw ZipSecurityException.InvalidArchive("The ZIP archive contains no files.")
        }

        return ZipExtractionSummary(
            extractedRoot = destCanonicalRoot,
            fileCount = fileCount,
            directoryCount = directoryCount,
            totalBytesWritten = totalBytesWritten
        )
    }

    private fun verifyArchiveIntegrity(archiveFile: File): Int {
        var count = 0
        val discard = ByteArray(BUFFER_SIZE)
        try {
            ZipInputStream(BufferedInputStream(FileInputStream(archiveFile), BUFFER_SIZE)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    count++
                    if (count > maxEntryCount) {
                        throw ZipSecurityException.QuotaExceeded(
                            "ZIP contains more than $maxEntryCount entries."
                        )
                    }
                    validateEntryName(entry.name)
                    while (zis.read(discard) > 0) {
                        // Stream through entry to verify CRC and compressed framing
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        } catch (sec: ZipSecurityException) {
            throw sec
        } catch (t: Throwable) {
            val detail = if (t is OutOfMemoryError) {
                val rt = Runtime.getRuntime()
                val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)
                val maxMb = rt.maxMemory() / (1024L * 1024L)
                "Out of memory while validating ZIP (heap ${usedMb} MB / ${maxMb} MB). Close background apps and retry."
            } else {
                "Corrupted or incomplete ZIP stream: ${t.message ?: t::class.java.simpleName}"
            }
            throw ZipSecurityException.InvalidArchive(detail, t)
        }

        if (count == 0) {
            throw ZipSecurityException.InvalidArchive("ZIP archive has zero entries.")
        }
        return count
    }

    internal fun validateEntryName(rawName: String): String {
        if (rawName.isBlank() || rawName.contains('\u0000')) {
            throw ZipSecurityException.ZipSlipDetected(rawName)
        }
        val unixStyle = rawName.replace('\\', '/')
        if (unixStyle.startsWith("/") || (unixStyle.length >= 2 && unixStyle[1] == ':')) {
            throw ZipSecurityException.ZipSlipDetected(rawName)
        }
        val segments = unixStyle.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) {
            // Allow single leading "./" only if normalized cleanly, reject any ".."
            if (segments.any { it == ".." }) {
                throw ZipSecurityException.ZipSlipDetected(rawName)
            }
        }
        return segments.filter { it != "." }.joinToString("/")
    }

    private fun isValidZipMagic(header: ByteArray): Boolean {
        return startsWith(header, ZIP_LOCAL_HEADER) ||
            startsWith(header, ZIP_EMPTY_HEADER) ||
            startsWith(header, ZIP_SPANNED_HEADER)
    }

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) {
            if (bytes[i] != prefix[i]) return false
        }
        return true
    }
}
