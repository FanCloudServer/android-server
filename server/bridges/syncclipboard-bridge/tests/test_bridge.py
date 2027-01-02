import asyncio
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
        self.assertFalse(decoded["has_data"])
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

    async def test_v3_image_snapshot_with_numeric_enum_and_data_name(self):
        cfg = self.make_config()
        b = bridge.SyncClipboardBridge(cfg)
        image_hash = "ab" * 32

        client = AsyncMock()
        client.get.return_value = FakeResponse(
            200,
            {
                "type": 2,
                "text": "shot_2027.png",
                "dataName": "shot_2027.png",
                "hasData": True,
                "hash": image_hash,
                "size": 184320,
            },
        )
        client.post.return_value = FakeResponse(200)

        forwarded = await b.fetch_and_forward(client)
        self.assertTrue(forwarded)

        posted_bytes = client.post.call_args.kwargs["content"]
        payload = json.loads(posted_bytes.decode("utf-8"))
        self.assertEqual(payload["type"], "Image")
        self.assertEqual(payload["file"], "shot_2027.png")
        self.assertEqual(payload["text"], "")
        self.assertFalse(payload["truncated"])
        self.assertEqual(payload["text_bytes"], 0)
        self.assertEqual(payload["size"], 184320)
        self.assertTrue(payload["has_data"])
        self.assertEqual(payload["content_hash"], image_hash.upper())
        self.assertEqual(
            payload["sha256"],
            bridge.compute_clip_hash("Image", "shot_2027.png", "shot_2027.png", image_hash),
        )

    async def test_v3_file_and_group_snapshots_omit_plaintext_and_preserve_metadata(self):
        cfg = self.make_config(inline_text=True)
        b = bridge.SyncClipboardBridge(cfg)

        client = AsyncMock()
        client.get.side_effect = [
            FakeResponse(
                200,
                {
                    "type": 1,
                    "text": "report.pdf",
                    "dataName": "report.pdf",
                    "hasData": True,
                    "hash": "12" * 32,
                    "size": 4096,
                },
            ),
            FakeResponse(
                200,
                {
                    "type": 3,
                    "text": "secret_doc.pdf\nphoto.png",
                    "dataName": "Group_20270101.zip",
                    "hasData": True,
                    "hash": "34" * 32,
                    "size": 99999,
                },
            ),
        ]
        client.post.return_value = FakeResponse(200)

        self.assertTrue(await b.fetch_and_forward(client))
        file_payload = json.loads(client.post.call_args_list[0].kwargs["content"].decode("utf-8"))
        self.assertEqual(file_payload["type"], "File")
        self.assertEqual(file_payload["file"], "report.pdf")
        self.assertEqual(file_payload["text"], "")
        self.assertEqual(file_payload["size"], 4096)
        self.assertTrue(file_payload["has_data"])

        self.assertTrue(await b.fetch_and_forward(client))
        group_raw = client.post.call_args_list[1].kwargs["content"].decode("utf-8")
        group_payload = json.loads(group_raw)
        self.assertEqual(group_payload["type"], "Group")
        self.assertEqual(group_payload["file"], "Group_20270101.zip")
        self.assertEqual(group_payload["text"], "")
        self.assertEqual(group_payload["size"], 99999)
        self.assertTrue(group_payload["has_data"])
        self.assertNotIn("secret_doc.pdf", group_raw)
        self.assertEqual(
            group_payload["sha256"],
            bridge.compute_clip_hash(
                "Group",
                "secret_doc.pdf\nphoto.png",
                "Group_20270101.zip",
                "34" * 32,
            ),
        )

    async def test_v3_external_long_text_is_never_inlined_and_empty_text_does_not_fallback(self):
        cfg = self.make_config(inline_text=True)
        b = bridge.SyncClipboardBridge(cfg)

        client = AsyncMock()
        client.get.return_value = FakeResponse(
            200,
            {
                "type": 0,
                "text": "he",
                "dataName": "Text_1.txt",
                "hasData": True,
                "hash": "56" * 32,
                "size": 50000,
            },
        )
        client.post.return_value = FakeResponse(200)

        self.assertTrue(await b.fetch_and_forward(client))
        payload = json.loads(client.post.call_args.kwargs["content"].decode("utf-8"))
        self.assertEqual(payload["type"], "Text")
        self.assertEqual(payload["text"], "")
        self.assertTrue(payload["truncated"])
        self.assertTrue(payload["has_data"])
        self.assertEqual(payload["file"], "Text_1.txt")
        self.assertEqual(payload["size"], 50000)
        self.assertEqual(payload["text_bytes"], 50000)
        self.assertEqual(
            payload["sha256"],
            bridge.compute_clip_hash("Text", "he", "Text_1.txt"),
        )

        # Empty modern "text" field must not fall through to a stale legacy "Clipboard" field
        snap = bridge.parse_profile_snapshot({"type": 0, "text": "", "Clipboard": "stale"})
        self.assertEqual(snap.clip_type, "Text")
        self.assertEqual(snap.clipboard, "")

    async def test_same_filename_with_different_content_hash_is_not_deduplicated(self):
        cfg = self.make_config()
        b = bridge.SyncClipboardBridge(cfg)

        client = AsyncMock()
        client.get.side_effect = [
            FakeResponse(
                200,
                {
                    "type": "File",
                    "text": "report.pdf",
                    "dataName": "report.pdf",
                    "hasData": True,
                    "hash": "aa" * 32,
                    "size": 1000,
                },
            ),
            FakeResponse(
                200,
                {
                    "type": "File",
                    "text": "report.pdf",
                    "dataName": "report.pdf",
                    "hasData": True,
                    "hash": "bb" * 32,
                    "size": 2000,
                },
            ),
            FakeResponse(
                200,
                {
                    "type": "File",
                    "text": "report.pdf",
                    "dataName": "report.pdf",
                    "hasData": True,
                    "hash": "bb" * 32,
                    "size": 2000,
                },
            ),
        ]
        client.post.return_value = FakeResponse(200)

        self.assertTrue(await b.fetch_and_forward(client))
        self.assertTrue(await b.fetch_and_forward(client))
        self.assertFalse(await b.fetch_and_forward(client))
        self.assertEqual(client.post.await_count, 2)

    def test_legacy_image_snapshot_and_oversized_data_name_budget(self):
        legacy = bridge.parse_profile_snapshot(
            {"Type": "Image", "Clipboard": "", "File": "legacy.png"}
        )
        self.assertEqual(legacy.clip_type, "Image")
        self.assertEqual(legacy.file_name, "legacy.png")
        self.assertTrue(legacy.has_data)
        self.assertEqual(legacy.content_hash, "")
        self.assertIsNone(legacy.size)

        long_name = ("图" * 2000) + ".png"
        sig_hash = bridge.compute_clip_hash("Image", long_name, long_name)
        raw = bridge.build_ntfy_payload(
            clip_type="Image",
            clipboard=long_name,
            file_name=long_name,
            clip_hash=sig_hash,
            max_payload_bytes=512,
            content_hash="ef" * 32,
            has_data=True,
            size=65536,
        )
        self.assertLessEqual(len(raw), 512)
        parsed = json.loads(raw.decode("utf-8"))
        self.assertEqual(parsed["sha256"], sig_hash)
        self.assertEqual(parsed["content_hash"], "EF" * 32)
        self.assertTrue(len(parsed["file"]) < len(long_name))

    def test_non_text_signal_hash_matches_android_loop_guard(self):
        # Text ignores content_hash; non-Text appends uppercase content_hash
        text_without = bridge.compute_clip_hash("Text", "hello", "")
        text_with = bridge.compute_clip_hash("Text", "hello", "", "ab" * 32)
        self.assertEqual(text_without, text_with)

        img_hash = bridge.compute_clip_hash("Image", "photo.png", "photo.png", "ab" * 32)
        img_hash_upper = bridge.compute_clip_hash("Image", "photo.png", "photo.png", "AB" * 32)
        img_hash_legacy = bridge.compute_clip_hash("Image", "photo.png", "photo.png")
        self.assertEqual(img_hash, img_hash_upper)
        self.assertNotEqual(img_hash, img_hash_legacy)

        snap = bridge.parse_profile_snapshot(
            {
                "type": 2,
                "text": "photo.png",
                "dataName": "photo.png",
                "hasData": True,
                "hash": "ab" * 32,
                "size": 1234,
            }
        )
        self.assertEqual(snap.signal_hash, img_hash_upper)

    async def test_handshake_timeout_raises_clear_error(self):
        class HangingWs(FakeWebSocket):
            async def recv(self) -> str:
                await asyncio.sleep(5.0)
                return "{}\x1e"

        cfg = self.make_config(handshake_timeout_sec=0.05)
        b = bridge.SyncClipboardBridge(cfg)
        ws = HangingWs("")
        with self.assertRaisesRegex(RuntimeError, "timed out"):
            await b.process_ws_session(ws, AsyncMock(), is_reconnect=False)

    async def test_non_retryable_401_fails_immediately_without_retries(self):
        cfg = self.make_config(forward_retries=3)
        b = bridge.SyncClipboardBridge(cfg)
        client = AsyncMock()
        client.get.return_value = FakeResponse(
            200, {"Type": "Text", "Clipboard": "secret", "File": ""}
        )
        client.post.return_value = FakeResponse(401)

        with self.assertRaises(FakeHttpError):
            await b.fetch_and_forward(client)
        self.assertEqual(client.post.await_count, 1)

    def test_retry_after_header_and_retryable_status_classification(self):
        self.assertTrue(bridge.is_retryable_status(408))
        self.assertTrue(bridge.is_retryable_status(429))
        self.assertTrue(bridge.is_retryable_status(503))
        self.assertFalse(bridge.is_retryable_status(401))
        self.assertFalse(bridge.is_retryable_status(403))
        self.assertFalse(bridge.is_retryable_status(400))

        self.assertEqual(bridge.parse_retry_after_seconds({"Retry-After": "3"}), 3.0)
        self.assertEqual(bridge.parse_retry_after_seconds({"retry-after": "120"}, max_delay=30.0), 30.0)
        self.assertIsNone(bridge.parse_retry_after_seconds({"Retry-After": "invalid"}))
        self.assertIsNone(bridge.parse_retry_after_seconds(None))

    async def test_background_forwarder_does_not_block_signalr_ping(self):
        cfg = self.make_config(sync_on_connect=False)
        b = bridge.SyncClipboardBridge(cfg)

        forward_started = asyncio.Event()
        release_forward = asyncio.Event()
        ping_replied = asyncio.Event()

        class SlowHttpClient:
            async def get(self, *args, **kwargs):
                forward_started.set()
                await release_forward.wait()
                return FakeResponse(200, {"Type": "Text", "Clipboard": "slow", "File": ""})

            async def post(self, *args, **kwargs):
                return FakeResponse(200)

        class InteractiveWs:
            def __init__(self):
                self.sent: list[str] = []

            async def send(self, data: str):
                self.sent.append(data)
                if '"type": 6' in data or '"type":6' in data:
                    ping_replied.set()

            async def recv(self) -> str:
                return "{}\x1e"

            def __aiter__(self):
                async def gen():
                    yield '{"type":1,"target":"RemoteProfileChanged"}\x1e'
                    await forward_started.wait()
                    yield '{"type":6}\x1e'
                    await asyncio.wait_for(ping_replied.wait(), timeout=1.0)
                    release_forward.set()
                    yield '{"type":7}\x1e'

                return gen()

        ws = InteractiveWs()
        await b.process_ws_session(ws, SlowHttpClient(), is_reconnect=False)
        self.assertTrue(ping_replied.is_set())
        self.assertIsNotNone(b.last_pushed_hash)


if __name__ == "__main__":
    unittest.main()
