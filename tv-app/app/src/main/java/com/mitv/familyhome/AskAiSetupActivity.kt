package com.mitv.familyhome

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 問 AI 設定：向 Mac 中繼要一次性設定連結，顯示 QR Code，
 * 家人用手機掃描貼上 Gemini key；電視輪詢 /health 顯示完成。
 * 中繼密語存本機 SharedPreferences（部署時寫入），不進 repo、不顯示。
 */
class AskAiSetupActivity : AppCompatActivity() {

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())
    private val handler = Handler(Looper.getMainLooper())

    private lateinit var tvStatus: TextView
    private lateinit var tvCountdown: TextView
    private lateinit var ivQr: ImageView
    private lateinit var btnAction: Button

    private var secondsLeft = 0
    private var polling = false
    private var forceReset = false

    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }
    private val relayBase: String
        get() = prefs.getString(KEY_BASE, DEFAULT_BASE) ?: DEFAULT_BASE
    private val relaySecret: String
        get() = prefs.getString(KEY_SECRET, "") ?: ""

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (secondsLeft > 0) {
                secondsLeft--
                tvCountdown.text = "QR Code 有效時間：${secondsLeft / 60} 分 ${secondsLeft % 60} 秒"
                if (secondsLeft == 0) {
                    tvStatus.text = "QR Code 已過期，請按「重新產生」再掃一次"
                    polling = false
                }
                handler.postDelayed(this, 1000L)
            }
        }
    }

    private val pollRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!polling) return
            val self: Runnable = this
            uiScope.launch {
                val configured = withContext(Dispatchers.IO) { fetchKeyConfigured() }
                if (polling && configured == true && !forceReset) {
                    showDone()
                } else if (polling) {
                    handler.postDelayed(self, 3000L)
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        checkInitialState()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(pollRunnable)
        polling = false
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
            setPadding(dp(48), dp(28), dp(48), dp(28))
        }
        root.addView(TextView(this).apply {
            text = "🤖 問 AI 設定"
            textSize = 34f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        })
        tvStatus = TextView(this).apply {
            text = "正在連接家中 Mac 中繼…"
            textSize = 22f
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
        }
        root.addView(tvStatus)
        ivQr = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(380), dp(380))
            setBackgroundColor(Color.WHITE)
            visibility = android.view.View.GONE
        }
        root.addView(ivQr)
        root.addView(TextView(this).apply {
            text = "用手機掃描 QR Code，貼上 Gemini API key 後按儲存。\n手機需與電視連同一個 Wi-Fi；Key 只存家中 Mac，不會顯示在電視上。"
            textSize = 18f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })
        tvCountdown = TextView(this).apply {
            textSize = 18f
            setTextColor(Color.parseColor("#FBBF24"))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(tvCountdown)
        btnAction = Button(this).apply {
            text = "重新產生 QR Code"
            textSize = 18f
            isFocusable = true
            setOnClickListener {
                forceReset = true
                startSetupFlow()
            }
        }
        root.addView(btnAction)
        setContentView(root)
        btnAction.requestFocus()
    }

    private fun checkInitialState() {
        if (relaySecret.isEmpty()) {
            tvStatus.text = "尚未配對中繼密語，請先完成部署配對"
            btnAction.isEnabled = false
            return
        }
        uiScope.launch {
            val configured = withContext(Dispatchers.IO) { fetchKeyConfigured() }
            when (configured) {
                true -> showDone()
                false -> startSetupFlow()
                null -> tvStatus.text = "連不上家中 Mac 中繼（$relayBase），請確認 Mac 已開機後按「重新產生」"
            }
        }
    }

    private fun showDone() {
        polling = false
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(pollRunnable)
        ivQr.visibility = android.view.View.GONE
        tvCountdown.text = ""
        tvStatus.text = "✅ 設定完成，問 AI 已可使用"
        btnAction.text = "重新設定（更換 Key）"
        btnAction.isEnabled = true
    }

    private fun startSetupFlow() {
        if (relaySecret.isEmpty()) {
            tvStatus.text = "尚未配對中繼密語，請先完成部署配對"
            return
        }
        tvStatus.text = "正在產生設定 QR Code…"
        btnAction.isEnabled = false
        uiScope.launch {
            val result = withContext(Dispatchers.IO) { requestSetupUrl() }
            btnAction.isEnabled = true
            if (result == null) {
                tvStatus.text = "產生失敗，請確認 Mac 中繼運作中後再試"
                return@launch
            }
            val (url, expiresIn) = result
            val bmp = qrBitmap(url, 760)
            if (bmp == null) {
                tvStatus.text = "QR Code 產生失敗"
                return@launch
            }
            ivQr.setImageBitmap(bmp)
            ivQr.visibility = android.view.View.VISIBLE
            tvStatus.text = "請用手機掃描下方 QR Code"
            btnAction.text = "重新產生 QR Code"
            secondsLeft = expiresIn
            handler.removeCallbacks(tickRunnable)
            handler.post(tickRunnable)
            polling = true
            handler.removeCallbacks(pollRunnable)
            handler.postDelayed(pollRunnable, 3000L)
        }
    }

    private fun fetchKeyConfigured(): Boolean? {
        return try {
            val conn = (URL("$relayBase/health").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
            }
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().readText()
            JSONObject(body).optBoolean("key_configured", false)
        } catch (e: Exception) {
            null
        }
    }

    private fun requestSetupUrl(): Pair<String, Int>? {
        return try {
            val conn = (URL("$relayBase/setup/start").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("X-Relay-Secret", relaySecret)
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write("{}".toByteArray()) }
            if (conn.responseCode != 200) return null
            val body = conn.inputStream.bufferedReader().readText()
            val json = JSONObject(body)
            val url = json.optString("setup_url")
            if (url.isEmpty()) null else url to json.optInt("expires_in", 300)
        } catch (e: Exception) {
            null
        }
    }

    private fun qrBitmap(content: String, size: Int): Bitmap? {
        return try {
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, size, size)
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
            for (x in 0 until size) {
                for (y in 0 until size) {
                    bmp.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
                }
            }
            bmp
        } catch (e: Exception) {
            null
        }
    }

    companion object {
        const val PREFS = "ask_ai"
        const val KEY_SECRET = "relay_secret"
        const val KEY_BASE = "relay_base"
        const val DEFAULT_BASE = "http://192.168.50.226:8791"
    }
}
