package com.mitv.familyhome

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class FamilyMessage(
    val id: String,
    val text: String,
    val image: String,
    val createdAt: String,
    val pinned: Boolean,
    val author: String = ""
)

data class BoardPayload(
    val updatedAt: String,
    val messages: List<FamilyMessage>
)

object TimeFormatters {
    private val weekdayNames = arrayOf("日", "一", "二", "三", "四", "五", "六")

    fun formatClock(date: Date = Date()): String {
        return SimpleDateFormat("HH:mm", Locale.TAIWAN).format(date)
    }

    fun formatDateWithWeekday(date: Date = Date()): String {
        val cal = java.util.Calendar.getInstance().apply { time = date }
        val year = cal.get(java.util.Calendar.YEAR)
        val month = cal.get(java.util.Calendar.MONTH) + 1
        val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
        val weekday = weekdayNames[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1]
        return "${year}年${month}月${day}日 星期${weekday}"
    }

    fun formatIsoShort(iso: String): String {
        if (iso.isBlank()) return ""
        val parsed = parseIso(iso) ?: return iso
        val cal = java.util.Calendar.getInstance().apply { time = parsed }
        val month = cal.get(java.util.Calendar.MONTH) + 1
        val day = cal.get(java.util.Calendar.DAY_OF_MONTH)
        val weekday = weekdayNames[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1]
        val hhmm = SimpleDateFormat("HH:mm", Locale.TAIWAN).format(parsed)
        return "${month}/${day} (週${weekday}) ${hhmm}"
    }

    fun nowIso(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("Asia/Taipei")
        return fmt.format(Date())
    }

    fun parseIsoMillis(iso: String): Long {
        return parseIso(iso)?.time ?: 0L
    }

    private fun parseIso(iso: String): Date? {
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        )
        for (pattern in patterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US)
                if (pattern.endsWith("'Z'")) {
                    fmt.timeZone = TimeZone.getTimeZone("UTC")
                }
                val d = fmt.parse(iso)
                if (d != null) return d
            } catch (_: Exception) {
            }
        }
        return null
    }
}
