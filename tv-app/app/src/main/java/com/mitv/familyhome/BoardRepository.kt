package com.mitv.familyhome

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

class BoardRepository(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun loadCached(): BoardPayload {
        val raw = prefs.getString(KEY_CACHE_JSON, null) ?: return BoardPayload("", emptyList())
        return runCatching { parseJson(raw) }.getOrDefault(BoardPayload("", emptyList()))
    }

    fun getLastSyncTime(): Long = prefs.getLong(KEY_LAST_SYNC, 0L)

    suspend fun fetchLatest(): Result<BoardPayload> = withContext(Dispatchers.IO) {
        runCatching {
            val urlStr = "${BuildConfig.BOARD_BASE_URL}messages.json?t=${System.currentTimeMillis()}"
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                requestMethod = "GET"
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val payload = parseJson(body)
                prefs.edit()
                    .putString(KEY_CACHE_JSON, body)
                    .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
                    .apply()
                payload
            } finally {
                conn.disconnect()
            }
        }
    }

    fun resolveImageUrl(imagePath: String): String {
        if (imagePath.isBlank()) return ""
        if (imagePath.startsWith("http://") || imagePath.startsWith("https://")) {
            return imagePath
        }
        return "${BuildConfig.BOARD_BASE_URL}${imagePath.trimStart('/')}"
    }

    private fun parseJson(raw: String): BoardPayload {
        val root = JSONObject(raw)
        val updatedAt = root.optString("updatedAt", "")
        val arr = root.optJSONArray("messages")
        val list = mutableListOf<FamilyMessage>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(
                    FamilyMessage(
                        id = obj.optString("id", "msg_$i"),
                        text = obj.optString("text", ""),
                        image = obj.optString("image", ""),
                        createdAt = obj.optString("createdAt", ""),
                        pinned = obj.optBoolean("pinned", false)
                    )
                )
            }
        }
        val sorted = list.sortedWith(
            compareByDescending<FamilyMessage> { it.pinned }
                .thenByDescending { TimeFormatters.parseIsoMillis(it.createdAt) }
        )
        return BoardPayload(updatedAt = updatedAt, messages = sorted)
    }

    companion object {
        private const val PREFS_NAME = "mitv_board_cache"
        private const val KEY_CACHE_JSON = "messages_json"
        private const val KEY_LAST_SYNC = "last_sync_millis"
        const val SYNC_INTERVAL_MS = 30L * 60L * 1000L // 30 minutes
    }
}
