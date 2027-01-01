#!/usr/bin/env python3
"""中繼本機測試：mock Gemini 上游，驗證全流程與錯誤路徑。"""
import base64
import io
import json
import os
import stat
import sys
import tempfile
import threading
import time
import urllib.parse
import unittest
import urllib.error
import urllib.request
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
import relay  # noqa: E402


def make_wav_b64(seconds=0.2, rate=16000):
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(rate)
        w.writeframes(b"\x00\x00" * int(rate * seconds))
    return base64.b64encode(buf.getvalue()).decode()


class MockGemini(BaseHTTPRequestHandler):
    mode = "ok"  # ok | upstream_error | tts_error | bad_json
    last_tts_body = None
    last_ask_body = None

    def log_message(self, *a):
        pass

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        is_tts = "tts" in self.path
        if MockGemini.mode == "upstream_error":
            return self._json(500, {"error": "boom"})
        if is_tts:
            MockGemini.last_tts_body = body
            if MockGemini.mode == "tts_error":
                return self._json(500, {"error": "tts boom"})
            pcm = b"\x10\x00" * 2400  # 0.1s @24kHz
            return self._json(200, {"candidates": [{"content": {"parts": [
                {"inlineData": {"mimeType": "audio/L16;rate=24000",
                                "data": base64.b64encode(pcm).decode()}}]}}]})
        # 問答：確認收到音訊或問題
        MockGemini.last_ask_body = body
        parts = body["contents"][0]["parts"]
        has_audio = any("inline_data" in p for p in parts)
        answer = {"transcript": "今天天氣好嗎" if has_audio else "你好",
                  "answer": "阿嬤，今天天氣不錯，適合出去走走，記得帶水喔。",
                  "memory_person": "阿嬤", "memory_kind": "summary",
                  "memory_summary": "阿嬤問天氣，想出門走走"}
        text = "not json" if MockGemini.mode == "bad_json" else json.dumps(answer, ensure_ascii=False)
        return self._json(200, {
            "candidates": [{"content": {"parts": [{"text": text}]}}],
            "usageMetadata": {"totalTokenCount": 321},
        })

    def _json(self, status, obj):
        data = json.dumps(obj).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


class RelayTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mock = ThreadingHTTPServer(("127.0.0.1", 0), MockGemini)
        threading.Thread(target=cls.mock.serve_forever, daemon=True).start()
        cls.mock_url = f"http://127.0.0.1:{cls.mock.server_address[1]}"
        cls.servers = []
        cls.base = cls._start_relay({
            "GEMINI_API_KEY": "test-key", "RELAY_SECRET": "s3cret",
            "LIVE_DATA_ENABLED": "0",
            "GEMINI_BASE_URL": cls.mock_url,
        })
        cls.base_nokey = cls._start_relay({
            "RELAY_SECRET": "s3cret", "GEMINI_BASE_URL": cls.mock_url,
        })

    @classmethod
    def _start_relay(cls, env):
        env = dict(env, RELAY_BIND="127.0.0.1", RELAY_PORT="0")
        env.setdefault("MEMORY_FILE",
                       str(Path(tempfile.mkdtemp()) / "memory.json"))
        cfg = relay.Config(environ=env, env_file=Path("/nonexistent/.env"))
        server = ThreadingHTTPServer(("127.0.0.1", 0),
                                     relay.make_handler(cfg, relay.RateLimiter(20, 200),
                                                        relay.GeminiClient(cfg)))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        cls.servers.append(server)
        return f"http://127.0.0.1:{server.server_address[1]}"

    def setUp(self):
        MockGemini.mode = "ok"

    def call(self, base, path, payload=None, secret="s3cret"):
        req = urllib.request.Request(
            base + path,
            data=json.dumps(payload).encode() if payload is not None else None,
            headers={"Content-Type": "application/json", "X-Relay-Secret": secret},
            method="POST" if payload is not None else "GET",
        )
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, json.loads(r.read())
        except urllib.error.HTTPError as e:
            return e.code, json.loads(e.read())

    def test_health(self):
        status, body = self.call(self.base, "/health")
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"] and body["key_configured"])

    def test_ask_audio_full_flow(self):
        status, body = self.call(self.base, "/ask",
                                 {"audio_base64": make_wav_b64(),
                                  "audio_mime_type": "audio/wav", "history": []})
        self.assertEqual(status, 200)
        self.assertEqual(body["transcript"], "今天天氣好嗎")
        self.assertIn("阿嬤", body["answer"])
        wav = base64.b64decode(body["audio_base64"])
        with wave.open(io.BytesIO(wav)) as w:
            self.assertEqual(w.getframerate(), 24000)
            self.assertGreater(w.getnframes(), 0)

    def test_ask_question_text(self):
        status, body = self.call(self.base, "/ask", {"question": "你好", "history": []})
        self.assertEqual(status, 200)
        self.assertTrue(body["audio_base64"])

    def test_tts_instruction_not_in_spoken_text(self):
        # contents 必須恰為回答原文，否則 TTS 會把
        # 「請用台灣國語、語速略慢…」指令唸出來（systemInstruction 實測被拒）。
        status, body = self.call(self.base, "/ask", {"question": "你好", "history": []})
        self.assertEqual(status, 200)
        tts = MockGemini.last_tts_body
        self.assertIsNotNone(tts)
        spoken = "".join(p.get("text", "")
                         for p in tts["contents"][0]["parts"])
        self.assertEqual(spoken, body["answer"])
        self.assertNotIn("台灣國語", spoken)
        self.assertNotIn("語速", spoken)
        self.assertNotIn("systemInstruction", tts)
        speech = tts["generationConfig"]["speechConfig"]
        self.assertEqual(speech["languageCode"], "cmn-TW")

    def test_maps_grounding_and_home_location(self):
        status, _ = self.call(self.base, "/ask",
                              {"question": "附近有藥局嗎", "history": []})
        self.assertEqual(status, 200)
        body = MockGemini.last_ask_body
        self.assertEqual(body["tools"], [{"googleMaps": {}}])
        latlng = body["toolConfig"]["retrievalConfig"]["latLng"]
        self.assertAlmostEqual(latlng["latitude"], relay.HOME_LAT)
        self.assertAlmostEqual(latlng["longitude"], relay.HOME_LNG)
        prompt = body["systemInstruction"]["parts"][0]["text"]
        self.assertIn("鶯歌區香賓街", prompt)
        self.assertIn("Google Maps", prompt)
        # Maps 與 JSON mime 不相容（實測 400），地圖模式不得帶 responseMimeType
        self.assertNotIn("responseMimeType", body["generationConfig"])
        status, health = self.call(self.base, "/health")
        self.assertTrue(health["maps_grounding"])
        self.assertIn("香賓街", health["home_label"])

    def _start_mia_relay(self, wait):
        tmp = tempfile.mkdtemp()
        base = self._start_relay({
            "GEMINI_API_KEY": "test-key", "RELAY_SECRET": "s3cret",
            "LIVE_DATA_ENABLED": "0",
            "GEMINI_BASE_URL": self.mock_url,
            "MIA_QUEUE_DIR": tmp, "MIA_WAIT_SECONDS": str(wait),
        })
        return base, Path(tmp)

    def test_ask_mia_queue_roundtrip(self):
        base, queue = self._start_mia_relay(wait=5)
        result = {}
        def ask():
            result["r"] = self.call(base, "/ask-mia",
                                    {"question": "Mia 你好嗎", "history": []})
        t = threading.Thread(target=ask); t.start()
        qfile = None
        for _ in range(50):
            files = [f for f in queue.glob("*.json") if not f.name.endswith(".answer.json")]
            if files:
                qfile = files[0]; break
            time.sleep(0.1)
        self.assertIsNotNone(qfile)
        payload = json.loads(qfile.read_text(encoding="utf-8"))
        self.assertEqual(payload["question"], "Mia 你好嗎")
        (queue / f"{payload['id']}.answer.json").write_text(
            json.dumps({"answer": "阿嬤，我是 Mia，我很好。"}, ensure_ascii=False),
            encoding="utf-8")
        t.join(timeout=10)
        status, body = result["r"]
        self.assertEqual(status, 200)
        self.assertEqual(body["answer"], "阿嬤，我是 Mia，我很好。")
        self.assertTrue(body["audio_base64"] and body["mia"] and body["prototype"])
        self.assertEqual(list(queue.glob("*.json")), [])  # 已清理

    def test_ask_mia_timeout_then_poll(self):
        base, queue = self._start_mia_relay(wait=1)
        status, body = self.call(base, "/ask-mia", {"question": "在嗎", "history": []})
        self.assertEqual((status, body["status"]), (202, "pending"))
        qid = body["id"]
        status, body = self.call(base, f"/ask-mia/{qid}")
        self.assertEqual(status, 202)
        (queue / f"{qid}.answer.json").write_text(
            json.dumps({"answer": "我在喔。"}, ensure_ascii=False), encoding="utf-8")
        status, body = self.call(base, f"/ask-mia/{qid}")
        self.assertEqual(status, 200)
        self.assertEqual(body["answer"], "我在喔。")
        self.assertTrue(body["audio_base64"])

    def test_ask_mia_stream_ack_and_segments(self):
        # B+A：stream 立即回 ack（不等回答），回答分句 segments 回傳
        base, queue = self._start_mia_relay(wait=5)
        t0 = time.time()
        status, body = self.call(base, "/ask-mia",
                                 {"question": "在嗎", "history": [], "stream": True})
        self.assertLess(time.time() - t0, 2)
        self.assertEqual((status, body["status"]), (202, "pending"))
        self.assertEqual(body["ack_text"], "收到，我查一下。")
        self.assertTrue(body["ack_audio_base64"])
        qid = body["id"]
        (queue / f"{qid}.answer.json").write_text(
            json.dumps({"answer": "阿嬤，我在喔。今天天氣不錯，要不要去走走？"},
                       ensure_ascii=False), encoding="utf-8")
        status, body = self.call(base, f"/ask-mia/{qid}")
        self.assertEqual(status, 200)
        self.assertEqual([seg["text"] for seg in body["audio_segments"]],
                         ["阿嬤，我在喔。", "今天天氣不錯，要不要去走走？"])
        self.assertTrue(all(seg["audio_base64"] for seg in body["audio_segments"]))
        self.assertEqual(body["audio_base64"], body["audio_segments"][0]["audio_base64"])

    def test_split_sentences(self):
        self.assertEqual(relay.split_sentences("好。嗯，我知道了！走吧？"),
                         ["好。嗯，我知道了！走吧？"])
        self.assertEqual(relay.split_sentences("沒有標點"), ["沒有標點"])

    def test_memory_summary_saved_and_recalled(self):
        tmp = Path(tempfile.mkdtemp()) / "memory.json"
        base = self._start_relay({
            "GEMINI_API_KEY": "test-key", "RELAY_SECRET": "s3cret",
            "LIVE_DATA_ENABLED": "0",
            "GEMINI_BASE_URL": self.mock_url, "MEMORY_FILE": str(tmp)})
        status, _ = self.call(base, "/ask", {"question": "今天天氣好嗎，我想去公園", "history": []})
        self.assertEqual(status, 200)
        entries = json.loads(tmp.read_text(encoding="utf-8"))
        self.assertEqual(len(entries), 1)
        self.assertEqual(entries[0]["person"], "阿嬤")
        self.assertEqual(entries[0]["kind"], "summary")
        self.assertEqual(entries[0]["summary"], "阿嬤問天氣，想出門走走")
        # 只存摘要不存原文：檔案不得含問題原文
        self.assertNotIn("我想去公園", tmp.read_text(encoding="utf-8"))
        self.assertEqual(stat.S_IMODE(os.stat(tmp).st_mode), 0o600)
        # 第二次問答帶入記憶上下文
        status, _ = self.call(base, "/ask", {"question": "那我帶水好嗎", "history": []})
        self.assertEqual(status, 200)
        parts = MockGemini.last_ask_body["contents"][0]["parts"]
        joined = "".join(p.get("text", "") for p in parts)
        self.assertIn("先前記憶摘要", joined)
        self.assertIn("阿嬤問天氣，想出門走走", joined)
        status, health = self.call(base, "/health")
        self.assertTrue(health["memory"])
        self.assertEqual(health["memory_retention_days"], 90)
        # 清除端點（需密語）
        status, _ = self.call(base, "/memory/clear", {}, secret="wrong")
        self.assertEqual(status, 401)
        status, body = self.call(base, "/memory/clear", {})
        self.assertEqual((status, body["cleared"]), (200, 1))
        self.assertEqual(json.loads(tmp.read_text(encoding="utf-8")), [])

    def test_memory_expiry_preference_and_unknown(self):
        tmp = Path(tempfile.mkdtemp()) / "memory.json"
        store = relay.MemoryStore(tmp, retention_days=90)
        now = 1_800_000_000.0
        self.assertEqual(store.add("阿嬤", "preference", "阿嬤愛吃鳳梨酥", now=now),
                         "preference")
        self.assertEqual(store.add("復忠", "summary", "復忠問週末行程", now=now),
                         "summary")
        # 未知不存偏好：降級一般摘要
        self.assertEqual(store.add("未知", "preference", "某人愛喝咖啡", now=now),
                         "summary")
        # 敏感內容不存
        self.assertIsNone(store.add("阿嬤", "summary", "阿嬤的密碼是某某", now=now))
        later = now + 91 * 86400
        ctx = store.context(now=later)
        self.assertIn("阿嬤愛吃鳳梨酥", ctx)       # 偏好長期保留
        self.assertNotIn("復忠問週末行程", ctx)     # 摘要 90 天過期
        self.assertNotIn("某人愛喝咖啡", ctx)       # 降級摘要同樣過期
        self.assertEqual(store.stats(now=later),
                         {"entries": 1, "preferences": 1})


    def test_wrong_secret(self):
        status, body = self.call(self.base, "/ask", {"question": "hi"}, secret="wrong")
        self.assertEqual((status, body["error"]["code"]), (401, "unauthorized"))

    def test_missing_key(self):
        status, body = self.call(self.base_nokey, "/ask", {"question": "hi"})
        self.assertEqual((status, body["error"]["code"]), (503, "config_missing_key"))

    def test_bad_request(self):
        status, body = self.call(self.base, "/ask", {"history": []})
        self.assertEqual((status, body["error"]["code"]), (400, "bad_request"))
        status, body = self.call(self.base, "/ask", {"audio_base64": "!!!"})
        self.assertEqual(body["error"]["code"], "bad_request")

    def test_upstream_error(self):
        MockGemini.mode = "upstream_error"
        status, body = self.call(self.base, "/ask", {"question": "hi"})
        self.assertEqual((status, body["error"]["code"]), (502, "upstream_error"))

    def test_tts_error_keeps_answer(self):
        MockGemini.mode = "tts_error"
        status, body = self.call(self.base, "/ask", {"question": "hi"})
        self.assertEqual((status, body["error"]["code"]), (502, "tts_error"))
        self.assertTrue(body["answer"])
        self.assertIsNone(body["audio_base64"])

    def test_bad_upstream_json(self):
        # 地圖模式純文字：非 JSON 回覆整段當回答，不讓問 AI 整個失敗
        MockGemini.mode = "bad_json"
        status, body = self.call(self.base, "/ask", {"question": "hi"})
        self.assertEqual(status, 200)
        self.assertEqual(body["answer"], "not json")

    def _start_setup_relay(self):
        tmp = tempfile.mkdtemp()
        env_file = Path(tmp) / ".env"
        env_file.write_text("RELAY_SECRET=s3cret\nGEMINI_API_KEY=\nOTHER=keepme\n")
        os.chmod(env_file, 0o600)
        cfg = relay.Config(environ={"RELAY_BIND": "127.0.0.1", "RELAY_PORT": "0",
                                    "GEMINI_BASE_URL": self.mock_url},
                           env_file=env_file)
        server = ThreadingHTTPServer(
            ("127.0.0.1", 0),
            relay.make_handler(cfg, relay.RateLimiter(20, 200),
                               relay.GeminiClient(cfg)))
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.servers.append(server)
        return f"http://127.0.0.1:{server.server_address[1]}", env_file

    def _raw(self, url, data=None, secret=None):
        headers = {}
        if secret:
            headers["X-Relay-Secret"] = secret
        if data is not None:
            headers["Content-Type"] = "application/x-www-form-urlencoded"
        req = urllib.request.Request(url, data=data, headers=headers,
                                     method="POST" if data is not None else "GET")
        try:
            with urllib.request.urlopen(req, timeout=10) as r:
                return r.status, r.read().decode()
        except urllib.error.HTTPError as e:
            return e.code, e.read().decode()

    def test_setup_flow_fake_key(self):
        base, env_file = self._start_setup_relay()
        # 無密語不能開始
        status, _ = self.call(base, "/setup/start", {}, secret="wrong")
        self.assertEqual(status, 401)
        # 開始 -> 取得一次性 URL
        status, body = self.call(base, "/setup/start", {})
        self.assertEqual(status, 200)
        self.assertEqual(body["expires_in"], 300)
        setup_url = body["setup_url"]
        token = urllib.parse.parse_qs(
            urllib.parse.urlparse(setup_url).query)["token"][0]
        # 手機頁面可開（GET 不消耗 token）
        status, html = self._raw(base + "/setup?token=" + token)
        self.assertEqual(status, 200)
        self.assertIn("貼上 Gemini API key", html)
        # 送假 key -> 寫入 .env、保留其他變數、chmod 600、health 熱載入
        data = urllib.parse.urlencode(
            {"token": token, "api_key": "fake-key-for-test-123"}).encode()
        status, html = self._raw(base + "/setup/submit", data=data)
        self.assertEqual(status, 200)
        self.assertIn("設定完成", html)
        self.assertNotIn("fake-key-for-test-123", html)
        content = env_file.read_text()
        self.assertIn("GEMINI_API_KEY=fake-key-for-test-123", content)
        self.assertIn("OTHER=keepme", content)
        self.assertEqual(stat.S_IMODE(os.stat(env_file).st_mode), 0o600)
        status, body = self.call(base, "/health")
        self.assertTrue(body["key_configured"])
        # token 一次性：重用拒絕
        status, _ = self._raw(base + "/setup/submit", data=data)
        self.assertEqual(status, 403)
        status, _ = self._raw(base + "/setup?token=" + token)
        self.assertEqual(status, 403)

    def test_setup_token_expiry_and_wrong(self):
        tokens = relay.SetupTokens(ttl=60)
        token = tokens.issue(now=1000.0)
        self.assertTrue(tokens.valid(token, now=1030.0))
        self.assertFalse(tokens.valid(token, now=1061.0))
        self.assertFalse(tokens.consume("wrong-token", now=1030.0))
        self.assertFalse(tokens.valid(token, now=1030.0))  # 失敗也作廢
        token2 = tokens.issue(now=2000.0)
        self.assertTrue(tokens.consume(token2, now=2010.0))
        self.assertFalse(tokens.consume(token2, now=2010.0))

    def test_rate_limit(self):
        limiter = relay.RateLimiter(per_minute=2, daily=10)
        limiter.check(); limiter.check()
        with self.assertRaises(relay.RelayError) as ctx:
            limiter.check()
        self.assertEqual(ctx.exception.code, "rate_limited")


