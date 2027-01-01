import asyncio
import base64
import hashlib
import json
import logging
import os
import time
from typing import Any
import httpx
import websockets

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
log = logging.getLogger("syncclipboard-bridge")

SIGNALR_RS = "\x1e"  # SignalR JSON protocol record separator
MAX_NTFY_BYTES = 3800  # Strict cap below ntfy's 4096-byte message threshold
MAX_FILENAME_BYTES = 256


def parse_bool(value: str | None, default: bool = False) -> bool:
    if value is None or not value.strip():
        return default
    return value.strip().lower() in {"1", "true", "yes", "on"}


def http_to_ws_url(url: str) -> str:
    lower = url.lower()
    if lower.startswith("https://"):
        return "wss://" + url[8:]
    if lower.startswith("http://"):
        return "ws://" + url[7:]
    return url


def load_settings(env: dict[str, str] | None = None) -> dict[str, Any]:
    src = os.environ if env is None else env
    sc_http_url = (src.get("SC_URL") or src.get("SC_HTTP_URL") or "").strip().rstrip("/")
    if not sc_http_url:
        raise RuntimeError("Missing required env var: SC_URL (or SC_HTTP_URL)")

    sc_ws_url = (src.get("SC_WS_URL") or "").strip().rstrip("/")
    if not sc_ws_url:
        sc_ws_url = f"{http_to_ws_url(sc_http_url)}/SyncClipboardHub"

    ntfy_url = (src.get("NTFY_URL") or "").strip().rstrip("/")
    if not ntfy_url:
        raise RuntimeError("Missing required env var: NTFY_URL")

    inline_limit = int(src.get("INLINE_TEXT_LIMIT", "3000"))
    inline_limit = max(0, min(inline_limit, MAX_NTFY_BYTES))

    return {
        "sc_http_url": sc_http_url,
        "sc_ws_url": sc_ws_url,
        "sc_user": src["SC_USER"],
        "sc_pass": src["SC_PASS"],
        "ntfy_url": ntfy_url,
        "ntfy_topic": src.get("NTFY_TOPIC", "sys-clip").strip() or "sys-clip",
        "ntfy_token": src.get("NTFY_TOKEN", "").strip(),
        "ntfy_user": src.get("NTFY_USER", "").strip(),
        "ntfy_pass": src.get("NTFY_PASS", ""),
        # Privacy-first defaults: event/metadata-only & disable ntfy server caching
        "inline_clipboard_text": parse_bool(src.get("INLINE_CLIPBOARD_TEXT"), default=False),
        "inline_text_limit": inline_limit,
        "ntfy_cache": src.get("NTFY_CACHE", "no").strip().lower() or "no",
        "sync_on_connect": parse_bool(src.get("SYNC_ON_CONNECT"), default=True),
        "push_retries": max(1, int(src.get("PUSH_RETRIES", "2"))),
    }


def build_basic_auth(user: str, pwd: str) -> str:
    token = base64.b64encode(f"{user}:{pwd}".encode("utf-8")).decode("ascii")
    return f"Basic {token}"


def build_ntfy_auth(ntfy_token: str, ntfy_user: str, ntfy_pass: str) -> tuple[str | None, str]:
    """Token takes precedence over username/password; both optional for public topics."""
    if ntfy_token:
        return f"Bearer {ntfy_token}", "token"
    if ntfy_user:
        return build_basic_auth(ntfy_user, ntfy_pass), "basic"
    return None, "none"


def compute_clip_hash(clip_type: str, clipboard: str, file_name: str) -> str:
    """Matches ClipboardLoopGuard.computeHash() on Android."""
    raw = f"{clip_type}|{clipboard}|{file_name}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def truncate_utf8(text: str, max_bytes: int) -> str:
    if max_bytes <= 0 or not text:
        return ""
    encoded = text.encode("utf-8")
    if len(encoded) <= max_bytes:
        return text
    return encoded[:max_bytes].decode("utf-8", errors="ignore")


