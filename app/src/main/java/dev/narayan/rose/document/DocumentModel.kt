package dev.narayan.rose.document

import android.net.Uri
import java.io.File

sealed class DocumentSource {
    abstract val title: String
    abstract val isReadOnly: Boolean

    data class FileSource(
        val file: File,
        override val isReadOnly: Boolean = !file.canWrite()
    ) : DocumentSource() {
        override val title: String get() = file.name
    }

    data class UriSource(
        val uri: Uri,
        val displayName: String,
        override val isReadOnly: Boolean
    ) : DocumentSource() {
        override val title: String get() = displayName
    }

    data class VirtualZipSource(
        val archiveFile: File,
        val entryPath: String,
        val displayName: String
    ) : DocumentSource() {
        override val isReadOnly: Boolean get() = true
        override val title: String get() = displayName
    }
}

enum class LineEnding(val separator: String, val label: String) {
    LF("\n", "LF"),
    CRLF("\r\n", "CRLF"),
    CR("\r", "CR");

    companion object {
        fun detect(text: String): LineEnding {
            val crlfIndex = text.indexOf("\r\n")
            val lfIndex = text.indexOf("\n")
            val crIndex = text.indexOf("\r")

            return when {
                crlfIndex != -1 -> CRLF
                lfIndex != -1 -> LF
                crIndex != -1 -> CR
                else -> LF
            }
        }
    }
}

enum class DocumentMode {
    VIEW,
    EDIT
}

data class DocumentStats(
    val lineCount: Int,
    val wordCount: Int,
    val charCount: Int,
    val byteSize: Long,
    val encoding: String,
    val lineEnding: LineEnding
) {
    companion object {
        fun compute(
            text: String,
            byteSize: Long,
            encoding: String,
            lineEnding: LineEnding,
            lineCount: Int = -1
        ): DocumentStats {
            val charCount = text.length
            val lines = if (lineCount >= 0) lineCount else (if (text.isEmpty()) 0 else text.count { it == '\n' } + 1)
            var count = 0
            var inWord = false
            for (i in 0 until text.length) {
                if (text[i].isWhitespace()) {
                    inWord = false
                } else if (!inWord) {
                    inWord = true
                    count++
                }
            }
            return DocumentStats(
                lineCount = lines,
                wordCount = count,
                charCount = charCount,
                byteSize = byteSize,
                encoding = encoding,
                lineEnding = lineEnding
            )
        }
    }
}

class DocumentData(
    val content: String,
    val lineStarts: IntArray,
    val lineCount: Int,
    val maxLineDigits: Int,
    val charsetName: String,
    val lineEnding: LineEnding,
    val byteSize: Long,
    val isTruncated: Boolean,
    val isLargeFile: Boolean
) {
    fun getLine(index: Int): String {
        if (index !in 0 until lineCount) return ""
        val start = lineStarts[index]
        val end = if (index + 1 < lineCount) {
            val next = lineStarts[index + 1]
            if (next > 0 && content[next - 1] == '\n') {
                if (next > 1 && content[next - 2] == '\r') next - 2 else next - 1
            } else next
        } else content.length
        return content.substring(start, end.coerceAtMost(content.length))
    }

    fun findLineForOffset(charOffset: Int): Int {
        if (lineStarts.isEmpty()) return 0
        val binarySearchResult = lineStarts.binarySearch(charOffset)
        val line = if (binarySearchResult >= 0) binarySearchResult else -binarySearchResult - 2
        return line.coerceIn(0, lineCount - 1)
    }

    companion object {
        const val LARGE_FILE_CHAR_THRESHOLD = 50_000

        fun create(
            content: String,
            charsetName: String,
            lineEnding: LineEnding,
            byteSize: Long,
            isTruncated: Boolean
        ): DocumentData {
            val starts = ArrayList<Int>(4096)
            starts.add(0)
            var idx = 0
            val len = content.length
            while (idx < len) {
                val next = content.indexOf('\n', idx)
                if (next == -1) break
                starts.add(next + 1)
                idx = next + 1
            }
            val lineStarts = starts.toIntArray()
            val lineCount = lineStarts.size
            val maxLineDigits = if (lineCount > 0) lineCount.toString().length else 1
            val isLarge = content.length >= LARGE_FILE_CHAR_THRESHOLD
            return DocumentData(
                content = content,
                lineStarts = lineStarts,
                lineCount = lineCount,
                maxLineDigits = maxLineDigits,
                charsetName = charsetName,
                lineEnding = lineEnding,
                byteSize = byteSize,
                isTruncated = isTruncated,
                isLargeFile = isLarge
            )
        }
    }
}

