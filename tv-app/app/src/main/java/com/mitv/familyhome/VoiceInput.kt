package com.mitv.familyhome

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * 直接用 SpeechRecognizer API 辨識（不經 RecognizerIntent activity）。
 * 小米電視 Katniss VoiceInputActivity 不以標準 EXTRA_RESULTS 回傳，改走此路徑。
 */
class VoiceInput(private val activity: Activity) {

    private var recognizer: SpeechRecognizer? = null
    private var dialog: AlertDialog? = null
    private var partialView: TextView? = null
    private var finished = false

    fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(activity)

    /** onResult(text) 辨識成功；onError(message) 失敗原因（中文），呼叫端 fallback 鍵盤。 */
    fun start(onResult: (String) -> Unit, onError: (String) -> Unit) {
        finished = false
        destroyRecognizer()
        val sr = try {
            SpeechRecognizer.createSpeechRecognizer(activity)
        } catch (e: Exception) {
            onError("無法建立語音辨識器：${e.message ?: "未知錯誤"}")
            return
        }
        recognizer = sr

        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val status = TextView(activity).apply {
            text = "🎤 聆聽中，請對遙控器說話…"
            textSize = 22f
        }
        val partial = TextView(activity).apply {
            text = ""
            textSize = 20f
            setPadding(0, pad / 2, 0, 0)
        }
        partialView = partial
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(status)
            addView(partial)
        }
        dialog = AlertDialog.Builder(activity)
            .setView(layout)
            .setNegativeButton("取消") { _, _ -> cancel() }
            .setOnCancelListener { cancel() }
            .show()

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                status.text = "🎤 聆聽中，請對遙控器說話…"
            }
            override fun onBeginningOfSpeech() { status.text = "🎤 正在聆聽…" }
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { status.text = "⏳ 辨識中…" }
            override fun onError(error: Int) {
                if (finished) return
                finished = true
                dismissDialog()
                destroyRecognizer()
                onError(errorMessage(error))
            }
            override fun onResults(results: Bundle?) {
                if (finished) return
                finished = true
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val best = list?.firstOrNull { it.isNotBlank() }.orEmpty()
                dismissDialog()
                destroyRecognizer()
                if (best.isBlank()) onError("沒有辨識到語音") else onResult(best)
            }
            override fun onPartialResults(partialResults: Bundle?) {
                val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = list?.firstOrNull().orEmpty()
                if (text.isNotBlank()) partialView?.text = text
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-TW")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-TW")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, activity.packageName)
        }
        try {
            sr.startListening(intent)
        } catch (e: Exception) {
            if (!finished) {
                finished = true
                dismissDialog()
                destroyRecognizer()
                onError("無法啟動語音辨識：${e.message ?: "未知錯誤"}")
            }
        }
    }

    fun cancel() {
        finished = true
        try { recognizer?.cancel() } catch (_: Exception) {}
        dismissDialog()
        destroyRecognizer()
    }

    fun destroy() {
        finished = true
        dismissDialog()
        destroyRecognizer()
    }

    private fun dismissDialog() {
        try { dialog?.dismiss() } catch (_: Exception) {}
        dialog = null
        partialView = null
    }

    private fun destroyRecognizer() {
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    companion object {
        fun errorMessage(error: Int): String = when (error) {
            SpeechRecognizer.ERROR_AUDIO -> "錄音失敗，請確認遙控器麥克風"
            SpeechRecognizer.ERROR_CLIENT -> "語音辨識被中斷"
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "缺少麥克風權限"
            SpeechRecognizer.ERROR_NETWORK -> "網路錯誤，語音辨識需要網路"
            SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "網路逾時，請再試一次"
            SpeechRecognizer.ERROR_NO_MATCH -> "沒有辨識到語音，請靠近遙控器再說一次"
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "語音辨識忙碌中，請稍候再試"
            SpeechRecognizer.ERROR_SERVER -> "語音辨識伺服器錯誤"
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "沒有聽到聲音，請對遙控器說話"
            else -> "語音辨識失敗（錯誤碼 $error）"
        }
    }
}