def encode_json_bytes(payload: dict[str, Any]) -> bytes:
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def build_ntfy_payload(
    clip_type: str,
    clipboard: str,
    file_name: str,
    clip_hash: str,
    *,
    inline_clipboard_text: bool = False,
    inline_text_limit: int = 3000,
    max_ntfy_bytes: int = MAX_NTFY_BYTES,
    now_ts: int | None = None,
) -> bytes:
    """
    Build a compact JSON payload guaranteed to stay within max_ntfy_bytes AFTER
    JSON escaping and UTF-8 encoding.

    By default (inline_clipboard_text=False), omits clipboard plaintext completely
    so sensitive clipboard contents never pass through ntfy.
    """
    safe_type = truncate_utf8(clip_type or "Text", 32) or "Text"
    safe_file = truncate_utf8(file_name or "", MAX_FILENAME_BYTES)
    ts = int(time.time()) if now_ts is None else int(now_ts)

    base_payload: dict[str, Any] = {
        "schema": "clip.v1",
        "event": "changed",
        "type": safe_type,
        "text": "",
        "hasInlineText": False,
        "truncated": False,
        "file": safe_file,
        "sha256": clip_hash,
        "ts": ts,
    }

    if not inline_clipboard_text or safe_type != "Text" or not clipboard:
        raw = encode_json_bytes(base_payload)
        if len(raw) <= max_ntfy_bytes:
            return raw
        base_payload["file"] = ""
        return encode_json_bytes(base_payload)

    # User explicitly opted into inline text: verify exact serialized JSON byte length
    candidate = dict(base_payload)
    candidate["text"] = clipboard
    candidate["hasInlineText"] = True
    candidate["truncated"] = False
    raw = encode_json_bytes(candidate)
    if len(clipboard.encode("utf-8")) <= inline_text_limit and len(raw) <= max_ntfy_bytes:
        return raw

    # Over budget after escaping/envelope: binary-search largest safe preview prefix
    lo, hi = 0, min(len(clipboard), 200)
    best_preview = ""
    while lo <= hi:
        mid = (lo + hi) // 2
        trial = dict(base_payload)
        trial["text"] = clipboard[:mid]
        trial["hasInlineText"] = False
        trial["truncated"] = True
        if len(encode_json_bytes(trial)) <= max_ntfy_bytes:
            best_preview = clipboard[:mid]
            lo = mid + 1
        else:
            hi = mid - 1

    final_payload = dict(base_payload)
    final_payload["text"] = best_preview
    final_payload["hasInlineText"] = False
    final_payload["truncated"] = True
    return encode_json_bytes(final_payload)


def split_signalr_frames(raw_frame: str | bytes) -> list[dict[str, Any]]:
    text = raw_frame.decode("utf-8") if isinstance(raw_frame, bytes) else raw_frame
    frames: list[dict[str, Any]] = []
    for part in text.split(SIGNALR_RS):
        stripped = part.strip()
        if not stripped:
            continue
        frames.append(json.loads(stripped))
    return frames


def parse_signalr_handshake(raw_frame: str | bytes) -> list[dict[str, Any]]:
    """
    Validate SignalR handshake response and return any trailing frames that
    arrived coalesced in the same WebSocket packet.
    """
    frames = split_signalr_frames(raw_frame)
    if not frames:
        raise RuntimeError("Empty SignalR handshake response")

    handshake = frames[0]
    if not isinstance(handshake, dict):
        raise RuntimeError(f"Unexpected SignalR handshake payload: {handshake!r}")

    error = handshake.get("error")
    if error:
        raise RuntimeError(f"SignalR handshake rejected: {error}")

    return frames[1:]


