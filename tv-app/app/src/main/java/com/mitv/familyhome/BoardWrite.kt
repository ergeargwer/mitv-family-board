package com.mitv.familyhome

/** 寫入錯誤，依 HTTP 狀態給使用者提示。 */
class BoardWriteException(val code: Int, message: String) : Exception(message) {
    fun userMessage(): String = when (code) {
        401 -> "Token 無效或已過期（401），請重新設定"
        403 -> "Token 權限不足（403），請確認 Contents 讀寫權限"
        404 -> message ?: "找不到資料（404）"
        409 -> "留言板剛被其他人更新（409），請再試一次"
        else -> message ?: "寫入失敗（HTTP $code）"
    }
}
