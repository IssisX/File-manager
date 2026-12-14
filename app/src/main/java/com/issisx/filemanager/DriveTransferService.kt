package com.issisx.filemanager

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.format.Formatter
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground dataSync service keeping verified Google Drive API batch uploads alive
 * across screen lock, app switching, and Activity recreation.
 * Access tokens live strictly in memory for the duration of the active job and are never
 * persisted or passed via Intent extras.
 */
class DriveTransferService : Service() {

    data class GoalHandoff(val planId: String, val actionIdsByPath: Map<String, String>)

    data class JobRequest(
        val token: String,
        val account: DriveOffload.Account,
        val root: File,
        val targets: List<DriveOffload.TransferTarget>,
        val extraNotes: List<String> = emptyList(),
        val tokenRefresher: (() -> String?)? = null,
        val promptDeleteAfterVerify: Boolean = false,
        val goalHandoff: GoalHandoff? = null
    ) {
        constructor(
            token: String,
            account: DriveOffload.Account,
            root: File,
            items: List<Recovery.Item>,
            mirrorFolders: Boolean,
            destinationFolderId: String = "",
            destinationFolderName: String = "",
            extraNotes: List<String> = emptyList(),
            tokenRefresher: (() -> String?)? = null,
            promptDeleteAfterVerify: Boolean = false
        ) : this(
            token = token,
            account = account,
            root = root,
            targets = items.map {
                DriveOffload.TransferTarget(
                    item = it,
                    destinationFolderId = destinationFolderId,
                    destinationFolderName = destinationFolderName,
                    mirrorFolders = mirrorFolders
                )
            },
            extraNotes = extraNotes,
            tokenRefresher = tokenRefresher,
            promptDeleteAfterVerify = promptDeleteAfterVerify
        )

        val items: List<Recovery.Item> get() = targets.map { it.item }

        fun destinationSummary(): String {
            val distinct = targets.map {
                val base = it.destinationDisplayName()
                if (it.mirrorFolders) "$base · keep subfolders" else base
            }.distinct()
            return when (distinct.size) {
                0 -> "My Drive"
                1 -> distinct.first()
                else -> "${distinct.size} Drive folders"
            }
        }
    }

    data class ProgressState(
        val running: Boolean = false,
        val accountEmail: String = "",
        val destinationLabel: String = "",
        val currentIndex: Int = 0,
        val totalItems: Int = 0,
        val currentFileName: String = "",
        val stage: String = "",
        val itemSent: Long = 0L,
        val itemTotal: Long = 0L,
        val batchSent: Long = 0L,
        val batchTotal: Long = 0L,
        val bytesPerSecond: Long = 0L,
        val etaSeconds: Long? = null,
        val promptDeleteAfterVerify: Boolean = false,
        val jobTargets: List<DriveOffload.TransferTarget> = emptyList(),
        val lastResult: DriveOffload.BatchResult? = null,
        val lastExtraNotes: List<String> = emptyList(),
        val lastAccount: DriveOffload.Account? = null,
        val resultSequence: Long = 0L
    ) {
        val jobPaths: List<String> get() = jobTargets.map { it.item.path }

        val batchPercent: Int
            get() = if (batchTotal > 0L) ((batchSent * 100L) / batchTotal).toInt().coerceIn(0, 100)
            else if (running) 0 else 100

        fun rateAndEtaLabel(context: Context): String {
            if (bytesPerSecond <= 0L) return ""
            val speed = "${Formatter.formatFileSize(context, bytesPerSecond)}/s"
            val eta = etaSeconds?.takeIf { it > 0L }?.let { sec ->
                when {
                    sec >= 3600L -> "%dh %02dm left".format(sec / 3600L, (sec % 3600L) / 60L)
                    sec >= 60L -> "%dm %02ds left".format(sec / 60L, sec % 60L)
                    else -> "${sec}s left"
                }
            }
            return if (eta != null) "$speed · ~$eta" else speed
        }
    }

