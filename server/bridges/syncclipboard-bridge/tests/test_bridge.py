import asyncio
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import AsyncMock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import bridge  # noqa: E402


class FakeResponse:
    def __init__(self, status_code: int = 200, json_data=None):
        self.status_code = status_code
        self._json = json_data or {}

    def raise_for_status(self):
        if self.status_code >= 400:
            raise RuntimeError(f"HTTP {self.status_code}")

    def json(self):
        return self._json


class FakeHttpClient:
    def __init__(self, profile, post_responses):
        self.profile = profile
        self.post_responses = list(post_responses)
        self.posts = []

    async def get(self, url, headers=None, timeout=None):
        return FakeResponse(200, self.profile)

    async def post(self, url, content=None, headers=None, timeout=None):
        self.posts.append((url, content, headers))
        if self.post_responses:
            return self.post_responses.pop(0)
        return FakeResponse(200)


class BridgeTests(unittest.TestCase):
    def _base_settings(self, **overrides):
        env = {
            "SC_URL": "https://clip.example.com",
            "SC_USER": "alice",
            "SC_PASS": "secret",
            "NTFY_URL": "https://ntfy.example.com",
            "NTFY_TOPIC": "sys-clip",
            "NTFY_TOKEN": "tk_abc",
            "PUSH_RETRIES": "1",
        }
        env.update(overrides)
        return bridge.load_settings(env)

    def test_default_metadata_only_and_no_cache(self):
        settings = self._base_settings()
        self.assertFalse(settings["inline_clipboard_text"])
        self.assertEqual(settings["ntfy_cache"], "no")

        b = bridge.SyncClipboardBridge(settings)
        client = FakeHttpClient(
            {"Type": "Text", "Clipboard": "my-super-secret-password", "File": ""},
            [FakeResponse(200)],
        )
        pushed = asyncio.run(b.fetch_and_forward(client))
        self.assertTrue(pushed)
        self.assertEqual(len(client.posts), 1)
        _, content, headers = client.posts[0]
        self.assertEqual(headers["X-Cache"], "no")
        body = json.loads(content.decode("utf-8"))
        self.assertEqual(body["text"], "")
        self.assertFalse(body["hasInlineText"])
        self.assertNotIn("my-super-secret-password", content.decode("utf-8"))

    def test_failed_push_does_not_dedup_next_attempt(self):
        settings = self._base_settings(PUSH_RETRIES="1")
        b = bridge.SyncClipboardBridge(settings)
        client = FakeHttpClient(
            {"Type": "Text", "Clipboard": "hello", "File": ""},
            [FakeResponse(503), FakeResponse(200)],
        )
        with self.assertRaises(RuntimeError):
            asyncio.run(b.fetch_and_forward(client))
        self.assertIsNone(b.last_pushed_hash)

        # Retry for the SAME content must NOT be skipped
        pushed = asyncio.run(b.fetch_and_forward(client))
        self.assertTrue(pushed)
        self.assertIsNotNone(b.last_pushed_hash)

        # Subsequent call for same content IS deduplicated
        pushed_again = asyncio.run(b.fetch_and_forward(client))
        self.assertFalse(pushed_again)

    def test_json_payload_never_exceeds_ntfy_limit_with_escaping(self):
        tricky_text = ('"\\\n' * 1200)
        clip_hash = bridge.compute_clip_hash("Text", tricky_text, "a" * 500)
        raw = bridge.build_ntfy_payload(
            "Text",
            tricky_text,
            "a" * 500,
            clip_hash,
            inline_clipboard_text=True,
            inline_text_limit=3500,
        )
        self.assertLessEqual(len(raw), bridge.MAX_NTFY_BYTES)
        parsed = json.loads(raw.decode("utf-8"))
        self.assertTrue(parsed["truncated"])
        self.assertFalse(parsed["hasInlineText"])

        short_hash = bridge.compute_clip_hash("Text", "hello world", "")
        short_raw = bridge.build_ntfy_payload(
            "Text",
            "hello world",
            "",
            short_hash,
            inline_clipboard_text=True,
        )
        parsed_short = json.loads(short_raw.decode("utf-8"))
        self.assertTrue(parsed_short["hasInlineText"])
        self.assertFalse(parsed_short["truncated"])
        self.assertEqual(parsed_short["text"], "hello world")

    def test_signalr_handshake_error_and_coalesced_frames(self):
        with self.assertRaises(RuntimeError):
            bridge.parse_signalr_handshake('{"error":"Unauthorized"}\x1e')

        trailing = bridge.parse_signalr_handshake(
            '{}\x1e{"type":1,"target":"RemoteProfileChanged"}\x1e'
        )
        self.assertEqual(len(trailing), 1)
        self.assertEqual(trailing[0]["target"], "RemoteProfileChanged")

    def test_signalr_ping_and_close_frames(self):
        b = bridge.SyncClipboardBridge(self._base_settings())
        ws = AsyncMock()
        client = FakeHttpClient({}, [])

        keep_going = asyncio.run(b.handle_signalr_message({"type": 6}, ws, client))
        self.assertTrue(keep_going)
        ws.send.assert_awaited_once_with('{"type": 6}\x1e')

        keep_going_close = asyncio.run(
            b.handle_signalr_message({"type": 7, "error": "server shutdown"}, ws, client)
        )
        self.assertFalse(keep_going_close)


if __name__ == "__main__":
    unittest.main()
