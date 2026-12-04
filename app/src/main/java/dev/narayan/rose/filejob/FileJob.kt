package dev.narayan.rose.filejob

import android.content.Context
import android.net.Uri
import dev.narayan.rose.CompressSource
import dev.narayan.rose.SafManager
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.UUID

sealed class FileJobType {
    data class Copy(val sources: List<SourcePath>, val targetDir: Path) : FileJobType()
    data class Move(val sources: List<SourcePath>, val targetDir: Path) : FileJobType()
    data class Delete(val targets: List<Path>) : FileJobType()
    data class Download(val source: SourcePath, val targetFile: Path) : FileJobType()
    data class Recycle(val sources: List<SourcePath>) : FileJobType()
    data class Restore(val sources: List<SourcePath>) : FileJobType()
    data class Extract(val source: Path, val targetDir: Path, val entries: List<String>? = null, val passphrase: String? = null) : FileJobType()
    data class Compress(val sources: List<SourcePath>, val targetFile: Path, val passphrase: String? = null) : FileJobType()
}

data class SourcePath(
    val path: String,
    val displayName: String
)

data class FileJob(
    val id: String = UUID.randomUUID().toString(),
    val type: FileJobType,
    @Volatile var totalItems: Int,
    @Volatile var processedItems: Int = 0,
    @Volatile var currentFileName: String = "",
    val completedPaths: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf()),
    val createdPaths: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf()),
    val failedItems: MutableList<FileOperationError> = java.util.Collections.synchronizedList(mutableListOf()),
    @Volatile var progress: Float = 0f, // 0.0 to 1.0
    @Volatile var totalBytes: Long = 0L,
    @Volatile var processedBytes: Long = 0L,
    @Volatile var isPaused: Boolean = false,
    // True while we don't yet know totalBytes (e.g. a cloud provider that
    // hasn't reported a size) - UI should show a spinner, not a stuck 0%.
    @Volatile var isIndeterminate: Boolean = false,
    // Wall-clock time the job was created. Only ever set once, on the
    // original construction - job.copy() (used by JobManager on every
    // update) carries the existing value forward instead of re-stamping
    // "now" each time, so elapsed-time/speed math in the UI stays correct
    // across the job's whole lifetime instead of resetting on every tick.
    val startTime: Long = System.currentTimeMillis()
)

/**
 * Runs copy/move/delete jobs. Paths under Android/data or Android/obb cannot
 * be touched with java.nio.file.Files (the OS blocks it even with
 * MANAGE_EXTERNAL_STORAGE) so those are routed through SafManager's
 * DocumentFile/ContentResolver based operations instead. Everything else
 * uses the fast, direct NIO path as before.
 */
@Suppress("NewApi")
object FileOperationRunner {

