package com.example.offline

import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

data class GgufHeaderInfo(
    val validMagic: Boolean,
    val formatVersion: Int,
    val tensorCount: Long,
    val kvCount: Long,
    val fileSizeBytes: Long,
    val errorReason: String? = null
)

object GgufInspector {
    // Little-endian ASCII "GGUF"
    private const val GGUF_MAGIC_LE = 0x46554747

    fun inspectHeader(file: File): GgufHeaderInfo {
        if (!file.exists() || !file.isFile) {
            return GgufHeaderInfo(false, 0, 0L, 0L, 0L, "File does not exist")
        }
        val fileSize = file.length()
        if (fileSize < 24L) {
            return GgufHeaderInfo(false, 0, 0L, 0L, fileSize, "File smaller than 24-byte GGUF header")
        }
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val header = ByteArray(24)
                raf.readFully(header)
                val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                val magic = buf.int
                if (magic != GGUF_MAGIC_LE) {
                    return GgufHeaderInfo(false, 0, 0L, 0L, fileSize, "Invalid GGUF magic header")
                }
                val version = buf.int
                if (version !in 1..3) {
                    return GgufHeaderInfo(false, version, 0L, 0L, fileSize, "Unsupported GGUF version: $version")
                }
                val tensorCount = buf.long
                val kvCount = buf.long
                if (tensorCount < 0L || kvCount < 0L) {
                    return GgufHeaderInfo(false, version, tensorCount, kvCount, fileSize, "Corrupted GGUF header counts")
                }
                GgufHeaderInfo(
                    validMagic = true,
                    formatVersion = version,
                    tensorCount = tensorCount,
                    kvCount = kvCount,
                    fileSizeBytes = fileSize
                )
            }
        } catch (e: Exception) {
            GgufHeaderInfo(false, 0, 0L, 0L, fileSize, e.message ?: "Failed reading GGUF header")
        }
    }

    fun computeSha256Hex(file: File, onProgress: ((Long, Long) -> Unit)? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val total = file.length().coerceAtLeast(1L)
        var readSoFar = 0L
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
                readSoFar += read
                onProgress?.invoke(readSoFar, total)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
