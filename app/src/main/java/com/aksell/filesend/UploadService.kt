package com.aksell.filesend

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import java.util.UUID

/**
 * Foreground service owning the PicoEngine WebView so upload/delete continue
 * while the app is backgrounded. Jobs run sequentially from a small queue.
 * Every failure surfaces as a notification + UiState.error, never silently.
 */
class UploadService : Service() {

    companion object {
        const val ACTION_UPLOAD = "com.aksell.filesend.UPLOAD"
        const val ACTION_DELETE = "com.aksell.filesend.DELETE"
        const val ACTION_DELETE_OVERDUE = "com.aksell.filesend.DELETE_OVERDUE"
        const val ACTION_CANCEL = "com.aksell.filesend.CANCEL"
        const val EXTRA_URI = "uri"
        const val EXTRA_NAME = "name"
        const val EXTRA_SIZE = "size"

        private const val CHANNEL = "filesend"
        private const val NOTIF_ID = 1001
        private const val NOTIF_DONE_ID = 1002
    }

    private sealed class Job {
        data class Upload(val uri: Uri, val name: String, val size: Long) : Job()
        data class Delete(val id: String) : Job()
        object DeleteOverdue : Job()
    }

    private val queue = ArrayDeque<Job>()
    private var running: Job? = null
    private lateinit var engine: PicoEngine

    // speed estimation
    private var lastLoaded = -1L
    private var lastLoadedAt = 0L
    private var speedEma = 0.0

    override fun onCreate() {
        super.onCreate()
        engine = PicoEngine(applicationContext)
        UiState.engine = engine
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "ارسال فایل", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must call startForeground promptly after startForegroundService.
        startForegroundCompat(notification("ارسال فایل", "در حال آماده‌سازی…", -1))

        when (intent?.action) {
            ACTION_UPLOAD -> {
                val uriText = intent.getStringExtra(EXTRA_URI)
                val name = intent.getStringExtra(EXTRA_NAME) ?: "file"
                val size = intent.getLongExtra(EXTRA_SIZE, -1)
                if (uriText != null) enqueue(Job.Upload(Uri.parse(uriText), name, size))
            }
            ACTION_DELETE -> {
                val id = intent.getStringExtra(DeleteScheduler.EXTRA_ID)
                if (id != null) enqueue(Job.Delete(id))
            }
            ACTION_DELETE_OVERDUE -> enqueue(Job.DeleteOverdue)
            ACTION_CANCEL -> {
                queue.removeAll { it is Job.Upload }
                if (running is Job.Upload) engine.cancel() // callback reports + advances queue
                else maybeStop()
            }
            else -> maybeStop()
        }
        return START_NOT_STICKY
    }

    private fun enqueue(job: Job) {
        queue.add(job)
        pump()
    }

    private fun pump() {
        if (running != null) return
        val next = queue.removeFirstOrNull()
        if (next == null) {
            maybeStop()
            return
        }
        running = next
        UiState.busy = true
        when (next) {
            is Job.Upload -> runUpload(next)
            is Job.Delete -> runDelete(next.id)
            Job.DeleteOverdue -> {
                val overdue = HistoryStore.overdue(this)
                if (overdue.isEmpty()) {
                    running = null
                    UiState.busy = false
                    pump()
                } else {
                    // Re-queue as individual deletes, then continue.
                    overdue.forEach { queue.addFirst(Job.Delete(it.id)) }
                    running = null
                    pump()
                }
            }
        }
    }

    private fun jobFinished() {
        running = null
        UiState.busy = queue.isNotEmpty()
        UiState.notifyChanged()
        pump()
    }