class SyncClipboardBridge:
    def __init__(self, settings: dict[str, Any]) -> None:
        self.settings = settings
        self.sc_auth = build_basic_auth(settings["sc_user"], settings["sc_pass"])
        self.ntfy_auth, self.ntfy_auth_mode = build_ntfy_auth(
            settings["ntfy_token"],
            settings["ntfy_user"],
            settings["ntfy_pass"],
        )
        self.last_pushed_hash: str | None = None
        self._forward_lock = asyncio.Lock()

    async def fetch_and_forward(self, client: httpx.AsyncClient) -> bool:
        """
        Fetch latest SyncClipboard profile and forward to ntfy if changed.
        Only updates last_pushed_hash AFTER ntfy acknowledges HTTP 2xx so failed
        pushes are never falsely deduplicated.
        Returns True if a push succeeded, False if skipped as duplicate.
        """
        async with self._forward_lock:
            resp = await client.get(
                f"{self.settings['sc_http_url']}/SyncClipboard.json",
                headers={"Authorization": self.sc_auth},
                timeout=5.0,
            )
            resp.raise_for_status()
            data = resp.json()

            clip_type = data.get("Type") or data.get("type") or "Text"
            clipboard = data.get("Clipboard") or data.get("clipboard") or ""
            file_name = data.get("File") or data.get("file") or ""

            clip_hash = compute_clip_hash(clip_type, clipboard, file_name)
            if clip_hash == self.last_pushed_hash:
                return False

            payload_bytes = build_ntfy_payload(
                clip_type,
                clipboard,
                file_name,
                clip_hash,
                inline_clipboard_text=self.settings["inline_clipboard_text"],
                inline_text_limit=self.settings["inline_text_limit"],
            )

            ntfy_headers = {
                "X-Priority": "2",
                "X-Tags": "clipboard",
                "X-Cache": self.settings["ntfy_cache"],
            }
            if self.ntfy_auth:
                ntfy_headers["Authorization"] = self.ntfy_auth

            last_exc: Exception | None = None
            attempts = self.settings["push_retries"]
            for attempt in range(1, attempts + 1):
                try:
                    push_resp = await client.post(
                        f"{self.settings['ntfy_url']}/{self.settings['ntfy_topic']}",
                        content=payload_bytes,
                        headers=ntfy_headers,
                        timeout=5.0,
                    )
                    push_resp.raise_for_status()
                    # Commit dedup hash ONLY after confirmed push success
                    self.last_pushed_hash = clip_hash
                    log.info(
                        "Forwarded %s -> ntfy/%s (hash=%s..., bytes=%d, inline=%s)",
                        clip_type,
                        self.settings["ntfy_topic"],
                        clip_hash[:8],
                        len(payload_bytes),
                        self.settings["inline_clipboard_text"],
                    )
                    return True
                except Exception as exc:
                    last_exc = exc
                    if attempt < attempts:
                        await asyncio.sleep(0.5 * attempt)

            assert last_exc is not None
            raise last_exc

    async def handle_signalr_message(
        self,
        msg: dict[str, Any],
        ws: Any,
        http_client: httpx.AsyncClient,
    ) -> bool:
        """
        Handle a single parsed SignalR frame.
        Returns False if the server sent a Close frame (type 7) and loop should exit.
        """
        msg_type = msg.get("type")
        if msg_type == 6:
            await ws.send(json.dumps({"type": 6}) + SIGNALR_RS)
            return True
        if msg_type == 7:
            log.warning(
                "SignalR server closed connection (error=%r, allowReconnect=%r)",
                msg.get("error"),
                msg.get("allowReconnect"),
            )
            return False
        if msg_type == 1 and msg.get("target") == "RemoteProfileChanged":
            try:
                await self.fetch_and_forward(http_client)
            except Exception as exc:
                log.warning("Forward failed (will retry on next event/sync): %s", exc)
        return True

    async def run(self) -> None:
        log.info(
            "Bridge started (sc=%s, ws=%s, ntfy=%s/%s, auth=%s, inline=%s, cache=%s)",
            self.settings["sc_http_url"],
            self.settings["sc_ws_url"],
            self.settings["ntfy_url"],
            self.settings["ntfy_topic"],
            self.ntfy_auth_mode,
            self.settings["inline_clipboard_text"],
            self.settings["ntfy_cache"],
        )
        backoff = 2

        async with httpx.AsyncClient() as http_client:
            while True:
                try:
                    log.info("Connecting to %s", self.settings["sc_ws_url"])
                    async with websockets.connect(
                        self.settings["sc_ws_url"],
                        additional_headers={"Authorization": self.sc_auth},
                        ping_interval=30,
                        ping_timeout=15,
                    ) as ws:
                        await ws.send(
                            json.dumps({"protocol": "json", "version": 1}) + SIGNALR_RS
                        )
                        handshake_raw = await ws.recv()
                        trailing_frames = parse_signalr_handshake(handshake_raw)
                        log.info("SignalR handshake ok (trailing=%d)", len(trailing_frames))
                        backoff = 2

                        # Recover any clipboard updates missed while disconnected
                        if self.settings["sync_on_connect"]:
                            try:
                                await self.fetch_and_forward(http_client)
                            except Exception as exc:
                                log.warning("Post-connect state sync failed: %s", exc)

                        should_continue = True
                        for frame in trailing_frames:
                            should_continue = await self.handle_signalr_message(
                                frame, ws, http_client
                            )
                            if not should_continue:
                                break

                        if not should_continue:
                            continue

                        async for raw_frame in ws:
                            for msg in split_signalr_frames(raw_frame):
                                should_continue = await self.handle_signalr_message(
                                    msg, ws, http_client
                                )
                                if not should_continue:
                                    break
                            if not should_continue:
                                break
                except Exception as exc:
                    log.warning("WebSocket disconnected (%s), retrying in %ds...", exc, backoff)
                    await asyncio.sleep(backoff)
                    backoff = min(backoff * 2, 60)


if __name__ == "__main__":
    bridge = SyncClipboardBridge(load_settings())
    asyncio.run(bridge.run())
