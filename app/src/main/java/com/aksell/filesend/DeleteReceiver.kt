package com.aksell.filesend

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** Alarm (12h auto-delete) and boot (reschedule + overdue sweep) entry point. */
class DeleteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                DeleteScheduler.rescheduleAll(context)
                startService(context, UploadService.ACTION_DELETE_OVERDUE, null)
            }
            DeleteScheduler.ACTION_DELETE_ID -> {
                val id = intent.getStringExtra(DeleteScheduler.EXTRA_ID)
                if (id != null) startService(context, UploadService.ACTION_DELETE, id)
            }
        }
    }

    private fun startService(ctx: Context, action: String, id: String?) {
        val svc = Intent(ctx, UploadService::class.java).apply {
            this.action = action
            if (id != null) putExtra(DeleteScheduler.EXTRA_ID, id)
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc)
            else ctx.startService(svc)
        } catch (e: Exception) {
            // Foreground-service start can be refused from background on some
            // Android versions; the app-open overdue check will retry.
        }
    }
}
