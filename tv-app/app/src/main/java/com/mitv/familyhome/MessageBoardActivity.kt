package com.mitv.familyhome

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MessageBoardActivity : AppCompatActivity() {

    private lateinit var tvBoardTitle: TextView
    private lateinit var tvEmptyAll: TextView
    private lateinit var rvAllMessages: RecyclerView
    private lateinit var repository: BoardRepository
    private lateinit var adapter: MessageAdapter

    companion object {
        private const val REQUEST_SPEECH = 1001
        private const val REQUEST_RECORD_AUDIO = 1002
    }

    private val voiceInput by lazy { VoiceInput(this) }

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())
    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoRefreshRunnable = object : Runnable {
        override fun run() {
            refreshNow(silent = true)
            mainHandler.postDelayed(this, repository.syncIntervalMs())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_message_board)

        repository = BoardRepository(this)
        tvBoardTitle = findViewById(R.id.tvBoardTitle)
        tvEmptyAll = findViewById(R.id.tvEmptyAll)
        rvAllMessages = findViewById(R.id.rvAllMessages)

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnBoardRefresh).setOnClickListener { refreshNow(silent = false) }
        findViewById<Button>(R.id.btnVoiceMessage).setOnClickListener { startVoiceMessage() }
        findViewById<Button>(R.id.btnBoardSettings).setOnClickListener {
            BoardDialogs.showSettings(this, repository)
        }

        adapter = MessageAdapter(repository) { msg ->
            TvSystemHelper.showMessageDetailDialog(this, msg, repository) { deleteMessage(msg) }
        }
        rvAllMessages.layoutManager = GridLayoutManager(this, 3)
        rvAllMessages.adapter = adapter

        renderMessages(repository.loadCached().messages)
    }

    override fun onResume() {
        super.onResume()
        // 開啟/回到前景立即同步，之後定期刷新（有 Token 60 秒、無 Token 2 分鐘）
        mainHandler.removeCallbacks(autoRefreshRunnable)
        mainHandler.post(autoRefreshRunnable)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(autoRefreshRunnable)
    }

    override fun onDestroy() {
        voiceInput.destroy()
        super.onDestroy()
        uiScope.cancel()
    }

    private fun refreshNow(silent: Boolean) {
        uiScope.launch {
            repository.fetchLatest()
                .onSuccess { payload ->
                    renderMessages(payload.messages)
                }
                .onFailure {
                    if (!silent) {
                        Toast.makeText(this@MessageBoardActivity, "更新失敗，顯示本機快取", Toast.LENGTH_SHORT).show()
                    }
                }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SPEECH) return
        val spoken = if (resultCode == Activity.RESULT_OK) {
            data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
        } else ""
        if (spoken.isBlank()) {
            Toast.makeText(this, "沒有辨識到語音，可改用鍵盤輸入", Toast.LENGTH_SHORT).show()
        }
        showCompose(spoken)
    }

    private fun startVoiceMessage() {
        if (!BoardDialogs.requireToken(this, repository)) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_RECORD_AUDIO
            )
            return
        }
        listenVoice()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_RECORD_AUDIO) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            listenVoice()
        } else {
            Toast.makeText(this, "未授權麥克風，改用鍵盤輸入", Toast.LENGTH_LONG).show()
            showCompose("")
        }
    }

    private fun listenVoice() {
        if (voiceInput.isAvailable()) {
            voiceInput.start(
                onResult = { spoken -> showCompose(spoken) },
                onError = { message ->
                    Toast.makeText(this, "$message，改用鍵盤輸入", Toast.LENGTH_LONG).show()
                    showCompose("")
                }
            )
            return
        }
        // fallback：原 RecognizerIntent activity 路徑
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-TW")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "zh-TW")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "請說出留言內容")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }
        if (intent.resolveActivity(packageManager) == null) {
            Toast.makeText(this, "此電視無語音辨識服務，改用鍵盤輸入", Toast.LENGTH_LONG).show()
            showCompose("")
            return
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_SPEECH)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "無法啟動語音辨識，改用鍵盤輸入", Toast.LENGTH_LONG).show()
            showCompose("")
        }
    }

    private fun showCompose(initialText: String) {
        BoardDialogs.showCompose(this, repository, initialText) { author, text ->
            uiScope.launch {
                Toast.makeText(this@MessageBoardActivity, "正在送出留言...", Toast.LENGTH_SHORT).show()
                repository.addMessage(author, text)
                    .onSuccess { payload ->
                        renderMessages(payload.messages)
                        Toast.makeText(this@MessageBoardActivity, "留言已送出", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { err -> BoardDialogs.writeError(this@MessageBoardActivity, err) }
            }
        }
    }

    private fun deleteMessage(msg: FamilyMessage) {
        if (!BoardDialogs.requireToken(this, repository)) return
        BoardDialogs.confirmDelete(this, msg) {
            uiScope.launch {
                repository.deleteMessage(msg.id)
                    .onSuccess { payload ->
                        renderMessages(payload.messages)
                        Toast.makeText(this@MessageBoardActivity, "留言已刪除", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { err -> BoardDialogs.writeError(this@MessageBoardActivity, err) }
            }
        }
    }

    private fun renderMessages(list: List<FamilyMessage>) {
        tvBoardTitle.text = "📺 阿嬤的電視留言板（${list.size}）"
        adapter.submitList(list)
        tvEmptyAll.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }
}