    fun execute(context: Context, job: FileJob, onProgress: (FileJob) -> Unit, onFinished: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        Thread {
            // MediaStore never learns about files this app writes/moves/deletes
            // directly on disk unless we tell it to rescan - without this,
            // copied/moved files silently don't show up in Recent, no matter
            // how many times the folder itself is refreshed.
            val touchedPaths = mutableListOf<String>()
            try {
                JobManager.updateJob(job)
                when (val type = job.type) {
                    is FileJobType.Copy -> {
                        val directBytes = calculateDirectFilesTotalSize(appContext, type.sources)
                        val availBytes = dev.narayan.rose.getAvailableStorageBytes(type.targetDir.toString())
                        if (directBytes != null && availBytes != null && directBytes > availBytes) {
                            throw java.io.IOException(appContext.getString(dev.narayan.rose.R.string.dialog_reason_storage_full))
                        }
                        if (directBytes != null) {
                            job.totalBytes = directBytes
                            job.totalItems = type.sources.size
                            job.processedBytes = 0L
                            job.isIndeterminate = false
                        } else {
                            job.totalBytes = 0L
                            job.totalItems = type.sources.size
                            job.processedBytes = 0L
                            job.isIndeterminate = true
                            startAsyncBatchStatsCalculation(appContext, type.sources, job, type.targetDir.toString())
                        }

                        val conflictSession = ConflictSession(
                            jobId = job.id,
                            operationLabel = appContext.getString(dev.narayan.rose.R.string.job_op_copy)
                        )

                        type.sources.forEach { source ->
                            if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")

                            val sourceIsDir = isDirectory(appContext, source.path)
                            if (sourceIsDir && SafManager.isSubdirectoryOrSame(type.targetDir.toString(), source.path)) {
                                throw IllegalArgumentException("Cannot copy a directory into itself or its subdirectories: ${source.displayName}")
                            }

                            job.currentFileName = source.displayName
                            onProgress(job)
                            JobManager.updateJob(job)

                            val resolved = resolveTargetWithConflict(
                                context = appContext,
                                targetDir = type.targetDir,
                                displayName = source.displayName,
                                sourcePath = source.path,
                                knownIsDir = sourceIsDir,
                                knownSize = null,
                                isCopy = true,
                                conflictSession = conflictSession,
                                job = job,
                                onProgress = {
                                    onProgress(it)
                                    JobManager.updateJob(it)
                                }
                            )
                            if (resolved.skip) {
                                return@forEach
                            }

                            val target = resolved.target
                            synchronized(job.createdPaths) {
                                job.createdPaths.add(target.toString())
                            }
                            val success = copyRecursive(
                                context = appContext,
                                sourcePath = source.path,
                                target = target,
                                job = job,
                                knownIsDir = sourceIsDir,
                                conflictSession = conflictSession,
                                checkChildConflicts = resolved.existingAlreadyDir
                            ) {
                                onProgress(it)
                                JobManager.updateJob(it)
                            }
                            if (!success && job.failedItems.isEmpty()) {
                                if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                                throw Exception("Failed to copy ${source.displayName}. Check if storage is full or access is denied.")
                            }
                            touchedPaths.add(target.toString())
                        }
                    }
                    is FileJobType.Move -> {
                        val targetDirStr = type.targetDir.toString()
                        val hasCrossVolume = type.sources.any { !dev.narayan.rose.isSameFilesystemDevice(it.path, targetDirStr) }
                        val directBytes = calculateDirectFilesTotalSize(appContext, type.sources)
                        val availBytes = if (hasCrossVolume) dev.narayan.rose.getAvailableStorageBytes(targetDirStr) else null
                        if (hasCrossVolume && directBytes != null && availBytes != null && directBytes > availBytes) {
                            throw java.io.IOException(appContext.getString(dev.narayan.rose.R.string.dialog_reason_storage_full))
                        }
                        if (directBytes != null) {
                            job.totalBytes = directBytes
                            job.totalItems = type.sources.size
                            job.processedBytes = 0L
                            job.isIndeterminate = false
                        } else {
                            job.totalBytes = 0L
                            job.totalItems = type.sources.size
                            job.processedBytes = 0L
                            job.isIndeterminate = true
                            startAsyncBatchStatsCalculation(appContext, type.sources, job, if (hasCrossVolume) targetDirStr else null)
                        }

                        val conflictSession = ConflictSession(
                            jobId = job.id,
                            operationLabel = appContext.getString(dev.narayan.rose.R.string.job_op_move)
                        )

                        type.sources.forEach { source ->
                            if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")

                            val sourceIsDir = isDirectory(appContext, source.path)
                            if (sourceIsDir && SafManager.isSubdirectoryOrSame(type.targetDir.toString(), source.path)) {
                                throw IllegalArgumentException("Cannot move a directory into itself or its subdirectories: ${source.displayName}")
                            }

                            job.currentFileName = source.displayName
                            onProgress(job)
                            JobManager.updateJob(job)

                            val resolved = resolveTargetWithConflict(
                                context = appContext,
                                targetDir = type.targetDir,
                                displayName = source.displayName,
                                sourcePath = source.path,
                                knownIsDir = sourceIsDir,
                                knownSize = null,
                                isCopy = false,
                                conflictSession = conflictSession,
                                job = job,
                                onProgress = {
                                    onProgress(it)
                                    JobManager.updateJob(it)
                                }
                            )
                            if (resolved.skip) {
                                return@forEach
                            }

                            val target = resolved.target

                            // If same file, skip
                            if (source.path == target.toString() || SafManager.isSamePath(source.path, target.toString())) {
                                job.processedItems++
                                return@forEach
                            }

                            synchronized(job.createdPaths) {
                                job.createdPaths.add(target.toString())
                            }

                            val success = moveRecursive(
                                context = appContext,
                                sourcePath = source.path,
                                target = target,
                                job = job,
                                conflictSession = conflictSession,
                                checkChildConflicts = resolved.existingAlreadyDir
                            ) {
                                onProgress(it)
                                JobManager.updateJob(it)
                            }
                            if (!success && job.failedItems.isEmpty()) {
                                if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                                throw Exception("Failed to move ${source.displayName}. Make sure Shizuku is authorized and target is writable.")
                            }
                            touchedPaths.add(source.path)
                            touchedPaths.add(target.toString())
                        }
                    }
                    is FileJobType.Delete -> {
                        // Priority 0: Root manager delete (Super fast, superuser privileges)
                        val isAnyRoot = type.targets.any { it.toString() == "/" || dev.narayan.rose.RootManager.isRootPath(it.toString()) }
                        if (isAnyRoot && dev.narayan.rose.RootManager.isRootAvailable()) {
                            val failedTargets = mutableListOf<String>()
                            type.targets.forEach { target ->
                                if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                                job.currentFileName = target.fileName?.toString() ?: target.toString()
                                val clean = target.toString()
                                val success = dev.narayan.rose.RootManager.delete(clean)
                                if (success) {
                                    job.completedPaths.add(target.toString())
                                    touchedPaths.add(target.toString())
                                } else {
                                    failedTargets.add(target.toString())
                                }
                                job.processedItems++
                                job.progress = if (job.totalItems > 0) {
                                    (job.processedItems.toFloat() / job.totalItems).coerceIn(0f, 1f)
                                } else 1f
                                onProgress(job)
                                JobManager.updateJob(job)
                            }
                            if (failedTargets.isNotEmpty()) {
                                failedTargets.forEach { failedPath ->
                                    val name = java.io.File(failedPath).name
                                    synchronized(job.failedItems) {
                                        job.failedItems.add(
                                            FileOperationError(
                                                path = failedPath,
                                                fileName = name,
                                                reason = detectFailureReason(appContext, name, null, null)
                                            )
                                        )
                                    }
                                }
                            }
                            job.progress = 1f
                            onProgress(job)
                            val hasFailures = job.failedItems.isNotEmpty()
                            JobManager.completeJob(
                                job,
                                success = !hasFailures,
                                error = if (hasFailures) "Failed to delete ${failedTargets.size} item(s) with root" else null
                            )
                            onFinished(!hasFailures)
                            return@Thread
                        }

                        // Priority 1: Shizuku bulk delete (Super fast, bypasses recursive walk)
                        if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission()) {
                            // Track failures instead of assuming every `rm -rf` succeeded -
                            // a discarded non-zero exit code here used to mean the job was
                            // always reported as a full success even when a target survived
                            // (read-only mount, a locked file, a permission edge case).
                            val failedTargets = mutableListOf<String>()
                            type.targets.forEach { target ->
                                if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                                job.currentFileName = target.fileName?.toString() ?: target.toString()
                                val clean = dev.narayan.rose.ShizukuManager.normalize(target.toString())
                                val exitCode = dev.narayan.rose.ShizukuManager.runCommandSync(
                                    "rm -rf ${dev.narayan.rose.ShizukuManager.shellEscape(clean)}"
                                )
                                if (exitCode == 0) {
                                    job.completedPaths.add(target.toString())
                                    touchedPaths.add(target.toString())
                                } else {
                                    failedTargets.add(target.toString())
                                }
                                job.processedItems++
                                job.progress = if (job.totalItems > 0) {
                                    (job.processedItems.toFloat() / job.totalItems).coerceIn(0f, 1f)
                                } else 1f
                                onProgress(job)
                                JobManager.updateJob(job)
                            }

                            if (touchedPaths.isNotEmpty()) {
                                try {
                                    android.media.MediaScannerConnection.scanFile(appContext, touchedPaths.toTypedArray(), null, null)
                                } catch (e: Exception) { /* best-effort */ }
                            }

                            if (failedTargets.isNotEmpty()) {
                                failedTargets.forEach { failedPath ->
                                    val name = java.io.File(failedPath).name
                                    synchronized(job.failedItems) {
                                        job.failedItems.add(
                                            FileOperationError(
                                                path = failedPath,
                                                fileName = name,
                                                reason = detectFailureReason(appContext, name, null, null)
                                            )
                                        )
                                    }
                                }
                            }

                            job.progress = 1f
                            onProgress(job)
                            val hasFailures = job.failedItems.isNotEmpty()
                            JobManager.completeJob(
                                job,
                                success = !hasFailures,
                                error = if (hasFailures) "Failed to delete ${failedTargets.size} item(s)" else null
                            )
                            onFinished(!hasFailures)
                            return@Thread
                        }

                        // Fast pre-calculation using java.io.File
                        var totalBytes = 0L
                        var totalItems = type.targets.size

                        val firstTarget = type.targets.firstOrNull()?.toFile()
                        val shouldPreScan = type.targets.size < 5 && (firstTarget?.listFiles()?.size ?: 0) < 100

                        if (shouldPreScan) {
                            var scannedItems = 0
                            fun fastScan(file: java.io.File) {
                                scannedItems++
                                if (dev.narayan.rose.isSymbolicLink(file)) {
                                    return
                                }
                                if (file.isFile) {
                                    totalBytes += file.length()
                                } else if (file.isDirectory) {
                                    file.listFiles()?.forEach { fastScan(it) }
                                }
                            }

                            type.targets.forEach { target ->
                                fastScan(target.toFile())
                            }
                            if (scannedItems > 0) totalItems = scannedItems
                        }

                        job.totalItems = totalItems
                        job.totalBytes = totalBytes
                        job.processedItems = 0
                        job.processedBytes = 0L
                        job.isIndeterminate = false

                        type.targets.forEach { target ->
                            if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                            val success = deleteRecursive(appContext, target, job, onProgress)
                            if (success) {
                                job.completedPaths.add(target.toString())
                                touchedPaths.add(target.toString())
                            }
                        }
                        job.progress = 1f
                        onProgress(job)
                        JobManager.updateJob(job)
                    }
                    is FileJobType.Download -> {
                        if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                        // Same pre-scan as Copy/Move (batch of one here) - copyFileWithProgress
                        // no longer sets job.totalBytes itself, so this is what gives Download
                        // its size and turns on the spinner if the size can't be known upfront.
                        val stats = calculateBatchStats(appContext, listOf(type.source.path))
                        val expectedBytes = stats?.first ?: 0L
                        val availBytes = dev.narayan.rose.getAvailableStorageBytes(type.targetFile.toString())
                        if (expectedBytes > 0L && availBytes != null && expectedBytes > availBytes) {
                            throw java.io.IOException(appContext.getString(dev.narayan.rose.R.string.dialog_reason_storage_full))
                        }
                        job.totalBytes = expectedBytes
                        job.processedBytes = 0L
                        job.isIndeterminate = expectedBytes <= 0L
                        job.currentFileName = type.source.displayName
                        onProgress(job)
                        JobManager.updateJob(job)

                        val partFile = type.targetFile.resolveSibling("${type.targetFile.fileName}.part.${job.id.take(8)}")
                        val success = try {
                            copyRecursive(
                                context = appContext,
                                sourcePath = type.source.path,
                                target = partFile,
                                job = job,
                                knownIsDir = false,
                                knownSize = if (expectedBytes > 0L) expectedBytes else null
                            ) {
                                onProgress(it)
                                JobManager.updateJob(it)
                            }
                        } catch (e: Exception) {
                            try { Files.deleteIfExists(partFile) } catch (_: Exception) {}
                            throw e
                        }
                        val isCancelled = JobManager.isCancelled(job.id)
                        if (!success || isCancelled) {
                            try { Files.deleteIfExists(partFile) } catch (_: Exception) {}
                            if (isCancelled) throw java.io.InterruptedIOException("Cancelled")
                            throw Exception("Failed to download file.")
                        }
                        try {
                            type.targetFile.parent?.let { if (!Files.exists(it)) Files.createDirectories(it) }
                            Files.move(partFile, type.targetFile, StandardCopyOption.REPLACE_EXISTING)
                        } catch (e: Exception) {
                            try { Files.deleteIfExists(partFile) } catch (_: Exception) {}
                            throw e
                        }
                        job.completedPaths.add(type.source.path)
                        touchedPaths.add(type.targetFile.toString())
                    }
                    is FileJobType.Recycle -> {
                        type.sources.forEach { source ->
                            if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                            job.currentFileName = source.displayName
                            job.progress = (job.processedItems.toFloat() / job.totalItems).coerceIn(0f, 1f)
                            onProgress(job)
                            JobManager.updateJob(job)

                            val file = java.io.File(source.path)
                            val recycled = dev.narayan.rose.RecycleBinManager.recycle(appContext, file) { processed, total ->
                                if (total > 0) {
                                    val itemWeight = 1f / job.totalItems
                                    val itemProgress = processed.toFloat() / total
                                    job.progress = (job.processedItems.toFloat() / job.totalItems + itemProgress * itemWeight).coerceIn(0f, 1f)
                                    onProgress(job)
                                    JobManager.updateJob(job)
                                }
                            }
                            if (recycled) {
                                job.completedPaths.add(source.path)
                                touchedPaths.add(source.path)
                                job.processedItems++
                            } else {
                                recordFailure(
                                    appContext,
                                    job,
                                    source.path,
                                    source.displayName,
                                    detectFailureReason(appContext, source.displayName, "Failed to move to recycle bin", null),
                                    0L,
                                    onProgress
                                )
                            }
                        }
                    }
                    is FileJobType.Restore -> {
                        val metadata = dev.narayan.rose.RecycleBinManager.listItems(appContext)
                        type.sources.forEach { source ->
                            if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                            job.currentFileName = source.displayName
                            job.progress = (job.processedItems.toFloat() / job.totalItems).coerceIn(0f, 1f)
                            onProgress(job)
                            JobManager.updateJob(job)
                            val item = metadata.find { it.id == source.path } // In Restore, path is the ID in bin
                            if (item != null) {
                                val success = dev.narayan.rose.RecycleBinManager.restore(appContext, item) { processed, total ->
                                    if (total > 0) {
                                        val itemWeight = 1f / job.totalItems
                                        val itemProgress = processed.toFloat() / total
                                        job.progress = (job.processedItems.toFloat() / job.totalItems + itemProgress * itemWeight).coerceIn(0f, 1f)
                                        onProgress(job)
                                        JobManager.updateJob(job)
                                    }
                                }
                                if (success) {
                                    touchedPaths.add(item.originalPath)
                                    job.completedPaths.add(source.path)
                                }
                            }
                            job.processedItems++
                            onProgress(job)
                            JobManager.updateJob(job)
                        }
                    }
                    is FileJobType.Extract -> {
                        if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                        job.currentFileName = type.source.fileName.toString()
                        onProgress(job)
                        JobManager.updateJob(job)

                        val success = extractRecursive(appContext, type.source, type.targetDir, job) {
                            onProgress(it)
                            JobManager.updateJob(it)
                        }
                        if (!success) {
                            if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                            throw Exception("Failed to extract archive. Check if storage is full or archive is corrupted.")
                        }
                        val created = synchronized(job.createdPaths) { job.createdPaths.toList() }
                        if (created.isNotEmpty()) {
                            touchedPaths.addAll(created)
                        } else {
                            touchedPaths.add(type.targetDir.toString())
                        }
                        if (job.processedItems == 0) job.processedItems++
                    }
                    is FileJobType.Compress -> {
                        if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                        job.currentFileName = type.targetFile.fileName.toString()
                        onProgress(job)
                        JobManager.updateJob(job)

                        var lastUpdate = 0L
                        val success = compressRecursive(appContext, type.sources, type.targetFile, job) {
                            val now = System.currentTimeMillis()
                            if (now - lastUpdate > 150 || it.processedBytes == it.totalBytes) {
                                onProgress(it)
                                JobManager.updateJob(it)
                                lastUpdate = now
                            }
                        }
                        if (!success) {
                            if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                            throw Exception("Failed to create archive.")
                        }
                        synchronized(job.createdPaths) {
                            job.createdPaths.add(type.targetFile.toString())
                        }
                        touchedPaths.add(type.targetFile.toString())
                        job.processedItems++
                    }
                }
                if (touchedPaths.isNotEmpty()) {
                    try {
                        android.media.MediaScannerConnection.scanFile(appContext, touchedPaths.toTypedArray(), null, null)
                    } catch (e: Exception) { /* best-effort */ }
                }
                val isJobCancelled = JobManager.isCancelled(job.id)
                val hasFailures = job.failedItems.isNotEmpty() || isJobCancelled
                val isSuccess = !hasFailures && !isJobCancelled
                JobManager.completeJob(
                    job,
                    success = isSuccess,
                    error = if (isJobCancelled) "Cancelled" else if (hasFailures) "Some items could not be processed" else null
                )
                onFinished(isSuccess)
            } catch (e: Exception) {
                e.printStackTrace()
                JobManager.completeJob(job, success = false, error = e.message ?: e.javaClass.simpleName)
                onFinished(false)
            }
        }.start()
    }

    // -- Helpers ----------------------------------------------------------

    private fun hasInvalidFatChars(name: String): Boolean {
        // FAT/FUSE /storage/emulated/0 rejects colons (:) and * ? " < > | \
        return name.any { it == ':' || it == '*' || it == '?' || it == '"' || it == '<' || it == '>' || it == '|' || it == '\\' }
    }

    private fun detectFailureReason(context: Context, fileName: String, errorMsg: String?, exception: Throwable?): String {
        if (hasInvalidFatChars(fileName)) {
            return context.getString(dev.narayan.rose.R.string.dialog_reason_invalid_characters)
        }
        val msg = (errorMsg ?: "") + " " + (exception?.message ?: "")
        return when {
            msg.contains("invalid", ignoreCase = true) || msg.contains("EINVAL", ignoreCase = true) ->
                context.getString(dev.narayan.rose.R.string.dialog_reason_invalid_characters)
            msg.contains("space", ignoreCase = true) || msg.contains("full", ignoreCase = true) || msg.contains("ENOSPC", ignoreCase = true) ->
                context.getString(dev.narayan.rose.R.string.dialog_reason_storage_full)
            msg.contains("permission", ignoreCase = true) || msg.contains("denied", ignoreCase = true) || msg.contains("EACCES", ignoreCase = true) ->
                context.getString(dev.narayan.rose.R.string.dialog_reason_access_denied)
            else -> context.getString(dev.narayan.rose.R.string.dialog_reason_io_error)
        }
    }

    private fun recordFailure(
        context: Context,
        job: FileJob?,
        sourcePath: String,
        fileName: String,
        reason: String,
        fileSize: Long,
        onProgress: ((FileJob) -> Unit)?
    ) {
        job?.let { j ->
            synchronized(j.failedItems) {
                j.failedItems.add(FileOperationError(path = sourcePath, fileName = fileName, reason = reason))
            }
            j.processedItems++
            if (fileSize > 0L) j.processedBytes += fileSize
            if (j.totalBytes > 0L) {
                j.progress = (j.processedBytes.toFloat() / j.totalBytes).coerceIn(0f, 1f)
            }
            JobManager.updateJob(j)
            onProgress?.invoke(j)
        }
    }

    private fun calculateDirectFilesTotalSize(context: Context, sources: List<SourcePath>): Long? {
        var sum = 0L
        for (source in sources) {
            val path = source.path
            if (SafManager.isSafUri(path)) return null
            val isRestricted = SafManager.isRestrictedPath(path)
            if (!isRestricted) {
                val f = java.io.File(path)
                if (dev.narayan.rose.isSymbolicLink(f)) {
                    sum += 0L
                } else if (f.isDirectory) {
                    return null
                } else if (f.isFile) {
                    sum += f.length()
                } else {
                    return null
                }
            } else if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission()) {
                val clean = dev.narayan.rose.ShizukuManager.normalize(path)
                val isDir = dev.narayan.rose.ShizukuManager.runCommandSync(
                    "[ -d ${dev.narayan.rose.ShizukuManager.shellEscape(clean)} ]"
                ) == 0
                if (isDir) return null
                val size = dev.narayan.rose.ShizukuManager.getFileSize(clean)
                sum += size
            } else {
                if (SafManager.isDirectory(context, path)) return null
                val size = SafManager.getReliableSize(context, path)
                sum += size
            }
        }
        return sum
    }

    private fun startAsyncBatchStatsCalculation(
        context: Context,
        sources: List<SourcePath>,
        job: FileJob,
        targetDirForSpaceCheck: String? = null
    ) {
        Thread {
            try {
                var totalBytes = 0L
                var totalCount = 0
                val availBytes = targetDirForSpaceCheck?.let { dev.narayan.rose.getAvailableStorageBytes(it) }
                for (source in sources) {
                    if (JobManager.isCancelled(job.id) || JobManager.isCompleted(job.id)) return@Thread
                    val path = source.path
                    val isRestricted = SafManager.isRestrictedPath(path) || SafManager.isSafUri(path)
                    if (!isRestricted) {
                        val f = java.io.File(path)
                        if (dev.narayan.rose.isSymbolicLink(f)) {
                            totalCount++
                        } else if (f.isDirectory) {
                            fun fastDirScan(dir: java.io.File) {
                                if (JobManager.isCancelled(job.id) || JobManager.isCompleted(job.id)) return
                                dir.listFiles()?.forEach { child ->
                                    if (dev.narayan.rose.isSymbolicLink(child)) {
                                        totalCount++
                                    } else if (child.isDirectory) {
                                        fastDirScan(child)
                                    } else {
                                        totalCount++
                                        totalBytes += child.length()
                                    }
                                }
                            }
                            fastDirScan(f)
                        } else {
                            totalCount++
                            totalBytes += f.length()
                        }
                    } else if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(path)) {
                        val clean = dev.narayan.rose.ShizukuManager.normalize(path)
                        val isDir = dev.narayan.rose.ShizukuManager.runCommandSync(
                            "[ -d ${dev.narayan.rose.ShizukuManager.shellEscape(clean)} ]"
                        ) == 0
                        if (isDir) {
                            val folderSize = dev.narayan.rose.ShizukuManager.getFolderSize(clean)
                            totalBytes += folderSize
                            totalCount += 1
                        } else {
                            totalCount += 1
                            totalBytes += dev.narayan.rose.ShizukuManager.getFileSize(clean)
                        }
                    } else {
                        fun scanSaf(p: String) {
                            if (JobManager.isCancelled(job.id) || JobManager.isCompleted(job.id)) return
                            val children = SafManager.listFiles(context, p)
                            children.forEach { child ->
                                if (child.isDirectory) {
                                    scanSaf(child.file.path)
                                } else {
                                    totalCount++
                                    totalBytes += child.size
                                }
                            }
                        }
                        if (SafManager.isDirectory(context, path)) {
                            scanSaf(path)
                        } else {
                            totalCount++
                            totalBytes += SafManager.getReliableSize(context, path)
                        }
                    }
                }
                if (availBytes != null && totalBytes > availBytes && !JobManager.isCancelled(job.id) && !JobManager.isCompleted(job.id)) {
                    synchronized(job.failedItems) {
                        job.failedItems.add(
                            FileOperationError(
                                path = targetDirForSpaceCheck,
                                fileName = job.currentFileName.ifBlank { "Storage" },
                                reason = context.getString(dev.narayan.rose.R.string.dialog_reason_storage_full)
                            )
                        )
                    }
                    JobManager.cancelJob(job.id)
                    return@Thread
                }
                if (!JobManager.isCancelled(job.id) && !JobManager.isCompleted(job.id) && totalBytes > 0) {
                    job.totalBytes = totalBytes
                    if (totalCount > 0) job.totalItems = totalCount
                    job.isIndeterminate = false
                    if (job.totalBytes > 0) {
                        job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                    }
                    JobManager.updateJob(job)
                }
            } catch (ignored: Exception) {}
        }.start()
    }

    private fun isDirectory(context: Context, path: String): Boolean {
        if ((path == "/" || dev.narayan.rose.RootManager.isRootPath(path)) && dev.narayan.rose.RootManager.isRootAvailable()) {
            return dev.narayan.rose.RootManager.isDirectory(path)
        }
        val restricted = SafManager.isRestrictedPath(path)
        return if (restricted || SafManager.isSafUri(path)) {
            if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(path)) {
                val cleanSource = dev.narayan.rose.ShizukuManager.normalize(path)
                dev.narayan.rose.ShizukuManager.runCommandSync(
                    "[ -d ${dev.narayan.rose.ShizukuManager.shellEscape(cleanSource)} ]"
                ) == 0
            } else {
                SafManager.isDirectory(context, path)
            }
        } else {
            try {
                val p = Paths.get(path)
                if (dev.narayan.rose.isSymbolicLink(p)) return false
                Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            } catch (e: Exception) {
                val f = java.io.File(path)
                !dev.narayan.rose.isSymbolicLink(f) && f.isDirectory
            }
        }
    }

    private fun isSubdirectoryOrSame(childPath: String, parentPath: String): Boolean {
        return SafManager.isSubdirectoryOrSame(childPath, parentPath)
    }

    private fun checkExists(context: Context, path: String): Boolean {
        if ((path == "/" || dev.narayan.rose.RootManager.isRootPath(path)) && dev.narayan.rose.RootManager.isRootAvailable()) {
            return dev.narayan.rose.RootManager.exists(path)
        }
        return if (SafManager.isRestrictedPath(path)) {
            if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(path)) {
                dev.narayan.rose.ShizukuManager.exists(path)
            } else if (SafManager.hasPermission(context, path) && SafManager.exists(context, path)) {
                true
            } else {
                SafManager.exists(context, path)
            }
        } else {
            try {
                val f = java.io.File(path)
                f.exists() || Files.exists(Paths.get(path))
            } catch (e: Exception) {
                false
            }
        }
    }

    private data class ItemMetadata(
        val isDirectory: Boolean,
        val size: Long?,
        val lastModified: Long?
    )

    private data class ResolvedTarget(
        val target: Path,
        val skip: Boolean,
        val existingAlreadyDir: Boolean
    )

    private fun sanitizeTargetLeaf(displayName: String): String {
        val rawLeaf = displayName.replace('\\', '/').substringAfterLast('/').trim()
        return if (rawLeaf.isEmpty() || rawLeaf == "." || rawLeaf == "..") {
            "file_${System.currentTimeMillis()}"
        } else {
            rawLeaf
        }
    }

    private fun resolveChildPath(targetDir: Path, childName: String): Path {
        val targetDirStr = SafManager.normalizeSafPath(targetDir.toString())
        return if (SafManager.isSafUri(targetDirStr)) {
            Paths.get("${targetDirStr.trimEnd('/')}/$childName")
        } else {
            targetDir.resolve(childName)
        }
    }

    private fun inspectItemMetadata(context: Context, path: String, knownIsDir: Boolean? = null, knownSize: Long? = null): ItemMetadata {
        val norm = SafManager.normalizeSafPath(path)
        if ((norm == "/" || dev.narayan.rose.RootManager.isRootPath(norm)) && dev.narayan.rose.RootManager.isRootAvailable()) {
            val isDir = knownIsDir ?: dev.narayan.rose.RootManager.isDirectory(norm)
            val sz = if (isDir) null else (knownSize ?: dev.narayan.rose.RootManager.getFileSize(norm))
            return ItemMetadata(isDir, sz, null)
        }
        if (SafManager.isSafUri(norm)) {
            val doc = SafManager.getDocumentFile(context, norm)
            val isDir = knownIsDir ?: (doc?.isDirectory == true)
            val sz = if (isDir) null else (knownSize ?: doc?.length()?.takeIf { it > 0L } ?: SafManager.getReliableSize(context, norm))
            val lm = doc?.lastModified()?.takeIf { it > 0L }
            return ItemMetadata(isDir, sz, lm)
        }
        if (SafManager.isRestrictedPath(norm)) {
            if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission()) {
                val isDir = knownIsDir ?: isDirectory(context, norm)
                val sz = if (isDir) null else (knownSize ?: dev.narayan.rose.ShizukuManager.getFileSize(norm))
                return ItemMetadata(isDir, sz, null)
            }
            val doc = SafManager.getDocumentFile(context, norm)
            val isDir = knownIsDir ?: (doc?.isDirectory == true)
            val sz = if (isDir) null else (knownSize ?: doc?.length())
            val lm = doc?.lastModified()?.takeIf { it > 0L }
            return ItemMetadata(isDir, sz, lm)
        }
        val f = java.io.File(norm)
        val isLink = dev.narayan.rose.isSymbolicLink(f)
        val isDir = knownIsDir ?: (!isLink && f.isDirectory)
        val sz = if (isDir || isLink) null else (knownSize ?: f.length())
        val lm = f.lastModified().takeIf { it > 0L }
        return ItemMetadata(isDir, sz, lm)
    }

    private fun deletePathForReplace(context: Context, path: String) {
        val norm = SafManager.normalizeSafPath(path)
        if ((norm == "/" || dev.narayan.rose.RootManager.isRootPath(norm)) && dev.narayan.rose.RootManager.isRootAvailable()) {
            dev.narayan.rose.RootManager.delete(norm)
            return
        }
        if (SafManager.isSafUri(norm) || SafManager.isRestrictedPath(norm)) {
            if (!SafManager.isSafUri(norm) && dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission()) {
                val clean = dev.narayan.rose.ShizukuManager.normalize(norm)
                dev.narayan.rose.ShizukuManager.runCommandSync("rm -rf ${dev.narayan.rose.ShizukuManager.shellEscape(clean)}")
            } else {
                SafManager.delete(context, norm)
            }
            return
        }
        deletePathRecursively(Paths.get(norm))
    }

    private fun deletePathRecursively(path: Path) {
        val file = path.toFile()
        if (!dev.narayan.rose.isSymbolicLink(file) && file.isDirectory) {
            file.listFiles()?.forEach { child ->
                deletePathRecursively(child.toPath())
            }
        }
        try {
            Files.deleteIfExists(path)
        } catch (_: Exception) {
            file.delete()
        }
    }

    private fun advanceProgressForSkipped(
        context: Context,
        sourcePath: String?,
        knownIsDir: Boolean?,
        knownSize: Long?,
        job: FileJob,
        onProgress: ((FileJob) -> Unit)?
    ) {
        job.processedItems++
        val isDir = knownIsDir ?: (sourcePath != null && isDirectory(context, sourcePath))
        if (!isDir && sourcePath != null) {
            val sz = knownSize ?: inspectItemMetadata(context, sourcePath, isDir, null).size ?: 0L
            if (sz > 0L) {
                job.processedBytes += sz
            }
        }
        if (job.totalBytes > 0L) {
            job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
        } else if (job.totalItems > 0) {
            job.progress = (job.processedItems.toFloat() / job.totalItems).coerceIn(0f, 1f)
        }
        onProgress?.invoke(job)
    }

    private fun resolveTargetWithConflict(
        context: Context,
        targetDir: Path,
        displayName: String,
        sourcePath: String,
        knownIsDir: Boolean? = null,
        knownSize: Long? = null,
        isCopy: Boolean,
        conflictSession: ConflictSession,
        job: FileJob,
        onProgress: ((FileJob) -> Unit)?
    ): ResolvedTarget {
        val safeDisplayName = sanitizeTargetLeaf(displayName)
        val defaultTarget = resolveChildPath(targetDir, safeDisplayName)
        val defaultTargetStr = SafManager.normalizeSafPath(defaultTarget.toString())

        if (!isCopy && (sourcePath == defaultTargetStr || SafManager.isSamePath(sourcePath, defaultTargetStr))) {
            advanceProgressForSkipped(context, sourcePath, knownIsDir, knownSize, job, onProgress)
            return ResolvedTarget(defaultTarget, skip = true, existingAlreadyDir = false)
        }

        val targetDirStr = SafManager.normalizeSafPath(targetDir.toString())
        val isSaf = SafManager.isSafUri(targetDirStr)
        val existingSafItem = if (isSaf) {
            runCatching {
                SafManager.listFiles(context, targetDirStr).firstOrNull { it.name.equals(safeDisplayName, ignoreCase = true) }
            }.getOrNull()
        } else null

        val targetExists = if (isSaf) {
            existingSafItem != null
        } else {
            checkExists(context, defaultTargetStr)
        }

        if (!targetExists) {
            return ResolvedTarget(defaultTarget, skip = false, existingAlreadyDir = false)
        }

        val incomingMeta = inspectItemMetadata(context, sourcePath, knownIsDir, knownSize)
        val existingMeta = if (existingSafItem != null) {
            ItemMetadata(
                isDirectory = existingSafItem.isDirectory,
                size = if (existingSafItem.isDirectory) null else existingSafItem.size,
                lastModified = existingSafItem.lastModified.takeIf { it > 0L }
            )
        } else {
            inspectItemMetadata(context, defaultTargetStr)
        }

        val isSameAsSource = isCopy && (sourcePath == defaultTargetStr || SafManager.isSamePath(sourcePath, defaultTargetStr))
        val targetDirDisplay = if (isSaf) {
            targetDirStr.substringAfterLast('/').ifEmpty { targetDirStr }
        } else {
            targetDir.toString()
        }

        val action = conflictSession.resolve(
            fileName = safeDisplayName,
            targetPath = defaultTargetStr,
            targetDirDisplay = targetDirDisplay,
            incomingIsDirectory = incomingMeta.isDirectory,
            incomingSize = incomingMeta.size,
            incomingLastModified = incomingMeta.lastModified,
            existingIsDirectory = existingMeta.isDirectory,
            existingSize = existingMeta.size,
            existingLastModified = existingMeta.lastModified,
            canReplace = !isSameAsSource
        )

        return when (action) {
            ConflictAction.CANCEL -> {
                JobManager.cancelJob(job.id)
                throw java.io.InterruptedIOException("Cancelled")
            }
            ConflictAction.SKIP -> {
                advanceProgressForSkipped(context, sourcePath, incomingMeta.isDirectory, incomingMeta.size, job, onProgress)
                ResolvedTarget(defaultTarget, skip = true, existingAlreadyDir = false)
            }
            ConflictAction.KEEP_BOTH -> {
                val unique = getNonConflictingTarget(
                    context = context,
                    targetDir = targetDir,
                    displayName = safeDisplayName,
                    sourcePath = sourcePath,
                    isCopy = isCopy,
                    isDirectory = incomingMeta.isDirectory
                )
                ResolvedTarget(unique, skip = false, existingAlreadyDir = false)
            }
            ConflictAction.REPLACE -> {
                if (incomingMeta.isDirectory && existingMeta.isDirectory) {
                    ResolvedTarget(defaultTarget, skip = false, existingAlreadyDir = true)
                } else {
                    if (incomingMeta.isDirectory != existingMeta.isDirectory) {
                        val deletePath = existingSafItem?.file?.path ?: defaultTargetStr
                        deletePathForReplace(context, deletePath)
                    } else if (existingSafItem != null) {
                        deletePathForReplace(context, existingSafItem.file.path)
                    } else if (SafManager.isRestrictedPath(defaultTargetStr) &&
                        (!dev.narayan.rose.ShizukuManager.isAvailable() || !dev.narayan.rose.ShizukuManager.hasPermission())
                    ) {
                        deletePathForReplace(context, defaultTargetStr)
                    } else if (!SafManager.isRestrictedPath(defaultTargetStr) &&
                        !dev.narayan.rose.RootManager.isRootPath(defaultTargetStr) &&
                        dev.narayan.rose.isSymbolicLink(java.io.File(defaultTargetStr))
                    ) {
                        Files.deleteIfExists(defaultTarget)
                    }
                    ResolvedTarget(defaultTarget, skip = false, existingAlreadyDir = false)
                }
            }
        }
    }

    private fun getNonConflictingTarget(
        context: Context,
        targetDir: Path,
        displayName: String,
        sourcePath: String? = null,
        isCopy: Boolean = false,
        isDirectory: Boolean = false
    ): Path {
        val safeDisplayName = sanitizeTargetLeaf(displayName)
        val lastDot = if (isDirectory) -1 else safeDisplayName.lastIndexOf('.')
        val (name, ext) = if (lastDot > 0 && !safeDisplayName.startsWith(".")) {
            safeDisplayName.substring(0, lastDot) to safeDisplayName.substring(lastDot)
        } else {
            safeDisplayName to ""
        }

        val targetDirStr = SafManager.normalizeSafPath(targetDir.toString())
        val isSaf = SafManager.isSafUri(targetDirStr)

        fun resolveCandidate(candidateName: String): Path {
            return resolveChildPath(targetDir, candidateName)
        }

        val existingSafNames = if (isSaf) {
            runCatching { SafManager.listFiles(context, targetDirStr).map { it.name.lowercase() }.toSet() }.getOrNull()
        } else null

        fun existsCandidate(candidatePath: Path, candidateName: String): Boolean {
            val candidatePathStr = SafManager.normalizeSafPath(candidatePath.toString())
            return if (isSaf && existingSafNames != null) {
                candidateName.lowercase() in existingSafNames
            } else {
                checkExists(context, candidatePathStr)
            }
        }

        var target = resolveCandidate(safeDisplayName)

        // If move and target is same as source, it's a no-op
        if (!isCopy && sourcePath != null && (sourcePath == target.toString() || SafManager.isSamePath(sourcePath, target.toString()))) {
            return target
        }

        var count = 1
        val isSameAsSource = isCopy && sourcePath != null && (
            sourcePath == target.toString() || SafManager.isSamePath(sourcePath, target.toString())
        )

        if (isSameAsSource || existsCandidate(target, safeDisplayName)) {
            var candidateName = "$name ($count)$ext"
            target = resolveCandidate(candidateName)
            count++
            while (existsCandidate(target, candidateName)) {
                candidateName = "$name ($count)$ext"
                target = resolveCandidate(candidateName)
                count++
            }
        }
        return target
    }

    // -- Copy -----------------------------------------------------------

    internal data class ChildItem(
        val path: String,
        val name: String,
        val isDirectory: Boolean,
        val size: Long
    )

    private fun listChildren(context: Context, path: String): List<ChildItem> {
        if ((path == "/" || dev.narayan.rose.RootManager.isRootPath(path)) && dev.narayan.rose.RootManager.isRootAvailable()) {
            val rootFiles = dev.narayan.rose.RootManager.listFilesSync(path, showHiddenFiles = true)
            return rootFiles.map {
                ChildItem(
                    path = it.file.absolutePath,
                    name = it.name,
                    isDirectory = it.isDirectory,
                    size = if (it.isDirectory) 0L else it.size
                )
            }
        }
        val restricted = SafManager.isRestrictedPath(path) || SafManager.isSafUri(path)
        if (!restricted) {
            val f = java.io.File(path)
            if (dev.narayan.rose.isSymbolicLink(f)) return emptyList()
            val list = f.listFiles() ?: return emptyList()
            return list.map {
                val isLink = dev.narayan.rose.isSymbolicLink(it)
                val isDir = !isLink && it.isDirectory
                ChildItem(
                    path = it.path,
                    name = it.name,
                    isDirectory = isDir,
                    size = if (isDir || isLink) 0L else it.length()
                )
            }
        }

        // If Shizuku is available and has permission, list via single Shizuku stat command (~15ms)
        if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(path)) {
            val results = mutableListOf<ChildItem>()
            val cleanSource = dev.narayan.rose.ShizukuManager.normalize(path)
            val searchPrefix = if (cleanSource == "/") "" else cleanSource.trimEnd('/')
            val escapedPrefix = dev.narayan.rose.ShizukuManager.shellEscape(searchPrefix)
            val cmd = "stat -c '%F|%s|%n' $escapedPrefix/* $escapedPrefix/.[!.]* $escapedPrefix/..?* 2>/dev/null"
            try {
                val process = dev.narayan.rose.ShizukuManager.newProcess(arrayOf("sh", "-c", cmd), null, null)
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        val trimmed = line.trim()
                        if (trimmed.isEmpty()) return@forEach
                        val parts = trimmed.split('|', limit = 3)
                        if (parts.size == 3) {
                            val typeStr = parts[0]
                            val sizeStr = parts[1]
                            val fullPath = parts[2]
                            val name = fullPath.substringAfterLast('/')
                            if (name.isNotEmpty() && name != "." && name != "..") {
                                val isDir = typeStr.contains("directory", ignoreCase = true)
                                results.add(
                                    ChildItem(
                                        path = fullPath,
                                        name = name,
                                        isDirectory = isDir,
                                        size = if (isDir) 0L else (sizeStr.toLongOrNull() ?: 0L)
                                    )
                                )
                            }
                        }
                    }
                }
                process.waitFor()
            } catch (e: Exception) {
                /* fallback below */
            }
            if (results.isNotEmpty()) return results

            // Fallback with find if stat glob was empty
            try {
                val findCmd = "find $escapedPrefix -mindepth 1 -maxdepth 1 2>/dev/null"
                val findProc = dev.narayan.rose.ShizukuManager.newProcess(arrayOf("sh", "-c", findCmd), null, null)
                val paths = mutableListOf<String>()
                findProc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { l ->
                        val t = l.trim()
                        if (t.isNotEmpty()) paths.add(t)
                    }
                }
                findProc.waitFor()
                if (paths.isNotEmpty()) {
                    return paths.map { p ->
                        val name = p.substringAfterLast('/')
                        val isDir = dev.narayan.rose.ShizukuManager.runCommandSync("[ -d ${dev.narayan.rose.ShizukuManager.shellEscape(p)} ]") == 0
                        val sz = if (isDir) 0L else dev.narayan.rose.ShizukuManager.getFileSize(p)
                        ChildItem(path = p, name = name, isDirectory = isDir, size = sz)
                    }
                }
            } catch (e: Exception) {}
        }

        // SAF fallback
        return try {
            SafManager.listFiles(context, path).map {
                ChildItem(
                    path = it.file.path,
                    name = it.name,
                    isDirectory = it.isDirectory,
                    size = it.size
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun calculateBatchStats(context: Context, paths: List<String>, job: FileJob? = null): Pair<Long, Int>? {
        var totalBytes = 0L
        var totalItems = 0
        val scanLimit = 20_000

        fun scan(path: String): Boolean {
            if (job != null) {
                if (JobManager.isCancelled(job.id)) return false
                try {
                    JobManager.checkWaitIfPaused(job.id)
                } catch (e: Exception) {
                    return false
                }
            }
            totalItems++
            if (totalItems > scanLimit) return false

            val restricted = SafManager.isRestrictedPath(path) || SafManager.isSafUri(path)
            return if (restricted) {
                if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(path)) {
                    val clean = dev.narayan.rose.ShizukuManager.normalize(path)
                    val isDir = dev.narayan.rose.ShizukuManager.runCommandSync("[ -d ${dev.narayan.rose.ShizukuManager.shellEscape(clean)} ]") == 0
                    if (isDir) {
                        val folderSize = dev.narayan.rose.ShizukuManager.getFolderSize(clean)
                        totalBytes += folderSize
                        try {
                            val countProc = dev.narayan.rose.ShizukuManager.newProcess(
                                arrayOf("sh", "-c", "find ${dev.narayan.rose.ShizukuManager.shellEscape(clean)} 2>/dev/null | wc -l"),
                                null, null
                            )
                            val countStr = countProc.inputStream.bufferedReader().readText().trim()
                            countProc.waitFor()
                            val c = countStr.toIntOrNull() ?: 1
                            totalItems += (c - 1).coerceAtLeast(0)
                        } catch (e: Exception) {}
                    } else {
                        totalBytes += dev.narayan.rose.ShizukuManager.getFileSize(path)
                    }
                    true
                } else if (isDirectory(context, path)) {
                    val children = listChildren(context, path)
                    children.all { child ->
                        if (child.isDirectory) {
                            scan(child.path)
                        } else {
                            totalItems++
                            totalBytes += child.size
                            true
                        }
                    }
                } else {
                    val size = SafManager.getReliableSize(context, path)
                    totalBytes += size
                    true
                }
            } else {
                val file = java.io.File(path)
                if (dev.narayan.rose.isSymbolicLink(file)) {
                    true
                } else if (file.isDirectory) {
                    file.listFiles()?.all { scan(it.path) } ?: true
                } else {
                    totalBytes += file.length()
                    true
                }
            }
        }

        for (path in paths) {
            if (!scan(path)) return null
        }
        return totalBytes to totalItems
    }

    private fun copyChannelWithProgress(
        srcChannel: java.nio.channels.FileChannel,
        destChannel: java.nio.channels.FileChannel,
        fileSize: Long,
        job: FileJob? = null,
        onProgress: ((FileJob) -> Unit)? = null
    ) {
        val chunkSize = 4L * 1024L * 1024L // 4 MB chunks for optimal sendfile throughput
        var position = 0L
        var lastReportedPos = 0L
        var lastUpdate = 0L
        var useDirectBuffer = false
        var directBuffer: java.nio.ByteBuffer? = null

        fun reportDelta() {
            if (job == null || onProgress == null) return
            val delta = position - lastReportedPos
            if (delta <= 0) return
            job.processedBytes += delta
            lastReportedPos = position
            if (job.totalBytes > 0) {
                job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
            }
            onProgress(job)
        }

        val actualSize = if (fileSize > 0) fileSize else try { srcChannel.size() } catch (e: Exception) { 0L }

        while (actualSize <= 0L || position < actualSize) {
            if (job != null) {
                if (JobManager.isCancelled(job.id)) {
                    throw java.io.InterruptedIOException("Copy cancelled")
                }
                JobManager.checkWaitIfPaused(job.id)
            }

            val count = if (actualSize > 0) Math.min(chunkSize, actualSize - position) else chunkSize
            var bytesThisLoop = 0L

            if (!useDirectBuffer) {
                try {
                    val transferred = srcChannel.transferTo(position, count, destChannel)
                    if (transferred > 0) {
                        bytesThisLoop = transferred
                    } else {
                        // transferTo returned 0, fallback to direct buffer
                        useDirectBuffer = true
                    }
                } catch (e: Exception) {
                    useDirectBuffer = true
                }
            }

            if (useDirectBuffer) {
                if (directBuffer == null) {
                    directBuffer = java.nio.ByteBuffer.allocateDirect(4 * 1024 * 1024)
                }
                directBuffer.clear()
                if (actualSize > 0 && directBuffer.capacity() > (actualSize - position)) {
                    directBuffer.limit((actualSize - position).toInt())
                }
                val read = srcChannel.read(directBuffer, position)
                if (read <= 0) break
                directBuffer.flip()
                while (directBuffer.hasRemaining()) {
                    destChannel.write(directBuffer)
                }
                bytesThisLoop = read.toLong()
            }

            if (bytesThisLoop <= 0) break
            position += bytesThisLoop

            val now = System.currentTimeMillis()
            if (now - lastUpdate >= 100 || (actualSize > 0 && position >= actualSize)) {
                reportDelta()
                lastUpdate = now
            }
        }
        reportDelta()
    }

    private fun copyFileWithProgress(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        totalSize: Long,
        job: FileJob? = null,
        onProgress: ((FileJob) -> Unit)? = null,
        activeProcesses: List<Process> = emptyList(),
        initialBytesAlreadyReported: Long = 0L
    ) {
        try {
            input.use { inp ->
                output.use { out ->
                    val buffer = ByteArray(64 * 1024) // 64 KB buffer for smooth real-time progress and speed calculations
                    var bytesRead: Int
                    var fileBytesRead = 0L
                    var lastReportedFileBytes = initialBytesAlreadyReported
                    var lastUpdate = 0L

                    val baseProcessed = if (job != null) {
                        (job.processedBytes - initialBytesAlreadyReported).coerceAtLeast(0L)
                    } else 0L

                    fun reportDelta() {
                        if (job == null) return
                        val effectiveFileBytes = maxOf(fileBytesRead, initialBytesAlreadyReported)
                        if (effectiveFileBytes <= lastReportedFileBytes) return
                        job.processedBytes = baseProcessed + effectiveFileBytes
                        lastReportedFileBytes = effectiveFileBytes
                        if (job.totalBytes > 0) {
                            job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                        }
                        onProgress?.invoke(job)
                        JobManager.updateJob(job)
                    }

                    while (inp.read(buffer).also { bytesRead = it } != -1) {
                        if (job != null) {
                            if (JobManager.isCancelled(job.id)) {
                                activeProcesses.forEach { it.destroy() }
                                throw java.io.InterruptedIOException("Copy cancelled")
                            }
                            JobManager.checkWaitIfPaused(job.id)
                        }
                        out.write(buffer, 0, bytesRead)
                        fileBytesRead += bytesRead

                        val now = System.currentTimeMillis()
                        if (now - lastUpdate >= 100 || (totalSize > 0 && fileBytesRead >= totalSize)) {
                            reportDelta()
                            lastUpdate = now
                        }
                    }
                    out.flush()
                    if (job != null) {
                        val finalBytes = if (totalSize > 0) totalSize else fileBytesRead
                        job.processedBytes = baseProcessed + finalBytes
                        if (job.totalBytes > 0) {
                            job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                        }
                        onProgress?.invoke(job)
                        JobManager.updateJob(job)
                    }
                }
            }
        } catch (e: Exception) {
            activeProcesses.forEach { it.destroy() }
            throw e
        }
    }

    private fun copyRecursive(
        context: Context,
        sourcePath: String,
        target: Path,
        job: FileJob? = null,
        knownIsDir: Boolean? = null,
        knownSize: Long? = null,
        conflictSession: ConflictSession? = null,
        checkChildConflicts: Boolean = false,
        onProgress: ((FileJob) -> Unit)? = null
    ): Boolean {
        if (job != null) {
            if (JobManager.isCancelled(job.id)) return false
            try {
                JobManager.checkWaitIfPaused(job.id)
            } catch (e: Exception) {
                return false
            }
        }

        val targetPath = SafManager.normalizeSafPath(target.toString())
        val sourceIsDir = knownIsDir ?: isDirectory(context, sourcePath)

        if (sourceIsDir && SafManager.isSubdirectoryOrSame(targetPath, sourcePath)) {
            return false
        }

        val sourceRestricted = SafManager.isRestrictedPath(sourcePath)
        val targetRestricted = SafManager.isRestrictedPath(targetPath)

        // Never follow symlinks when copying: recreate the link if supported, or skip/fail safely.
        if (!sourceRestricted && !SafManager.isSafUri(sourcePath) && dev.narayan.rose.isSymbolicLink(java.io.File(sourcePath))) {
            return try {
                if (targetRestricted || SafManager.isSafUri(targetPath)) {
                    throw UnsupportedOperationException("Symbolic links cannot be copied to restricted/SAF storage")
                }
                target.parent?.let { if (!Files.exists(it)) Files.createDirectories(it) }
                val linkTarget = Files.readSymbolicLink(Paths.get(sourcePath))
                Files.createSymbolicLink(target, linkTarget)
                job?.let { it.processedItems++ }
                true
            } catch (e: Exception) {
                val targetName = target.fileName?.toString() ?: sourcePath.substringAfterLast('/')
                recordFailure(
                    context,
                    job,
                    sourcePath,
                    targetName,
                    "Symbolic link cannot be copied to this storage",
                    0L,
                    onProgress
                )
                false
            }
        }

        // Resolve fileSize upfront for all files before branching
        val fileSize = if (sourceIsDir) 0L else {
            knownSize ?: if (sourceRestricted || SafManager.isSafUri(sourcePath)) {
                if (sourceRestricted && dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(sourcePath)) {
                    dev.narayan.rose.ShizukuManager.getFileSize(sourcePath)
                } else {
                    SafManager.getReliableSize(context, sourcePath)
                }
            } else {
                try { Files.size(Paths.get(sourcePath)) } catch (e: Exception) { 0L }
            }
        }

        val targetFileName = target.fileName?.toString() ?: ""

        if (!sourceIsDir && fileSize > 0L) {
            val avail = dev.narayan.rose.getAvailableStorageBytes(targetPath)
            if (avail != null && fileSize > avail) {
                recordFailure(
                    context,
                    job,
                    sourcePath,
                    targetFileName,
                    context.getString(dev.narayan.rose.R.string.dialog_reason_storage_full),
                    fileSize,
                    onProgress
                )
                return false
            }
        }

        // If job totalBytes was unknown (e.g. single file where pre-scan was skipped
        // or async calculation is still running), immediately set totalBytes and switch to determinate mode.
        if (job != null && job.totalBytes == 0L && fileSize > 0L) {
            job.totalBytes = fileSize
            job.isIndeterminate = false
            JobManager.updateJob(job)
        }

        // Check for characters that cannot be written to shared storage (/storage/emulated/0)
        if (!sourceIsDir && hasInvalidFatChars(targetFileName)) {
            val reason = detectFailureReason(context, targetFileName, "Invalid characters in filename", null)
            recordFailure(context, job, sourcePath, targetFileName, reason, fileSize, onProgress)
            return false
        }

        var lastException: Exception? = null

        // -- Fast path #1: Shizuku native cp (~300 MB/s, matches CX File Explorer) --------
        // Applied for individual FILES only, and ONLY when at least one end is a restricted
        // path (Android/data, Android/obb). For unrestricted paths (e.g. Camera -> Downloads)
        // the NIO FileChannel path below gives smooth per-100ms progress updates at the same
        // speed, so there is no benefit to routing through Shizuku and losing granular progress.
        if (!sourceIsDir
            && (sourceRestricted || targetRestricted)
            && dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission()
            && !SafManager.isSafUri(sourcePath) && !SafManager.isSafUri(targetPath)) {
            val cleanSrc = dev.narayan.rose.ShizukuManager.normalize(sourcePath)
            val cleanDest = dev.narayan.rose.ShizukuManager.normalize(targetPath)
            val cpDestParent = java.io.File(cleanDest).parent
            if (cpDestParent != null) {
                val cleanParent = dev.narayan.rose.ShizukuManager.normalize(cpDestParent)
                dev.narayan.rose.ShizukuManager.runCommandSync(
                    "mkdir -p ${dev.narayan.rose.ShizukuManager.shellEscape(cleanParent)}"
                )
            }

            fun cleanTarget() {
                try {
                    val clean = dev.narayan.rose.ShizukuManager.normalize(cleanDest)
                    dev.narayan.rose.ShizukuManager.runCommandSync("rm -rf ${dev.narayan.rose.ShizukuManager.shellEscape(clean)}")
                } catch (ignored: Exception) {}
            }

            try {
                // Launch cp -f asynchronously so we can poll dest size while it runs
                val cpProcess = dev.narayan.rose.ShizukuManager.newProcess(
                    arrayOf("sh", "-c", "cp -f ${dev.narayan.rose.ShizukuManager.shellEscape(cleanSrc)} ${dev.narayan.rose.ShizukuManager.shellEscape(cleanDest)}"),
                    null, null
                )

                val isFinished = java.util.concurrent.atomic.AtomicBoolean(false)
                val exitCodeHolder = java.util.concurrent.atomic.AtomicInteger(-1)
                val errorMsgHolder = java.lang.StringBuilder()

                val waitThread = Thread {
                    try {
                        try { cpProcess.outputStream.close() } catch (ignored: Exception) {}
                        val errThread = Thread {
                            try {
                                cpProcess.errorStream.bufferedReader().useLines { lines ->
                                    lines.forEach { line ->
                                        if (errorMsgHolder.length < 1000) {
                                            errorMsgHolder.appendLine(line)
                                        }
                                    }
                                }
                            } catch (ignored: Exception) {}
                        }.apply { isDaemon = true; start() }

                        val code = cpProcess.waitFor()
                        exitCodeHolder.set(code)
                        try { errThread.join(500) } catch (ignored: Exception) {}
                    } catch (e: Exception) {
                        android.util.Log.e("FileJob", "cpProcess waiter thread error", e)
                        exitCodeHolder.set(-1)
                    } finally {
                        isFinished.set(true)
                    }
                }.apply {
                    name = "ShizukuCpWaiter-${System.currentTimeMillis()}"
                    isDaemon = true
                    start()
                }

                val bytesAtFileStart = job?.processedBytes ?: 0L
                val destFile = java.io.File(cleanDest)

                // Poll dest size while cp is running -- gives real-time byte progress & speed
                var lastPolledBytes = 0L
                while (!isFinished.get()) {
                    Thread.sleep(120)
                    if (job != null && onProgress != null) {
                        // Cancellation check: destroy the cp process, clean target, and bail
                        if (JobManager.isCancelled(job.id)) {
                            try { cpProcess.destroy() } catch (ignored: Exception) {}
                            try { waitThread.join(500) } catch (ignored: Exception) {}
                            cleanTarget()
                            return false
                        }
                        try {
                            JobManager.checkWaitIfPaused(job.id)
                        } catch (e: Exception) {
                            try { cpProcess.destroy() } catch (ignored: Exception) {}
                            try { waitThread.join(500) } catch (ignored: Exception) {}
                            cleanTarget()
                            return false
                        }

                        // Poll current destination size:
                        // 1. If not restricted, destFile.length() works directly and instantly in Java.
                        // 2. If target is restricted (Android/data or Android/obb), java.io.File.length() returns 0
                        //    due to Android 11+ UID isolation, so query Shizuku stat directly (~3ms).
                        val rawDestBytes = if (!targetRestricted) {
                            val len = destFile.length()
                            if (len > 0L) len else {
                                if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission()) {
                                    dev.narayan.rose.ShizukuManager.getFileSize(cleanDest)
                                } else len
                            }
                        } else {
                            val len = destFile.length()
                            if (len > 0L) len else {
                                dev.narayan.rose.ShizukuManager.getFileSize(cleanDest)
                            }
                        }

                        val destBytes = if (fileSize > 0L) rawDestBytes.coerceIn(0L, fileSize) else rawDestBytes
                        if (destBytes >= lastPolledBytes) {
                            lastPolledBytes = destBytes
                            job.processedBytes = bytesAtFileStart + destBytes
                            if (job.totalBytes > 0L) {
                                job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                            }
                            JobManager.updateJob(job)
                            onProgress(job)
                        }
                    }
                }

                try { waitThread.join(2000) } catch (ignored: Exception) {}
                val cpExitCode = exitCodeHolder.get()
                if (cpExitCode == 0) {
                    job?.let { j ->
                        j.processedItems++
                        // Set final bytes to exact file size
                        val finalFileBytes = if (fileSize > 0L) fileSize else {
                            if (targetRestricted) dev.narayan.rose.ShizukuManager.getFileSize(cleanDest)
                            else destFile.length()
                        }
                        j.processedBytes = bytesAtFileStart + finalFileBytes
                        if (j.totalBytes > 0L) {
                            j.progress = (j.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                        }
                        JobManager.updateJob(j)
                        onProgress?.invoke(j)
                    }
                    return true
                } else {
                    val err = errorMsgHolder.toString().trim()
                    android.util.Log.e("FileJob", "cp failed with exit code $cpExitCode: $err")
                    lastException = Exception("cp failed ($cpExitCode): $err")
                    cleanTarget()
                }
            } catch (e: Exception) {
                lastException = e
                if (job != null && JobManager.isCancelled(job.id)) {
                    cleanTarget()
                    return false
                }
                android.util.Log.e("FileJob", "Fast path cp failed with exception, falling through", e)
                cleanTarget()
            }
            // Non-zero exit or exception -- fall through to SAF / channel path below
        }

        // -- Fast path #2: Same SAF provider copyDocument (instant, no JVM data crossing) ---
        // Mirrors moveDocument() in moveRecursive(). Available on API 24+.
        // Only run when Shizuku is NOT available/permitted so Fast Path #1 handles Shizuku with full speed & animation.
        if (sourceRestricted && targetRestricted
            && (!dev.narayan.rose.ShizukuManager.isAvailable() || !dev.narayan.rose.ShizukuManager.hasPermission())
            && !SafManager.isSafUri(sourcePath) && !SafManager.isSafUri(targetPath)) {
            val targetParentForCopy = target.parent?.toString()
            if (targetParentForCopy != null) {
                val copied = SafManager.copyDocument(context, sourcePath, targetParentForCopy)
                if (copied) {
                    val expectedName = target.fileName.toString()
                    val actualSrcName = sourcePath.substringAfterLast('/')
                    if (expectedName != actualSrcName) {
                        SafManager.rename(context, "$targetParentForCopy/$actualSrcName", expectedName)
                    }
                    job?.let { j ->
                        j.processedItems++
                        if (fileSize > 0L) {
                            j.processedBytes += fileSize
                            if (j.totalBytes > 0L) {
                                j.progress = (j.processedBytes.toFloat() / j.totalBytes).coerceIn(0f, 1f)
                            }
                            JobManager.updateJob(j)
                            onProgress?.invoke(j)
                        }
                    }
                    return true
                }
            }
        }

        if (sourceIsDir) {
            val dirCreated = try {
                if (targetRestricted) {
                    if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(targetPath)) {
                        val clean = dev.narayan.rose.ShizukuManager.normalize(targetPath)
                        dev.narayan.rose.ShizukuManager.runCommandSync("mkdir -p ${dev.narayan.rose.ShizukuManager.shellEscape(clean)}") == 0
                    } else {
                        SafManager.createDirectory(context, targetPath)
                    }
                } else if (!Files.exists(target)) {
                    Files.createDirectories(target)
                    true
                } else true
            } catch (e: Exception) {
                val reason = detectFailureReason(context, targetFileName, e.message, e)
                recordFailure(context, job, sourcePath, targetFileName, reason, 0L, onProgress)
                false
            }

            if (!dirCreated) {
                return false
            }

            val children = listChildren(context, sourcePath)
            children.forEach { child ->
                if (job != null && JobManager.isCancelled(job.id)) return false
                job?.currentFileName = child.name
                if (checkChildConflicts && conflictSession != null && job != null) {
                    val resolved = resolveTargetWithConflict(
                        context = context,
                        targetDir = target,
                        displayName = child.name,
                        sourcePath = child.path,
                        knownIsDir = child.isDirectory,
                        knownSize = child.size,
                        isCopy = true,
                        conflictSession = conflictSession,
                        job = job,
                        onProgress = onProgress
                    )
                    if (resolved.skip) return@forEach
                    copyRecursive(
                        context = context,
                        sourcePath = child.path,
                        target = resolved.target,
                        job = job,
                        knownIsDir = child.isDirectory,
                        knownSize = child.size,
                        conflictSession = conflictSession,
                        checkChildConflicts = resolved.existingAlreadyDir,
                        onProgress = onProgress
                    )
                } else {
                    val childTarget = resolveChildPath(target, child.name)
                    copyRecursive(
                        context = context,
                        sourcePath = child.path,
                        target = childTarget,
                        job = job,
                        knownIsDir = child.isDirectory,
                        knownSize = child.size,
                        conflictSession = conflictSession,
                        checkChildConflicts = false,
                        onProgress = onProgress
                    )
                }
            }
            return true
        } else {
            fun cleanTarget() {
                if (targetRestricted) {
                    if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(targetPath)) {
                        val clean = dev.narayan.rose.ShizukuManager.normalize(targetPath)
                        dev.narayan.rose.ShizukuManager.runCommandSync("rm -rf ${dev.narayan.rose.ShizukuManager.shellEscape(clean)}")
                    } else {
                        SafManager.delete(context, targetPath)
                    }
                } else {
                    try { Files.deleteIfExists(target) } catch (ignored: Exception) {}
                }
            }

            // High Performance Path: FileChannel (zero-copy kernel sendfile via ParcelFileDescriptor / NIO)
            var srcChannel: java.nio.channels.FileChannel? = null
            var srcCloseable: java.io.Closeable? = null
            var destChannel: java.nio.channels.FileChannel? = null
            var destCloseable: java.io.Closeable? = null

            if (!SafManager.isSafUri(sourcePath) && !SafManager.isSafUri(targetPath)) {
                try {
                    // Open source channel
                    if (sourceRestricted) {
                        val pfd = SafManager.openFileDescriptor(context, sourcePath, "r")
                        if (pfd != null) {
                            val stream = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
                            srcCloseable = stream
                            srcChannel = stream.channel
                        }
                    } else {
                        val fis = java.io.FileInputStream(java.io.File(sourcePath))
                        srcCloseable = fis
                        srcChannel = fis.channel
                    }

                    // Open dest channel
                    if (targetRestricted) {
                        val pfd = SafManager.openFileDescriptorForNewFile(context, targetPath)
                        if (pfd != null) {
                            val stream = android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd)
                            destCloseable = stream
                            destChannel = stream.channel
                        }
                    } else {
                        target.parent?.let { if (!Files.exists(it)) Files.createDirectories(it) }
                        val fos = java.io.FileOutputStream(target.toFile())
                        destCloseable = fos
                        destChannel = fos.channel
                    }

                    if (srcChannel != null && destChannel != null) {
                        copyChannelWithProgress(srcChannel, destChannel, fileSize, job, onProgress)
                        job?.let { it.processedItems++ }
                        return true
                    }
                } catch (e: Exception) {
                    lastException = e
                    cleanTarget()
                    if (JobManager.isCancelled(job?.id ?: "")) {
                        throw java.io.InterruptedIOException("Cancelled")
                    }
                    // If channel copy failed, fall through to streaming fallback below
                } finally {
                    try { srcCloseable?.close() } catch (ignored: Exception) {}
                    try { destCloseable?.close() } catch (ignored: Exception) {}
                }
            }

            var simulatedNetworkBytes = 0L
            val cancellationSignal = android.os.CancellationSignal()
            val isCloud = SafManager.isCloudUri(sourcePath)

            // -- SAF / Root InputStream fallback --
            val input = if (isCloud && job != null) {
                val inputRef = java.util.concurrent.atomic.AtomicReference<InputStream?>()
                val isOpeningFinished = java.util.concurrent.atomic.AtomicBoolean(false)
                val openException = java.util.concurrent.atomic.AtomicReference<Exception?>()

                val openThread = Thread({
                    try {
                        val stream = SafManager.openInputStream(context, sourcePath, cancellationSignal)
                        inputRef.set(stream)
                    } catch (e: Exception) {
                        openException.set(e)
                    } finally {
                        isOpeningFinished.set(true)
                    }
                }, "CloudStreamOpener-${job.id}").apply {
                    isDaemon = true
                    start()
                }

                val initialRx = android.net.TrafficStats.getTotalRxBytes()
                val hasTrafficStats = initialRx != android.net.TrafficStats.UNSUPPORTED.toLong()
                val baseProcessedBytes = job.processedBytes

                while (!isOpeningFinished.get()) {
                    Thread.sleep(120)

                    if (JobManager.isCancelled(job.id)) {
                        cancellationSignal.cancel()
                        openThread.interrupt()
                        return false
                    }
                    try {
                        JobManager.checkWaitIfPaused(job.id)
                    } catch (e: Exception) {
                        cancellationSignal.cancel()
                        openThread.interrupt()
                        return false
                    }

                    if (fileSize > 0L && hasTrafficStats) {
                        val currentRx = android.net.TrafficStats.getTotalRxBytes()
                        if (currentRx >= initialRx) {
                            val netDelta = currentRx - initialRx
                            // Reserve 2% for the local copy commit; clamp strictly to file size to prevent runaway data
                            val progressBytes = netDelta.coerceIn(0L, (fileSize * 0.98).toLong())
                            if (progressBytes > simulatedNetworkBytes) {
                                simulatedNetworkBytes = progressBytes
                                job.processedBytes = baseProcessedBytes + progressBytes
                                if (job.totalBytes > 0L) {
                                    job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 0.98f)
                                }
                                JobManager.updateJob(job)
                                onProgress?.invoke(job)
                            }
                        }
                    } else if (fileSize <= 0L) {
                        // For unknown file sizes, keep job indeterminate without adding device-wide network data to processedBytes
                        if (!job.isIndeterminate) {
                            job.isIndeterminate = true
                            JobManager.updateJob(job)
                            onProgress?.invoke(job)
                        }
                    }
                }

                try { openThread.join(2000) } catch (ignored: Exception) {}
                if (openException.get() != null) {
                    lastException = openException.get()
                    null
                } else {
                    inputRef.get()
                }
            } else {
                try {
                    if ((sourcePath == "/" || dev.narayan.rose.RootManager.isRootPath(sourcePath)) && dev.narayan.rose.RootManager.isRootAvailable()) {
                        dev.narayan.rose.RootManager.openInputStream(sourcePath)
                    } else if (sourceRestricted || SafManager.isSafUri(sourcePath)) {
                        SafManager.openInputStream(context, sourcePath)
                    } else {
                        Files.newInputStream(Paths.get(sourcePath))
                    }
                } catch (e: Exception) {
                    lastException = e
                    null
                }
            }

            val output = try {
                if ((targetPath == "/" || dev.narayan.rose.RootManager.isRootPath(targetPath)) && dev.narayan.rose.RootManager.isRootAvailable()) {
                    dev.narayan.rose.RootManager.openOutputStream(targetPath)
                } else if (targetRestricted) {
                    SafManager.openOutputStreamForNewFile(context, targetPath)
                } else {
                    target.parent?.let { if (!Files.exists(it)) Files.createDirectories(it) }
                    Files.newOutputStream(target)
                }
            } catch (e: Exception) {
                lastException = e
                null
            }

            var streamCopied = false
            if (input != null && output != null) {
                streamCopied = try {
                    copyFileWithProgress(
                        input = input,
                        output = output,
                        totalSize = fileSize,
                        job = job,
                        onProgress = onProgress,
                        activeProcesses = emptyList(),
                        initialBytesAlreadyReported = simulatedNetworkBytes
                    )
                    job?.let { it.processedItems++ }
                    true
                } catch (e: Exception) {
                    lastException = e
                    cleanTarget()
                    false
                }
            } else {
                cleanTarget()
            }

            if (!streamCopied) {
                val reason = detectFailureReason(context, targetFileName, lastException?.message, lastException)
                recordFailure(context, job, sourcePath, targetFileName, reason, fileSize, onProgress)
                return false
            }
            return true
        }
    }

    // -- Move -------------------------------------------------------------

    private fun getPackageDir(path: String): String? {
        val clean = dev.narayan.rose.ShizukuManager.normalize(path)
        val markerData = "/Android/data/"
        val markerObb = "/Android/obb/"
        val marker = when {
            clean.contains(markerData) -> markerData
            clean.contains(markerObb) -> markerObb
            else -> null
        } ?: return null
        val after = clean.substringAfter(marker)
        val pkg = after.substringBefore('/')
        return if (pkg.isNotBlank()) pkg else null
    }

    private fun moveRecursive(
        context: Context,
        sourcePath: String,
        target: Path,
        job: FileJob? = null,
        conflictSession: ConflictSession? = null,
        checkChildConflicts: Boolean = false,
        onProgress: ((FileJob) -> Unit)? = null
    ): Boolean {
        if (job != null) {
            if (JobManager.isCancelled(job.id)) return false
            try {
                JobManager.checkWaitIfPaused(job.id)
            } catch (e: Exception) {
                return false
            }
        }

        val targetPath = SafManager.normalizeSafPath(target.toString())
        val sourceIsDir = isDirectory(context, sourcePath)
        if (sourceIsDir && SafManager.isSubdirectoryOrSame(targetPath, sourcePath)) {
            return false
        }

        if (sourceIsDir && (checkChildConflicts || checkExists(context, targetPath))) {
            val children = listChildren(context, sourcePath)
            var hadSkippedOrFailed = false
            children.forEach { child ->
                if (job != null && JobManager.isCancelled(job.id)) return false
                job?.currentFileName = child.name
                if (conflictSession != null && job != null) {
                    val resolved = resolveTargetWithConflict(
                        context = context,
                        targetDir = target,
                        displayName = child.name,
                        sourcePath = child.path,
                        knownIsDir = child.isDirectory,
                        knownSize = child.size,
                        isCopy = false,
                        conflictSession = conflictSession,
                        job = job,
                        onProgress = onProgress
                    )
                    if (resolved.skip) {
                        hadSkippedOrFailed = true
                        return@forEach
                    }
                    val childOk = moveRecursive(
                        context = context,
                        sourcePath = child.path,
                        target = resolved.target,
                        job = job,
                        conflictSession = conflictSession,
                        checkChildConflicts = resolved.existingAlreadyDir,
                        onProgress = onProgress
                    )
                    if (!childOk) hadSkippedOrFailed = true
                } else {
                    val childTarget = resolveChildPath(target, child.name)
                    val childOk = moveRecursive(context, child.path, childTarget, job, onProgress = onProgress)
                    if (!childOk) hadSkippedOrFailed = true
                }
            }
            if (!hadSkippedOrFailed && job?.failedItems?.isEmpty() != false && listChildren(context, sourcePath).isEmpty()) {
                deleteRecursive(context, Paths.get(sourcePath), null, null)
            }
            return true
        }

        val sourceRestricted = SafManager.isRestrictedPath(sourcePath)
        val targetRestricted = SafManager.isRestrictedPath(targetPath)

        // 1. Direct local file to direct local file -> Fast atomic filesystem move
        if (!sourceRestricted && !targetRestricted && !SafManager.isSafUri(sourcePath) && !SafManager.isSafUri(targetPath)) {
            val srcFile = java.io.File(sourcePath)
            val movedSize = if (srcFile.isFile) srcFile.length() else 0L
            return try {
                Files.move(Paths.get(sourcePath), target, StandardCopyOption.REPLACE_EXISTING)
                job?.let {
                    it.processedItems++
                    if (movedSize > 0L) it.processedBytes += movedSize
                    if (it.totalBytes > 0L) {
                        it.progress = (it.processedBytes.toFloat() / it.totalBytes).coerceIn(0f, 1f)
                    }
                    JobManager.updateJob(it)
                    onProgress?.invoke(it)
                }
                true
            } catch (e: Exception) {
                // If atomic move fails (e.g. cross filesystem boundary), fall through to copy + delete
                if (copyRecursive(context, sourcePath, target, job, onProgress = onProgress)) {
                    if (job?.failedItems?.isEmpty() != false) {
                        deleteRecursive(context, Paths.get(sourcePath), null, null)
                    } else {
                        deleteSucceededSourceItems(context, sourcePath, job)
                    }
                    true
                } else false
            }
        }

        // 2. Intra-package atomic move inside Android/data or Android/obb via Shizuku
        // On Android 11+ FUSE, atomic rename ONLY succeeds if source and destination
        // reside within the EXACT same package folder. Across different packages or
        // between Downloads and Android/data, rename() returns EXDEV.
        // For intra-package, atomic `mv` finishes in ~1ms!
        if (sourceRestricted && targetRestricted
            && dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission()
            && !SafManager.isSafUri(sourcePath) && !SafManager.isSafUri(targetPath)) {
            val srcPkg = getPackageDir(sourcePath)
            val dstPkg = getPackageDir(targetPath)
            if (srcPkg != null && dstPkg != null && srcPkg == dstPkg) {
                val cleanSrc = dev.narayan.rose.ShizukuManager.normalize(sourcePath)
                val cleanTarget = dev.narayan.rose.ShizukuManager.normalize(targetPath)
                val parent = java.io.File(cleanTarget).parent
                if (parent != null) {
                    val cleanParent = dev.narayan.rose.ShizukuManager.normalize(parent)
                    dev.narayan.rose.ShizukuManager.runCommandSync("mkdir -p ${dev.narayan.rose.ShizukuManager.shellEscape(cleanParent)}")
                }
                val isDir = dev.narayan.rose.ShizukuManager.runCommandSync("[ -d ${dev.narayan.rose.ShizukuManager.shellEscape(cleanSrc)} ]") == 0
                val movedFileSize = if (isDir) {
                    dev.narayan.rose.ShizukuManager.getFolderSize(cleanSrc)
                } else {
                    dev.narayan.rose.ShizukuManager.getFileSize(cleanSrc)
                }
                val exitCode = dev.narayan.rose.ShizukuManager.runCommandSync(
                    "mv -f ${dev.narayan.rose.ShizukuManager.shellEscape(cleanSrc)} ${dev.narayan.rose.ShizukuManager.shellEscape(cleanTarget)}"
                )
                if (exitCode == 0) {
                    job?.let {
                        it.processedItems++
                        if (movedFileSize > 0L) it.processedBytes += movedFileSize
                        if (it.totalBytes > 0L) {
                            it.progress = (it.processedBytes.toFloat() / it.totalBytes).coerceIn(0f, 1f)
                        }
                        JobManager.updateJob(it)
                        onProgress?.invoke(it)
                    }
                    return true
                }
            }
        }

        // 3. Same SAF DocumentProvider atomic move (e.g. Android/data to Android/data via DocumentsContract.moveDocument)
        // Used when Shizuku is not available.
        if (sourceRestricted && targetRestricted
            && (!dev.narayan.rose.ShizukuManager.isAvailable() || !dev.narayan.rose.ShizukuManager.hasPermission())) {
            val targetParent = target.parent?.toString()
            if (targetParent != null) {
                val moved = SafManager.moveDocument(context, sourcePath, targetParent)
                if (moved) {
                    val expectedName = target.fileName.toString()
                    val actualSrcName = sourcePath.substringAfterLast('/')
                    if (expectedName != actualSrcName) {
                        SafManager.rename(context, "$targetParent/$actualSrcName", expectedName)
                    }
                    job?.let {
                        it.processedItems++
                        val sz = SafManager.getReliableSize(context, sourcePath)
                        if (sz > 0L) it.processedBytes += sz
                        if (it.totalBytes > 0L) {
                            it.progress = (it.processedBytes.toFloat() / it.totalBytes).coerceIn(0f, 1f)
                        }
                        JobManager.updateJob(it)
                        onProgress?.invoke(it)
                    }
                    return true
                }
            }
        }

        // 4. Cross-boundary move (e.g. Downloads to Android/data, Android/data to Downloads,
        // or cross-package Android/data moves):
        // Shizuku native copy first with real-time 300 MB/s speed, smooth progress animation,
        // and full cancellation protection, then delete source without double-counting bytes.
        if (copyRecursive(context, sourcePath, target, job, onProgress = onProgress)) {
            if (job?.failedItems?.isEmpty() != false) {
                deleteRecursive(context, Paths.get(sourcePath), null, null)
            } else {
                deleteSucceededSourceItems(context, sourcePath, job)
            }
            return true
        }
        return false
    }

    // -- Delete -----------------------------------------------------------

    private fun deleteRecursive(context: Context, path: Path, job: FileJob? = null, onProgress: ((FileJob) -> Unit)? = null): Boolean {
        if (job != null) {
            if (JobManager.isCancelled(job.id)) return false
            try {
                JobManager.checkWaitIfPaused(job.id)
            } catch (e: Exception) {
                return false
            }
        }

        val pathStr = SafManager.normalizeSafPath(path.toString())
        val file = path.toFile()
        val size = if (file.isFile) file.length() else if (SafManager.isSafUri(pathStr)) SafManager.getReliableSize(context, pathStr) else 0L

        if ((pathStr == "/" || dev.narayan.rose.RootManager.isRootPath(pathStr)) && dev.narayan.rose.RootManager.isRootAvailable()) {
            val success = dev.narayan.rose.RootManager.delete(pathStr)
            if (success) {
                if (job != null && onProgress != null) {
                    job.processedBytes += size
                    job.processedItems++
                    onProgress(job)
                    JobManager.updateJob(job)
                }
                return true
            } else {
                if (job != null) {
                    recordFailure(context, job, pathStr, file.name, detectFailureReason(context, file.name, "Failed to delete with root", null), size, onProgress)
                }
                return false
            }
        }

        if (SafManager.isRestrictedPath(pathStr) || SafManager.isCloudUri(pathStr) || SafManager.isSafUri(pathStr)) {
            val success = if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(pathStr) && !SafManager.isCloudUri(pathStr)) {
                val clean = dev.narayan.rose.ShizukuManager.normalize(pathStr)
                dev.narayan.rose.ShizukuManager.runCommandSync(
                    "rm -rf ${dev.narayan.rose.ShizukuManager.shellEscape(clean)}"
                ) == 0
            } else if (SafManager.isCloudUri(pathStr) || SafManager.hasPermission(context, pathStr)) {
                SafManager.delete(context, pathStr)
            } else {
                false
            }
            if (success) {
                if (job != null && onProgress != null) {
                    job.processedBytes += size
                    job.processedItems++
                    if (!job.isIndeterminate) {
                        if (job.totalBytes > 0) {
                            job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                        } else if (job.totalItems > 0) {
                            job.progress = (job.processedItems.toFloat() / job.totalItems).coerceIn(0f, 1f)
                        }
                    }
                    onProgress(job)
                    JobManager.updateJob(job)
                }
                return true
            } else {
                if (job != null) {
                    recordFailure(context, job, pathStr, file.name, detectFailureReason(context, file.name, "Failed to delete restricted path", null), size, onProgress)
                }
                return false
            }
        }

        val isSymlink = !SafManager.isSafUri(pathStr) && dev.narayan.rose.isSymbolicLink(file)
        var allChildrenDeleted = true
        if (!isSymlink && file.isDirectory) {
            file.listFiles()?.forEach {
                val childSuccess = deleteRecursive(context, it.toPath(), job, onProgress)
                if (!childSuccess) allChildrenDeleted = false
            }
        }

        var deleted = false
        try {
            Files.delete(path)
            deleted = true
        } catch (e: Exception) {
            deleted = file.delete()
        }

        if (!deleted && (file.exists() || (SafManager.isRestrictedPath(pathStr) && SafManager.exists(context, pathStr)))) {
            if (job != null) {
                recordFailure(context, job, pathStr, file.name, detectFailureReason(context, file.name, null, null), size, onProgress)
            }
            return false
        }

        if (job != null && onProgress != null) {
            job.processedBytes += size
            job.processedItems++

            // Only update UI occasionally for large deletions to keep it super fast.
            // Pushing StateFlow updates for every file in a 10,000 file folder
            // is what makes the app feel laggy during deletion.
            val shouldUpdate = if (job.processedItems < 10) true
            else if (job.processedItems < 100) job.processedItems % 10 == 0
            else job.processedItems % 50 == 0 || job.processedItems == job.totalItems

            if (shouldUpdate) {
                job.currentFileName = path.fileName.toString()
                if (!job.isIndeterminate) {
                    if (job.totalBytes > 0) {
                        job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                    } else if (job.totalItems > 0) {
                        job.progress = (job.processedItems.toFloat() / job.totalItems).coerceIn(0f, 1f)
                    }
                }
                onProgress(job)
                JobManager.updateJob(job)
            }
        }
        return true
    }

    private fun deleteSucceededSourceItems(context: Context, sourcePath: String, job: FileJob?) {
        if (job == null) return
        val failedPaths = synchronized(job.failedItems) {
            job.failedItems.map { it.path }.toSet()
        }
        if (failedPaths.isEmpty()) {
            deleteRecursive(context, Paths.get(sourcePath), null, null)
            return
        }

        fun isOrContainsFailed(path: String): Boolean {
            val normPath = dev.narayan.rose.ShizukuManager.normalize(path)
            return failedPaths.any { failed ->
                val normFailed = dev.narayan.rose.ShizukuManager.normalize(failed)
                normFailed == normPath || normFailed.startsWith(if (normPath.endsWith("/")) normPath else "$normPath/")
            }
        }

        fun cleanSource(currentSource: String) {
            if (!isOrContainsFailed(currentSource)) {
                deleteRecursive(context, Paths.get(currentSource), null, null)
            } else if (isDirectory(context, currentSource)) {
                val children = listChildren(context, currentSource)
                children.forEach { child ->
                    cleanSource(child.path)
                }
                val remaining = listChildren(context, currentSource)
                if (remaining.isEmpty()) {
                    deleteRecursive(context, Paths.get(currentSource), null, null)
                }
            }
        }

        cleanSource(sourcePath)
    }

    private fun extractRecursive(context: Context, sourceZip: Path, targetDir: Path, job: FileJob, onProgress: (FileJob) -> Unit): Boolean {
        val createdEntries = mutableListOf<Path>()
        try {
            val file = sourceZip.toFile()

            val extractType = job.type as? FileJobType.Extract
            val entriesToExtract = extractType?.entries
            val passphrase = extractType?.passphrase
            val entries = dev.narayan.rose.ArchiveManager.readEntries(file)
            val filteredEntries = if (entriesToExtract != null) {
                entries.filter { entry ->
                    entriesToExtract.any { target ->
                        entry.name == target || entry.name.startsWith("$target/")
                    }
                }
            } else {
                entries
            }

            val declaredBytes = filteredEntries.filter { !it.isDirectory }.sumOf { it.size.coerceAtLeast(0L) }
            val availBytes = dev.narayan.rose.getAvailableStorageBytes(targetDir.toString())
            if (availBytes != null && declaredBytes > availBytes) {
                throw java.io.IOException("Not enough free storage space to extract archive")
            }

            job.totalItems = filteredEntries.size
            job.totalBytes = declaredBytes
            job.processedItems = 0
            job.processedBytes = 0L

            val conflictSession = ConflictSession(
                jobId = job.id,
                operationLabel = context.getString(dev.narayan.rose.R.string.job_op_extraction)
            )

            var effectiveTargetDir = targetDir
            if (entriesToExtract == null && Files.exists(effectiveTargetDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                val targetIsDir = Files.isDirectory(effectiveTargetDir, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                val shouldPromptFolder = if (targetIsDir) {
                    Files.list(effectiveTargetDir).use { it.findFirst().isPresent }
                } else {
                    true
                }
                if (shouldPromptFolder) {
                    val existingSize = if (targetIsDir) null else runCatching { Files.size(effectiveTargetDir) }.getOrNull()
                    val existingMtime = runCatching { Files.getLastModifiedTime(effectiveTargetDir).toMillis() }.getOrNull()
                    val action = conflictSession.resolve(
                        fileName = effectiveTargetDir.fileName?.toString() ?: file.nameWithoutExtension,
                        targetPath = effectiveTargetDir.toString(),
                        targetDirDisplay = effectiveTargetDir.parent?.toString() ?: effectiveTargetDir.toString(),
                        incomingIsDirectory = true,
                        incomingSize = declaredBytes.takeIf { it > 0L },
                        incomingLastModified = file.lastModified().takeIf { it > 0L },
                        existingIsDirectory = targetIsDir,
                        existingSize = existingSize,
                        existingLastModified = existingMtime,
                        canReplace = true
                    )
                    when (action) {
                        ConflictAction.CANCEL -> {
                            JobManager.cancelJob(job.id)
                            throw java.io.InterruptedIOException("Cancelled")
                        }
                        ConflictAction.SKIP -> {
                            job.processedItems = job.totalItems
                            job.processedBytes = job.totalBytes
                            job.progress = 1f
                            onProgress(job)
                            return true
                        }
                        ConflictAction.KEEP_BOTH -> {
                            val parentDir = effectiveTargetDir.parent?.toFile()
                            if (parentDir != null) {
                                effectiveTargetDir = dev.narayan.rose.getNonConflictingFolder(
                                    parentDir,
                                    effectiveTargetDir.fileName?.toString() ?: file.nameWithoutExtension
                                ).toPath()
                            }
                        }
                        ConflictAction.REPLACE -> {
                            if (!targetIsDir) {
                                Files.deleteIfExists(effectiveTargetDir)
                            }
                        }
                    }
                }
            }

            if (!Files.exists(effectiveTargetDir)) Files.createDirectories(effectiveTargetDir)

            val entryMetaByName = HashMap<String, dev.narayan.rose.RoseArchiveEntry>(filteredEntries.size * 2)
            filteredEntries.forEach { e ->
                val clean = e.name.trimStart('/')
                entryMetaByName[clean] = e
                entryMetaByName[clean.trimEnd('/')] = e
            }

            val targetSet = if (entriesToExtract != null) filteredEntries.map { it.name }.toSet() else null
            val archiveSize = file.length().coerceAtLeast(1L)
            var actualWrittenBytes = 0L
            val skippedDirPrefixes = mutableSetOf<String>()
            val renamedDirPrefixes = linkedMapOf<String, String>()
            val topLevelCreated = linkedSetOf<String>()

            fun remapEntryName(rawName: String): String {
                val matchingPrefix = renamedDirPrefixes.keys
                    .filter { rawName == it.trimEnd('/') || rawName.startsWith(it) }
                    .maxByOrNull { it.length }
                if (matchingPrefix == null) return rawName
                val replacement = renamedDirPrefixes[matchingPrefix] ?: return rawName
                return if (rawName == matchingPrefix.trimEnd('/')) {
                    replacement.trimEnd('/')
                } else {
                    replacement + rawName.removePrefix(matchingPrefix)
                }
            }

            dev.narayan.rose.ArchiveManager.extractAll(file, passphrase) { name, isDirectory, copyTask ->
                if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                if (targetSet != null && name !in targetSet) return@extractAll

                val cleanName = name.trimStart('/')
                val entryInfo = entryMetaByName[cleanName] ?: entryMetaByName[cleanName.trimEnd('/')]
                val entrySize = if (isDirectory) 0L else (entryInfo?.size?.coerceAtLeast(0L) ?: 0L)
                val entryMtime = entryInfo?.lastModified?.takeIf { it > 0L }

                if (skippedDirPrefixes.any { cleanName == it.trimEnd('/') || cleanName.startsWith(it) }) {
                    job.processedItems++
                    job.processedBytes += entrySize
                    if (job.totalBytes > 0L) {
                        job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                    }
                    job.currentFileName = cleanName.substringAfterLast('/')
                    onProgress(job)
                    return@extractAll
                }

                val mappedName = remapEntryName(cleanName)
                val entryFile = effectiveTargetDir.resolve(mappedName).normalize()
                if (!entryFile.startsWith(effectiveTargetDir)) return@extractAll

                if (isDirectory) {
                    if (Files.exists(entryFile, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isDirectory(entryFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    ) {
                        val existingSize = runCatching { Files.size(entryFile) }.getOrNull()
                        val existingMtime = runCatching { Files.getLastModifiedTime(entryFile).toMillis() }.getOrNull()
                        val action = conflictSession.resolve(
                            fileName = entryFile.fileName?.toString() ?: cleanName.trimEnd('/'),
                            targetPath = entryFile.toString(),
                            targetDirDisplay = entryFile.parent?.toString() ?: effectiveTargetDir.toString(),
                            incomingIsDirectory = true,
                            incomingSize = null,
                            incomingLastModified = entryMtime,
                            existingIsDirectory = false,
                            existingSize = existingSize,
                            existingLastModified = existingMtime,
                            canReplace = true
                        )
                        when (action) {
                            ConflictAction.CANCEL -> {
                                JobManager.cancelJob(job.id)
                                throw java.io.InterruptedIOException("Cancelled")
                            }
                            ConflictAction.SKIP -> {
                                skippedDirPrefixes.add(cleanName.trimEnd('/') + "/")
                                job.processedItems++
                                job.currentFileName = cleanName.substringAfterLast('/')
                                onProgress(job)
                                return@extractAll
                            }
                            ConflictAction.KEEP_BOTH -> {
                                val parentDir = entryFile.parent?.toFile() ?: effectiveTargetDir.toFile()
                                val uniqueDir = dev.narayan.rose.getNonConflictingFolder(
                                    parentDir,
                                    entryFile.fileName?.toString() ?: "folder"
                                ).toPath()
                                val oldPrefix = cleanName.trimEnd('/') + "/"
                                val newPrefix = effectiveTargetDir.relativize(uniqueDir).toString()
                                    .replace('\\', '/').trimEnd('/') + "/"
                                renamedDirPrefixes[oldPrefix] = newPrefix
                                Files.createDirectories(uniqueDir)
                                createdEntries.add(uniqueDir)
                            }
                            ConflictAction.REPLACE -> {
                                Files.deleteIfExists(entryFile)
                                Files.createDirectories(entryFile)
                                createdEntries.add(entryFile)
                            }
                        }
                    } else if (!Files.exists(entryFile)) {
                        Files.createDirectories(entryFile)
                        createdEntries.add(entryFile)
                    }
                } else {
                    if (entryFile.parent != null && !Files.exists(entryFile.parent)) {
                        Files.createDirectories(entryFile.parent)
                    }
                    var destEntryFile = entryFile
                    if (Files.exists(destEntryFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        val existingIsDir = Files.isDirectory(destEntryFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)
                        val existingSize = if (existingIsDir) null else runCatching { Files.size(destEntryFile) }.getOrNull()
                        val existingMtime = runCatching { Files.getLastModifiedTime(destEntryFile).toMillis() }.getOrNull()
                        val action = conflictSession.resolve(
                            fileName = destEntryFile.fileName?.toString() ?: cleanName.substringAfterLast('/'),
                            targetPath = destEntryFile.toString(),
                            targetDirDisplay = destEntryFile.parent?.toString() ?: effectiveTargetDir.toString(),
                            incomingIsDirectory = false,
                            incomingSize = entrySize.takeIf { it > 0L },
                            incomingLastModified = entryMtime,
                            existingIsDirectory = existingIsDir,
                            existingSize = existingSize,
                            existingLastModified = existingMtime,
                            canReplace = true
                        )
                        when (action) {
                            ConflictAction.CANCEL -> {
                                JobManager.cancelJob(job.id)
                                throw java.io.InterruptedIOException("Cancelled")
                            }
                            ConflictAction.SKIP -> {
                                job.processedItems++
                                job.processedBytes += entrySize
                                if (job.totalBytes > 0L) {
                                    job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                                }
                                job.currentFileName = cleanName.substringAfterLast('/')
                                onProgress(job)
                                return@extractAll
                            }
                            ConflictAction.KEEP_BOTH -> {
                                val parentDir = destEntryFile.parent?.toFile() ?: effectiveTargetDir.toFile()
                                destEntryFile = dev.narayan.rose.getNonConflictingFile(
                                    parentDir,
                                    destEntryFile.fileName?.toString() ?: "file"
                                ).toPath()
                            }
                            ConflictAction.REPLACE -> {
                                if (existingIsDir) {
                                    deletePathRecursively(destEntryFile)
                                } else if (dev.narayan.rose.isSymbolicLink(destEntryFile)) {
                                    Files.deleteIfExists(destEntryFile)
                                }
                            }
                        }
                    }

                    val existedBefore = Files.exists(destEntryFile)
                    if (!existedBefore) createdEntries.add(destEntryFile)
                    val topSeg = effectiveTargetDir.relativize(destEntryFile).toString()
                        .replace('\\', '/').substringBefore('/')
                    if (entriesToExtract == null) {
                        topLevelCreated.add(effectiveTargetDir.toString())
                    } else if (topSeg.isNotEmpty()) {
                        topLevelCreated.add(effectiveTargetDir.resolve(topSeg).toString())
                    }

                    Files.newOutputStream(destEntryFile).use { output ->
                        var lastProgressUpdate = 0L
                        val progressOutput = object : java.io.OutputStream() {
                            private fun checkExtractionBounds(delta: Int) {
                                actualWrittenBytes += delta
                                if (availBytes != null && actualWrittenBytes > availBytes) {
                                    throw java.io.IOException("Not enough free storage space while extracting archive")
                                }
                                if (actualWrittenBytes > 100L * 1024L * 1024L && (actualWrittenBytes / archiveSize) > 500L) {
                                    throw SecurityException("Archive decompression ratio exceeded safe limit")
                                }
                                if (declaredBytes > 0L && actualWrittenBytes > maxOf(declaredBytes * 4L, 100L * 1024L * 1024L)) {
                                    throw SecurityException("Archive extracted size far exceeds declared size")
                                }
                            }

                            override fun write(b: Int) {
                                checkExtractionBounds(1)
                                output.write(b)
                                job.processedBytes += 1
                            }
                            override fun write(b: ByteArray, off: Int, len: Int) {
                                checkExtractionBounds(len)
                                output.write(b, off, len)
                                job.processedBytes += len
                                val now = System.currentTimeMillis()
                                if (job.totalBytes > 0 && (now - lastProgressUpdate >= 100L || job.processedBytes == job.totalBytes)) {
                                    lastProgressUpdate = now
                                    job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                                    onProgress(job)
                                }
                            }
                        }
                        copyTask(progressOutput)
                    }
                }
                job.processedItems++
                job.currentFileName = cleanName.substringAfterLast('/')
                onProgress(job)
            }
            if (entriesToExtract == null && topLevelCreated.isEmpty()) {
                topLevelCreated.add(effectiveTargetDir.toString())
            }
            synchronized(job.createdPaths) {
                job.createdPaths.addAll(topLevelCreated)
            }
            job.completedPaths.addAll(topLevelCreated)
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            createdEntries.asReversed().forEach { path ->
                runCatching {
                    if (Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) ||
                        dev.narayan.rose.isSymbolicLink(path)
                    ) {
                        Files.deleteIfExists(path)
                    } else if (Files.isDirectory(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        // Only remove empty dirs created by this run
                        Files.deleteIfExists(path)
                    }
                }
            }
            if (JobManager.isCancelled(job.id)) return false
            throw e
        }
    }

    private fun openSourceInputStream(context: Context, path: String): InputStream? {
        if ((path == "/" || dev.narayan.rose.RootManager.isRootPath(path)) && dev.narayan.rose.RootManager.isRootAvailable()) {
            return try {
                dev.narayan.rose.RootManager.openInputStream(path)
            } catch (e: Exception) {
                null
            }
        }
        val restricted = SafManager.isRestrictedPath(path) || SafManager.isSafUri(path)
        if (restricted) {
            if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(path)) {
                val pfd = dev.narayan.rose.ShizukuManager.openFileDescriptor(context, path, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                if (pfd != null) {
                    return android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
                }
            }
            return SafManager.openInputStream(context, path)
        }
        return try {
            Files.newInputStream(Paths.get(path))
        } catch (e: Exception) {
            try {
                java.io.FileInputStream(path)
            } catch (e2: Exception) {
                null
            }
        }
    }

    private fun buildCompressSource(
        context: Context,
        path: String,
        entryName: String,
        knownIsDir: Boolean? = null,
        knownSize: Long? = null
    ): CompressSource {
        val isDir = knownIsDir ?: isDirectory(context, path)
        val size = if (isDir) 0L else {
            knownSize ?: if ((path == "/" || dev.narayan.rose.RootManager.isRootPath(path)) && dev.narayan.rose.RootManager.isRootAvailable()) {
                dev.narayan.rose.RootManager.getFileSize(path)
            } else if (SafManager.isRestrictedPath(path) || SafManager.isSafUri(path)) {
                if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(path)) {
                    dev.narayan.rose.ShizukuManager.getFileSize(path)
                } else {
                    SafManager.getReliableSize(context, path)
                }
            } else {
                try {
                    Files.size(Paths.get(path))
                } catch (e: Exception) {
                    java.io.File(path).length()
                }
            }
        }
        val lastModified = try {
            java.io.File(path).lastModified().takeIf { it > 0L } ?: System.currentTimeMillis()
        } catch (e: Exception) {
            System.currentTimeMillis()
        }

        return CompressSource(
            entryName = entryName,
            isDirectory = isDir,
            size = size,
            lastModified = lastModified,
            openStream = if (!isDir) {
                { openSourceInputStream(context, path) }
            } else null,
            children = if (isDir) {
                {
                    val children = listChildren(context, path)
                    children.map { child ->
                        val childEntryName = if (entryName.isEmpty()) child.name else "$entryName/${child.name}"
                        buildCompressSource(context, child.path, childEntryName, child.isDirectory, child.size)
                    }
                }
            } else null
        )
    }

    private fun transferArchiveToTarget(context: Context, tempFile: java.io.File, targetPath: String): Boolean {
        var out: OutputStream? = null
        try {
            if ((targetPath == "/" || dev.narayan.rose.RootManager.isRootPath(targetPath)) && dev.narayan.rose.RootManager.isRootAvailable()) {
                out = dev.narayan.rose.RootManager.openOutputStream(targetPath)
            } else if (SafManager.isRestrictedPath(targetPath) || SafManager.isSafUri(targetPath)) {
                if (dev.narayan.rose.ShizukuManager.isAvailable() && dev.narayan.rose.ShizukuManager.hasPermission() && !SafManager.isSafUri(targetPath)) {
                    val clean = dev.narayan.rose.ShizukuManager.normalize(targetPath)
                    val parent = java.io.File(clean).parent
                    if (parent != null) {
                        val cleanParent = dev.narayan.rose.ShizukuManager.normalize(parent)
                        dev.narayan.rose.ShizukuManager.runCommandSync("mkdir -p ${dev.narayan.rose.ShizukuManager.shellEscape(cleanParent)}")
                    }
                    val pfd = dev.narayan.rose.ShizukuManager.openFileDescriptor(
                        context,
                        clean,
                        android.os.ParcelFileDescriptor.MODE_CREATE or
                                android.os.ParcelFileDescriptor.MODE_WRITE_ONLY or
                                android.os.ParcelFileDescriptor.MODE_TRUNCATE
                    )
                    if (pfd != null) {
                        out = android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd)
                    }
                }
                if (out == null) {
                    out = SafManager.openOutputStreamForNewFile(context, targetPath)
                }
            } else {
                val file = java.io.File(targetPath)
                file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                out = java.io.FileOutputStream(file)
            }

            if (out == null) return false

            tempFile.inputStream().use { input ->
                out.use { output ->
                    input.copyTo(output, bufferSize = 128 * 1024)
                }
            }
            return true
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        } finally {
            try { out?.close() } catch (ignored: Exception) {}
        }
    }

    private fun compressRecursive(context: android.content.Context, sources: List<SourcePath>, targetFile: Path, job: FileJob, onProgress: (FileJob) -> Unit): Boolean {
        val targetPath = targetFile.toString()
        val isRestrictedTarget = SafManager.isRestrictedPath(targetPath) ||
                SafManager.isSafUri(targetPath) ||
                ((targetPath == "/" || dev.narayan.rose.RootManager.isRootPath(targetPath)) && dev.narayan.rose.RootManager.isRootAvailable())

        val tempArchiveFile = if (isRestrictedTarget) {
            val fileName = targetFile.fileName?.toString() ?: "archive.zip"
            java.io.File(context.cacheDir, "temp_compress_${System.currentTimeMillis()}_$fileName")
        } else {
            null
        }
        val actualOutputFile = tempArchiveFile ?: targetFile.toFile()

        try {
            val stats = calculateBatchStats(context, sources.map { it.path })
            val requiredBytes = stats?.first ?: 0L
            if (requiredBytes > 0L) {
                val outputAvail = dev.narayan.rose.getAvailableStorageBytes(actualOutputFile.absolutePath)
                if (outputAvail != null && requiredBytes > outputAvail) {
                    throw java.io.IOException(context.getString(dev.narayan.rose.R.string.dialog_reason_storage_full))
                }
                if (tempArchiveFile != null) {
                    val targetAvail = dev.narayan.rose.getAvailableStorageBytes(targetPath)
                    if (targetAvail != null && requiredBytes > targetAvail) {
                        throw java.io.IOException(context.getString(dev.narayan.rose.R.string.dialog_reason_storage_full))
                    }
                }
            }
            job.totalBytes = requiredBytes
            job.processedBytes = 0L
            job.isIndeterminate = stats == null

            val compressType = job.type as? FileJobType.Compress
            val passphrase = compressType?.passphrase

            val compressSources = sources.map { source ->
                buildCompressSource(context, source.path, source.displayName)
            }

            dev.narayan.rose.ArchiveManager.compressSources(
                sources = compressSources,
                targetFile = actualOutputFile,
                passphrase = passphrase
            ) { name, processed ->
                if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                job.currentFileName = name
                job.processedBytes += processed
                if (job.totalBytes > 0) {
                    job.progress = (job.processedBytes.toFloat() / job.totalBytes).coerceIn(0f, 1f)
                    onProgress(job)
                }
            }

            if (tempArchiveFile != null) {
                if (JobManager.isCancelled(job.id)) throw java.io.InterruptedIOException("Cancelled")
                val transferred = transferArchiveToTarget(context, tempArchiveFile, targetPath)
                if (!transferred) {
                    return false
                }
            }

            return true
        } catch (e: Exception) {
            e.printStackTrace()
            return false
        } finally {
            if (tempArchiveFile != null) {
                try { tempArchiveFile.delete() } catch (ignored: Exception) {}
            }
        }
    }
}
