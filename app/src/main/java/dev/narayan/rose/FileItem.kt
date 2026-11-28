package dev.narayan.rose

import androidx.compose.runtime.Immutable
import java.io.File

@Immutable
data class FileItem(
    val file: File,
    val isDirectory: Boolean,
    val name: String,
    val size: Long,
    val lastModified: Long,
    val extension: String,
    val mimeType: String? = null,
    val itemCount: Int? = null,
    val virtualZipSource: File? = null,
    // Full path of this entry inside the archive (e.g. "folder/sub/file.txt"),
    // used for zip lookups since `name` is just the display basename.
    val zipEntryPath: String? = null,
    val bucketId: String? = null,
    val thumbnailPath: String? = null,
    val isEncrypted: Boolean = false
) {
    // Secondary constructor for convenience that still does the IO hits
    constructor(file: File, itemCount: Int? = null, virtualZipSource: File? = null) : this(
        file = file,
        isDirectory = file.isDirectory,
        name = file.name,
        size = if (file.isFile) file.length() else 0,
        lastModified = file.lastModified(),
        extension = file.extension.lowercase(),
        mimeType = null,
        itemCount = itemCount,
        virtualZipSource = virtualZipSource
    )

    val fileType: FileType = when {
        isDirectory -> FileType.FOLDER
        extension == "apk" || mimeType == "application/vnd.android.package-archive" -> FileType.APK
        extension in ZIP_EXTS || mimeType in ZIP_MIMES -> FileType.ZIP
        extension == "pdf" || mimeType == "application/pdf" -> FileType.PDF
        extension in IMAGE_EXTS || mimeType?.startsWith("image/") == true || mimeType == "image/avif" -> FileType.IMAGE
        extension in VIDEO_EXTS || mimeType?.startsWith("video/") == true -> FileType.VIDEO
        extension in AUDIO_EXTS || mimeType?.startsWith("audio/") == true -> FileType.AUDIO
        extension in DOC_EXTS || mimeType?.startsWith("text/") == true || mimeType in DOC_MIMES -> FileType.DOCUMENT
        else -> FileType.OTHER
    }

    companion object {
        val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif", "avif", "avifs")
        val VIDEO_EXTS = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "3gp", "webm")
        val AUDIO_EXTS = setOf("mp3", "wav", "ogg", "flac", "m4a", "aac", "wma")
        val ZIP_EXTS = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "iso", "7-zip")
        val ZIP_MIMES = setOf(
            "application/zip", "application/x-7z-compressed", "application/x-rar-compressed",
            "application/x-tar", "application/gzip", "application/x-bzip2",
            "application/x-xz", "application/x-iso9660-image"
        )
        val DOC_EXTS = setOf(
            "txt", "md", "markdown", "doc", "docx", "xls", "xlsx", "ppt", "pptx",
            "html", "htm", "xml", "json", "yml", "yaml", "css", "js", "ts", "sh",
            "py", "csv", "ml", "cpp", "c", "h", "hpp", "cc", "cxx", "java", "kt",
            "kts", "rs", "go", "rb", "php", "swift", "lua", "sql"
        )
        val DOC_MIMES = setOf(
            "text/markdown", "text/x-markdown", "text/csv", "application/json",
            "application/xml", "application/javascript", "text/javascript",
            "application/x-sh", "application/x-yaml", "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-excel", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        )
    }
}

enum class FileType {
    FOLDER, APK, ZIP, PDF, IMAGE, VIDEO, AUDIO, DOCUMENT, OTHER
}

fun FileItem.matchesCategory(type: FileType): Boolean {
    return when (type) {
        FileType.DOCUMENT -> this.fileType == FileType.DOCUMENT || this.fileType == FileType.PDF
        FileType.IMAGE -> this.fileType == FileType.IMAGE
        FileType.VIDEO -> this.fileType == FileType.VIDEO
        FileType.AUDIO -> this.fileType == FileType.AUDIO
        FileType.APK -> this.fileType == FileType.APK
        FileType.ZIP -> this.fileType == FileType.ZIP
        else -> this.fileType == type
    }
}