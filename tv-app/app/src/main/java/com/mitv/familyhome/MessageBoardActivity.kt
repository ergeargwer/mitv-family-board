package com.mitv.familyhome

import android.os.Bundle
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

    private val uiScope = CoroutineScope(Dispatchers.Main + Job())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_message_board)

        repository = BoardRepository(this)
        tvBoardTitle = findViewById(R.id.tvBoardTitle)
        tvEmptyAll = findViewById(R.id.tvEmptyAll)
        rvAllMessages = findViewById(R.id.rvAllMessages)

        findViewById<Button>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnBoardRefresh).setOnClickListener { refreshNow() }

        adapter = MessageAdapter(repository) { msg ->
            TvSystemHelper.showMessageDetailDialog(this, msg, repository)
        }
        rvAllMessages.layoutManager = GridLayoutManager(this, 3)
        rvAllMessages.adapter = adapter

        renderMessages(repository.loadCached().messages)
        refreshNow()
    }

    override fun onDestroy() {
        super.onDestroy()
        uiScope.cancel()
    }

    private fun refreshNow() {
        uiScope.launch {
            repository.fetchLatest()
                .onSuccess { payload ->
                    renderMessages(payload.messages)
                }
                .onFailure {
                    Toast.makeText(this@MessageBoardActivity, "更新失敗，顯示本機快取", Toast.LENGTH_SHORT).show()
                }
        }
    }

    private fun renderMessages(list: List<FamilyMessage>) {
        tvBoardTitle.text = "📋 全部家庭留言（${list.size}）"
        adapter.submitList(list)
        tvEmptyAll.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }
}
