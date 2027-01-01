# 問 AI Mac 中繼（relay）

規格：`../specs/ask-ai-spec.md` v0.2 §2.2。單一 Python 標準函式庫服務，無第三方相依。

## API

- `GET /health` → `{ok, version, key_configured, secret_configured, model, tts_model}`
- `POST /ask`，header `X-Relay-Secret: <共享密語>`
  - body：`{audio_base64, audio_mime_type?, history:[{role,content}]}` 或 fallback `{question, history}`
  - 成功：`{transcript, answer, audio_base64, audio_mime_type:"audio/wav"}`
  - TTS 失敗：HTTP 502 `{transcript, answer, audio_base64:null, error:{code:"tts_error"}}`（電視可先大字顯示）
  - 其他錯誤：`{error:{code,message}}`，code 含 `unauthorized`、`forbidden_subnet`、`rate_limited`、`daily_limit`、`bad_request`、`payload_too_large`、`config_missing_key`、`config_missing_secret`、`upstream_timeout`、`upstream_error`、`upstream_bad_response`
- QR 設定 Gemini key（v0.2.0）：
  - `POST /setup/start`（header `X-Relay-Secret`）→ `{setup_url, expires_in:300}`，一次性 token、5 分鐘失效、同時只保留最新一個
  - `GET /setup?token=...` 手機繁中設定頁；`POST /setup/submit` 驗 token 後把 key 寫入 `.env`（保留其他變數、chmod 600、不回顯、不寫 log）並熱載入
  - 電視主畫面「問 AI 設定」卡片顯示 QR Code，手機掃描貼 key，電視輪詢 `/health` 顯示完成；中繼密語存電視本機 SharedPreferences（部署時經 ADB 寫入，不進 repo）

## 部署到 Mac（~/ask-ai-relay）

1. 複製 `relay.py`、`ask-ai-relay.service` 到 Mac `~/ask-ai-relay/`；unit 複製到 `~/.config/systemd/user/`。
2. 以 `.env.example` 為範本在 Mac 本機建立 `~/ask-ai-relay/.env`，填 `GEMINI_API_KEY` 與 `RELAY_SECRET`（自行產生隨機密語），`chmod 600 .env`。key/密語不經聊天、不進 repo。
3. `systemctl --user daemon-reload && systemctl --user enable --now ask-ai-relay`
4. 驗證：`curl http://192.168.50.226:8791/health`（區網內）；只綁 192.168.50.226:8791，不做路由器埠轉發。
5. 電視端實作時把同一密語內建進 tv-app 設定（或設定畫面輸入）。

## 測試

`python3 -m unittest discover -s tests`（mock Gemini，含音訊全流程、錯誤路徑、限流）。

## 注意

- 模型名以規格查證值為預設（`gemini-3.1-flash-lite`／`gemini-3.8-flash-lite-tts`），可用 .env 覆寫；真實 Gemini 呼叫尚未實測（NOT VERIFIED），部署後以一句合成語音打 `/ask` 驗證。
- Log 只記時間/耗時/token/成敗，不記問答全文。
- 記憶強化（v0.5.0，用戶 2027-01-01 核准）：只存一行摘要不存原文，一般摘要 90 天過期、家人偏好長期、分人標記（阿嬤/復忠/未知，未知不存偏好），存 Mac 本機 `~/ask-ai-relay/memory.json`（chmod 600，不上雲、不進 repo）。`POST /memory/clear`（需密語）清除全部；.env 可設 `MEMORY_ENABLED=0` 停用、`MEMORY_RETENTION_DAYS` 改保留天數。