    private fun maybeStop() {
        if (running == null && queue.isEmpty()) {
            UiState.busy = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // ---------------- upload ----------------

    private fun runUpload(job: Job.Upload) {
        UiState.step = 2
        UiState.percent = 0
        UiState.speedBps = 0.0
        UiState.etaSec = -1
        UiState.fileName = job.name
        UiState.fileSize = job.size
        UiState.error = null
        UiState.status = "در حال باز کردن پیکوفایل…"
        UiState.notifyChanged()
        lastLoaded = -1
        speedEma = 0.0
        updateNotification("در حال آپلود", job.name, 0)

        engine.upload(job.uri, job.size, object : PicoEngine.UploadCallback {
            override fun onStatus(message: String) {
                UiState.status = message
                UiState.notifyChanged()
                updateNotification("ارسال فایل", message, UiState.percent)
            }

            override fun onProgress(percent: Int, loadedBytes: Long, totalBytes: Long) {
                val now = System.currentTimeMillis()
                if (loadedBytes >= 0 && lastLoaded >= 0 && now > lastLoadedAt) {
                    val inst = (loadedBytes - lastLoaded) * 1000.0 / (now - lastLoadedAt)
                    if (inst >= 0) {
                        speedEma = if (speedEma == 0.0) inst else speedEma * 0.7 + inst * 0.3
                    }
                }
                if (loadedBytes >= 0) {
                    lastLoaded = loadedBytes
                    lastLoadedAt = now
                }
                UiState.percent = percent
                UiState.speedBps = speedEma
                UiState.etaSec = if (speedEma > 0 && totalBytes > 0 && loadedBytes in 0 until totalBytes) {
                    ((totalBytes - loadedBytes) / speedEma).toLong()
                } else -1
                UiState.notifyChanged()
                updateNotification("در حال آپلود", "${job.name} — ${Format.faNum(percent.toLong())}٪", percent)
            }

            override fun onDone(pageLink: String, deleteLink: String) {
                val now = System.currentTimeMillis()
                val item = HistItem(
                    id = UUID.randomUUID().toString(),
                    name = job.name,
                    size = job.size,
                    pageLink = pageLink,
                    deleteLink = deleteLink,
                    uploadedAt = now,
                    expiresAt = now + HistoryStore.RETENTION_MS,
                    status = "active"
                )
                HistoryStore.add(this@UploadService, item)
                DeleteScheduler.schedule(this@UploadService, item)
                UiState.step = 3
                UiState.percent = 100
                UiState.resultId = item.id
                UiState.error = if (deleteLink.isBlank()) {
                    "لینک آماده‌ست، ولی لینک حذف از پیکوفایل نیومد؛ حذف خودکار دوازده‌ساعته برای این فایل کار نمی‌کنه."
                } else null
                notifyResult("لینک آماده‌ست", job.name)
                jobFinished()
            }

            override fun onError(message: String) {
                // Error must reach the visible UI (pick panel error line),
                // not only a notification.
                UiState.error = message
                UiState.status = message
                if (UiState.step == 2) UiState.step = 1
                UiState.notifyChanged()
                notifyResult("آپلود انجام نشد", message)
                jobFinished()
            }
        })
    }

    // ---------------- delete ----------------

    private fun runDelete(id: String) {
        val item = HistoryStore.find(this, id)
        if (item == null || item.status == "deleted") {
            jobFinished()
            return
        }
        if (item.deleteLink.isBlank()) {
            UiState.error = "برای «${item.name}» لینک حذف نداریم؛ حذف از سرور ممکن نیست."
            notifyResult("حذف ممکن نیست", UiState.error!!)
            jobFinished()
            return
        }
        updateNotification("در حال حذف فایل", item.name, -1)
        engine.delete(item.deleteLink, object : PicoEngine.DeleteCallback {
            override fun onDone() {
                HistoryStore.markDeleted(this@UploadService, id)
                UiState.notifyChanged()
                jobFinished()
            }

            override fun onError(message: String) {
                // Not marked deleted: server never confirmed.
                UiState.error = "حذف «${item.name}» انجام نشد: $message"
                notifyResult("حذف انجام نشد", item.name)
                jobFinished()
            }
        })
    }

    // ---------------- notifications ----------------

    private fun startForegroundCompat(notif: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(title: String, text: String, percent: Int) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, notification(title, text, percent))
    }

    private fun notifyResult(title: String, text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_DONE_ID, notification(title, text, -1, autoCancel = true))
    }

    private fun notification(
        title: String,
        text: String,
        percent: Int,
        autoCancel: Boolean = false
    ): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder.setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentIntent(open)
            .setOngoing(!autoCancel)
            .setAutoCancel(autoCancel)
        if (percent in 0..100) builder.setProgress(100, percent, false)
        return builder.build()
    }
}
