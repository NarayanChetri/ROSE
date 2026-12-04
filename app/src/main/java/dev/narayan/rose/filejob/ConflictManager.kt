package dev.narayan.rose.filejob

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

enum class ConflictAction {
    REPLACE,
    SKIP,
    KEEP_BOTH,
    CANCEL
}

data class ConflictDecision(
    val action: ConflictAction,
    val applyToAll: Boolean = false
)

data class FileConflictRequest(
    val id: String = UUID.randomUUID().toString(),
    val jobId: String? = null,
    val fileName: String,
    val targetPath: String,
    val targetDirDisplay: String,
    val incomingIsDirectory: Boolean,
    val incomingSize: Long?,
    val incomingLastModified: Long?,
    val existingIsDirectory: Boolean,
    val existingSize: Long?,
    val existingLastModified: Long?,
    val canReplace: Boolean = true,
    val operationLabel: String
)

/**
 * Coordinates interactive file/folder conflict resolution between background
 * file operations (Copy, Move, Extract, Zip Paste) and the UI dialog.
 */
object ConflictManager {

    private class PendingEntry(
        val request: FileConflictRequest,
        @Volatile var decision: ConflictDecision? = null,
        val lock: Object = Object()
    )

    private val queueLock = Object()
    private val queue = ArrayDeque<PendingEntry>()

    private val _activeConflict = MutableStateFlow<FileConflictRequest?>(null)
    val activeConflict: StateFlow<FileConflictRequest?> = _activeConflict.asStateFlow()

    /**
     * Blocks the calling background thread until the user chooses an action in
     * [FileConflictDialog] or the associated job is cancelled.
     */
    fun resolveConflict(request: FileConflictRequest): ConflictDecision {
        if (request.jobId != null && JobManager.isCancelled(request.jobId)) {
            return ConflictDecision(ConflictAction.CANCEL)
        }

        val entry = PendingEntry(request)
        synchronized(queueLock) {
            if (request.jobId != null && JobManager.isCancelled(request.jobId)) {
                return ConflictDecision(ConflictAction.CANCEL)
            }
            queue.addLast(entry)
            _activeConflict.value = queue.firstOrNull()?.request
        }

        try {
            synchronized(entry.lock) {
                while (entry.decision == null) {
                    if (request.jobId != null && JobManager.isCancelled(request.jobId)) {
                        entry.decision = ConflictDecision(ConflictAction.CANCEL)
                        break
                    }
                    try {
                        entry.lock.wait(200)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        entry.decision = ConflictDecision(ConflictAction.CANCEL)
                        break
                    }
                }
            }
        } finally {
            synchronized(queueLock) {
                queue.remove(entry)
                _activeConflict.value = queue.firstOrNull()?.request
            }
        }

        return entry.decision ?: ConflictDecision(ConflictAction.CANCEL)
    }

    /**
     * Submits the user's decision for the active conflict with [conflictId].
     */
    fun submitDecision(conflictId: String, action: ConflictAction, applyToAll: Boolean = false) {
        val targetEntry: PendingEntry?
        synchronized(queueLock) {
            targetEntry = queue.firstOrNull { it.request.id == conflictId }
            if (targetEntry != null) {
                queue.remove(targetEntry)
                _activeConflict.value = queue.firstOrNull()?.request
            }
        }
        if (targetEntry != null) {
            synchronized(targetEntry.lock) {
                targetEntry.decision = ConflictDecision(action, applyToAll)
                targetEntry.lock.notifyAll()
            }
        }
    }

    /**
     * Unblocks and cancels any pending conflict prompts belonging to [jobId].
     */
    fun cancelForJob(jobId: String) {
        val matching = mutableListOf<PendingEntry>()
        synchronized(queueLock) {
            val iterator = queue.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (entry.request.jobId == jobId) {
                    matching.add(entry)
                    iterator.remove()
                }
            }
            _activeConflict.value = queue.firstOrNull()?.request
        }
        matching.forEach { entry ->
            synchronized(entry.lock) {
                entry.decision = ConflictDecision(ConflictAction.CANCEL)
                entry.lock.notifyAll()
            }
        }
    }
}

/**
 * Holds per-operation "Apply to all" state so a user choice only applies to
 * remaining conflicts within the same Paste or Extract operation.
 */
class ConflictSession(
    private val jobId: String? = null,
    private val operationLabel: String
) {
    @Volatile
    private var applyAllAction: ConflictAction? = null

    fun resolve(
        fileName: String,
        targetPath: String,
        targetDirDisplay: String,
        incomingIsDirectory: Boolean,
        incomingSize: Long?,
        incomingLastModified: Long?,
        existingIsDirectory: Boolean,
        existingSize: Long?,
        existingLastModified: Long?,
        canReplace: Boolean = true
    ): ConflictAction {
        val cached = applyAllAction
        if (cached != null) {
            return if (cached == ConflictAction.REPLACE && !canReplace) {
                ConflictAction.SKIP
            } else {
                cached
            }
        }

        val decision = ConflictManager.resolveConflict(
            FileConflictRequest(
                jobId = jobId,
                fileName = fileName,
                targetPath = targetPath,
                targetDirDisplay = targetDirDisplay,
                incomingIsDirectory = incomingIsDirectory,
                incomingSize = incomingSize,
                incomingLastModified = incomingLastModified,
                existingIsDirectory = existingIsDirectory,
                existingSize = existingSize,
                existingLastModified = existingLastModified,
                canReplace = canReplace,
                operationLabel = operationLabel
            )
        )

        if (decision.applyToAll && decision.action != ConflictAction.CANCEL) {
            applyAllAction = decision.action
        }
        return decision.action
    }
}
