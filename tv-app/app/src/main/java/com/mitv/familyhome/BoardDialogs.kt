package com.mitv.familyhome

import android.app.Activity
import android.app.AlertDialog
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

object BoardDialogs {

    /** Token 設定：輸入 fine-grained PAT，存本機，遮罩顯示，可清除。 */
    fun showSettings(activity: Activity, repository: BoardRepository) {
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val hintView = TextView(activity).apply {
            text = if (repository.hasToken()) {
                "目前已設定 Token（${repository.maskedToken()}）。輸入新 Token 可更換，留空按儲存不變更。"
            } else {
                "尚未設定。請建立 fine-grained PAT：只授權 mitv-family-board、Contents 讀寫，貼上後儲存。"
            }
            textSize = 16f
        }
        val input = EditText(activity).apply {
            hint = "github_pat_..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        layout.addView(hintView)
        layout.addView(input)

        val builder = AlertDialog.Builder(activity)
            .setTitle("⚙ 留言板設定（GitHub Token）")
            .setView(layout)
            .setPositiveButton("儲存") { _, _ ->
                val value = input.text.toString().trim()
                if (value.isNotEmpty()) {
                    repository.saveToken(value)
                    Toast.makeText(activity, "Token 已儲存到電視本機", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
        if (repository.hasToken()) {
            builder.setNeutralButton("清除 Token") { _, _ ->
                repository.clearToken()
                Toast.makeText(activity, "Token 已清除", Toast.LENGTH_SHORT).show()
            }
        }
        val dialog = builder.create()
        dialog.show()
        input.requestFocus()
    }

    /** 編輯留言：作者 + 內容（語音辨識結果帶入），確認後回呼。 */
    fun showCompose(
        activity: Activity,
        repository: BoardRepository,
        initialText: String,
        onSubmit: (author: String, text: String) -> Unit
    ) {
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val authorInput = EditText(activity).apply {
            hint = "留言者名稱"
            setText(repository.lastAuthor())
            inputType = InputType.TYPE_CLASS_TEXT
            isFocusable = true
        }
        val textInput = EditText(activity).apply {
            hint = "留言內容"
            setText(initialText)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            isFocusable = true
        }
        layout.addView(TextView(activity).apply { text = "留言者"; textSize = 15f })
        layout.addView(authorInput)
        layout.addView(TextView(activity).apply { text = "內容（可修改）"; textSize = 15f })
        layout.addView(textInput)

        val dialog = AlertDialog.Builder(activity)
            .setTitle("✉ 新增留言")
            .setView(layout)
            .setPositiveButton("送出留言") { _, _ ->
                val author = authorInput.text.toString().trim().ifBlank { "電視" }
                val text = textInput.text.toString().trim()
                if (text.isBlank()) {
                    Toast.makeText(activity, "留言內容不能空白", Toast.LENGTH_SHORT).show()
                } else {
                    repository.saveAuthor(author)
                    onSubmit(author, text)
                }
            }
            .setNegativeButton("取消", null)
            .create()
        dialog.show()
        textInput.requestFocus()
    }

    fun confirmDelete(activity: Activity, message: FamilyMessage, onConfirm: () -> Unit) {
        val preview = message.text.take(60).ifBlank { "（圖片留言）" }
        AlertDialog.Builder(activity)
            .setTitle("刪除這則留言？")
            .setMessage("「$preview」\n刪除後所有裝置同步移除，無法復原。")
            .setPositiveButton("確定刪除") { _, _ -> onConfirm() }
            .setNegativeButton("取消", null)
            .show()
    }

    fun requireToken(activity: Activity, repository: BoardRepository): Boolean {
        if (repository.hasToken()) return true
        Toast.makeText(activity, "請先按「⚙ 設定」輸入 GitHub Token 才能留言/刪除", Toast.LENGTH_LONG).show()
        showSettings(activity, repository)
        return false
    }

    fun writeError(activity: Activity, err: Throwable) {
        val msg = (err as? BoardWriteException)?.userMessage() ?: "操作失敗：${err.message}"
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
    }
}
