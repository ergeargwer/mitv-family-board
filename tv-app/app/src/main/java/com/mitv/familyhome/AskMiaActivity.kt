package com.mitv.familyhome

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.media.MediaPlayer
import android.os.Bundle
import android.util.Base64
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 問 Mia（原型）：語音辨識（VoiceInput）→ Mac 中繼 POST /ask-mia {stream:true}
 * → 立即播放 ack「收到，我查一下」（B 感知延遲 <1 秒）→ 輪詢 GET /ask-mia/<id>
 * → 回答分句 audio_segments 逐句大字顯示＋播放（串流補答）。
 * 真 Mia 自動喚醒已接（hook 長連線等待佇列，推送式）。
 * 必須從主畫面「問 Mia」進入後按「開始說話」（遙控器語音鍵是系統搜尋）。
 */
class AskMiaActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())
    private lateinit var tvQuestion: TextView
    private lateinit var tvAnswer: TextView
    private lateinit var btnAsk: Button
    private lateinit var btnSetup: Button
    private var voice: VoiceInput? = null
    private var player: MediaPlayer? = null
    private val history = JSONArray()

    private val prefs by lazy { getSharedPreferences(AskAiSetupActivity.PREFS, Context.MODE_PRIVATE) }
    private val relayBase: String
        get() = prefs.getString(AskAiSetupActivity.KEY_BASE, AskAiSetupActivity.DEFAULT_BASE)
            ?: AskAiSetupActivity.DEFAULT_BASE
    private val relaySecret: String
        get() = prefs.getString(AskAiSetupActivity.KEY_SECRET, "") ?: ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        checkRelay()
    }

    override fun onDestroy() {
        voice?.destroy()
        stopPlayer()
        uiScope.cancel()
        super.onDestroy()
    }

    private fun buildUi() {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(64), dp(32), dp(64), dp(32))
        }
        root.addView(TextView(this).apply {
            text = "🌙 問 Mia（原型）"
            textSize = 36f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        tvQuestion = TextView(this).apply {
            text = "按「開始說話」，對 Mia 說出問題"
            textSize = 24f
            setTextColor(Color.parseColor("#93C5FD"))
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, dp(8))
        }
        root.addView(tvQuestion)
        tvAnswer = TextView(this).apply {
            text = ""
            textSize = 32f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        root.addView(ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(tvAnswer)
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        fun pillBg(normal: String, focused: String, radius: Int): StateListDrawable {
            fun shape(fill: String, stroke: String?, strokeW: Int) = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(radius).toFloat()
                setColor(Color.parseColor(fill))
                if (stroke != null) setStroke(dp(strokeW), Color.parseColor(stroke))
            }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused),
                    shape(focused, "#FFFFFF", 4))
                addState(intArrayOf(android.R.attr.state_pressed),
                    shape(focused, "#FFFFFF", 4))
                addState(intArrayOf(), shape(normal, "#334155", 1))
            }
        }
        fun styleBtn(b: Button, normal: String, focused: String) {
            b.background = pillBg(normal, focused, 999)
            b.setTextColor(Color.WHITE)
            b.stateListAnimator = null
            b.setOnFocusChangeListener { v, hasFocus ->
                v.animate().scaleX(if (hasFocus) 1.08f else 1f)
                    .scaleY(if (hasFocus) 1.08f else 1f).setDuration(120).start()
                v.elevation = if (hasFocus) dp(12).toFloat() else dp(2).toFloat()
            }
        }
        btnAsk = Button(this).apply {
            text = "🎤 開始說話"
            textSize = 26f
            isFocusable = true
            setPadding(dp(40), dp(18), dp(40), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT).apply { setMargins(0, 0, dp(24), 0) }
            setOnClickListener { startAsk() }
        }
        styleBtn(btnAsk, "#1D4ED8", "#2563EB")
        btnSetup = Button(this).apply {
            text = "⚙"
            textSize = 28f
            isFocusable = true
            contentDescription = "設定"
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener {
                startActivity(Intent(this@AskMiaActivity, AskAiSetupActivity::class.java))
            }
        }
        styleBtn(btnSetup, "#1E293B", "#334155")
        val btnExit = Button(this).apply {
            text = "結束"
            textSize = 22f
            isFocusable = true
            setPadding(dp(36), dp(18), dp(36), dp(18))
            setOnClickListener { finish() }
        }
        styleBtn(btnExit, "#1E293B", "#475569")
        row.addView(btnAsk); row.addView(btnExit)
        root.addView(row)
        val frame = FrameLayout(this)
        frame.addView(root)
        frame.addView(btnSetup, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END).apply { setMargins(0, dp(24), dp(32), 0) })
        setContentView(frame)
        btnAsk.requestFocus()
    }

    private fun checkRelay() {
        if (relaySecret.isEmpty()) {
            tvAnswer.text = "尚未配對中繼密語，請先完成部署配對。"
            btnAsk.isEnabled = false
            return
        }
        uiScope.launch {
            val configured = withContext(Dispatchers.IO) {
                try {
                    val conn = (URL("$relayBase/health").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 5000; readTimeout = 5000
                    }
                    if (conn.responseCode != 200) null
                    else JSONObject(conn.inputStream.bufferedReader().readText())
                        .optBoolean("key_configured", false)
                } catch (e: Exception) { null }
            }
            when (configured) {
                true -> { /* ready */ }
                false -> tvAnswer.text = "中繼尚未設定完成，請先用「問 AI」完成設定。"
                null -> tvAnswer.text = "現在連不上家中 Mac 中繼，請確認 Mac 已開機後再試。"
            }
            if (configured != true) btnAsk.isEnabled = configured == true
        }
    }

    private fun startAsk() {
        stopPlayer()
        val v = VoiceInput(this).also { voice = it }
        if (!v.isAvailable()) {
            tvAnswer.text = "這台電視的語音辨識目前不可用。"
            return
        }
        btnAsk.isEnabled = false
        v.start(
            onResult = { question ->
                tvQuestion.text = "你問：$question"
                tvAnswer.text = "收到，我查一下…"
                askRelay(question)
            },
            onError = { message ->
                btnAsk.isEnabled = true
                tvAnswer.text = "沒有聽清楚（$message），請再按「開始說話」試一次。"
            }
        )
    }

    private fun askRelay(question: String) {
        uiScope.launch {
            // B 立即回應：stream 模式中繼立即回 ack 語音，不等 Mia 回答
            val ack = withContext(Dispatchers.IO) {
                try {
                    val body = JSONObject().apply {
                        put("question", question)
                        put("history", history)
                        put("stream", true)
                    }
                    val conn = (URL("$relayBase/ask-mia").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 10000
                        readTimeout = 15000
                        doOutput = true
                        setRequestProperty("X-Relay-Secret", relaySecret)
                        setRequestProperty("Content-Type", "application/json")
                    }
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
                    val text = stream?.bufferedReader()?.readText().orEmpty()
                    conn.responseCode to JSONObject(text)
                } catch (e: Exception) {
                    -1 to JSONObject().put("error", JSONObject().put("message", e.message ?: "連線失敗"))
                }
            }
            val (ackCode, ackJson) = ack
            if (ackCode == 200) { // 舊版中繼直接回回答
                showAnswer(question, ackJson)
                return@launch
            }
            val qid = ackJson.optString("id")
            if (ackCode != 202 || qid.isBlank()) {
                finishAsk()
                val msg = ackJson.optJSONObject("error")?.optString("message").orEmpty()
                tvAnswer.text = if (msg.isNotBlank()) "現在無法回答：$msg" else "現在無法回答，請稍後再試。"
                return@launch
            }
            val ackAudio = ackJson.optString("ack_audio_base64")
            if (ackAudio.isNotBlank()) playAudio(ackAudio)
            // 輪詢回答（區網 2 秒一次，上限約 150 秒）
            var waited = 0
            while (waited < 150_000) {
                delay(2000); waited += 2000
                val result = withContext(Dispatchers.IO) {
                    try {
                        val conn = (URL("$relayBase/ask-mia/$qid").openConnection() as HttpURLConnection).apply {
                            connectTimeout = 5000
                            readTimeout = 60000 // 含分句 TTS 合成
                            setRequestProperty("X-Relay-Secret", relaySecret)
                        }
                        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
                        val text = stream?.bufferedReader()?.readText().orEmpty()
                        conn.responseCode to JSONObject(text)
                    } catch (e: Exception) {
                        -1 to JSONObject()
                    }
                }
                val (code, json) = result
                if (code == 200 || json.optString("answer").isNotBlank()) {
                    showAnswer(question, json)
                    return@launch
                }
                if (code == 404) break
            }
            finishAsk()
            tvAnswer.text = "問題已送給 Mia，她還沒回覆，請稍後再問一次。"
        }
    }

    private fun finishAsk() {
        btnAsk.isEnabled = true
        btnAsk.text = "🎤 再問一句"
        btnAsk.requestFocus()
    }

    private fun showAnswer(question: String, json: JSONObject) {
        finishAsk()
        val answer = json.optString("answer")
        if (answer.isBlank()) {
            val msg = json.optJSONObject("error")?.optString("message").orEmpty()
            tvAnswer.text = if (msg.isNotBlank()) "現在無法回答：$msg" else "現在無法回答，請稍後再試。"
            return
        }
        history.put(JSONObject().put("role", "user").put("content", question))
        history.put(JSONObject().put("role", "assistant").put("content", answer))
        val segments = json.optJSONArray("audio_segments")
        if (segments != null && segments.length() > 0) {
            // 串流補答：逐句顯示＋播放
            tvAnswer.text = ""
            playSegments(segments, 0)
        } else {
            tvAnswer.text = answer
            val audio = json.optString("audio_base64")
            if (audio.isNotBlank()) playAudio(audio)
        }
    }

    private fun playSegments(segments: JSONArray, index: Int) {
        if (index >= segments.length()) return
        val seg = segments.optJSONObject(index) ?: return
        val text = seg.optString("text")
        if (text.isNotBlank()) {
            tvAnswer.text = if (tvAnswer.text.isNullOrBlank()) text
                            else "${tvAnswer.text}$text"
        }
        val audio = seg.optString("audio_base64")
        if (audio.isBlank()) {
            playSegments(segments, index + 1)
            return
        }
        playAudio(audio) { playSegments(segments, index + 1) }
    }

    private fun playAudio(base64: String, onDone: (() -> Unit)? = null) {
        try {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            val file = File(cacheDir, "ask-mia-answer.audio")
            file.writeBytes(bytes)
            stopPlayer()
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                setOnPreparedListener { it.start() }
                setOnCompletionListener { stopPlayer(); onDone?.invoke() }
                setOnErrorListener { _, _, _ -> stopPlayer(); onDone?.invoke(); true }
                prepareAsync()
            }
        } catch (e: Exception) {
            // 文字已顯示，語音播放失敗不擋畫面
        }
    }

    private fun stopPlayer() {
        try { player?.stop() } catch (_: Exception) {}
        try { player?.release() } catch (_: Exception) {}
        player = null
    }
}
