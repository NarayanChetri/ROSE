package dev.narayan.rose.filejob

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import dev.narayan.rose.MainActivity
import dev.narayan.rose.R

@Suppress("NewApi")
class FileJobService : Service() {

    companion object {
        const val CHANNEL_ID = "file_job_channel"
        const val SILENT_CHANNEL_ID = "file_job_silent_channel"
        const val COMPLETION_CHANNEL_ID = "file_job_completion_channel"
        // Base id for the live foreground/progress notification of a given job.
        // Kept per-job (not a single shared constant) so a download in progress
        // doesn't get its notification clobbered/replaced by an unrelated copy/move.
        private const val NOTIFICATION_ID_BASE = 1001
        private const val COMPLETION_NOTIFICATION_ID_BASE = 2001

        const val ACTION_START_COPY = "action_start_copy"
        const val ACTION_START_MOVE = "action_start_move"
        const val ACTION_START_DELETE = "action_start_delete"
        const val ACTION_START_DOWNLOAD = "action_start_download"
        const val ACTION_START_RECYCLE = "action_start_recycle"
        const val ACTION_START_RESTORE = "action_start_restore"
        const val ACTION_START_EXTRACT = "action_start_extract"
        const val ACTION_START_COMPRESS = "action_start_compress"
        const val EXTRA_ENTRIES = "extra_entries"
        const val EXTRA_SOURCES = "extra_sources"
        const val EXTRA_DISPLAY_NAMES = "extra_display_names"
        const val EXTRA_TARGET_DIR = "extra_target_dir"
        const val EXTRA_TARGET_FILE = "extra_target_file"
        const val EXTRA_JOB_ID = "extra_job_id"

        fun startCopy(
            context: Context,
            sources: List<String>,
            displayNames: List<String>,
            targetDir: String,
            clipUris: List<android.net.Uri>? = null
        ) {
            val intent = Intent(context, FileJobService::class.java).apply {
                action = ACTION_START_COPY
                putStringArrayListExtra(EXTRA_SOURCES, ArrayList(sources))
                putStringArrayListExtra(EXTRA_DISPLAY_NAMES, ArrayList(displayNames))
                putExtra(EXTRA_TARGET_DIR, targetDir)
                if (!clipUris.isNullOrEmpty()) {
                    val clip = android.content.ClipData.newRawUri("shared_uris", clipUris[0])
                    for (i in 1 until clipUris.size) {
                        clip.addItem(android.content.ClipData.Item(clipUris[i]))
                    }
                    clipData = clip
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            try {
                startService(context, intent)
            } catch (e: SecurityException) {
                // Some providers disallow re-granting temporary URI permissions across
                // Intent boundaries even within the same app process; retry without
                // ClipData since the service shares the process URI grant.
                intent.clipData = null
                intent.removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startService(context, intent)
            }
        }

        fun startMove(context: Context, sources: List<String>, displayNames: List<String>, targetDir: String) {
            val intent = Intent(context, FileJobService::class.java).apply {
                action = ACTION_START_MOVE
                putStringArrayListExtra(EXTRA_SOURCES, ArrayList(sources))
                putStringArrayListExtra(EXTRA_DISPLAY_NAMES, ArrayList(displayNames))
                putExtra(EXTRA_TARGET_DIR, targetDir)
            }
            startService(context, intent)
        }

        fun startDelete(context: Context, sources: List<String>, displayNames: List<String>) {
            val intent = Intent(context, FileJobService::class.java).apply {
                action = ACTION_START_DELETE
                putStringArrayListExtra(EXTRA_SOURCES, ArrayList(sources))
                putStringArrayListExtra(EXTRA_DISPLAY_NAMES, ArrayList(displayNames))
            }
            startService(context, intent)
        }

        fun startRecycle(context: Context, sources: List<String>, displayNames: List<String>) {
            val intent = Intent(context, FileJobService::class.java).apply {
                action = ACTION_START_RECYCLE
                putStringArrayListExtra(EXTRA_SOURCES, ArrayList(sources))
                putStringArrayListExtra(EXTRA_DISPLAY_NAMES, ArrayList(displayNames))
            }
            startService(context, intent)
        }

        fun startRestore(context: Context, ids: List<String>, displayNames: List<String>): String {
            val jobId = java.util.UUID.randomUUID().toString()
            val intent = Intent(context, FileJobService::class.java).apply {
                action = ACTION_START_RESTORE
                putStringArrayListExtra(EXTRA_SOURCES, ArrayList(ids))
                putStringArrayListExtra(EXTRA_DISPLAY_NAMES, ArrayList(displayNames))
                putExtra(EXTRA_JOB_ID, jobId)
            }
            startService(context, intent)
            return jobId
        }

        fun startDownload(context: Context, sourcePath: String, displayName: String, targetFile: String) {
            val intent = Intent(context, FileJobService::class.java).apply {
                action = ACTION_START_DOWNLOAD
                putStringArrayListExtra(EXTRA_SOURCES, arrayListOf(sourcePath))
                putStringArrayListExtra(EXTRA_DISPLAY_NAMES, arrayListOf(displayName))
                putExtra(EXTRA_TARGET_FILE, targetFile)
            }
            startService(context, intent)
        }

        const val EXTRA_PASSPHRASE = "extra_passphrase"

        fun startExtract(context: Context, sourcePath: String, targetDir: String, entries: List<String>? = null, passphrase: String? = null) {
            val intent = Intent(context, FileJobService::class.java).apply {
                action = ACTION_START_EXTRACT
                putStringArrayListExtra(EXTRA_SOURCES, arrayListOf(sourcePath))
                putStringArrayListExtra(EXTRA_DISPLAY_NAMES, arrayListOf(sourcePath.substringAfterLast('/')))
                putExtra(EXTRA_TARGET_DIR, targetDir)
                putExtra(EXTRA_PASSPHRASE, passphrase)
                if (entries != null) {
                    putStringArrayListExtra(EXTRA_ENTRIES, ArrayList(entries))
                }
            }
            startService(context, intent)
        }

        fun startCompress(context: Context, sources: List<String>, displayNames: List<String>, targetFile: String, passphrase: String? = null) {
            val intent = Intent(context, FileJobService::class.java).apply {
                action = ACTION_START_COMPRESS
                putStringArrayListExtra(EXTRA_SOURCES, ArrayList(sources))
                putStringArrayListExtra(EXTRA_DISPLAY_NAMES, ArrayList(displayNames))
                putExtra(EXTRA_TARGET_FILE, targetFile)
                putExtra(EXTRA_PASSPHRASE, passphrase)
            }
            startService(context, intent)
        }

        private fun startService(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    // job.id -> stable small int, so each concurrent job keeps its own notification slot.
    private val notificationIds = mutableMapOf<String, Int>()
    private var nextSlot = 0
    private val inFlightJobCount = java.util.concurrent.atomic.AtomicInteger(0)

    private fun notificationIdFor(jobId: String): Int =
        notificationIds.getOrPut(jobId) { NOTIFICATION_ID_BASE + (nextSlot++) }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    private fun createFallbackNotification(): Notification {
        return NotificationCompat.Builder(this, SILENT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("File operation")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setSilent(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        fun stopEarly(): Int {
            val fallbackNotif = createFallbackNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID_BASE, fallbackNotif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID_BASE, fallbackNotif)
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val action = intent?.action ?: return stopEarly()
        val sources = intent.getStringArrayListExtra(EXTRA_SOURCES) ?: return stopEarly()
        val displayNames = intent.getStringArrayListExtra(EXTRA_DISPLAY_NAMES) ?: return stopEarly()

        val sourcePaths = sources.indices.map { i ->
            val path = sources[i]
            val name = displayNames.getOrNull(i) ?: path.substringAfterLast('/').ifEmpty { "file" }
            SourcePath(path, name)
        }

        val jobType = when (action) {
            ACTION_START_COPY -> {
                val targetDir = intent.getStringExtra(EXTRA_TARGET_DIR) ?: return stopEarly()
                FileJobType.Copy(sourcePaths, java.io.File(targetDir).toPath())
            }
            ACTION_START_MOVE -> {
                val targetDir = intent.getStringExtra(EXTRA_TARGET_DIR) ?: return stopEarly()
                FileJobType.Move(sourcePaths, java.io.File(targetDir).toPath())
            }
            ACTION_START_DELETE -> {
                FileJobType.Delete(sourcePaths.map { java.io.File(it.path).toPath() })
            }
            ACTION_START_RECYCLE -> {
                FileJobType.Recycle(sourcePaths)
            }
            ACTION_START_RESTORE -> {
                FileJobType.Restore(sourcePaths)
            }
            ACTION_START_DOWNLOAD -> {
                val targetFile = intent.getStringExtra(EXTRA_TARGET_FILE) ?: return stopEarly()
                FileJobType.Download(sourcePaths[0], java.io.File(targetFile).toPath())
            }
            ACTION_START_EXTRACT -> {
                val targetDir = intent.getStringExtra(EXTRA_TARGET_DIR) ?: return stopEarly()
                val entries = intent.getStringArrayListExtra(EXTRA_ENTRIES)
                val passphrase = intent.getStringExtra(EXTRA_PASSPHRASE)
                FileJobType.Extract(java.io.File(sourcePaths[0].path).toPath(), java.io.File(targetDir).toPath(), entries, passphrase)
            }
            ACTION_START_COMPRESS -> {
                val targetFile = intent.getStringExtra(EXTRA_TARGET_FILE) ?: return stopEarly()
                val passphrase = intent.getStringExtra(EXTRA_PASSPHRASE)
                FileJobType.Compress(sourcePaths, java.io.File(targetFile).toPath(), passphrase)
            }
            else -> return stopEarly()
        }

        val job = FileJob(
            id = intent.getStringExtra(EXTRA_JOB_ID) ?: java.util.UUID.randomUUID().toString(),
            type = jobType,
            totalItems = sourcePaths.size
        )
        // Register job synchronously before launching thread to avoid premature stopSelf race condition
        JobManager.updateJob(job)
        inFlightJobCount.incrementAndGet()

        val notificationId = notificationIdFor(job.id)

        // Only show status bar notifications for downloads (Save offline)
        val isDownload = jobType is FileJobType.Download
        val channelToUse = if (isDownload) CHANNEL_ID else SILENT_CHANNEL_ID

        // Foreground notification must be posted synchronously here
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(notificationId, createNotification(job, channelToUse), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(notificationId, createNotification(job, channelToUse))
        }

        FileOperationRunner.execute(applicationContext, job, { updatedJob ->
            // Only update live progress in notification shade for downloads
            if (isDownload) {
                updateNotification(notificationId, updatedJob, channelToUse)
            }
        }, { success ->
            notificationIds.remove(job.id)
            lastNotifUpdateMap.remove(notificationId)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(notificationId)

            // Only show completion notifications for downloads if not cancelled
            val isCancelled = JobManager.isCancelled(job.id)
            if (isDownload && !isCancelled) {
                showCompletionNotification(job, success, notificationId)
            }

            // Only drop foreground state / stop the service once nothing else
            // is running - a second job may have started while this one finished.
            val remaining = inFlightJobCount.decrementAndGet()
            if (remaining <= 0 && JobManager.activeJobs.value.isEmpty()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelfResult(startId)
            } else {
                stopForeground(STOP_FOREGROUND_DETACH)
                // Maintain foreground status with one of the remaining active jobs
                val remainingJob = JobManager.activeJobs.value.values.firstOrNull()
                if (remainingJob != null) {
                    val remNotifId = notificationIdFor(remainingJob.id)
                    val remIsDownload = remainingJob.type is FileJobType.Download
                    val remChannel = if (remIsDownload) CHANNEL_ID else SILENT_CHANNEL_ID
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(remNotifId, createNotification(remainingJob, remChannel), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
                    } else {
                        startForeground(remNotifId, createNotification(remainingJob, remChannel))
                    }
                }
            }
        })

        return START_NOT_STICKY
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ActivityCompat.checkSelfPermission(
            this, android.Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun createNotification(job: FileJob, channelId: String = CHANNEL_ID): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        )

        val title = when (job.type) {
            is FileJobType.Copy -> getString(R.string.notif_title_copying)
            is FileJobType.Move -> getString(R.string.notif_title_moving)
            is FileJobType.Delete -> getString(R.string.notif_title_deleting)
            is FileJobType.Download -> getString(R.string.notif_title_saving_offline)
            is FileJobType.Recycle -> getString(R.string.notif_title_moving_to_recycle_bin)
            is FileJobType.Restore -> getString(R.string.notif_title_restoring)
            is FileJobType.Extract -> getString(R.string.notif_title_extracting)
            is FileJobType.Compress -> getString(R.string.notif_title_creating_archive)
        }

        val progressPercent = (job.progress * 100).toInt()
        val sizeSuffix = if (job.isIndeterminate && job.processedBytes > 0) {
            " (${formatBytes(job.processedBytes)})"
        } else ""

        val contentText = if (job.isIndeterminate) {
            if (job.totalItems > 1) {
                getString(R.string.notif_content_indeterminate_multi, job.processedItems, job.totalItems, job.currentFileName, sizeSuffix)
            } else {
                getString(R.string.notif_content_indeterminate_single, job.currentFileName, sizeSuffix)
            }
        } else if (job.type is FileJobType.Download && job.totalBytes > 0) {
            "${job.currentFileName} • ${formatBytes(job.processedBytes)} of ${formatBytes(job.totalBytes)} ($progressPercent%)"
        } else if (job.totalItems > 1) {
            getString(R.string.notif_content_determinate_multi, job.processedItems, job.totalItems, job.currentFileName, progressPercent)
        } else {
            getString(R.string.notif_content_determinate_single, job.currentFileName, progressPercent)
        }

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            // Unknown size -> indeterminate spinner instead of a bar frozen at 0%.
            // Known size -> a real, moving progress bar.
            .setProgress(100, progressPercent, job.isIndeterminate)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private val lastNotifUpdateMap = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private fun updateNotification(notificationId: Int, job: FileJob, channelId: String = CHANNEL_ID) {
        if (!hasNotificationPermission()) return
        val now = System.currentTimeMillis()
        val lastUpdate = lastNotifUpdateMap[notificationId] ?: 0L
        if (now - lastUpdate < 250 && job.progress < 1f && job.progress > 0f) return
        lastNotifUpdateMap[notificationId] = now
        val notification = createNotification(job, channelId)
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(notificationId, notification)
    }

    private fun showCompletionNotification(job: FileJob, success: Boolean, oldNotificationId: Int = -1) {
        if (oldNotificationId != -1) {
            lastNotifUpdateMap.remove(oldNotificationId)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(oldNotificationId)
        }
        if (!hasNotificationPermission()) return

        val label = when (job.type) {
            is FileJobType.Copy -> getString(R.string.job_op_copy)
            is FileJobType.Move -> getString(R.string.job_op_move)
            is FileJobType.Delete -> getString(R.string.job_op_delete)
            is FileJobType.Download -> getString(R.string.job_op_save_offline)
            is FileJobType.Recycle -> getString(R.string.job_op_moving_to_bin)
            is FileJobType.Restore -> getString(R.string.job_op_restore)
            is FileJobType.Extract -> getString(R.string.job_op_extraction)
            is FileJobType.Compress -> getString(R.string.job_op_compression)
        }
        val title = if (success) {
            when (job.type) {
                is FileJobType.Recycle -> getString(R.string.notif_completion_moved_to_bin)
                is FileJobType.Restore -> getString(R.string.notif_completion_restored)
                else -> getString(R.string.notif_completion_success, label)
            }
        } else getString(R.string.notif_completion_failure, label)
        val text = if (success) {
            job.currentFileName.ifBlank { getString(R.string.status_done) }
        } else {
            getString(R.string.notif_completion_couldnt_finish, job.currentFileName)
        }

        val notification = NotificationCompat.Builder(this, COMPLETION_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(
                if (success) android.R.drawable.stat_sys_download_done
                else android.R.drawable.stat_notify_error
            )
            .setAutoCancel(true)
            .setTimeoutAfter(5000)
            .build()

        val notificationManager = getSystemService(NotificationManager::class.java)
        val notifId = COMPLETION_NOTIFICATION_ID_BASE + (job.id.hashCode() and 0xFFFF)
        notificationManager.notify(notifId, notification)

        // Automatically disappear completion notification after 5 seconds
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try {
                notificationManager.cancel(notifId)
            } catch (e: Exception) {}
        }, 5000L)
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.0f KB".format(kb)
        val mb = kb / 1024.0
        return "%.1f MB".format(mb)
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel_file_operations), NotificationManager.IMPORTANCE_LOW)
            )
            manager.createNotificationChannel(
                NotificationChannel(SILENT_CHANNEL_ID, getString(R.string.notif_channel_background_operations), NotificationManager.IMPORTANCE_MIN).apply {
                    setShowBadge(false)
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(COMPLETION_CHANNEL_ID, getString(R.string.notif_channel_completion), NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
    }

    override fun onTimeout(startId: Int) {
        handleForegroundTimeout(startId)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleForegroundTimeout(startId)
    }

    private fun handleForegroundTimeout(startId: Int) {
        JobManager.activeJobs.value.keys.toList().forEach { jobId ->
            JobManager.cancelJob(jobId)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationIds.values.toList().forEach { id ->
            runCatching { nm.cancel(id) }
        }
        notificationIds.clear()
        lastNotifUpdateMap.clear()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf(startId)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}