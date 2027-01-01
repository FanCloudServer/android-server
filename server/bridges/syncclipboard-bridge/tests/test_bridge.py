import json
import sys
import unittest
from pathlib import Path
from unittest.mock import AsyncMock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import bridge  # noqa: E402


class FakeHttpError(RuntimeError):
    pass


class FakeResponse:
    def __init__(self, status_code: int = 200, json_data: dict | None = None):
        self.status_code = status_code
        self._json = json_data or {}

    def json(self):
        return self._json

    def raise_for_status(self):
        if self.status_code >= 400:
            raise FakeHttpError(f"HTTP {self.status_code}")


class FakeWebSocket:
    def __init__(self, handshake_reply: str, frames: list[str] | None = None):
        self.handshake_reply = handshake_reply
        self.frames = list(frames or [])
        self.sent: list[str] = []

    async def send(self, data: str):
        self.sent.append(data)

    async def recv(self) -> str:
        return self.handshake_reply

    def __aiter__(self):
        self._iter = iter(self.frames)
        return self

    async def __anext__(self) -> str:
        try:
            return next(self._iter)
        except StopIteration:
            raise StopAsyncIteration


class TestSyncClipboardBridge(unittest.IsolatedAsyncioTestCase):
    def make_config(self, **overrides) -> bridge.BridgeConfig:
        base = dict(
            sc_http_url="http://sc:5033",
            sc_ws_url="ws://sc:5033/SyncClipboardHub",
            sc_user="alice",
            sc_pass="secret",
            ntfy_url="http://ntfy",
            ntfy_topic="sys-clip",
            ntfy_token="tk_123",
            forward_retries=1,
        )
        base.update(overrides)
        return bridge.BridgeConfig(**base)

    def test_p0_default_signal_only_omits_plaintext_and_sets_no_cache(self):
        cfg = self.make_config()
        b = bridge.SyncClipboardBridge(cfg)
        headers = b.build_ntfy_headers()
        self.assertEqual(headers["X-Cache"], "no")
        self.assertEqual(headers["Authorization"], "Bearer tk_123")

        raw = bridge.build_ntfy_payload(
            clip_type="Text",
            clipboard="SUPER_SECRET_PASSWORD_123!",
            file_name="",
            clip_hash="a" * 64,
            inline_text=cfg.inline_text,
        )
        decoded = json.loads(raw.decode("utf-8"))
        self.assertEqual(decoded["schema"], "clip.v2")
        self.assertEqual(decoded["mode"], "signal")
        self.assertEqual(decoded["text"], "")
        self.assertTrue(decoded["truncated"])
        self.assertNotIn("SUPER_SECRET_PASSWORD_123!", raw.decode("utf-8"))

    async def test_p1_failed_push_does_not_poison_dedup_hash(self):
        cfg = self.make_config(forward_retries=1)
        b = bridge.SyncClipboardBridge(cfg)

        client = AsyncMock()
        client.get.return_value = FakeResponse(
            200, {"Type": "Text", "Clipboard": "important-data", "File": ""}
        )
        client.post.side_effect = [FakeResponse(503), FakeResponse(200)]

        with self.assertRaises(FakeHttpError):
            await b.fetch_and_forward(client)
        self.assertIsNone(b.last_pushed_hash)

        forwarded = await b.fetch_and_forward(client)
        self.assertTrue(forwarded)
        self.assertIsNotNone(b.last_pushed_hash)

        forwarded_again = await b.fetch_and_forward(client)
        self.assertFalse(forwarded_again)

    def test_p1_json_payload_strictly_respects_serialized_byte_budget(self):
        tricky_text = ('"\n😀中' * 600)
        raw = bridge.build_ntfy_payload(
            clip_type="Text",
            clipboard=tricky_text,
            file_name="x" * 5000,
            clip_hash="b" * 64,
            inline_text=True,
            max_payload_bytes=3800,
        )
        self.assertLessEqual(len(raw), 3800)
        parsed = json.loads(raw.decode("utf-8"))
        self.assertTrue(parsed["truncated"])
        self.assertEqual(parsed["text"], "")

        small_raw = bridge.build_ntfy_payload(
            clip_type="Text",
            clipboard="hello 世界",
            file_name="",
            clip_hash="c" * 64,
            inline_text=True,
            max_payload_bytes=3800,
        )
        self.assertLessEqual(len(small_raw), 3800)
        parsed_small = json.loads(small_raw.decode("utf-8"))
        self.assertFalse(parsed_small["truncated"])
        self.assertEqual(parsed_small["text"], "hello 世界")

    def test_p1_signalr_handshake_validation_and_trailing_frames(self):
        with self.assertRaises(RuntimeError):
            bridge.parse_signalr_handshake('{"error":"auth failed"}\x1e')

        trailing = bridge.parse_signalr_handshake(
            '{}\x1e{"type":6}\x1e{"type":1,"target":"RemoteProfileChanged"}\x1e'
        )
        self.assertEqual(len(trailing), 2)
        self.assertEqual(trailing[0]["type"], 6)
        self.assertEqual(trailing[1]["target"], "RemoteProfileChanged")

    async def test_p1_signalr_close_frame_stops_loop_and_ping_replies(self):
        cfg = self.make_config()
        b = bridge.SyncClipboardBridge(cfg)
        ws = AsyncMock()
        http_client = AsyncMock()

        keep_going = await b.handle_signalr_message({"type": 6}, ws, http_client)
        self.assertTrue(keep_going)
        ws.send.assert_awaited_once()

        keep_going_after_close = await b.handle_signalr_message(
            {"type": 7, "error": "server restart"}, ws, http_client
        )
        self.assertFalse(keep_going_after_close)

    async def test_p1_reconnect_recovers_missed_clipboard_update(self):
        cfg = self.make_config(sync_on_connect=False)
        b = bridge.SyncClipboardBridge(cfg)

        client = AsyncMock()
        client.get.side_effect = [
            FakeResponse(200, {"Type": "Text", "Clipboard": "first", "File": ""}),
            FakeResponse(200, {"Type": "Text", "Clipboard": "missed-during-disconnect", "File": ""}),
        ]
        client.post.return_value = FakeResponse(200)

        # Session 1: initial connect receives one live event then closes
        ws1 = FakeWebSocket(
            handshake_reply="{}\x1e",
            frames=['{"type":1,"target":"RemoteProfileChanged"}\x1e{"type":7}\x1e'],
        )
        await b.process_ws_session(ws1, client, is_reconnect=False)
        self.assertEqual(client.post.await_count, 1)

        # Session 2: reconnect recovers missed update automatically even with no live event
        ws2 = FakeWebSocket(handshake_reply="{}\x1e", frames=[])
        await b.process_ws_session(ws2, client, is_reconnect=True)
        self.assertEqual(client.post.await_count, 2)

    def test_dual_auth_and_url_derivation(self):
        cfg = bridge.BridgeConfig.from_env(
            {
                "SC_URL": "https://clip.example.com/",
                "SC_USER": "u",
                "SC_PASS": "p",
                "NTFY_URL": "https://ntfy.example.com/",
                "NTFY_USER": "nu",
                "NTFY_PASS": "np",
            }
        )
        self.assertEqual(cfg.sc_ws_url, "wss://clip.example.com/SyncClipboardHub")
        auth, mode = bridge.build_ntfy_auth(cfg.ntfy_token, cfg.ntfy_user, cfg.ntfy_pass)
        self.assertEqual(mode, "basic")
        self.assertTrue(auth.startswith("Basic "))


if __name__ == "__main__":
    unittest.main()
