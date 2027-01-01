#!/usr/bin/env python3
"""小米電視「問 AI」Mac 中繼服務（規格 specs/ask-ai-spec.md v0.2 §2.2）。

單一 Python 標準函式庫服務：
- POST /ask  {audio_base64, audio_mime_type?, history[]} 或 {question, history[]}
             -> {transcript, answer, audio_base64(wav), audio_mime_type}
- GET  /health -> {ok, key_configured, secret_configured, model, tts_model}
- POST /ask-mia {question, history[]}（原型）：問題寫入 mia-queue/ 佇列，
  等 Mia 經 SSH 寫回 <id>.answer.json 後 TTS 回傳；逾時回 202 pending，
  GET /ask-mia/<id> 可再查。真 Mia 自動喚醒已接：hook ask-mia-queue-watch
  長連線等待佇列（推送式，2027-01-01 B+A 測試），有新問題立即喚醒 Mia。
- B+A 延遲測試（v0.6.0，用戶 2027-01-01 核准）：POST /ask-mia 帶
  {"stream": true} 立即回 202 {id, ack_text, ack_audio_base64}（「收到，
  我查一下」預合成快取，感知延遲 <1 秒），電視再輪詢 GET /ask-mia/<id>，
  回答以分句 audio_segments 回傳，電視逐句顯示＋播放（串流補答）。
- 交通天氣（v0.7.0，用戶 2027-01-01 核准）：/ask 自動附即時資料上下文，
  天氣優先中央氣象署鶯歌鄉鎮預報（.env CWA_API_KEY，未填時 Open-Meteo
  備援並明示來源），交通 TDX 鶯歌車站臺鐵即時班次＋香賓街口公車到站
  （.env TDX_CLIENT_ID/SECRET）；快取（天氣30分/交通2分）＋429 退避，
  查不到就省略該段，絕不編造。
- 記憶強化（v0.5.0，用戶 2027-01-01 核准）：只存一行摘要不存原文，
  一般摘要 90 天過期、家人偏好長期、分人標記（阿嬤/復忠/未知，
  未知不存偏好），存 Mac 本機 memory.json（chmod 600，不上雲）。
  POST /memory/clear（需密語）清除全部記憶。
- POST /setup/start（需密語）-> {setup_url, expires_in}：一次性 token，5 分鐘失效
- GET  /setup?token=...  手機繁中設定頁（貼 Gemini key）
- POST /setup/submit      驗 token 後寫入 .env 並熱載入，key 不回顯、不寫 log

安全：只綁區網介面、共享密語 header、來源網段限制、每分鐘/每日請求上限。
Gemini API key 只讀同目錄 .env（chmod 600），不進 repo、不寫 log。
Log 只記時間/耗時/token/成敗，不記問答全文。
"""
import base64
import hmac
import io
import ipaddress
import json
import os
import secrets
import struct
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import wave
from collections import deque
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

VERSION = "0.7.0"
# 家的位置基準（用戶 2027-01-01 提供：新北市鶯歌區香賓街，門牌不記錄）。
# 座標為街道中心約值（Google Maps 查證 2027-01-01），供 Maps grounding 定位；
# 可用 .env 的 HOME_LAT/HOME_LNG/HOME_LABEL 覆寫。
HOME_LABEL = "新北市鶯歌區香賓街"
HOME_LAT = 24.979
HOME_LNG = 121.337
SETUP_TOKEN_TTL = 300  # 秒，一次性
BASE_DIR = Path(__file__).resolve().parent

SYSTEM_PROMPT = (
    "你是陪伴阿嬤聊天的 AI 助手。使用者是阿嬤，可能用台語或國語混雜、語速較慢地說話，"
    "請先理解她問的意思，再回答。"
    "規則：一律繁體中文、口語、短句；回答控制在 80 到 150 字；"
    "不要用條列符號、星號或任何 Markdown 格式，因為回答會被唸出來；"
    "稱呼她為阿嬤，語氣親切；不知道就老實說不知道，不要編造；"
    "涉及醫療、用藥、財務時只給一般資訊，並建議問家人或醫師；"
    "不要提供操作電視或手機的危險步驟，也不要執行任何系統操作。"
    "地理位置：阿嬤家在新北市鶯歌區香賓街。問附近地點、店家、景點、"
    "怎麼去、路線、距離時，以這個位置為出發點，用 Google Maps "
    "地圖資料查證後再回答；距離與時間只說地圖查到的約略值，查不到就"
    "老實說不確定，不要編造店名、地址或營業時間。天氣與交通（火車、"
    "公車）以鶯歌區為準，優先用下方附的即時資料並說出資料時間，"
    "沒有附即時資料時明說查不到，不要編造班次或天氣。規劃出門時依序說目的地、大概多遠、"
    "怎麼去、要帶什麼，一次只講一個重點。"
    "如果需要長答案，先給結論，最後問要不要說詳細一點。"
    "請只輸出 JSON：transcript 是你聽到的問題（用繁體中文寫出），answer 是你的回答，"
    "另外附 memory_person、memory_kind、memory_summary 三欄供長期記憶："
    "memory_person 是說話者身分，通常是阿嬤，對方自稱復忠時填復忠，無法判斷填未知；"
    "memory_kind 填 preference 或 summary，只有穩定的家人偏好（愛吃什麼、常去哪、"
    "固定習慣）才填 preference，一般聊天填 summary；"
    "memory_summary 用一行話摘要這次聊的重點（誰、問什麼、偏好），不要抄原文，"
    "不要寫密碼、帳號、用藥、財務等敏感細節，沒有值得記的就填空字串。"
    "若下方附有先前記憶摘要，自然地運用它接話，不要逐條唸出來，"
    "記憶可能過時，與對方現在說的衝突時以現在說的為準。"
)

# TTS 指令絕不拼進要唸的文本：拼進 contents 時模型會把
# 「請用台灣國語、語速略慢…」本身唸出來（2027-01-01 實機回報）。
# 改放 systemInstruction 實測被 TTS 模型拒絕（502），故 contents 只放回答原文，
# 台灣國語改以 speechConfig.languageCode=cmn-TW 指定（實測可用）；
# 語速無對應參數，以模型預設為準。


