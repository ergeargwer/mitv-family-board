package com.mitv.familyhome

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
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

    // Token / 作者設定（僅存本機 SharedPreferences，不寫 log）
    fun hasToken(): Boolean = !prefs.getString(KEY_TOKEN, null).isNullOrBlank()
    fun maskedToken(): String {
        val t = prefs.getString(KEY_TOKEN, null).orEmpty()
        return if (t.length <= 8) "••••" else "••••" + t.takeLast(4)
    }
    fun saveToken(token: String) { prefs.edit().putString(KEY_TOKEN, token.trim()).apply() }
    fun clearToken() { prefs.edit().remove(KEY_TOKEN).apply() }
    fun lastAuthor(): String = prefs.getString(KEY_AUTHOR, "電視") ?: "電視"
    fun saveAuthor(author: String) { prefs.edit().putString(KEY_AUTHOR, author).apply() }

    /** 前景同步間隔：有 Token 走 API 額度充足 60 秒；無 Token 2 分鐘（未授權 API 60 次/小時上限內）。 */
    fun syncIntervalMs(): Long = if (hasToken()) SYNC_INTERVAL_TOKEN_MS else SYNC_INTERVAL_ANON_MS

    suspend fun fetchLatest(): Result<BoardPayload> = withContext(Dispatchers.IO) {
        runCatching {
            // 優先 GitHub Contents API（即時，無 CDN 快取延遲）；失敗 fallback raw 網址
            val body = runCatching { fetchViaGitHubApi() }.getOrElse { fetchViaRawUrl() }
            val payload = parseJson(body)
            cache(body)
            payload
        }
    }

    private fun fetchViaGitHubApi(): String {
        val url = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/contents/docs/messages.json?ref=main"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            requestMethod = "GET"
            useCaches = false
            setRequestProperty("Accept", "application/vnd.github.raw+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            setRequestProperty("Cache-Control", "no-cache")
            prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }?.let {
                setRequestProperty("Authorization", "Bearer $it")
            }
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("GitHub API HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { conn.disconnect() }
    }

    private fun fetchViaRawUrl(): String {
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
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally { conn.disconnect() }
    }


    suspend fun addMessage(author: String, text: String): Result<BoardPayload> =
        mutateBoard("電視留言：新增") { root ->
            val arr = root.optJSONArray("messages") ?: JSONArray().also { root.put("messages", it) }
            val msg = JSONObject()
                .put("id", "msg_" + System.currentTimeMillis() + "_tv")
                .put("author", author)
                .put("text", text)
                .put("image", "")
                .put("createdAt", TimeFormatters.nowIso())
                .put("pinned", false)
            val newArr = JSONArray().put(msg)
            for (i in 0 until arr.length()) newArr.put(arr.get(i))
            root.put("messages", newArr)
            true
        }

    suspend fun deleteMessage(id: String): Result<BoardPayload> =
        mutateBoard("電視留言：刪除") { root ->
            val arr = root.optJSONArray("messages") ?: return@mutateBoard false
            val newArr = JSONArray()
            var removed = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                if (obj != null && obj.optString("id") == id) removed = true
                else newArr.put(arr.get(i))
            }
            if (removed) root.put("messages", newArr)
            removed
        }

    /** GitHub Contents API 讀-改-寫，409 衝突重新抓取重試一次。 */
    private suspend fun mutateBoard(
        commitMessage: String,
        mutate: (JSONObject) -> Boolean
    ): Result<BoardPayload> = withContext(Dispatchers.IO) {
        runCatching {
            val token = prefs.getString(KEY_TOKEN, null)?.takeIf { it.isNotBlank() }
                ?: throw BoardWriteException(401, "尚未設定 Token")
            var lastError: Exception? = null
            repeat(2) { attempt ->
                try {
                    val (sha, root) = fetchFromGitHub(token)
                    if (!mutate(root)) {
                        throw BoardWriteException(404, "找不到這則留言，可能已被刪除")
                    }
                    root.put("updatedAt", TimeFormatters.nowIso())
                    if (!root.has("version")) root.put("version", 1)
                    val body = root.toString(2)
                    putToGitHub(token, sha, body, commitMessage)
                    cache(body)
                    return@runCatching parseJson(body)
                } catch (e: BoardWriteException) {
                    lastError = e
                    if (e.code != 409 || attempt == 1) throw e
                }
            }
            throw lastError ?: IllegalStateException("寫入失敗")
        }
    }

    private fun fetchFromGitHub(token: String): Pair<String, JSONObject> {
        val conn = openGitHub(token, "GET", "?ref=main")
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw BoardWriteException(code, "讀取失敗 HTTP $code")
            val resp = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            val decoded = String(
                Base64.decode(resp.optString("content").replace("\n", ""), Base64.DEFAULT),
                Charsets.UTF_8
            )
            return resp.optString("sha") to JSONObject(decoded)
        } finally { conn.disconnect() }
    }

    private fun putToGitHub(token: String, sha: String, body: String, message: String) {
        val conn = openGitHub(token, "PUT", "")
        try {
            val payload = JSONObject()
                .put("message", message)
                .put("content", Base64.encodeToString(body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP))
                .put("sha", sha)
                .put("branch", "main")
            conn.doOutput = true
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) throw BoardWriteException(code, "寫入失敗 HTTP $code")
        } finally { conn.disconnect() }
    }

    private fun openGitHub(token: String, method: String, query: String): HttpURLConnection {
        val url = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/contents/docs/messages.json$query"
        return (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 15_000
            requestMethod = method
            useCaches = false
            setRequestProperty("Authorization", "Bearer $token")
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
            if (method == "PUT") setRequestProperty("Content-Type", "application/json")
        }
    }

    private fun cache(body: String) {
        prefs.edit()
            .putString(KEY_CACHE_JSON, body)
            .putLong(KEY_LAST_SYNC, System.currentTimeMillis())
            .apply()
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
                        pinned = obj.optBoolean("pinned", false),
                        author = obj.optString("author", "")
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
        private const val KEY_TOKEN = "github_token"
        private const val KEY_AUTHOR = "last_author"
        private const val REPO_OWNER = "ergeargwer"
        private const val REPO_NAME = "mitv-family-board"
        const val SYNC_INTERVAL_TOKEN_MS = 60L * 1000L // 有 Token：60 秒
        const val SYNC_INTERVAL_ANON_MS = 2L * 60L * 1000L // 無 Token：2 分鐘
    }
}
