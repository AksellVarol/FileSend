package com.aksell.filesend

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/** Schedules the 12-hour auto-delete alarm for one history item. */
object DeleteScheduler {

    const val ACTION_DELETE_ID = "com.aksell.filesend.DELETE_ID"
    const val EXTRA_ID = "hist_id"

    fun schedule(ctx: Context, item: HistItem) {
        if (item.deleteLink.isBlank() || item.status != "active") return
        val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = pendingIntent(ctx, item.id)
        val at = item.expiresAt
        try {
            if (Build.VERSION.SDK_INT >= 31 && am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            } else {
                // Inexact fallback; app-open overdue check covers the rest.
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    fun rescheduleAll(ctx: Context) {
        HistoryStore.load(ctx)
            .filter { it.status == "active" && it.deleteLink.isNotBlank() }
            .forEach { schedule(ctx, it) }
    }

    private fun pendingIntent(ctx: Context, id: String): PendingIntent {
        val intent = Intent(ctx, DeleteReceiver::class.java).apply {
            action = ACTION_DELETE_ID
            putExtra(EXTRA_ID, id)
        }
        return PendingIntent.getBroadcast(
            ctx,
            id.hashCode() and 0x3FFFFFFF,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