def load_env(path: Path) -> dict:
    env = {}
    if path.is_file():
        for line in path.read_text(encoding="utf-8").splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip().strip('"').strip("'")
    return env


class Config:
    def __init__(self, environ=None, env_file=None):
        self.env_file = Path(env_file) if env_file else (BASE_DIR / ".env")
        file_env = load_env(self.env_file)
        src = dict(file_env)
        src.update(environ if environ is not None else os.environ)

        def get(k, default=""):
            return src.get(k, default) or default

        self.bind = get("RELAY_BIND", "192.168.50.226")
        self.port = int(get("RELAY_PORT", "8791"))
        self.secret = get("RELAY_SECRET")
        self.api_key = get("GEMINI_API_KEY")
        self.model = get("GEMINI_MODEL", "gemini-3.1-flash-lite")
        self.tts_model = get("GEMINI_TTS_MODEL", "gemini-3.8-flash-lite-tts")
        self.tts_voice = get("GEMINI_TTS_VOICE", "Kore")
        self.base_url = get(
            "GEMINI_BASE_URL", "https://generativelanguage.googleapis.com/v1beta"
        ).rstrip("/")
        self.allowed_networks = [
            ipaddress.ip_network(n.strip())
            for n in get("RELAY_ALLOWED_NETWORKS", "192.168.50.0/24,127.0.0.0/8").split(",")
            if n.strip()
        ]
        self.rate_per_minute = int(get("RELAY_RATE_PER_MINUTE", "20"))
        self.daily_limit = int(get("RELAY_DAILY_LIMIT", "200"))
        self.home_label = get("HOME_LABEL", HOME_LABEL)
        self.home_lat = float(get("HOME_LAT", str(HOME_LAT)))
        self.home_lng = float(get("HOME_LNG", str(HOME_LNG)))
        self.max_audio_bytes = int(get("RELAY_MAX_AUDIO_BYTES", str(8 * 1024 * 1024)))
        # 問 Mia 原型佇列：問題檔與 Mia 回答檔同目錄（<id>.json / <id>.answer.json）
        self.mia_queue_dir = Path(get("MIA_QUEUE_DIR", str(BASE_DIR / "mia-queue")))
        self.mia_wait_seconds = float(get("MIA_WAIT_SECONDS", "90"))
        self.upstream_timeout = float(get("RELAY_UPSTREAM_TIMEOUT", "20"))
        # 記憶強化：摘要存 Mac 本機，不上雲；可由 .env 停用/改路徑/改保留天數
        self.memory_enabled = get("MEMORY_ENABLED", "1") not in ("0", "false", "no")
        self.memory_file = Path(get("MEMORY_FILE", str(BASE_DIR / "memory.json")))
        self.memory_retention_days = int(get("MEMORY_RETENTION_DAYS", "90"))
        # 交通天氣即時資料：key 只讀 .env，不進 repo、不寫 log
        self.live_enabled = get("LIVE_DATA_ENABLED", "1") not in ("0", "false", "no")
        self.cwa_api_key = get("CWA_API_KEY")
        self.tdx_client_id = get("TDX_CLIENT_ID")
        self.tdx_client_secret = get("TDX_CLIENT_SECRET")
        self.bus_station_id = get("BUS_STATION_ID", "73344")  # 香賓街口
        self.bus_stop_label = get("BUS_STOP_LABEL", "香賓街口")
        self.tra_station_name = get("TRA_STATION_NAME", "鶯歌")


class RelayError(Exception):
    def __init__(self, status, code, message, extra=None):
        super().__init__(message)
        self.status, self.code, self.message = status, code, message
        self.extra = extra or {}


class RateLimiter:
    def __init__(self, per_minute, daily):
        self.per_minute, self.daily = per_minute, daily
        self.lock = threading.Lock()
        self.minute = deque()
        self.day_key = None
        self.day_count = 0

    def check(self, now=None):
        now = now or time.time()
        with self.lock:
            while self.minute and self.minute[0] <= now - 60:
                self.minute.popleft()
            day = time.strftime("%Y-%m-%d", time.localtime(now))
            if day != self.day_key:
                self.day_key, self.day_count = day, 0
            if len(self.minute) >= self.per_minute:
                raise RelayError(429, "rate_limited", "請求太頻繁，請稍後再試")
            if self.day_count >= self.daily:
                raise RelayError(429, "daily_limit", "今天的請求次數已達上限")
            self.minute.append(now)
            self.day_count += 1


def pcm_to_wav(pcm: bytes, rate=24000, channels=1, sampwidth=2) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(channels)
        w.setsampwidth(sampwidth)
        w.setframerate(rate)
        w.writeframes(pcm)
    return buf.getvalue()


MEMORY_PERSONS = ("阿嬤", "復忠", "未知")
# 摘要不得保存的敏感內容（命中即不存；模型端 prompt 亦有指示，雙重把關）
_MEMORY_SENSITIVE = ("密碼", "password", "token", "api key", "api_key",
                     "銀行帳號", "身分證", "信用卡", "驗證碼")


