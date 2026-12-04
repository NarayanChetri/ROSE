package dev.narayan.rose

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import org.json.JSONObject
import java.io.File
import java.util.*

data class RecycledItem(
    val id: String,
    val originalName: String,
    val originalPath: String,
    val deletionTime: Long,
    val size: Long,
    val isDirectory: Boolean,
    val binPath: String? = null // Path to the recycle bin containing this item
)

object RecycleBinManager {
    private const val RECYCLE_BIN_FOLDER = ".rose_recycle_bin"
    private const val METADATA_FILE = "metadata.json"
    private const val RETENTION_PERIOD_MS = 30L * 24 * 60 * 60 * 1000 // 30 days

    private val lock = Any()

    private fun shellEscape(arg: String): String {
        return "'" + arg.replace("'", "'\\''") + "'"
    }

    private fun existsInternal(file: File): Boolean {
        if (file.exists()) return true
        if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
            val clean = ShizukuManager.normalize(file.absolutePath)
            return ShizukuManager.runCommandSync("test -e ${shellEscape(clean)}") == 0
        }
        return false
    }

    private fun deleteInternal(file: File): Boolean {
        return if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
            val clean = ShizukuManager.normalize(file.absolutePath)
            ShizukuManager.runCommandSync("rm -rf ${shellEscape(clean)}") == 0
        } else {
            deleteRecursivelySafe(file)
        }
    }

    private fun mkdirsInternal(dir: File): Boolean {
        if (existsInternal(dir)) return dir.isDirectory || (ShizukuManager.isAvailable() && ShizukuManager.hasPermission())
        return if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
            val clean = ShizukuManager.normalize(dir.absolutePath)
            ShizukuManager.runCommandSync("mkdir -p ${shellEscape(clean)}") == 0
        } else {
            dir.mkdirs()
        }
    }

    private fun readTextInternal(context: Context, file: File): String? {
        try {
            if (file.exists()) return file.readText()
        } catch (e: Exception) {}

        if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
            return try {
                val clean = ShizukuManager.normalize(file.absolutePath)
                val process = ShizukuManager.newProcess(arrayOf("sh", "-c", "cat ${shellEscape(clean)}"), null, null)
                val text = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() == 0) text else null
            } catch (e: Exception) { null }
        }
        return null
    }

    private fun writeTextInternal(context: Context, file: File, text: String): Boolean {
        // Write atomically: write to a temp file first, then rename/move it
        // over the destination. `loadMetadata()` treats any parse failure as
        // "no items", so a metadata.json left half-written by a process death
        // mid-write used to be able to silently make the whole recycle bin
        // look empty, even though the underlying recycled files were still
        // on disk. Renaming a fully-written temp file avoids ever exposing a
        // torn write.
        try {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) parent.mkdirs()
            val tempFile = File(parent, "${file.name}.tmp-${UUID.randomUUID()}")
            tempFile.writeText(text)
            if (tempFile.renameTo(file)) return true
            // renameTo can fail on some filesystem/provider edge cases even
            // within the same directory - fall back to a direct write and
            // clean up the leftover temp file either way.
            return try {
                file.writeText(text)
                true
            } finally {
                tempFile.delete()
            }
        } catch (e: Exception) {
            // Direct java.io write failed (e.g. a restricted path Shizuku
            // has to handle) - fall back to a Shizuku-mediated atomic write:
            // write the full content to a temp file in our own cache dir,
            // then `mv` it into place in one shell operation.
            if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
                val tempFile = File(context.cacheDir, "rose_meta_tmp_${UUID.randomUUID()}.json")
                return try {
                    tempFile.writeText(text)
                    val cleanTemp = ShizukuManager.normalize(tempFile.absolutePath)
                    val cleanDest = ShizukuManager.normalize(file.absolutePath)
                    val success = ShizukuManager.runCommandSync(
                        "mv ${shellEscape(cleanTemp)} ${shellEscape(cleanDest)}"
                    ) == 0
                    if (!success) tempFile.delete()
                    success
                } catch (e2: Exception) {
                    tempFile.delete()
                    false
                } finally {
                    if (tempFile.exists()) {
                        runCatching { tempFile.delete() }
                    }
                }
            }
        }
        return false
    }

    private fun getRecycleBinDirs(context: Context): List<File> {
        val dirs = mutableListOf<File>()

        // 1. Primary storage root - instant renameTo target
        val primary = Environment.getExternalStorageDirectory()
        dirs.add(File(primary, RECYCLE_BIN_FOLDER))

        // 2. SD Cards and other volumes - each should have its own trash at root
        // so that renameTo remains an instant same-volume operation.
        try {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as StorageManager
            sm.storageVolumes.forEach { volume ->
                if (!volume.isPrimary && volume.state == Environment.MEDIA_MOUNTED) {
                    val root = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        volume.directory
                    } else {
                        try {
                            val getPath = volume.javaClass.getMethod("getPath")
                            File(getPath.invoke(volume) as String)
                        } catch (e: Exception) { null }
                    }
                    if (root != null) {
                        dirs.add(File(root, RECYCLE_BIN_FOLDER))
                    }
                }
            }
        } catch (e: Exception) {}

        // Fallback: app-specific directories (slowest, but always writable)
        context.getExternalFilesDirs(null).forEach { baseDir ->
            if (baseDir != null) {
                val binDir = File(baseDir, RECYCLE_BIN_FOLDER)
                if (!dirs.any { it.absolutePath == binDir.absolutePath }) {
                    dirs.add(binDir)
                }
            }
        }

        dirs.forEach { mkdirsInternal(it) }
        return dirs
    }

    private fun getRecycleBinDirForFile(context: Context, file: File): File {
        val absolutePath = file.absolutePath
        val bins = getRecycleBinDirs(context)

        // Find the bin on the SAME volume as the file.
        // Use canonical-path + trailing-slash comparison to avoid false prefix
        // matches between volumes mounted at paths that share a string prefix
        // (e.g. /storage/emulated/10 vs /storage/emulated/100).
        return bins.find { bin ->
            val binRoot = try {
                bin.parentFile?.canonicalPath ?: bin.parentFile?.absolutePath ?: "???"
            } catch (_: Exception) {
                bin.parentFile?.absolutePath ?: "???"
            }
            val canonical = try { File(absolutePath).canonicalPath } catch (_: Exception) { absolutePath }
            canonical.startsWith(binRoot + "/") || canonical == binRoot
        } ?: bins.first()
    }

    private fun getMetadataFile(binDir: File): File {
        return File(binDir, METADATA_FILE)
    }

    private fun loadMetadata(context: Context, binDir: File): MutableMap<String, RecycledItem> {
        val text = readTextInternal(context, getMetadataFile(binDir)) ?: return mutableMapOf()

        return try {
            val json = JSONObject(text)
            val map = mutableMapOf<String, RecycledItem>()
            json.keys().forEach { id ->
                val obj = json.getJSONObject(id)
                map[id] = RecycledItem(
                    id = id,
                    originalName = obj.getString("name"),
                    originalPath = obj.getString("path"),
                    deletionTime = obj.getLong("time"),
                    size = obj.optLong("size", 0L),
                    isDirectory = obj.optBoolean("isDir", false),
                    binPath = binDir.absolutePath
                )
            }
            map
        } catch (e: Exception) {
            mutableMapOf()
        }
    }

    private fun saveMetadata(context: Context, binDir: File, metadata: Map<String, RecycledItem>): Boolean {
        val json = JSONObject()
        metadata.forEach { (id, item) ->
            val obj = JSONObject().apply {
                put("name", item.originalName)
                put("path", item.originalPath)
                put("time", item.deletionTime)
                put("size", item.size)
                put("isDir", item.isDirectory)
            }
            json.put(id, obj)
        }
        return writeTextInternal(context, getMetadataFile(binDir), json.toString())
    }

    fun getRecycledFile(context: Context, item: RecycledItem): File {
        val binDir = if (item.binPath != null) File(item.binPath) else getRecycleBinDirs(context).first()
        return File(binDir, item.id)
    }

    fun recycle(context: Context, file: File, onProgress: ((Long, Long) -> Unit)? = null): Boolean {
        val path = file.absolutePath
        val isRestricted = SafManager.isRestrictedPath(path)
        val exists = if (isRestricted) {
            if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
                val clean = ShizukuManager.normalize(path)
                ShizukuManager.runCommandSync("[ -e ${shellEscape(clean)} ]") == 0
            } else {
                SafManager.exists(context, path)
            }
        } else {
            file.exists()
        }
        if (!exists) return false

        val isDir = if (isRestricted) {
            if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
                val clean = ShizukuManager.normalize(path)
                ShizukuManager.runCommandSync("[ -d ${shellEscape(clean)} ]") == 0
            } else {
                SafManager.isDirectory(context, path)
            }
        } else {
            file.isDirectory
        }

        val extension = file.extension
        val uuid = UUID.randomUUID().toString()
        val fileName = if (extension.isNotEmpty() && !isDir) "$uuid.$extension" else uuid
        val recycleBinDir = getRecycleBinDirForFile(context, file)
        val destination = File(recycleBinDir, fileName)

        return try {
            val isLink = !isRestricted && isSymbolicLink(file)
            val size = if (isDir || isLink) 0L else {
                if (isRestricted) {
                    SafManager.getReliableSize(context, path).coerceAtLeast(0L)
                } else {
                    file.length()
                }
            }
            val item = RecycledItem(
                id = fileName,
                originalName = file.name,
                originalPath = file.absolutePath,
                deletionTime = System.currentTimeMillis(),
                size = size,
                isDirectory = isDir && !isLink,
                binPath = recycleBinDir.absolutePath
            )

            // Write metadata before moving the file so a metadata persistence failure
            // never leaves the file silently orphaned inside the bin.
            val metadataSaved = synchronized(lock) {
                val metadata = loadMetadata(context, recycleBinDir)
                metadata[fileName] = item
                saveMetadata(context, recycleBinDir, metadata)
            }
            if (!metadataSaved) {
                return false
            }

            // Priority 1: Shizuku move (Super fast, bypasses most restrictions)
            val moved = if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
                val cleanSrc = ShizukuManager.normalize(file.absolutePath)
                val cleanDest = ShizukuManager.normalize(destination.absolutePath)
                ShizukuManager.runCommandSync("mv ${shellEscape(cleanSrc)} ${shellEscape(cleanDest)}") == 0
            } else {
                false
            }

            if (moved || file.renameTo(destination)) {
                true
            } else if (isLink) {
                // Symlink rename failed (e.g. cross-volume); roll back metadata and fail safely
                synchronized(lock) {
                    val metadata = loadMetadata(context, recycleBinDir)
                    metadata.remove(fileName)
                    saveMetadata(context, recycleBinDir, metadata)
                }
                false
            } else {
                // Fallback for cross-volume move: copy to a staging .tmp name first,
                // then rename to destination before deleting source.
                var totalSize = 0L
                fun fastScan(f: File) {
                    if (isSymbolicLink(f)) return
                    if (f.isFile) totalSize += f.length()
                    else if (f.isDirectory) f.listFiles()?.forEach { fastScan(it) }
                }
                fastScan(file)

                val stagingDest = File(recycleBinDir, "$fileName.tmp")
                if (stagingDest.exists()) deleteRecursivelySafe(stagingDest)

                var bytesCopied = 0L
                val copied = if (file.isDirectory) {
                    copyRecursivelyWithProgress(file, stagingDest) { copiedBytes ->
                        bytesCopied += copiedBytes
                        onProgress?.invoke(bytesCopied, totalSize)
                    }
                } else {
                    copyWithProgress(file, stagingDest, onProgress)
                }

                val committed = copied && stagingDest.renameTo(destination)
                val success = if (committed) {
                    deleteInternal(file)
                } else {
                    deleteRecursivelySafe(stagingDest)
                    false
                }

                if (!success) {
                    synchronized(lock) {
                        val metadata = loadMetadata(context, recycleBinDir)
                        metadata.remove(fileName)
                        saveMetadata(context, recycleBinDir, metadata)
                    }
                }
                success
            }
        } catch (e: Exception) {
            false
        }
    }


    private fun copyWithProgress(source: File, target: File, onProgress: ((Long, Long) -> Unit)?): Boolean {
        return try {
            val totalBytes = source.length()
            var bytesCopied = 0L
            source.inputStream().use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(8192 * 4)
                    var bytesRead: Int
                    while (input.read(buffer).also { bytesRead = it } >= 0) {
                        output.write(buffer, 0, bytesRead)
                        bytesCopied += bytesRead
                        onProgress?.invoke(bytesCopied, totalBytes)
                    }
                }
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    private var lastCleanupTime = 0L

    fun listItems(context: Context): List<RecycledItem> {
        val now = System.currentTimeMillis()
        if (now - lastCleanupTime > 10 * 60 * 1000L) {
            lastCleanupTime = now
            cleanupExpired(context)
        }
        val allItems = mutableListOf<RecycledItem>()
        getRecycleBinDirs(context).forEach { binDir ->
            synchronized(lock) {
                val metadata = loadMetadata(context, binDir)
                adoptOrphanedBinFiles(context, binDir, metadata)
                allItems.addAll(metadata.values)
            }
        }
        return allItems.sortedByDescending { it.deletionTime }
    }

    private fun adoptOrphanedBinFiles(
        context: Context,
        binDir: File,
        metadata: MutableMap<String, RecycledItem>
    ) {
        val entries = try { binDir.listFiles() } catch (_: Exception) { null } ?: return
        var modified = false
        val baseDir = binDir.parentFile ?: Environment.getExternalStorageDirectory()
        for (entry in entries) {
            val name = entry.name
            if (name == METADATA_FILE ||
                name.startsWith("${METADATA_FILE}.tmp") ||
                name.endsWith(".tmp") ||
                metadata.containsKey(name)
            ) {
                continue
            }
            val isDir = !isSymbolicLink(entry) && entry.isDirectory
            metadata[name] = RecycledItem(
                id = name,
                originalName = name,
                originalPath = File(baseDir, name).absolutePath,
                deletionTime = entry.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
                size = if (isDir) 0L else entry.length(),
                isDirectory = isDir,
                binPath = binDir.absolutePath
            )
            modified = true
        }
        if (modified) {
            saveMetadata(context, binDir, metadata)
        }
    }

    private fun getNonConflictingTarget(file: File): File {
        if (!existsInternal(file)) return file
        val parent = file.parentFile ?: return file
        val name = file.name
        val dotIndex = name.lastIndexOf('.')
        val base = if (dotIndex > 0) name.substring(0, dotIndex) else name
        val ext = if (dotIndex > 0) name.substring(dotIndex) else ""
        var counter = 1
        while (true) {
            val candidate = File(parent, "$base ($counter)$ext")
            if (!existsInternal(candidate)) {
                return candidate
            }
            counter++
        }
    }

    fun restore(context: Context, item: RecycledItem, onProgress: ((Long, Long) -> Unit)? = null): Boolean {
        val binDir = if (item.binPath != null) File(item.binPath) else {
            // Fallback: search all bins if binPath is missing
            getRecycleBinDirs(context).find { existsInternal(File(it, item.id)) }
        } ?: return false

        val recycledFile = File(binDir, item.id)
        if (!existsInternal(recycledFile)) {
            synchronized(lock) {
                val metadata = loadMetadata(context, binDir)
                metadata.remove(item.id)
                saveMetadata(context, binDir, metadata)
            }
            return false
        }

        val originalFile = File(item.originalPath)
        val targetFile = getNonConflictingTarget(originalFile)
        targetFile.parentFile?.let { mkdirsInternal(it) }

        return try {
            // Priority 1: Shizuku move (Instant and reliable)
            val moved = if (ShizukuManager.isAvailable() && ShizukuManager.hasPermission()) {
                val cleanSrc = ShizukuManager.normalize(recycledFile.absolutePath)
                val cleanDest = ShizukuManager.normalize(targetFile.absolutePath)
                ShizukuManager.runCommandSync("mv ${shellEscape(cleanSrc)} ${shellEscape(cleanDest)}") == 0
            } else {
                false
            }

            if (moved || recycledFile.renameTo(targetFile)) {
                var success = false
                synchronized(lock) {
                    val metadata = loadMetadata(context, binDir)
                    metadata.remove(item.id)
                    success = saveMetadata(context, binDir, metadata)
                }
                success
            } else {
                // Fallback for cross-volume move: stage in a .tmp name and rename on success
                var totalSize = 0L

                fun fastScan(f: File) {
                    if (isSymbolicLink(f)) return
                    if (f.isFile) totalSize += f.length()
                    else if (f.isDirectory) f.listFiles()?.forEach { fastScan(it) }
                }
                fastScan(recycledFile)

                val parentDir = targetFile.parentFile ?: binDir
                val stagingTarget = File(parentDir, ".${targetFile.name}.${UUID.randomUUID()}.tmp")
                if (stagingTarget.exists()) deleteRecursivelySafe(stagingTarget)

                var bytesCopied = 0L
                val copied = if (!isSymbolicLink(recycledFile) && recycledFile.isDirectory) {
                    copyRecursivelyWithProgress(recycledFile, stagingTarget) { copiedBytes ->
                        bytesCopied += copiedBytes
                        onProgress?.invoke(bytesCopied, totalSize)
                    }
                } else {
                    copyWithProgress(recycledFile, stagingTarget, onProgress)
                }

                var success = if (copied && stagingTarget.renameTo(targetFile)) {
                    deleteInternal(recycledFile)
                } else {
                    deleteRecursivelySafe(stagingTarget)
                    false
                }

                if (success) {
                    synchronized(lock) {
                        val metadata = loadMetadata(context, binDir)
                        metadata.remove(item.id)
                        if (!saveMetadata(context, binDir, metadata)) {
                            success = false
                        }
                    }
                }
                success
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun copyRecursivelyWithProgress(source: File, target: File, onProgress: (Long) -> Unit): Boolean {
        if (isSymbolicLink(source)) {
            return false
        }
        if (source.isDirectory) {
            if (!target.exists() && !target.mkdirs()) return false
            source.listFiles()?.forEach { child ->
                if (isSymbolicLink(child)) return@forEach
                if (!copyRecursivelyWithProgress(child, File(target, child.name), onProgress)) return false
            }
            return true
        } else {
            return try {
                source.inputStream().use { input ->
                    target.outputStream().use { output ->
                        val buffer = ByteArray(8192 * 4)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } >= 0) {
                            output.write(buffer, 0, bytesRead)
                            onProgress(bytesRead.toLong())
                        }
                    }
                }
                true
            } catch (e: Exception) {
                false
            }
        }
    }

    fun deletePermanently(context: Context, item: RecycledItem): Boolean {
        val binDir = if (item.binPath != null) File(item.binPath) else {
            getRecycleBinDirs(context).find { existsInternal(File(it, item.id)) }
        } ?: return false

        val recycledFile = File(binDir, item.id)
        val deleted = deleteInternal(recycledFile)

        if (deleted || !existsInternal(recycledFile)) {
            synchronized(lock) {
                val metadata = loadMetadata(context, binDir)
                metadata.remove(item.id)
                saveMetadata(context, binDir, metadata)
            }
            return true
        }
        return false
    }

    fun emptyBin(context: Context) {
        getRecycleBinDirs(context).forEach { binDir ->
            synchronized(lock) {
                deleteInternal(binDir)
                mkdirsInternal(binDir)
                saveMetadata(context, binDir, emptyMap())
            }
        }
    }

    private fun cleanupExpired(context: Context) {
        val now = System.currentTimeMillis()
        getRecycleBinDirs(context).forEach { binDir ->
            // The whole read-modify-write cycle (load metadata, decide what's
            // expired, delete those files, write the pruned metadata back)
            // must happen under the same lock used by recycle()/restore()/
            // deletePermanently(). Previously this ran unlocked: a recycle()
            // finishing in between this method's load and its later save
            // could have its brand-new metadata entry silently overwritten
            // and lost, since save always replaces the whole file.
            synchronized(lock) {
                val metadata = loadMetadata(context, binDir)
                val toRemove = mutableListOf<String>()

                metadata.forEach { (id, item) ->
                    if (now - item.deletionTime > RETENTION_PERIOD_MS) {
                        val file = File(binDir, id)
                        if (existsInternal(file)) {
                            deleteInternal(file)
                        }
                        toRemove.add(id)
                    }
                }

                if (toRemove.isNotEmpty()) {
                    toRemove.forEach { metadata.remove(it) }
                    saveMetadata(context, binDir, metadata)
                }
            }
        }
    }
}