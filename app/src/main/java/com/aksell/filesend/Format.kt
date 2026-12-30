package com.aksell.filesend

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Pure formatting / expiry logic. No Android dependencies, unit-testable on the JVM. */
object Format {

    private val faDigits = charArrayOf('۰', '۱', '۲', '۳', '۴', '۵', '۶', '۷', '۸', '۹')

    fun fa(text: String): String {
        val sb = StringBuilder(text.length)
        for (c in text) {
            sb.append(if (c in '0'..'9') faDigits[c - '0'] else c)
        }
        return sb.toString()
    }

    fun faNum(n: Long): String = fa(n.toString())

    fun faSize(bytes: Long): String {
        if (bytes < 0) return "نامشخص"
        val kb = 1024.0
        val mb = kb * 1024
        val gb = mb * 1024
        return when {
            bytes < kb -> "${faNum(bytes)} بایت"
            bytes < mb -> "${fa(String.format(Locale.US, "%.0f", bytes / kb))} کیلوبایت"
            bytes < gb -> "${fa(String.format(Locale.US, "%.1f", bytes / mb))} مگابایت"
            else -> "${fa(String.format(Locale.US, "%.2f", bytes / gb))} گیگابایت"
        }
    }

    fun faSpeed(bytesPerSec: Double): String {
        if (bytesPerSec <= 0) return ""
        val mb = bytesPerSec / (1024.0 * 1024.0)
        return if (mb >= 0.1) {
            "${fa(String.format(Locale.US, "%.1f", mb))} مگابایت بر ثانیه"
        } else {
            "${fa(String.format(Locale.US, "%.0f", bytesPerSec / 1024.0))} کیلوبایت بر ثانیه"
        }
    }

    fun faEta(seconds: Long): String {
        if (seconds < 0) return ""
        return when {
            seconds < 60 -> "حدود ${faNum(seconds)} ثانیه مانده"
            seconds < 3600 -> "حدود ${faNum((seconds + 59) / 60)} دقیقه مانده"
            else -> "حدود ${faNum((seconds + 3599) / 3600)} ساعت مانده"
        }
    }

    /** «امروز، ساعت ۱۴:۳۰» / «دیروز، ساعت ۲۱:۰۰» / «۱۴۰۵/۱۰/۰۹، ساعت ۱۸:۰۰» (Gregorian date, fa digits). */
    fun dayTime(ts: Long, now: Long = System.currentTimeMillis()): String {
        val time = SimpleDateFormat("HH:mm", Locale.US).format(Date(ts))
        val cal = Calendar.getInstance().apply { timeInMillis = ts }
        val today = Calendar.getInstance().apply { timeInMillis = now }
        val yesterday = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -1) }
        val sameDay = { a: Calendar, b: Calendar ->
            a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
                a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        }
        val day = when {
            sameDay(cal, today) -> "امروز"
            sameDay(cal, yesterday) -> "دیروز"
            else -> SimpleDateFormat("yyyy/MM/dd", Locale.US).format(Date(ts))
        }
        return fa("$day، ساعت $time")
    }

    enum class BadgeKind { GREEN, ORANGE, RED, GRAY }

    data class Badge(val kind: BadgeKind, val text: String)

    /**
     * Expiry badge for a history item.
     * status: "active" or "deleted".
     */
    fun expiryBadge(status: String, expiresAt: Long, now: Long = System.currentTimeMillis()): Badge {
        if (status == "deleted") return Badge(BadgeKind.GRAY, "حذف شده")
        val remainMs = expiresAt - now
        if (remainMs <= 0) return Badge(BadgeKind.RED, "منقضی شده")
        val remainMin = remainMs / 60000
        if (remainMin < 60) return Badge(BadgeKind.ORANGE, "کمتر از یک ساعت")
        val hours = remainMin / 60
        return Badge(BadgeKind.GREEN, "${faNum(hours)} ساعت مانده")
    }

    fun isExpired(status: String, expiresAt: Long, now: Long = System.currentTimeMillis()): Boolean =
        status != "deleted" && now >= expiresAt

    /** Emoji icon by file extension. */
    fun typeIcon(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return when (ext) {
            "mp4", "mkv", "mov", "avi", "webm", "3gp", "m4v" -> "🎬"
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic" -> "🖼️"
            "mp3", "wav", "ogg", "m4a", "aac", "flac" -> "🎵"
            "zip", "rar", "7z", "tar", "gz" -> "📦"
            "pdf" -> "📕"
            "doc", "docx", "txt", "rtf", "odt" -> "📄"
            "xls", "xlsx", "csv" -> "📊"
            "apk" -> "📱"
            "srt", "vtt" -> "💬"
            else -> "📄"
        }
    }
}
