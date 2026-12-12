package com.tli.tracker

import java.io.File
import java.io.RandomAccessFile
import kotlin.math.min
import kotlin.system.exitProcess

class LogReaderService : ILogReaderService.Stub() {
    companion object {
        // Giới hạn tối đa 128KB mỗi lần đọc để không vượt quá giới hạn 1MB của Android Binder
        private const val MAX_CHUNK_BYTES = 128L * 1024L
    }

    override fun readNewLogLines(filePath: String, lastOffset: Long): Array<String> {
        override fun readNewLogLines(filePath: String, lastOffset: Long): Array<String> {
        return try {
            val file = File(filePath)
            if (!file.exists() || !file.canRead()) return arrayOf("", "0")

            val currentLength = file.length()
            if (currentLength <= 0L) return arrayOf("", "0")

            if (lastOffset == Long.MAX_VALUE) {
                return arrayOf("", currentLength.toString())
            }

            val startOffset = when {
                currentLength < lastOffset -> 0L
                (currentLength - lastOffset) > (MAX_CHUNK_BYTES * 8) -> currentLength - MAX_CHUNK_BYTES
                else -> lastOffset
            }

            if (currentLength <= startOffset) {
                return arrayOf("", currentLength.toString())
            }

            val bytesToRead = min(currentLength - startOffset, MAX_CHUNK_BYTES).toInt()
            val buffer = ByteArray(bytesToRead)

            RandomAccessFile(file, "r").use { raf ->
                raf.seek(startOffset)
                raf.readFully(buffer)
            }

            // Tìm vị trí xuống dòng (\n) cuối cùng để không bao giờ cắt đôi một dòng log
            var lastNewlineIdx = -1
            for (i in buffer.indices.reversed()) {
                if (buffer[i] == '\n'.code.toByte()) {
                    lastNewlineIdx = i
                    break
                }
            }

            if (lastNewlineIdx == -1) {
                // Dòng hiện tại chưa ghi xong xuống dòng -> Chờ lần đọc tiếp theo
                return arrayOf("", startOffset.toString())
            }

            val validBytesCount = lastNewlineIdx + 1
            val newOffset = startOffset + validBytesCount
            val validText = String(buffer, 0, validBytesCount, Charsets.UTF_8)

            arrayOf(validText, newOffset.toString())
        } catch (e: Exception) {
            arrayOf("", lastOffset.toString())
        }
    }

    override fun findLogFilePath(): String {
        return try {
            val dataDir = File("/storage/emulated/0/Android/data")
            if (!dataDir.exists() || !dataDir.isDirectory) return ""

            val candidates = dataDir.listFiles { file ->
                file.isDirectory && (
                    file.name.contains("TLglobalTap", ignoreCase = true) ||
                    file.name.contains("tli", ignoreCase = true) ||
                    file.name.contains("torchlight", ignoreCase = true)
                )
            } ?: return ""

            for (pkgDir in candidates) {
                val found = searchFileRecursive(pkgDir, "UE_game.log", maxDepth = 6)
                if (found != null) return found.absolutePath
            }
            ""
        } catch (e: Exception) {
            ""
        }
    }

    private fun searchFileRecursive(dir: File, targetName: String, maxDepth: Int): File? {
        if (maxDepth < 0 || !dir.isDirectory) return null
        val files = dir.listFiles() ?: return null
        for (f in files) {
            if (f.isFile && f.name.equals(targetName, ignoreCase = true)) {
                return f
            } else if (f.isDirectory) {
                val res = searchFileRecursive(f, targetName, maxDepth - 1)
                if (res != null) return res
            }
        }
        return null
    }

    override fun destroy() {
        exitProcess(0)
    }
}