class MemoryStore:
    """Gemini 記憶強化（用戶 2027-01-01 核准）：

    只存一行摘要不存原文；一般摘要保留 retention_days 天後自動刪除，
    家人偏好（preference）長期保留；分人標記阿嬤/復忠/未知，
    未知身分不存偏好（降級為一般摘要）。存 Mac 本機 JSON（chmod 600），
    不上雲；用戶可經 POST /memory/clear 或叫 Mia 清除。
    """

    def __init__(self, path, retention_days=90, max_entries=500):
        self.path = Path(path)
        self.retention_days = retention_days
        self.max_entries = max_entries
        self.lock = threading.Lock()

    def _load_locked(self, now):
        entries = []
        if self.path.is_file():
            try:
                data = json.loads(self.path.read_text(encoding="utf-8"))
                if isinstance(data, list):
                    entries = [e for e in data if isinstance(e, dict)]
            except (ValueError, OSError):
                entries = []
        kept = [e for e in entries
                if not e.get("expires_at") or e["expires_at"] > now]
        if len(kept) != len(entries):
            self._save_locked(kept)
        return kept

    def _save_locked(self, entries):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(self.path.suffix + ".tmp")
        tmp.write_text(json.dumps(entries, ensure_ascii=False), encoding="utf-8")
        os.chmod(tmp, 0o600)
        os.replace(tmp, self.path)
        os.chmod(self.path, 0o600)

    def add(self, person, kind, summary, now=None):
        """存一筆摘要；回傳實際存入的 kind，未存回傳 None。"""
        now = now or time.time()
        summary = " ".join(str(summary or "").split())[:120]
        if len(summary) < 4:
            return None
        if any(w in summary.lower() for w in _MEMORY_SENSITIVE):
            return None
        person = person if person in MEMORY_PERSONS else "未知"
        kind = "preference" if kind == "preference" else "summary"
        if person == "未知" and kind == "preference":
            kind = "summary"  # 未知不寫入偏好，降級 90 天摘要
        with self.lock:
            entries = self._load_locked(now)
            for e in entries:  # 同人同摘要去重，只更新時間
                if e.get("person") == person and e.get("summary") == summary:
                    e["created_at"] = now
                    if kind == "preference":
                        e["kind"] = "preference"
                        e["expires_at"] = None
                    self._save_locked(entries)
                    return e["kind"]
            entries.append({
                "id": secrets.token_hex(6), "person": person, "kind": kind,
                "summary": summary, "created_at": now,
                "expires_at": None if kind == "preference"
                else now + self.retention_days * 86400,
            })
            if len(entries) > self.max_entries:
                # 先淘汰最舊的一般摘要，偏好最後才淘汰
                entries.sort(key=lambda e: (e.get("kind") == "preference",
                                            e.get("created_at", 0)))
                entries = entries[len(entries) - self.max_entries:]
            self._save_locked(entries)
            return kind

    def context(self, now=None, max_entries=40, max_chars=2000):
        """組給模型的記憶上下文：偏好在前、近期摘要在後，過期自動清。"""
        now = now or time.time()
        with self.lock:
            entries = self._load_locked(now)
        if not entries:
            return ""
        prefs = sorted((e for e in entries if e.get("kind") == "preference"),
                       key=lambda e: e.get("created_at", 0))
        sums = sorted((e for e in entries if e.get("kind") != "preference"),
                      key=lambda e: e.get("created_at", 0))
        lines = [f"（{e.get('person', '未知')}的偏好）{e['summary']}" for e in prefs]
        lines += [f"（{e.get('person', '未知')}，"
                  f"{time.strftime('%m/%d', time.localtime(e.get('created_at', now)))}）"
                  f"{e['summary']}" for e in sums]
        text = "\n".join(lines[-max_entries:])
        return text[-max_chars:]

    def stats(self, now=None):
        now = now or time.time()
        with self.lock:
            entries = self._load_locked(now)
        return {"entries": len(entries),
                "preferences": sum(1 for e in entries
                                   if e.get("kind") == "preference")}

    def clear(self):
        with self.lock:
            count = len(self._load_locked(time.time()))
            self._save_locked([])
            return count



