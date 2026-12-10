package com.tli.tracker

import java.io.File
import java.io.RandomAccessFile
import kotlin.system.exitProcess

class LogReaderService : ILogReaderService.Stub() {
    override fun readNewLogLines(filePath: String, lastOffset: Long): Array<String> {
        val file = File(filePath)
        if (!file.exists()) return arrayOf("", "0")

        val currentLength = file.length()
        val startOffset = if (currentLength < lastOffset) 0L else lastOffset

        if (currentLength <= startOffset) {
            return arrayOf("", startOffset.toString())
        }

        val sb = StringBuilder()
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(startOffset)
            val bytesToRead = (currentLength - startOffset).toInt()
            val buffer = ByteArray(bytesToRead)
            raf.readFully(buffer)
            sb.append(String(buffer, Charsets.UTF_8))
        }

        return arrayOf(sb.toString(), currentLength.toString())
    }

    override fun findLogFilePath(): String {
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
        return ""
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
