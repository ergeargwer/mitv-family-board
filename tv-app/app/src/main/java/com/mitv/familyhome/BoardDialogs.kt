package com.mitv.familyhome

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.ImageView
import android.text.InputType
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter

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
        val pairButton = Button(activity).apply {
            text = "📱 手機配對輸入（免手動打長 Token）"
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        layout.addView(pairButton)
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
        pairButton.setOnClickListener { showPairing(activity, repository) { dialog.dismiss() } }
        dialog.show()
        pairButton.requestFocus()
    }

    /** 手機配對：電視開本機伺服器，手機掃 QR/開網址貼 Token。 */
    private fun showPairing(activity: Activity, repository: BoardRepository, onDone: () -> Unit) {
        val ip = TokenPairingServer.localIpAddress()
        if (ip == null) {
            Toast.makeText(activity, "取不到電視區網 IP，請改用手動輸入", Toast.LENGTH_LONG).show()
            return
        }
        val mainHandler = Handler(Looper.getMainLooper())
        var pairingDialog: AlertDialog? = null
        lateinit var server: TokenPairingServer
        server = TokenPairingServer(
            onTokenReceived = { token ->
                repository.saveToken(token)
                mainHandler.post {
                    pairingDialog?.dismiss()
                    onDone()
                    Toast.makeText(activity, "Token 已儲存", Toast.LENGTH_SHORT).show()
                }
            },
            onClosed = { reason ->
                mainHandler.post {
                    pairingDialog?.dismiss()
                    Toast.makeText(activity, reason, Toast.LENGTH_LONG).show()
                }
            }
        )
        if (!server.start()) {
            Toast.makeText(activity, "配對伺服器啟動失敗，請改用手動輸入", Toast.LENGTH_LONG).show()
            return
        }
        val url = "http://$ip:${server.port}/"
        val pad = (24 * activity.resources.displayMetrics.density).toInt()
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(pad, pad / 2, pad, 0)
        }
        qrBitmap(url, 420)?.let { bmp ->
            layout.addView(ImageView(activity).apply {
                setImageBitmap(bmp)
                layoutParams = LinearLayout.LayoutParams(420, 420)
            })
        }
        layout.addView(TextView(activity).apply {
            text = "手機掃 QR Code，或瀏覽器開：\n$url"
            textSize = 18f
            gravity = Gravity.CENTER
        })
        layout.addView(TextView(activity).apply {
            text = "配對碼：${server.pairingCode}"
            textSize = 36f
            gravity = Gravity.CENTER
        })
        layout.addView(TextView(activity).apply {
            text = "5 分鐘內有效；配對碼錯誤 3 次自動關閉。手機需與電視同一區網。"
            textSize = 15f
            gravity = Gravity.CENTER
        })
        pairingDialog = AlertDialog.Builder(activity)
            .setTitle("📱 手機配對輸入 Token")
            .setView(layout)
            .setNegativeButton("取消配對") { _, _ -> server.stop() }
            .setOnCancelListener { server.stop() }
            .create()
        pairingDialog?.show()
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