    companion object {
        private const val CHANNEL_ID = "drive_transfers"
        private const val NOTIF_ID = 4201
        private const val ACTION_START = "com.issisx.filemanager.DRIVE_START"
        private const val ACTION_PAUSE = "com.issisx.filemanager.DRIVE_PAUSE"

        private val pendingJob = AtomicReference<JobRequest?>(null)
        private val activeClient = AtomicReference<DriveOffload?>(null)
        private val activeThread = AtomicReference<Thread?>(null)
        private val pauseRequested = AtomicBoolean(false)
        private val mainHandler = Handler(Looper.getMainLooper())
        private val listeners = CopyOnWriteArraySet<(ProgressState) -> Unit>()

        @Volatile
        var state: ProgressState = ProgressState()
            private set

        @Volatile
        var lastStartError: String? = null
            private set

        @Volatile
        internal var clientFactory: (JobRequest, OffloadJournal) -> DriveOffload = { req, journal ->
            DriveOffload(
                initialToken = req.token,
                journal = journal,
                tokenRefresher = req.tokenRefresher,
                expectedAccountId = req.account.id
            )
        }

        fun isRunning(): Boolean = state.running

        fun addListener(listener: (ProgressState) -> Unit) {
            listeners.add(listener)
            mainHandler.post { listener(state) }
        }

        fun removeListener(listener: (ProgressState) -> Unit) {
            listeners.remove(listener)
        }

        fun startBatch(context: Context, request: JobRequest): Boolean {
            if (state.running) {
                lastStartError = "An upload is already running"
                return false
            }
            if (!pendingJob.compareAndSet(null, request)) {
                lastStartError = "An upload is already starting"
                return false
            }
            pauseRequested.set(false)
            lastStartError = null
            val previousState = state
            val destLabel = request.destinationSummary()
            publish(
                ProgressState(
                    running = true,
                    accountEmail = request.account.email,
                    destinationLabel = destLabel,
                    totalItems = request.targets.size,
                    stage = "Starting upload to $destLabel…",
                    batchTotal = request.targets.sumOf { it.item.bytes },
                    promptDeleteAfterVerify = request.promptDeleteAfterVerify,
                    jobTargets = request.targets,
                    lastAccount = request.account,
                    resultSequence = previousState.resultSequence
                )
            )
            val intent = Intent(context.applicationContext, DriveTransferService::class.java).setAction(ACTION_START)
            return try {
                context.applicationContext.startForegroundService(intent)
                true
            } catch (_: Exception) {
                pendingJob.compareAndSet(request, null)
                pauseRequested.set(false)
                val msg = "Open File Manager and tap Resume to start uploading"
                lastStartError = msg
                publish(previousState.copy(running = false, stage = msg))
                false
            }
        }

        fun requestPause() {
            pauseRequested.set(true)
            activeClient.get()?.cancel()
            activeThread.get()?.interrupt()
        }

        internal fun resetForTest() {
            pendingJob.set(null)
            activeClient.set(null)
            activeThread.set(null)
            pauseRequested.set(false)
            lastStartError = null
            state = ProgressState()
        }

        private fun publish(next: ProgressState) {
            state = next
            mainHandler.post {
                for (listener in listeners) listener(next)
            }
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private lateinit var journal: OffloadJournal
    private lateinit var notificationManager: NotificationManager
    private var lastNotificationMs = 0L

    override fun onCreate() {
        super.onCreate()
        journal = OffloadJournal(applicationContext)
        notificationManager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Google Drive uploads",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Progress and controls for verified Google Drive uploads"
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                requestPause()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val job = pendingJob.getAndSet(null)
                if (job == null) {
                    if (!state.running) stopSelf(startId)
                    return START_NOT_STICKY
                }
                startForeground(
                    NOTIF_ID,
                    buildNotification(
                        "Uploading to ${job.destinationSummary()}",
                        "${job.targets.size} files · ${job.account.email}",
                        0,
                        indeterminate = true
                    ),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                executor.execute { runJob(job, startId) }
                return START_NOT_STICKY
            }
            else -> {
                if (!state.running) stopSelf(startId)
                return START_NOT_STICKY
            }
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15 enforces a 6-hour dataSync foreground timeout; pause cleanly so the user can resume.
        requestPause()
        stopSelf(startId)
    }

    private fun runJob(job: JobRequest, startId: Int) {
        activeThread.set(Thread.currentThread())
        val uniqueTargets = job.targets.distinctBy {
            Triple(it.item.path, it.destinationFolderId.trim(), it.mirrorFolders)
        }
        val totalBytes = uniqueTargets.sumOf { it.item.bytes }
        val defaultDestLabel = job.destinationSummary()
        var client: DriveOffload? = null
        var result: DriveOffload.BatchResult? = null
        var rateAnchorNs = 0L
        var rateAnchorBytes = 0L
        var smoothedBps = 0L

        fun destForIndex(index: Int): String =
            uniqueTargets.getOrNull(index)?.let {
                val base = it.destinationDisplayName()
                if (it.mirrorFolders) "$base · keep subfolders" else base
            } ?: defaultDestLabel

        val listener = object : DriveOffload.BatchListener {
            override fun onItemStage(index: Int, total: Int, item: Recovery.Item, stage: String) {
                val next = state.copy(
                    running = true,
                    accountEmail = job.account.email,
                    destinationLabel = destForIndex(index),
                    currentIndex = index + 1,
                    totalItems = total,
                    currentFileName = item.file.name,
                    stage = stage,
                    batchTotal = totalBytes,
                    promptDeleteAfterVerify = job.promptDeleteAfterVerify,
                    jobTargets = uniqueTargets
                )
                publish(next)
                updateNotificationThrottled(next, force = true)
            }

            override fun onItemProgress(
                index: Int,
                total: Int,
                item: Recovery.Item,
                itemSent: Long,
                itemTotal: Long,
                batchSent: Long,
                batchTotal: Long
            ) {
                val nowNs = System.nanoTime()
                if (rateAnchorNs == 0L || batchSent < rateAnchorBytes) {
                    rateAnchorNs = nowNs
                    rateAnchorBytes = batchSent
                } else {
                    val dtNs = nowNs - rateAnchorNs
                    if (dtNs >= 350_000_000L) {
                        val deltaBytes = (batchSent - rateAnchorBytes).coerceAtLeast(0L)
                        val instantBps = (deltaBytes * 1_000_000_000L) / dtNs
                        smoothedBps = if (smoothedBps == 0L) instantBps else ((smoothedBps * 65L + instantBps * 35L) / 100L)
                        rateAnchorNs = nowNs
                        rateAnchorBytes = batchSent
                    }
                }
                val remainingBytes = (batchTotal - batchSent).coerceAtLeast(0L)
                val eta = if (smoothedBps > 0L && remainingBytes > 0L) (remainingBytes / smoothedBps).coerceAtLeast(1L) else null

                val next = state.copy(
                    running = true,
                    accountEmail = job.account.email,
                    destinationLabel = destForIndex(index),
                    currentIndex = index + 1,
                    totalItems = total,
                    currentFileName = item.file.name,
                    stage = "Uploading ${item.file.name}",
                    itemSent = itemSent,
                    itemTotal = itemTotal,
                    batchSent = batchSent,
                    batchTotal = batchTotal,
                    bytesPerSecond = smoothedBps,
                    etaSeconds = eta,
                    promptDeleteAfterVerify = job.promptDeleteAfterVerify,
                    jobTargets = uniqueTargets
                )
                publish(next)
                updateNotificationThrottled(next, force = false)
            }
        }

        fun persistGoalHandoff(queued: List<OffloadJournal.Entry>) {
            val handoff = job.goalHandoff ?: return
            GoalPlanStore(applicationContext).use { store ->
                GoalPlanExecutor.markDriveBatchQueued(handoff.planId, handoff.actionIdsByPath, queued, store)
            }
        }

        try {
            if (pauseRequested.get()) {
                val queued = journal.enqueueTargets(job.account, uniqueTargets)
                persistGoalHandoff(queued)
                for (entry in queued) {
                    if (!entry.verified && !entry.removed) {
                        journal.save(
                            entry.copy(
                                status = OffloadJournal.Status.PAUSED,
                                lastError = "Paused; tap Resume to continue",
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                    }
                }
                result = DriveOffload.BatchResult(
                    total = uniqueTargets.size,
                    attempted = 0,
                    verified = 0,
                    failed = 0,
                    paused = uniqueTargets.size,
                    cancelled = true,
                    blocker = null,
                    failures = emptyList()
                )
            } else {
                val created = clientFactory(job, journal)
                client = created
                activeClient.set(created)
                if (pauseRequested.get()) {
                    created.cancel()
                }
                result = created.uploadTargets(
                    root = job.root,
                    account = job.account,
                    targets = uniqueTargets,
                    listener = listener,
                    onQueued = ::persistGoalHandoff
                )
            }
        } catch (e: Exception) {
            result = DriveOffload.BatchResult(
                total = uniqueTargets.size,
                attempted = 0,
                verified = 0,
                failed = uniqueTargets.size,
                paused = 0,
                cancelled = false,
                blocker = e.message ?: e.javaClass.simpleName,
                failures = emptyList()
            )
        } finally {
            if (client != null) activeClient.compareAndSet(client, null)
            activeThread.compareAndSet(Thread.currentThread(), null)
            pauseRequested.set(false)
            Thread.interrupted()
            val finalResult = result ?: DriveOffload.BatchResult(uniqueTargets.size, 0, 0, 0, uniqueTargets.size, true, null, emptyList())
            val nextSeq = state.resultSequence + 1L
            val summary = buildString {
                append(finalResult.verified).append(" of ").append(finalResult.total).append(" backed up")
                if (finalResult.cancelled) append(" · paused")
                if (finalResult.failed > 0) append(" · ").append(finalResult.failed).append(" need attention")
                append(" · local files kept")
            }
            publish(
                ProgressState(
                    running = false,
                    accountEmail = job.account.email,
                    destinationLabel = defaultDestLabel,
                    currentIndex = finalResult.attempted,
                    totalItems = finalResult.total,
                    stage = summary,
                    batchSent = if (finalResult.verified == finalResult.total) totalBytes else state.batchSent,
                    batchTotal = totalBytes,
                    promptDeleteAfterVerify = job.promptDeleteAfterVerify,
                    jobTargets = uniqueTargets,
                    lastResult = finalResult,
                    lastExtraNotes = job.extraNotes,
                    lastAccount = job.account,
                    resultSequence = nextSeq
                )
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
        }
    }

    private fun updateNotificationThrottled(current: ProgressState, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastNotificationMs < 400L) return
        lastNotificationMs = now
        val rateInfo = current.rateAndEtaLabel(this)
        val title = buildString {
            append("Drive ").append(current.currentIndex).append('/').append(current.totalItems)
            append(" · ").append(current.batchPercent).append('%')
            if (rateInfo.isNotEmpty()) append(" · ").append(rateInfo)
        }
        val text = buildString {
            if (current.destinationLabel.isNotBlank()) {
                append("To ").append(current.destinationLabel).append(" · ")
            }
            if (current.itemTotal > 0L && current.stage.startsWith("Uploading")) {
                append(current.currentFileName)
                append(" · ")
                append(Formatter.formatFileSize(this@DriveTransferService, current.itemSent))
                append(" / ")
                append(Formatter.formatFileSize(this@DriveTransferService, current.itemTotal))
            } else {
                append(current.stage)
            }
        }
        try {
            notificationManager.notify(
                NOTIF_ID,
                buildNotification(title, text, current.batchPercent, indeterminate = current.batchTotal == 0L)
            )
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS declined; foreground service still keeps transfer alive.
        }
    }

    private fun buildNotification(title: String, text: String, percent: Int, indeterminate: Boolean): Notification {
        val openIntent = Intent(this, RecoveryActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("open_page", "Drive")
        val openPending = PendingIntent.getActivity(
            this,
            101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val pauseIntent = Intent(this, DriveTransferService::class.java).setAction(ACTION_PAUSE)
        val pausePending = PendingIntent.getService(
            this,
            102,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cloud_outline)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, percent.coerceIn(0, 100), indeterminate)
            .setContentIntent(openPending)
            .addAction(Notification.Action.Builder(null, "Pause", pausePending).build())
            .build()
    }

    override fun onDestroy() {
        if (state.running) requestPause()
        executor.shutdown()
        journal.close()
        super.onDestroy()
    }
}
