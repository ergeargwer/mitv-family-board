# MiTV Family Board（小米電視家庭主畫面與留言板）

本專案包含兩大模組：
1. **網頁版家庭留言板（`docs/`）**：託管於 GitHub Pages，手機與電腦皆可留言（支援留言者、文字、Emoji、自動壓縮圖片、置頂、刪除與模擬電視預覽）。
2. **Android TV 自訂主畫面（`tv-app/`，下一階段建置）**：顯示時鐘與日期（含星期）、YouTube、Apple 畫面鏡像（AirScreen）、訊號源切換、留言板（前景自動同步 `docs/messages.json`：有 Token 每 60 秒、無 Token 每 2 分鐘，回到前景立即同步）。

---

## 本機預覽測試

在 `D:\MiTV-Home` 目錄執行簡易網頁伺服器（例如使用 Node.js）：

```powershell
npx --yes serve docs -l 8080
```

或使用 Python：

```powershell
python -m http.server 8080 --directory docs
```

接著在瀏覽器開啟 `http://localhost:8080` 即可體驗（預設為「本機預覽模式」，可直接測試發文、Emoji、圖片壓縮與「模擬電視預覽」）。

---

## 推送至 GitHub 並啟用雲端留言板

1. **建立公開 Repo**：在 GitHub 建立名為 `mitv-family-board` 的公開（Public）Repository，並推送本地程式碼：
   ```powershell
   git remote add origin https://github.com/<你的帳號>/mitv-family-board.git
   git branch -M main
   git push -u origin main
   ```
2. **開啟 GitHub Pages**：
   - 進入 Repo 的 **Settings → Pages**
   - Source 選擇 **Deploy from a branch**
   - Branch 選擇 `main`，資料夾選擇 `/docs`，按 **Save**
   - 等待約 1 分鐘即可透過 `https://<你的帳號>.github.io/mitv-family-board/` 存取。
3. **建立 Fine-grained Personal Access Token（給網頁寫入留言用）**：
   - 前往 GitHub **Settings → Developer settings → Personal access tokens → Fine-grained tokens → Generate new token**
   - **Repository access**：選擇 **Only select repositories** → 勾選 `mitv-family-board`
   - **Permissions → Repository permissions → Contents**：設為 **Read and write**
   - 產生並複製 Token（`github_pat_...`）。
4. **在留言板網頁填入設定**：
   - 點擊網頁右上角 **「⚙️ GitHub 設定」**，填入你的 GitHub 帳號、Repo 名稱（`mitv-family-board`）與 Token，按下「儲存並同步」即可開始使用（Token 僅儲存在你的瀏覽器本機）。

---

## 資料格式（供小米電視 App 讀取）

電視端前景定期同步（有 Token 60 秒、無 Token 2 分鐘，回到前景立即同步），
優先走 GitHub Contents API（即時、無 CDN 快取延遲），失敗 fallback 公開 Raw URL：
`https://raw.githubusercontent.com/<你的帳號>/mitv-family-board/main/docs/messages.json`

```json
{
  "version": 1,
  "updatedAt": "2026-12-24T22:20:00+08:00",
  "messages": [
    {
      "id": "msg_1766586000000_a1b2",
      "author": "爸爸",
      "text": "今晚記得早點回家吃飯喔！🍲",
      "image": "images/1766586000000_abc12.jpg",
      "createdAt": "2026-12-24T22:20:00+08:00",
      "pinned": false
    }
  ]
}
```


---

## 電視端留言／刪除／語音輸入

電視留言板頁（全部留言）提供：

- **🎤 語音留言**：按遙控器確認鍵啟動語音辨識（zh-TW），辨識結果帶入編輯框，可改字、改留言者名稱（預設「電視」或上次使用者）後送出；電視無語音辨識服務時自動改鍵盤輸入。
- **刪除**：點開任一留言詳情 →「🗑 刪除」→ 二次確認後刪除並同步所有裝置。
- **⚙ 設定（Token）**：電視留言/刪除透過 GitHub Contents API 寫入 `docs/messages.json`，需先設定 Token：
  1. GitHub → Settings → Developer settings → Fine-grained tokens → Generate new token
  2. Repository access 只選 `mitv-family-board`；Permissions → Contents 設 **Read and write**（不要給其他權限）
  3. 在電視留言板按「⚙ 設定」→「📱 手機配對輸入」：電視顯示 QR Code、區網網址與 6 位配對碼，手機（同一區網）掃 QR 開網頁，輸入配對碼並貼上 Token 送出即可，免用遙控器手打長 Token。配對伺服器只在對話框開啟期間運作，5 分鐘逾時或配對碼錯誤 3 次自動關閉。也可以在設定畫面手動輸入。
  4. Token 僅存電視本機 SharedPreferences，遮罩顯示，可清除；切勿寫入程式碼或公開分享
- 寫入衝突（409）會自動重新抓取重試一次；401/403 會提示檢查 Token。

### 電視語音留言（v1.2.1）
- 語音辨識改用 `SpeechRecognizer` API 直接呼叫（zh-TW、即時 partial 文字），不經 RecognizerIntent activity（小米 Katniss 不以標準 EXTRA_RESULTS 回傳）。
- 首次使用會請求麥克風權限（RECORD_AUDIO，遙控器麥克風）；拒絕或辨識失敗（無聲音/網路/忙碌等）會顯示中文原因並改用鍵盤輸入。
- SpeechRecognizer 不可用時 fallback 原 RecognizerIntent 路徑。
