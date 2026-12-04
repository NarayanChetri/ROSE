package dev.narayan.rose

import android.os.StatFs
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/**
 * Checks whether [file] is a symbolic link without following it.
 */
fun isSymbolicLink(file: File): Boolean {
    return try {
        if (Files.isSymbolicLink(file.toPath())) return true
        val st = android.system.Os.lstat(file.absolutePath)
        android.system.OsConstants.S_ISLNK(st.st_mode)
    } catch (_: Throwable) {
        try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Checks whether [path] is a symbolic link without following it.
 */
fun isSymbolicLink(path: Path): Boolean {
    return try {
        if (Files.isSymbolicLink(path)) return true
        val st = android.system.Os.lstat(path.toString())
        android.system.OsConstants.S_ISLNK(st.st_mode)
    } catch (_: Throwable) {
        try {
            Files.isSymbolicLink(path)
        } catch (_: Throwable) {
            false
        }
    }
}

/**
 * Deletes [file] (and its children if it is a real directory) without following symbolic links.
 */
fun deleteRecursivelySafe(file: File): Boolean {
    return try {
        if (isSymbolicLink(file)) {
            return Files.deleteIfExists(file.toPath()) || file.delete()
        }
        var allDeleted = true
        if (file.isDirectory) {
            file.listFiles()?.forEach { child ->
                if (!deleteRecursivelySafe(child)) {
                    allDeleted = false
                }
            }
        }
        val selfDeleted = try {
            Files.deleteIfExists(file.toPath()) || !file.exists()
        } catch (_: Throwable) {
            file.delete()
        }
        allDeleted && selfDeleted
    } catch (_: Throwable) {
        false
    }
}

/**
 * Returns available bytes on the filesystem containing [targetPath] (walking up to the
 * nearest existing ancestor), or null if unavailable (e.g. cloud/SAF URI).
 */
fun getAvailableStorageBytes(targetPath: String): Long? {
    if (SafManager.isSafUri(targetPath) || targetPath.contains("://")) return null
    return try {
        var dir: File? = File(targetPath)
        while (dir != null && !dir.exists()) {
            dir = dir.parentFile
        }
        if (dir == null) return null
        StatFs(dir.absolutePath).availableBytes
    } catch (_: Throwable) {
        null
    }
}

/**
 * Returns true if [sourcePath] and [targetDirPath] are local paths on the same mounted
 * filesystem device (so a rename/move requires zero additional free space).
 */
fun isSameFilesystemDevice(sourcePath: String, targetDirPath: String): Boolean {
    if (SafManager.isSafUri(sourcePath) || SafManager.isSafUri(targetDirPath)) return false
    if (SafManager.isRestrictedPath(sourcePath) || SafManager.isRestrictedPath(targetDirPath)) return false
    return try {
        var src: File? = File(sourcePath)
        while (src != null && !src.exists()) src = src.parentFile
        var dst: File? = File(targetDirPath)
        while (dst != null && !dst.exists()) dst = dst.parentFile
        if (src == null || dst == null) return false
        android.system.Os.stat(src.absolutePath).st_dev == android.system.Os.stat(dst.absolutePath).st_dev
    } catch (_: Throwable) {
        false
    }
}
