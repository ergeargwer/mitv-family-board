package com.mitv.familyhome

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import java.util.Date

class MainActivity : AppCompatActivity() {

    private lateinit var tvClock: TextView
    private lateinit var tvDate: TextView
    private lateinit var tvSyncStatus: TextView
    private lateinit var tvBoardCountHint: TextView
    private lateinit var tvEmptyPreview: TextView
    private lateinit var rvPreviewMessages: RecyclerView

    private lateinit var repository: BoardRepository
    private lateinit var previewAdapter: MessageAdapter

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())
    private val mainHandler = Handler(Looper.getMainLooper())

    private val clockRunnable = object : Runnable {
        override fun run() {
            val now = Date()
            tvClock.text = TimeFormatters.formatClock(now)
            tvDate.text = TimeFormatters.formatDateWithWeekday(now)
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private val autoSyncRunnable = object : Runnable {
        override fun run() {
            syncMessages(showToastOnResult = false)
            mainHandler.postDelayed(this, repository.syncIntervalMs())
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        repository = BoardRepository(this)

        tvClock = findViewById(R.id.tvClock)
        tvDate = findViewById(R.id.tvDate)
        tvSyncStatus = findViewById(R.id.tvSyncStatus)
        tvBoardCountHint = findViewById(R.id.tvBoardCountHint)
        tvEmptyPreview = findViewById(R.id.tvEmptyPreview)
        rvPreviewMessages = findViewById(R.id.rvPreviewMessages)

        setupShortcuts()
        setupPreviewList()
        renderPayload(repository.loadCached())
    }

    override fun onResume() {
        super.onResume()
        mainHandler.removeCallbacks(clockRunnable)
        mainHandler.post(clockRunnable)

        // 回到前景立即同步，之後依間隔定期同步（有 Token 60 秒、無 Token 2 分鐘）
        mainHandler.removeCallbacks(autoSyncRunnable)
        mainHandler.post(autoSyncRunnable)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(clockRunnable)
        mainHandler.removeCallbacks(autoSyncRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // 作為電視主畫面時，按返回鍵不退出 Launcher
    }

    private fun setupShortcuts() {
        val cardYoutube = findViewById<View>(R.id.cardYoutube)
        val cardAirScreen = findViewById<View>(R.id.cardAirScreen)
        val cardInputSource = findViewById<View>(R.id.cardInputSource)
        val cardMessageBoard = findViewById<View>(R.id.cardMessageBoard)
        val cardAskAiSetup = findViewById<View>(R.id.cardAskAiSetup)
        val cardAskMia = findViewById<View>(R.id.cardAskMia)
        val btnRefresh = findViewById<Button>(R.id.btnRefresh)
        val btnSettings = findViewById<Button>(R.id.btnSettings)

        listOf(cardYoutube, cardAirScreen, cardInputSource, cardMessageBoard, cardAskAiSetup, cardAskMia).forEach { tile ->
            tile.setOnFocusChangeListener { v, hasFocus ->
                val scale = if (hasFocus) 1.05f else 1.0f
                v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            }
        }

        cardYoutube.setOnClickListener { TvSystemHelper.launchYouTube(this) }
        cardAirScreen.setOnClickListener { TvSystemHelper.launchIphoneMirror(this) }
        cardInputSource.setOnClickListener { TvSystemHelper.switchToKtv(this) }
        cardMessageBoard.setOnClickListener {
            startActivity(Intent(this, MessageBoardActivity::class.java))
        }
        cardAskAiSetup.setOnClickListener {
            startActivity(Intent(this, AskAiActivity::class.java))
        }
        cardAskMia.setOnClickListener {
            startActivity(Intent(this, AskMiaActivity::class.java))
        }

        btnRefresh.setOnClickListener { syncMessages(showToastOnResult = true) }
        btnSettings.setOnClickListener { TvSystemHelper.openSystemSettings(this) }

        cardYoutube.requestFocus()
    }

    private fun setupPreviewList() {
        previewAdapter = MessageAdapter(repository) { msg ->
            TvSystemHelper.showMessageDetailDialog(this, msg, repository) { deleteMessage(msg) }
        }
        rvPreviewMessages.layoutManager = GridLayoutManager(this, 3)
        rvPreviewMessages.adapter = previewAdapter
    }

    private fun deleteMessage(msg: FamilyMessage) {
        if (!BoardDialogs.requireToken(this, repository)) return
        BoardDialogs.confirmDelete(this, msg) {
            uiScope.launch {
                repository.deleteMessage(msg.id)
                    .onSuccess { payload ->
                        renderPayload(payload)
                        updateSyncStatusText()
                        Toast.makeText(this@MainActivity, "留言已刪除", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { err -> BoardDialogs.writeError(this@MainActivity, err) }
            }
        }
    }

    private fun syncMessages(showToastOnResult: Boolean) {
        tvSyncStatus.text = "正在更新留言..."
        uiScope.launch {
            val result = repository.fetchLatest()
            result.onSuccess { payload ->
                renderPayload(payload)
                updateSyncStatusText()
                if (showToastOnResult) {
                    Toast.makeText(this@MainActivity, "留言已更新（共 ${payload.messages.size} 則）", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                tvSyncStatus.text = "同步失敗（顯示快取）"
                if (showToastOnResult) {
                    Toast.makeText(this@MainActivity, "無法連線更新：${err.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun renderPayload(payload: BoardPayload) {
        val total = payload.messages.size
        tvBoardCountHint.text = if (total > 0) "共 $total 則留言" else "查看全部留言"

        val top3 = payload.messages.take(3)
        previewAdapter.submitList(top3)
        tvEmptyPreview.visibility = if (top3.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun updateSyncStatusText() {
        val last = repository.getLastSyncTime()
        tvSyncStatus.text = if (last > 0L) {
            "上次同步：${TimeFormatters.formatClock(Date(last))}"
        } else {
            "尚未同步"
        }
    }
}