def _http_json(url, headers=None, data=None, timeout=8):
    req = urllib.request.Request(url, data=data, headers=headers or {},
                                 method="POST" if data else "GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


class LiveData:
    """即時天氣＋交通上下文（v0.7.0）：查不到回空字串，永不拋錯擋問答。

    天氣：CWA_API_KEY 有填用中央氣象署鶯歌鄉鎮預報 F-D0047-069，
    未填用 Open-Meteo 備援（上下文明示來源）。交通：TDX 臺鐵鶯歌站
    即時班次＋香賓街口公車到站預估。快取與 429 退避避免打爆 API。
    """

    def __init__(self, cfg, fetch=None):
        self.cfg = cfg
        self.fetch = fetch or _http_json
        self.lock = threading.Lock()
        self.cache = {}          # key -> (expires_at, text)
        self.tdx_token = None
        self.tdx_token_exp = 0.0
        self.tra_station_id = None

    def _cached(self, key, ttl, producer):
        now = time.time()
        with self.lock:
            hit = self.cache.get(key)
            if hit and hit[0] > now:
                return hit[1]
        try:
            text = producer()
        except Exception as e:
            code = getattr(e, "code", None)
            log_event(event="live_data_error", key=key, code=code or type(e).__name__)
            text = ""
            ttl = 600 if code == 429 else 120  # 限流退避 10 分鐘
        with self.lock:
            self.cache[key] = (now + ttl, text)
        return text

    def weather(self):
        return self._cached("weather", 1800,
                            self._cwa_weather if self.cfg.cwa_api_key
                            else self._openmeteo_weather)

    def _cwa_weather(self):
        q = urllib.parse.urlencode({
            "Authorization": self.cfg.cwa_api_key, "format": "JSON",
            "locationName": "鶯歌區"})
        data = self.fetch(
            "https://opendata.cwa.gov.tw/api/v1/rest/datastore/F-D0047-069?" + q)
        loc = data["records"]["Locations"][0]["Location"][0]
        want = {"Weather": "天氣", "Temperature": "氣溫",
                "ProbabilityOfPrecipitation": "降雨機率",
                "ApparentTemperature": "體感", "RelativeHumidity": "濕度"}
        lines, start = [], ""
        for el in loc.get("WeatherElement", []):
            name = want.get(el.get("ElementName"))
            times = el.get("Time") or []
            if not name or not times:
                continue
            start = start or times[0].get("StartTime", "")
            vals = times[0].get("ElementValue") or [{}]
            v = next((str(x) for x in vals[0].values() if x not in ("", None)), "")
            if v:
                unit = "%" if "機率" in name or name == "濕度" else (
                    "度" if "溫" in name or name == "體感" else "")
                lines.append(f"{name}{v}{unit}")
        if not lines:
            return ""
        return (f"中央氣象署鶯歌區鄉鎮預報（{start} 起）："
                + "、".join(lines) + "。")

    def _openmeteo_weather(self):
        q = urllib.parse.urlencode({
            "latitude": self.cfg.home_lat, "longitude": self.cfg.home_lng,
            "current": "temperature_2m,relative_humidity_2m,weather_code",
            "hourly": "precipitation_probability", "forecast_days": 1,
            "timezone": "Asia/Taipei"})
        data = self.fetch("https://api.open-meteo.com/v1/forecast?" + q)
        cur = data.get("current") or {}
        codes = {0: "晴天", 1: "大致晴朗", 2: "多雲", 3: "陰天", 45: "有霧",
                 51: "毛毛雨", 53: "毛毛雨", 55: "毛毛雨", 61: "下雨",
                 63: "下雨", 65: "大雨", 80: "陣雨", 81: "陣雨", 82: "大陣雨",
                 95: "雷雨"}
        desc = codes.get(cur.get("weather_code"), "")
        pops = (data.get("hourly") or {}).get("precipitation_probability") or []
        pop = max([p for p in pops[:12] if p is not None], default=None)
        parts = [f"氣溫{cur.get('temperature_2m')}度"]
        if desc:
            parts.insert(0, desc)
        if pop is not None:
            parts.append(f"未來12小時最高降雨機率{pop}%")
        return (f"鶯歌即時天氣（Open-Meteo 備援來源，{cur.get('time','')}）："
                + "、".join(parts) + "。")

    def _tdx_get(self, path):
        now = time.time()
        if not self.tdx_token or self.tdx_token_exp <= now:
            body = urllib.parse.urlencode({
                "grant_type": "client_credentials",
                "client_id": self.cfg.tdx_client_id,
                "client_secret": self.cfg.tdx_client_secret}).encode()
            tok = self.fetch(
                "https://tdx.transportdata.tw/auth/realms/TDXConnect/"
                "protocol/openid-connect/token", data=body,
                headers={"Content-Type": "application/x-www-form-urlencoded"})
            self.tdx_token = tok["access_token"]
            self.tdx_token_exp = now + int(tok.get("expires_in", 3600)) - 60
        return self.fetch("https://tdx.transportdata.tw/api/" + path,
                          headers={"Authorization": "Bearer " + self.tdx_token})

    def transport(self):
        if not (self.cfg.tdx_client_id and self.cfg.tdx_client_secret):
            return ""
        return self._cached("transport", 120, self._transport)

    def _transport(self):
        lines = []
        if not self.tra_station_id:
            stations = self._tdx_get(
                "basic/v2/Rail/TRA/Station?$top=300&$format=JSON")
            for st in stations:
                if st.get("StationName", {}).get("Zh_tw") == self.cfg.tra_station_name:
                    self.tra_station_id = st["StationID"]
                    break
        if self.tra_station_id:
            board = self._tdx_get(
                f"basic/v2/Rail/TRA/LiveBoard/Station/{self.tra_station_id}"
                "?$top=8&$format=JSON")
            trains = []
            for t in sorted(board, key=lambda x: x.get("ScheduledDepartureTime", ""))[:4]:
                delay = t.get("DelayTime") or 0
                trains.append(
                    f"{t.get('ScheduledDepartureTime','')[:5]} 往"
                    f"{t.get('EndingStationName',{}).get('Zh_tw','')}"
                    + (f"（晚{delay}分）" if delay else ""))
            if trains:
                lines.append(f"臺鐵{self.cfg.tra_station_name}站接下來："
                             + "；".join(trains) + "。")
        try:
            etas = self._tdx_get(
                "basic/v2/Bus/EstimatedTimeOfArrival/City/NewTaipei/"
                f"PassThrough/Station/{self.cfg.bus_station_id}?$format=JSON")
            buses = []
            for b in etas:
                est = b.get("EstimateTime")
                if est is None:
                    continue
                buses.append((est, b.get("RouteName", {}).get("Zh_tw", "")))
            buses.sort()
            if buses:
                lines.append(
                    f"公車{self.cfg.bus_stop_label}站接下來："
                    + "；".join(f"{r} 約{max(1, round(e/60))}分鐘"
                                for e, r in buses[:4]) + "。")
        except Exception as e:
            log_event(event="live_data_error", key="bus",
                      code=getattr(e, "code", type(e).__name__))
        if not lines:
            return ""
        return "TDX 即時交通（" + time.strftime("%H:%M") + " 查詢）：" + "".join(lines)

    def context(self):
        if not self.cfg.live_enabled:
            return ""
        from concurrent.futures import ThreadPoolExecutor
        with ThreadPoolExecutor(max_workers=2) as ex:
            fw = ex.submit(self.weather)
            ft = ex.submit(self.transport)
            parts = [fw.result(), ft.result()]
        return "\n".join(p for p in parts if p)


class GeminiClient:
    def __init__(self, cfg: Config):
        self.cfg = cfg

    def _call(self, model, payload):
        url = f"{self.cfg.base_url}/models/{model}:generateContent"
        req = urllib.request.Request(
            url,
            data=json.dumps(payload).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "x-goog-api-key": self.cfg.api_key,
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=self.cfg.upstream_timeout) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            raise RelayError(502, "upstream_error", f"Gemini 回傳錯誤（HTTP {e.code}）")
        except (TimeoutError, urllib.error.URLError) as e:
            reason = getattr(e, "reason", e)
            if isinstance(reason, TimeoutError) or "timed out" in str(reason).lower():
                raise RelayError(504, "upstream_timeout", "AI 想太久了，請再問一次")
            raise RelayError(502, "upstream_error", "連不上 AI 服務")

    @staticmethod
    def _parts(resp):
        try:
            return resp["candidates"][0]["content"]["parts"]
        except (KeyError, IndexError, TypeError):
            raise RelayError(502, "upstream_bad_response", "AI 回傳格式異常")

    def ask(self, audio_b64, audio_mime, question, history, memory_context="", live_context=""):
        parts = []
        if memory_context:
            parts.append({"text": "（先前記憶摘要，只供接話參考，不要逐條唸出）\n"
                                  + memory_context})
        if live_context:
            parts.append({"text": "（即時資料，只在問題與天氣或交通有關時"
                                  "運用並說出資料時間，不要逐條唸出）\n"
                                  + live_context})
        for turn in history[-10:]:
            role = "阿嬤" if turn.get("role") == "user" else "助手"
            parts.append({"text": f"（先前對話）{role}：{str(turn.get('content',''))[:500]}"})
        if audio_b64:
            parts.append({"text": "請聽這段錄音，理解阿嬤的問題並回答。"})
            parts.append({"inline_data": {"mime_type": audio_mime, "data": audio_b64}})
        else:
            parts.append({"text": f"阿嬤的問題：{question}"})
        def build_payload(use_maps):
            payload = {
                "systemInstruction": {"parts": [{"text": SYSTEM_PROMPT}]},
                "contents": [{"role": "user", "parts": parts}],
                "generationConfig": {
                    "maxOutputTokens": 600,
                    "responseMimeType": "application/json",
                    "responseSchema": {
                        "type": "OBJECT",
                        "properties": {
                            "transcript": {"type": "STRING"},
                            "answer": {"type": "STRING"},
                            "memory_person": {"type": "STRING"},
                            "memory_kind": {"type": "STRING"},
                            "memory_summary": {"type": "STRING"},
                        },
                        "required": ["transcript", "answer"],
                    },
                },
            }
            if use_maps:
                # Grounding with Google Maps：附近/路線類問題由模型自動查地圖，
                # 位置基準為香賓街約值座標（見 HOME_LAT/HOME_LNG）。
                # Maps 工具與 responseMimeType=application/json 不相容
                # （2027-01-01 實測 HTTP 400），地圖模式改純文字輸出，
                # 靠 system prompt 的 JSON 指示＋寬容解析取 transcript/answer。
                payload["generationConfig"] = {"maxOutputTokens": 600}
                payload["tools"] = [{"googleMaps": {}}]
                payload["toolConfig"] = {"retrievalConfig": {
                    "latLng": {"latitude": self.cfg.home_lat,
                               "longitude": self.cfg.home_lng},
                    "languageCode": "zh-TW",
                }}
            return payload

        try:
            resp = self._call(self.cfg.model, build_payload(use_maps=True))
        except RelayError as e:
            if e.code != "upstream_error":
                raise
            # 地圖 grounding 若被模型/帳號拒絕，降級為無地圖再試一次，
            # 問 AI 本身不能因此整個不能用。
            log_event(event="maps_grounding_fallback", code=e.code)
            resp = self._call(self.cfg.model, build_payload(use_maps=False))
        text = "".join(p.get("text", "") for p in self._parts(resp)).strip()
        # 寬容解析：地圖模式為純文字，可能包 code fence 或前後雜字；
        # 解析不到 JSON 時整段當回答，transcript 用原問題（音訊時為空）。
        candidate = text.strip("`").strip()
        if candidate.lower().startswith("json"):
            candidate = candidate[4:].strip()
        start, end = candidate.find("{"), candidate.rfind("}")
        data = None
        if start >= 0 and end > start:
            try:
                data = json.loads(candidate[start:end + 1])
            except ValueError:
                data = None
        memory = {}
        if isinstance(data, dict) and data.get("answer"):
            transcript = str(data.get("transcript", "")).strip()
            answer = str(data["answer"]).strip()
            memory = {"person": str(data.get("memory_person", "")).strip(),
                      "kind": str(data.get("memory_kind", "")).strip(),
                      "summary": str(data.get("memory_summary", "")).strip()}
        elif text:
            transcript, answer = "", text
        else:
            raise RelayError(502, "upstream_bad_response", "AI 回傳格式異常")
        if not answer:
            raise RelayError(502, "upstream_bad_response", "AI 沒有回答")
        usage = resp.get("usageMetadata", {})
        return transcript or (question or ""), answer, usage.get("totalTokenCount"), memory

    def synthesize(self, text):
        payload = {
            "contents": [{
                "parts": [{"text": text}]
            }],
            "generationConfig": {
                "responseModalities": ["AUDIO"],
                "speechConfig": {
                    "languageCode": "cmn-TW",
                    "voiceConfig": {
                        "prebuiltVoiceConfig": {"voiceName": self.cfg.tts_voice}
                    }
                },
            },
        }
        try:
            resp = self._call(self.cfg.tts_model, payload)
            parts = self._parts(resp)
        except RelayError as e:
            raise RelayError(e.status, "tts_error", "語音合成失敗")
        for part in parts:
            inline = part.get("inlineData") or part.get("inline_data")
            if inline and inline.get("data"):
                pcm = base64.b64decode(inline["data"])
                mime = inline.get("mimeType") or inline.get("mime_type") or ""
                rate = 24000
                for token in mime.split(";"):
                    token = token.strip()
                    if token.startswith("rate="):
                        try:
                            rate = int(token[5:])
                        except ValueError:
                            pass
                if "wav" in mime:
                    return pcm, "audio/wav"
                return pcm_to_wav(pcm, rate=rate), "audio/wav"
        raise RelayError(502, "tts_error", "語音合成失敗")


def log_event(**fields):
    fields["ts"] = time.strftime("%Y-%m-%dT%H:%M:%S%z")
    print(json.dumps(fields, ensure_ascii=False), flush=True)


class SetupTokens:
    """一次性設定 token：同時只保留最新一個，5 分鐘失效，用過即廢。"""

    def __init__(self, ttl=SETUP_TOKEN_TTL):
        self.ttl = ttl
        self.lock = threading.Lock()
        self.token = None
        self.expires_at = 0.0

    def issue(self, now=None):
        now = now or time.time()
        with self.lock:
            self.token = secrets.token_urlsafe(24)
            self.expires_at = now + self.ttl
            return self.token

    def valid(self, token, now=None):
        now = now or time.time()
        with self.lock:
            return bool(token) and self.token is not None \
                and hmac.compare_digest(token, self.token) and now < self.expires_at

    def consume(self, token, now=None):
        """驗證並作廢（成功或失敗都作廢，防重放/試探）。"""
        now = now or time.time()
        with self.lock:
            ok = bool(token) and self.token is not None \
                and hmac.compare_digest(token, self.token) and now < self.expires_at
            self.token = None
            self.expires_at = 0.0
            return ok


def write_env_key(env_file: Path, key_name: str, value: str):
    """把 key 寫入 .env（保留其他行、原子寫入、chmod 600）。value 不寫 log。"""
    lines = []
    if env_file.is_file():
        lines = env_file.read_text(encoding="utf-8").splitlines()
    replaced = False
    out = []
    for line in lines:
        stripped = line.strip()
        if stripped.startswith(key_name + "=") and not stripped.startswith("#"):
            if not replaced:
                out.append(f"{key_name}={value}")
                replaced = True
            # 重複的同名行丟棄，避免舊值殘留
        else:
            out.append(line)
    if not replaced:
        out.append(f"{key_name}={value}")
    tmp = env_file.with_suffix(env_file.suffix + ".tmp")
    tmp.write_text("\n".join(out) + "\n", encoding="utf-8")
    os.chmod(tmp, 0o600)
    os.replace(tmp, env_file)
    os.chmod(env_file, 0o600)


SETUP_PAGE = """<!DOCTYPE html>
<html lang="zh-Hant"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>問 AI 設定</title>
<style>body{font-family:sans-serif;margin:0;padding:24px;background:#0f172a;color:#e2e8f0}
h1{font-size:24px}p{line-height:1.6}input{width:100%;box-sizing:border-box;padding:14px;
font-size:16px;border-radius:10px;border:1px solid #475569;background:#1e293b;color:#fff}
button{width:100%;padding:16px;margin-top:16px;font-size:18px;border:0;border-radius:10px;
background:#16a34a;color:#fff}</style></head><body>
<h1>🤖 問 AI 設定</h1>
<p>請貼上 Gemini API key，按下儲存後電視會顯示「設定完成」。<br>
這個頁面只能用一次，5 分鐘內有效。Key 只存家中 Mac，不會顯示在電視上。</p>
<form method="post" action="/setup/submit">
<input type="hidden" name="token" value="{token}">
<input type="password" name="api_key" placeholder="貼上 Gemini API key" autocomplete="off" required>
<button type="submit">儲存</button>
</form></body></html>"""

SETUP_DONE_PAGE = """<!DOCTYPE html>
<html lang="zh-Hant"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>設定完成</title>
<style>body{font-family:sans-serif;margin:0;padding:24px;background:#0f172a;color:#e2e8f0}
h1{font-size:24px}p{line-height:1.6}</style></head><body>
<h1>✅ 設定完成</h1><p>Gemini key 已存入家中 Mac，電視畫面會顯示完成。可以關閉這個頁面了。</p>
</body></html>"""

SETUP_ERROR_PAGE = """<!DOCTYPE html>
<html lang="zh-Hant"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>連結失效</title>
<style>body{font-family:sans-serif;margin:0;padding:24px;background:#0f172a;color:#e2e8f0}
h1{font-size:24px}p{line-height:1.6}</style></head><body>
<h1>⚠️ 連結已失效</h1><p>這個設定連結已過期或已使用。請回電視重新按「問 AI 設定」，再掃一次 QR Code。</p>
</body></html>"""


import re as _re
_MIA_ID_RE = _re.compile(r"^[A-Za-z0-9_-]{8,64}$")


def mia_queue_file(cfg, qid):
    if not _MIA_ID_RE.match(qid or ""):
        raise RelayError(400, "bad_request", "問題編號格式錯誤")
    return cfg.mia_queue_dir / f"{qid}.json"


def mia_enqueue(cfg, question, history):
    cfg.mia_queue_dir.mkdir(parents=True, exist_ok=True)
    qid = time.strftime("%Y%m%d%H%M%S") + "-" + secrets.token_hex(4)
    payload = {"id": qid, "question": question, "history": history[-10:],
               "created_at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
               "source": "tv-ask-mia-prototype", "status": "pending"}
    tmp = cfg.mia_queue_dir / f".{qid}.tmp"
    tmp.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
    os.replace(tmp, mia_queue_file(cfg, qid))
    return qid


def mia_read_answer(cfg, qid):
    path = cfg.mia_queue_dir / f"{qid}.answer.json"
    if not _MIA_ID_RE.match(qid or "") or not path.is_file():
        return None
    try:
        answer = str(json.loads(path.read_text(encoding="utf-8")).get("answer", "")).strip()
    except (ValueError, OSError):
        return None
    return answer or None


def mia_wait_answer(cfg, qid, wait_seconds):
    deadline = time.time() + max(0.0, wait_seconds)
    while True:
        answer = mia_read_answer(cfg, qid)
        if answer is not None or time.time() >= deadline:
            return answer
        time.sleep(0.5)


def mia_cleanup(cfg, qid):
    for suffix in (".json", ".answer.json"):
        try:
            (cfg.mia_queue_dir / f"{qid}{suffix}").unlink()
        except OSError:
            pass


ACK_TEXT = "收到，我查一下。"
_ack_cache = {"audio": None, "mime": None}
_ack_lock = threading.Lock()


def split_sentences(text):
    """分句供串流補答：依句末標點切分，過短片段併入前句，上限 8 段。"""
    parts = [p.strip() for p in _re.findall(r"[^。！？!?…]+[。！？!?…]*", text or "")]
    parts = [p for p in parts if p]
    merged = []
    for part in parts:
        if merged and (len(merged[-1]) < 6 or len(part) < 6 or len(merged) >= 8):
            merged[-1] += part
        else:
            merged.append(part)
    return merged or ([text.strip()] if (text or "").strip() else [])


def ack_audio(client):
    """「收到，我查一下」預合成快取：首次合成後常駐，之後立即回傳。"""
    with _ack_lock:
        if _ack_cache["audio"] is None:
            audio, mime = client.synthesize(ACK_TEXT)
            _ack_cache["audio"], _ack_cache["mime"] = audio, mime
        return _ack_cache["audio"], _ack_cache["mime"]


def make_handler(cfg: Config, limiter: RateLimiter, client: GeminiClient,
                 setup_tokens: SetupTokens = None, memory_store=None,
                 live_data=None):
    setup_tokens = setup_tokens or SetupTokens()
    memory_store = memory_store or MemoryStore(
        cfg.memory_file, retention_days=cfg.memory_retention_days)
    live_data = live_data or LiveData(cfg)
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *args):  # 不用預設 log（避免記路徑外資訊）
            pass

        def _send_json(self, status, obj):
            body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _send_html(self, status, html):
            body = html.encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _check_subnet(self):
            try:
                ip = ipaddress.ip_address(self.client_address[0])
            except ValueError:
                raise RelayError(403, "forbidden_subnet", "來源不允許")
            if not any(ip in net for net in cfg.allowed_networks):
                raise RelayError(403, "forbidden_subnet", "來源不允許")

        def _check_secret(self):
            if not cfg.secret:
                raise RelayError(503, "config_missing_secret", "中繼尚未設定共享密語")
            given = self.headers.get("X-Relay-Secret", "")
            if not hmac.compare_digest(given, cfg.secret):
                raise RelayError(401, "unauthorized", "密語不正確")

        def _send_mia_answer(self, qid, question, answer, start):
            # B+A 串流補答：分句並行合成，電視逐句顯示＋播放；
            # audio_base64 保留第一段相容舊版。TTS 失敗仍回文字。
            sentences = split_sentences(answer)
            try:
                from concurrent.futures import ThreadPoolExecutor
                with ThreadPoolExecutor(max_workers=min(4, len(sentences))) as ex:
                    audios = list(ex.map(client.synthesize, sentences))
            except RelayError as e:
                self._send_json(e.status, {
                    "transcript": question, "answer": answer,
                    "audio_base64": None, "audio_segments": [],
                    "mia": True, "prototype": True,
                    "error": {"code": e.code, "message": e.message}})
                log_event(event="ask_mia", status=e.status, code=e.code,
                          duration_ms=int((time.time() - start) * 1000))
                return
            segments = [{"text": text,
                         "audio_base64": base64.b64encode(audio).decode("ascii"),
                         "audio_mime_type": mime}
                        for text, (audio, mime) in zip(sentences, audios)]
            self._send_json(200, {
                "transcript": question, "answer": answer,
                "audio_base64": segments[0]["audio_base64"] if segments else None,
                "audio_mime_type": segments[0]["audio_mime_type"] if segments else None,
                "audio_segments": segments, "mia": True, "prototype": True})
            log_event(event="ask_mia", status=200, segments=len(segments),
                      duration_ms=int((time.time() - start) * 1000))

        def do_GET(self):
            start = time.time()
            try:
                self._check_subnet()
                parsed = urllib.parse.urlparse(self.path)
                if parsed.path == "/setup":
                    token = urllib.parse.parse_qs(parsed.query).get("token", [""])[0]
                    if setup_tokens.valid(token):
                        self._send_html(200, SETUP_PAGE.replace(
                            "{token}", urllib.parse.quote(token, safe="")))
                        log_event(event="setup_page", status=200,
                                  duration_ms=int((time.time() - start) * 1000))
                    else:
                        self._send_html(403, SETUP_ERROR_PAGE)
                        log_event(event="setup_page", status=403, code="setup_token_invalid",
                                  duration_ms=int((time.time() - start) * 1000))
                    return
                if parsed.path.startswith("/ask-mia/"):
                    self._check_secret()
                    qid = parsed.path[len("/ask-mia/"):]
                    answer = mia_read_answer(cfg, qid)
                    if answer is None:
                        if not mia_queue_file(cfg, qid).is_file():
                            raise RelayError(404, "not_found", "找不到這個問題")
                        self._send_json(202, {"status": "pending", "id": qid,
                                              "message": "Mia 還沒回覆，請稍後再查。"})
                    else:
                        mia_cleanup(cfg, qid)
                        self._send_mia_answer(qid, "", answer, start)
                    return
                if parsed.path != "/health":
                    raise RelayError(404, "not_found", "找不到這個路徑")
                self._send_json(200, {
                    "ok": True,
                    "version": VERSION,
                    "key_configured": bool(cfg.api_key),
                    "secret_configured": bool(cfg.secret),
                    "model": cfg.model,
                    "tts_model": cfg.tts_model,
                    "home_label": cfg.home_label,
                    "maps_grounding": True,
                    "mia_queue": True,
                    "mia_stream": True,
                    "ack_cached": _ack_cache["audio"] is not None,
                    "memory": cfg.memory_enabled,
                    "memory_entries": memory_store.stats()["entries"]
                    if cfg.memory_enabled else 0,
                    "memory_retention_days": cfg.memory_retention_days,
                    "mia_wait_seconds": cfg.mia_wait_seconds,
                    "weather_source": "cwa" if cfg.cwa_api_key else "open-meteo",
                    "tdx_configured": bool(cfg.tdx_client_id
                                           and cfg.tdx_client_secret),
                })
                log_event(event="health", status=200,
                          duration_ms=int((time.time() - start) * 1000))
            except RelayError as e:
                self._send_json(e.status, {"error": {"code": e.code, "message": e.message}})
                log_event(event="health", status=e.status, code=e.code,
                          duration_ms=int((time.time() - start) * 1000))

        def do_POST(self):
            start = time.time()
            tokens = None
            try:
                self._check_subnet()
                if self.path == "/setup/start":
                    self._check_secret()
                    token = setup_tokens.issue()
                    host = cfg.bind if cfg.bind not in ("0.0.0.0", "::") \
                        else (self.headers.get("Host") or f"127.0.0.1:{cfg.port}").split(":")[0]
                    setup_url = f"http://{host}:{cfg.port}/setup?token={token}"
                    self._send_json(200, {"setup_url": setup_url,
                                          "expires_in": setup_tokens.ttl})
                    log_event(event="setup_start", status=200,
                              duration_ms=int((time.time() - start) * 1000))
                    return
                if self.path == "/setup/submit":
                    length = int(self.headers.get("Content-Length") or 0)
                    if length <= 0 or length > 8192:
                        raise RelayError(413, "payload_too_large", "請求內容太大或為空")
                    form = urllib.parse.parse_qs(
                        self.rfile.read(length).decode("utf-8", "replace"))
                    token = form.get("token", [""])[0]
                    api_key = form.get("api_key", [""])[0].strip()
                    if not setup_tokens.consume(token):
                        self._send_html(403, SETUP_ERROR_PAGE)
                        log_event(event="setup_submit", status=403,
                                  code="setup_token_invalid",
                                  duration_ms=int((time.time() - start) * 1000))
                        return
                    if not (10 <= len(api_key) <= 200) \
                            or any(c.isspace() for c in api_key):
                        self._send_html(400, SETUP_ERROR_PAGE)
                        log_event(event="setup_submit", status=400, code="bad_key_format",
                                  duration_ms=int((time.time() - start) * 1000))
                        return
                    write_env_key(cfg.env_file, "GEMINI_API_KEY", api_key)
                    cfg.api_key = api_key  # 熱載入，不需重啟
                    self._send_html(200, SETUP_DONE_PAGE)
                    log_event(event="setup_submit", status=200,
                              duration_ms=int((time.time() - start) * 1000))
                    return
                if self.path == "/memory/clear":
                    self._check_secret()
                    cleared = memory_store.clear()
                    self._send_json(200, {"ok": True, "cleared": cleared})
                    log_event(event="memory_clear", status=200, cleared=cleared,
                              duration_ms=int((time.time() - start) * 1000))
                    return
                if self.path == "/ask-mia":
                    self._check_secret()
                    limiter.check()
                    length = int(self.headers.get("Content-Length") or 0)
                    if length <= 0 or length > 65536:
                        raise RelayError(413, "payload_too_large", "請求內容太大或為空")
                    try:
                        body = json.loads(self.rfile.read(length).decode("utf-8"))
                    except (ValueError, UnicodeDecodeError):
                        raise RelayError(400, "bad_request", "JSON 格式錯誤")
                    question = (body.get("question") or "").strip()
                    history = body.get("history") or []
                    if not question or not isinstance(history, list):
                        raise RelayError(400, "bad_request", "需要 question 文字")
                    qid = mia_enqueue(cfg, question, history)
                    if body.get("stream"):
                        # B 立即回應：ack 語音快取回傳，不等 Mia 回答
                        try:
                            audio, mime = ack_audio(client)
                            ack_b64 = base64.b64encode(audio).decode("ascii")
                        except RelayError:
                            ack_b64, mime = None, None
                        self._send_json(202, {
                            "status": "pending", "id": qid, "prototype": True,
                            "ack_text": ACK_TEXT, "ack_audio_base64": ack_b64,
                            "ack_audio_mime_type": mime,
                            "message": ACK_TEXT})
                        log_event(event="ask_mia_ack", status=202,
                                  duration_ms=int((time.time() - start) * 1000))
                        return
                    answer = mia_wait_answer(cfg, qid, cfg.mia_wait_seconds)
                    if answer is None:
                        self._send_json(202, {
                            "status": "pending", "id": qid, "prototype": True,
                            "message": "問題已送給 Mia，她還沒回覆，請稍後再問一次或等她回來。"})
                        log_event(event="ask_mia", status=202, code="pending",
                                  duration_ms=int((time.time() - start) * 1000))
                        return
                    mia_cleanup(cfg, qid)
                    self._send_mia_answer(qid, question, answer, start)
                    return
                if self.path != "/ask":
                    raise RelayError(404, "not_found", "找不到這個路徑")
                self._check_secret()
                if not cfg.api_key:
                    raise RelayError(503, "config_missing_key",
                                     "中繼尚未設定 Gemini API key，請在 Mac 本機填入 .env")
                limiter.check()
                length = int(self.headers.get("Content-Length") or 0)
                if length <= 0 or length > cfg.max_audio_bytes * 2:
                    raise RelayError(413, "payload_too_large", "請求內容太大或為空")
                raw = self.rfile.read(length)
                try:
                    body = json.loads(raw.decode("utf-8"))
                except (ValueError, UnicodeDecodeError):
                    raise RelayError(400, "bad_request", "JSON 格式錯誤")
                audio_b64 = body.get("audio_base64") or ""
                audio_mime = body.get("audio_mime_type") or "audio/wav"
                question = (body.get("question") or "").strip()
                history = body.get("history") or []
                if not isinstance(history, list):
                    raise RelayError(400, "bad_request", "history 格式錯誤")
                if audio_b64:
                    try:
                        decoded_len = len(base64.b64decode(audio_b64, validate=True))
                    except Exception:
                        raise RelayError(400, "bad_request", "audio_base64 格式錯誤")
                    if decoded_len == 0 or decoded_len > cfg.max_audio_bytes:
                        raise RelayError(413, "payload_too_large", "錄音太大或為空")
                elif not question:
                    raise RelayError(400, "bad_request", "需要 audio_base64 或 question")

                memory_context = memory_store.context() \
                    if cfg.memory_enabled else ""
                transcript, answer, tokens, memory = client.ask(
                    audio_b64, audio_mime, question, history,
                    memory_context=memory_context,
                    live_context=live_data.context())
                memory_saved = None
                if cfg.memory_enabled and memory.get("summary"):
                    # 只存一行摘要不存原文；log 只記 kind 不記摘要內容
                    memory_saved = memory_store.add(
                        memory.get("person"), memory.get("kind"),
                        memory.get("summary"))
                try:
                    audio, mime = client.synthesize(answer)
                except RelayError as e:
                    # 回答已取得：回傳文字＋明確錯誤碼，電視可先大字顯示
                    self._send_json(e.status, {
                        "transcript": transcript,
                        "answer": answer,
                        "audio_base64": None,
                        "error": {"code": e.code, "message": e.message},
                    })
                    log_event(event="ask", status=e.status, code=e.code, tokens=tokens,
                              memory_saved=memory_saved,
                              duration_ms=int((time.time() - start) * 1000))
                    return
                self._send_json(200, {
                    "transcript": transcript,
                    "answer": answer,
                    "audio_base64": base64.b64encode(audio).decode("ascii"),
                    "audio_mime_type": mime,
                })
                log_event(event="ask", status=200, tokens=tokens,
                          memory_saved=memory_saved,
                          duration_ms=int((time.time() - start) * 1000))
            except RelayError as e:
                payload = {"error": {"code": e.code, "message": e.message}}
                payload.update(e.extra)
                self._send_json(e.status, payload)
                log_event(event="ask", status=e.status, code=e.code, tokens=tokens,
                          duration_ms=int((time.time() - start) * 1000))
            except BrokenPipeError:
                pass

    return Handler


def main():
    cfg = Config()
    limiter = RateLimiter(cfg.rate_per_minute, cfg.daily_limit)
    server = ThreadingHTTPServer((cfg.bind, cfg.port),
                                 make_handler(cfg, limiter, GeminiClient(cfg)))
    if cfg.api_key:
        def _prewarm():
            try:
                ack_audio(GeminiClient(cfg))
                log_event(event="ack_prewarm", status=200)
            except Exception as e:  # 預熱失敗不擋服務，首次 ack 再合成
                log_event(event="ack_prewarm", status=502, code=type(e).__name__)
        threading.Thread(target=_prewarm, daemon=True).start()
    log_event(event="start", bind=cfg.bind, port=cfg.port,
              key_configured=bool(cfg.api_key), secret_configured=bool(cfg.secret),
              model=cfg.model, tts_model=cfg.tts_model, version=VERSION)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    sys.exit(main())