class TestLiveData(unittest.TestCase):
    def cfg(self, **kw):
        env = {"RELAY_BIND": "127.0.0.1", "LIVE_DATA_ENABLED": "1"}
        env.update(kw)
        return relay.Config(environ=env, env_file=Path("/nonexistent/.env"))

    def test_cwa_weather_parse_and_cache(self):
        calls = []
        def fetch(url, headers=None, data=None, timeout=8):
            calls.append(url)
            return {"records": {"Locations": [{"Location": [{"WeatherElement": [
                {"ElementName": "Weather", "Time": [{"StartTime": "2027-01-01 18:00:00",
                 "ElementValue": [{"Weather": "陰短暫雨"}]}]},
                {"ElementName": "Temperature", "Time": [{"StartTime": "2027-01-01 18:00:00",
                 "ElementValue": [{"Temperature": "15"}]}]},
                {"ElementName": "ProbabilityOfPrecipitation", "Time": [
                 {"StartTime": "2027-01-01 18:00:00",
                  "ElementValue": [{"ProbabilityOfPrecipitation": "60"}]}]},
            ]}]}]}}
        live = relay.LiveData(self.cfg(CWA_API_KEY="k"), fetch=fetch)
        out = live.weather()
        self.assertIn("中央氣象署鶯歌區", out)
        self.assertIn("陰短暫雨", out)
        self.assertIn("降雨機率60%", out)
        live.weather()
        self.assertEqual(len(calls), 1)  # 快取

    def test_openmeteo_fallback_labelled(self):
        def fetch(url, headers=None, data=None, timeout=8):
            return {"current": {"time": "2027-01-01T18:15", "temperature_2m": 15.2,
                                "weather_code": 61},
                    "hourly": {"precipitation_probability": [80, 70]}}
        live = relay.LiveData(self.cfg(), fetch=fetch)
        out = live.weather()
        self.assertIn("Open-Meteo 備援", out)
        self.assertIn("下雨", out)

    def test_tdx_transport_parse(self):
        def fetch(url, headers=None, data=None, timeout=8):
            if "openid-connect" in url:
                return {"access_token": "t", "expires_in": 3600}
            if "TRA/Station?" in url:
                return [{"StationID": "1060",
                         "StationName": {"Zh_tw": "鶯歌"}}]
            if "LiveBoard" in url:
                return [{"ScheduledDepartureTime": "18:32:00", "DelayTime": 2,
                         "EndingStationName": {"Zh_tw": "基隆"}}]
            if "EstimatedTimeOfArrival" in url:
                return [{"EstimateTime": 300,
                         "RouteName": {"Zh_tw": "981"}}]
            raise AssertionError(url)
        live = relay.LiveData(self.cfg(TDX_CLIENT_ID="i", TDX_CLIENT_SECRET="s"),
                              fetch=fetch)
        out = live.transport()
        self.assertIn("臺鐵鶯歌站", out)
        self.assertIn("18:32 往基隆（晚2分）", out)
        self.assertIn("981 約5分鐘", out)

    def test_live_failure_never_raises(self):
        def fetch(url, headers=None, data=None, timeout=8):
            raise OSError("down")
        live = relay.LiveData(self.cfg(TDX_CLIENT_ID="i", TDX_CLIENT_SECRET="s"),
                              fetch=fetch)
        self.assertEqual(live.context(), "")


if __name__ == "__main__":
    unittest.main(verbosity=2)
