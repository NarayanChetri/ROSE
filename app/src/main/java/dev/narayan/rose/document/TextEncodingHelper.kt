package dev.narayan.rose.document

import android.content.Context
import android.net.Uri
import dev.narayan.rose.rescanForMediaStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object TextEncodingHelper {

    // 2 MB limit for full in-memory interactive editing (prevents Android text engine lockup)
    const val MAX_EDIT_BYTES = 2L * 1024L * 1024L

    data class LoadedText(
        val content: String,
        val charsetName: String,
        val lineEnding: LineEnding,
        val byteSize: Long,
        val isTruncated: Boolean = false,
        val hasBom: Boolean = false
    )

    /**
     * Reads text safely from an InputStream, detecting BOM, Charset, and line endings.
     * If the stream length exceeds [maxBytes], it safely reads up to [maxBytes] and marks
     * [LoadedText.isTruncated] as true.
     */
    fun readText(inputStream: InputStream, maxBytes: Long = MAX_EDIT_BYTES): LoadedText {
        val buffer = ByteArray(8192)
        val baos = ByteArrayOutputStream()
        var totalRead = 0L
        var isTruncated = false

        while (true) {
            val toRead = if (maxBytes > 0) {
                val remaining = maxBytes - totalRead
                if (remaining <= 0) {
                    isTruncated = true
                    break
                }
                buffer.size.toLong().coerceAtMost(remaining).toInt()
            } else {
                buffer.size
            }

            val read = inputStream.read(buffer, 0, toRead)
            if (read == -1) break
            baos.write(buffer, 0, read)
            totalRead += read
        }

        // Also check if there were more bytes available in the stream
        if (!isTruncated && inputStream.read() != -1) {
            isTruncated = true
            totalRead++
        }

        val bytes = baos.toByteArray()
        val byteSize = totalRead

        if (bytes.isEmpty()) {
            return LoadedText(
                content = "",
                charsetName = "UTF-8",
                lineEnding = LineEnding.LF,
                byteSize = 0L,
                isTruncated = false,
                hasBom = false
            )
        }

        // BOM Detection
        var offset = 0
        var detectedCharset: Charset? = null
        var hasBom = false

        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            detectedCharset = StandardCharsets.UTF_8
            offset = 3
            hasBom = true
        } else if (bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() &&
            bytes[1] == 0xFF.toByte()
        ) {
            detectedCharset = StandardCharsets.UTF_16BE
            offset = 2
            hasBom = true
        } else if (bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte()
        ) {
            detectedCharset = StandardCharsets.UTF_16LE
            offset = 2
            hasBom = true
        }

        // If no BOM, test strict UTF-8 decoding
        if (detectedCharset == null) {
            val byteBuffer = ByteBuffer.wrap(bytes)
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)

            detectedCharset = try {
                decoder.decode(byteBuffer)
                StandardCharsets.UTF_8
            } catch (e: Exception) {
                // Not strictly UTF-8, fall back safely to ISO-8859-1 (Latin-1) which preserves every byte 0..255
                StandardCharsets.ISO_8859_1
            }
        }

        val textLength = bytes.size - offset
        val decoded = String(bytes, offset, textLength, detectedCharset)
        val lineEnding = LineEnding.detect(decoded)

        return LoadedText(
            content = decoded,
            charsetName = detectedCharset.name(),
            lineEnding = lineEnding,
            byteSize = byteSize,
            isTruncated = isTruncated,
            hasBom = hasBom
        )
    }

    /**
     * Normalizes line endings to the given style.
     */
    fun normalizeLineEndings(text: String, lineEnding: LineEnding): String {
        val standardLf = text.replace("\r\n", "\n").replace("\r", "\n")
        return if (lineEnding == LineEnding.LF) {
            standardLf
        } else {
            standardLf.replace("\n", lineEnding.separator)
        }
    }

    /**
     * Atomically saves text to a File on disk with the given encoding and line endings.
     */
    fun saveFile(
        context: Context,
        targetFile: File,
        content: String,
        charsetName: String = "UTF-8",
        lineEnding: LineEnding = LineEnding.LF,
        includeBom: Boolean = false
    ): Result<Unit> {
        return try {
            val parentDir = targetFile.parentFile ?: context.cacheDir
            if (!parentDir.exists()) {
                parentDir.mkdirs()
            }

            val tempFile = File(parentDir, ".${targetFile.name}.${System.currentTimeMillis()}.tmp")
            val normalized = normalizeLineEndings(content, lineEnding)
            val charset = try { Charset.forName(charsetName) } catch (e: Exception) { StandardCharsets.UTF_8 }
            val textBytes = normalized.toByteArray(charset)

            FileOutputStream(tempFile).use { fos ->
                if (includeBom && charset == StandardCharsets.UTF_8) {
                    fos.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                }
                fos.write(textBytes)
                fos.flush()
                fos.channel.force(true)
            }

            // Safe atomic replacement with rollback protection
            var backupFile: File? = null
            try {
                var moved = false
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    try {
                        Files.move(
                            tempFile.toPath(),
                            targetFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING,
                            StandardCopyOption.ATOMIC_MOVE
                        )
                        moved = true
                    } catch (e: Exception) {
                        try {
                            Files.move(
                                tempFile.toPath(),
                                targetFile.toPath(),
                                StandardCopyOption.REPLACE_EXISTING
                            )
                            moved = true
                        } catch (e2: Exception) {
                            moved = false
                        }
                    }
                }

                if (!moved) {
                    if (!tempFile.renameTo(targetFile)) {
                        if (targetFile.exists()) {
                            val backup = File(parentDir, ".${targetFile.name}.${System.currentTimeMillis()}.bak")
                            if (targetFile.renameTo(backup)) {
                                backupFile = backup
                            }
                        }
                        if (!tempFile.renameTo(targetFile)) {
                            tempFile.inputStream().use { input ->
                                targetFile.outputStream().use { output ->
                                    input.copyTo(output)
                                }
                            }
                        }
                    }
                }
                backupFile?.delete()
                tempFile.delete()
            } catch (e: Exception) {
                if (backupFile != null && backupFile.exists() && !targetFile.exists()) {
                    backupFile.renameTo(targetFile)
                }
                tempFile.delete()
                throw e
            } finally {
                runCatching { if (tempFile.exists()) tempFile.delete() }
                runCatching { if (backupFile != null && backupFile.exists() && targetFile.exists()) backupFile.delete() }
            }

            // Notify Android MediaStore of updated file size and timestamp
            rescanForMediaStore(context, targetFile)

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Safely saves text to a content/file Uri via ContentResolver.
     * File URIs use atomic [saveFile]; content URIs stage the full encoded payload
     * in a cache temp file before opening the target URI so encoding or disk errors
     * never truncate the destination.
     */
    fun saveUri(
        context: Context,
        targetUri: Uri,
        content: String,
        charsetName: String = "UTF-8",
        lineEnding: LineEnding = LineEnding.LF,
        includeBom: Boolean = false
    ): Result<Unit> {
        if (targetUri.scheme == "file") {
            val filePath = targetUri.path ?: return Result.failure(IOException("Invalid file URI: $targetUri"))
            return saveFile(context, File(filePath), content, charsetName, lineEnding, includeBom)
        }

        val tempFile = File(
            context.cacheDir,
            "rose_uri_save_${System.currentTimeMillis()}_${java.util.UUID.randomUUID()}.tmp"
        )
        return try {
            val normalized = normalizeLineEndings(content, lineEnding)
            val charset = try { Charset.forName(charsetName) } catch (e: Exception) { StandardCharsets.UTF_8 }
            val textBytes = normalized.toByteArray(charset)

            FileOutputStream(tempFile).use { fos ->
                if (includeBom && charset == StandardCharsets.UTF_8) {
                    fos.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                }
                fos.write(textBytes)
                fos.flush()
                fos.channel.force(true)
            }

            val resolver = context.contentResolver
            val outputStream = try {
                resolver.openOutputStream(targetUri, "wt")
            } catch (e: IllegalArgumentException) {
                resolver.openOutputStream(targetUri, "w")
            } catch (e: UnsupportedOperationException) {
                resolver.openOutputStream(targetUri)
            } ?: throw IOException("Could not open stream for $targetUri")

            outputStream.use { os ->
                tempFile.inputStream().use { input ->
                    input.copyTo(os)
                }
                os.flush()
            }

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { if (tempFile.exists()) tempFile.delete() }
        }
    }
}

