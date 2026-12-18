package com.example.engine.toolchain

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Inspects ELF headers and PT_INTERP dynamic linker paths of native toolchain binaries
 * to verify ABI compatibility and distinguish Android Bionic executables from desktop glibc ones.
 */
class ElfBinaryInspector {

    data class ElfInspectionResult(
        val isValidElf: Boolean,
        val is64Bit: Boolean,
        val abiName: String?,
        val interpreterPath: String?,
        val isAndroidBionicCompatible: Boolean,
        val errorReason: String?
    )

    fun inspect(file: File): ElfInspectionResult {
        if (!file.isFile || file.length() < 64L) {
            return ElfInspectionResult(
                isValidElf = false,
                is64Bit = false,
                abiName = null,
                interpreterPath = null,
                isAndroidBionicCompatible = false,
                errorReason = "File is missing or smaller than ELF header (64 bytes)."
            )
        }

        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(64)
                raf.readFully(header)

                if (header[0] != 0x7F.toByte() ||
                    header[1] != 'E'.code.toByte() ||
                    header[2] != 'L'.code.toByte() ||
                    header[3] != 'F'.code.toByte()
                ) {
                    return@use ElfInspectionResult(
                        isValidElf = false,
                        is64Bit = false,
                        abiName = null,
                        interpreterPath = null,
                        isAndroidBionicCompatible = false,
                        errorReason = "Not an ELF binary (missing 0x7F ELF magic)."
                    )
                }

                val eiClass = header[4].toInt() and 0xFF
                val eiData = header[5].toInt() and 0xFF
                val is64Bit = when (eiClass) {
                    2 -> true
                    1 -> false
                    else -> return@use ElfInspectionResult(
                        isValidElf = false,
                        is64Bit = false,
                        abiName = null,
                        interpreterPath = null,
                        isAndroidBionicCompatible = false,
                        errorReason = "Unknown ELF class ($eiClass)."
                    )
                }
                val order = if (eiData == 1) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN
                val buf = ByteBuffer.wrap(header).order(order)

                val eMachine = buf.getShort(18).toInt() and 0xFFFF
                val abiName = when (eMachine) {
                    183 -> "arm64-v8a"
                    40 -> "armeabi-v7a"
                    62 -> "x86_64"
                    3 -> "x86"
                    else -> "unknown($eMachine)"
                }

                val ePhoff = if (is64Bit) buf.getLong(32) else (buf.getInt(28).toLong() and 0xFFFFFFFFL)
                val ePhentsize = buf.getShort(if (is64Bit) 54 else 42).toInt() and 0xFFFF
                val ePhnum = buf.getShort(if (is64Bit) 56 else 44).toInt() and 0xFFFF

                var interpreter: String? = null
                if (ePhoff > 0 && ePhentsize >= (if (is64Bit) 56 else 32) && ePhnum in 1..256) {
                    for (i in 0 until ePhnum) {
                        val offset = ePhoff + i.toLong() * ePhentsize
                        if (offset + ePhentsize > raf.length()) break
                        raf.seek(offset)
                        val ph = ByteArray(ePhentsize)
                        raf.readFully(ph)
                        val pBuf = ByteBuffer.wrap(ph).order(order)
                        val pType = pBuf.getInt(0)
                        if (pType == 3) { // PT_INTERP
                            val pOffset = if (is64Bit) pBuf.getLong(8) else (pBuf.getInt(4).toLong() and 0xFFFFFFFFL)
                            val pFilesz = if (is64Bit) pBuf.getLong(32) else (pBuf.getInt(16).toLong() and 0xFFFFFFFFL)
                            if (pOffset > 0 && pFilesz in 1..512 && pOffset + pFilesz <= raf.length()) {
                                raf.seek(pOffset)
                                val interpBytes = ByteArray(pFilesz.toInt())
                                raf.readFully(interpBytes)
                                interpreter = interpBytes
                                    .takeWhile { it != 0.toByte() }
                                    .toByteArray()
                                    .toString(Charsets.UTF_8)
                            }
                            break
                        }
                    }
                }

                val isBionic = when {
                    interpreter == null -> true // Static binary or shared library without PT_INTERP
                    interpreter.startsWith("/system/bin/linker") -> true
                    interpreter.contains("ld-linux") || interpreter.contains("ld-musl") -> false
                    else -> false
                }

                ElfInspectionResult(
                    isValidElf = true,
                    is64Bit = is64Bit,
                    abiName = abiName,
                    interpreterPath = interpreter,
                    isAndroidBionicCompatible = isBionic,
                    errorReason = if (!isBionic) {
                        "Incompatible dynamic linker '$interpreter' (desktop Linux glibc/musl binary cannot run on Android Bionic)."
                    } else null
                )
            }
        }.getOrElse { err ->
            ElfInspectionResult(
                isValidElf = false,
                is64Bit = false,
                abiName = null,
                interpreterPath = null,
                isAndroidBionicCompatible = false,
                errorReason = "ELF inspection failed: ${err.message}"
            )
        }
    }
}
