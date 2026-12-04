package dev.narayan.rose

import java.io.File

/**
 * Sanitizes an untrusted display name (for example from an external SEND/VIEW intent
 * or ContentProvider DISPLAY_NAME column) into a single safe filename with no path
 * separators, traversal segments, or FAT-invalid characters.
 */
fun sanitizeSharedFileName(
    rawName: String?,
    fallbackPrefix: String = "shared_file",
    nowMillis: Long = System.currentTimeMillis()
): String {
    val fallback = "${fallbackPrefix}_$nowMillis"
    if (rawName.isNullOrBlank()) return fallback

    val lastSegment = rawName
        .replace('\\', '/')
        .substringAfterLast('/')
        .trim()

    if (lastSegment.isEmpty() || lastSegment == "." || lastSegment == "..") {
        return fallback
    }

    val cleaned = lastSegment
        .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_")
        .trim()

    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
        fallback
    } else {
        cleaned
    }
}

/**
 * Returns a non-conflicting [File] inside [destDir] by appending ` (1)`, ` (2)`, etc.
 * before the extension if [fileName] already exists.
 */
fun getNonConflictingFile(destDir: File, fileName: String): File {
    val safeName = sanitizeSharedFileName(fileName)
    var candidate = File(destDir, safeName)
    if (!candidate.exists()) return candidate

    val dotIndex = safeName.lastIndexOf('.')
    val (base, ext) = if (dotIndex > 0) {
        safeName.substring(0, dotIndex) to safeName.substring(dotIndex)
    } else {
        safeName to ""
    }

    var counter = 1
    while (candidate.exists()) {
        candidate = File(destDir, "$base ($counter)$ext")
        counter++
    }
    return candidate
}

/**
 * Returns a non-conflicting folder [File] inside [destDir] by appending ` (1)`, ` (2)`, etc.
 * without splitting on dots (so `archive.v1` becomes `archive.v1 (1)`).
 */
fun getNonConflictingFolder(destDir: File, folderName: String): File {
    val safeName = sanitizeSharedFileName(folderName, fallbackPrefix = "folder")
    var candidate = File(destDir, safeName)
    if (!candidate.exists()) return candidate

    var counter = 1
    while (candidate.exists()) {
        candidate = File(destDir, "$safeName ($counter)")
        counter++
    }
    return candidate
}
