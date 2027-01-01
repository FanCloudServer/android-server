import asyncio
import base64
import hashlib
import json
import logging
import os
import time
from dataclasses import dataclass
from typing import Any

import httpx
import websockets

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
log = logging.getLogger("syncclipboard-bridge")

SIGNALR_RS = "\x1e"  # SignalR JSON protocol record separator
HARD_NTFY_LIMIT_BYTES = 4000  # Keep safely under ntfy's default 4096-byte message cap


def parse_bool_env(value: str | None, default: bool = False) -> bool:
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


def build_basic_auth(user: str, pwd: str) -> str:
    token = base64.b64encode(f"{user}:{pwd}".encode("utf-8")).decode("ascii")
    return f"Basic {token}"


def build_ntfy_auth(token: str, user: str, pwd: str) -> tuple[str | None, str]:
    """Token takes precedence over username/password; both optional for public topics."""
    if token.strip():
        return f"Bearer {token.strip()}", "token"
    if user.strip():
        return build_basic_auth(user.strip(), pwd), "basic"
    return None, "none"


def compute_clip_hash(clip_type: str, clipboard: str, file_name: str) -> str:
    """Matches ClipboardLoopGuard.computeHash() on Android."""
    raw = f"{clip_type}|{clipboard}|{file_name}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


@dataclass(frozen=True)
class BridgeConfig:
    sc_http_url: str
    sc_ws_url: str
    sc_user: str
    sc_pass: str
    ntfy_url: str
    ntfy_topic: str = "sys-clip"
    ntfy_token: str = ""
    ntfy_user: str = ""
    ntfy_pass: str = ""
    inline_text: bool = False          # P0: signal-only by default (no plaintext through ntfy)
    ntfy_no_cache: bool = True         # P0: prevent ntfy server-side caching of clipboard events
    max_payload_bytes: int = 3800      # P1: strict serialized UTF-8 byte cap
    sync_on_connect: bool = True       # P1: recover missed updates on connect/reconnect
    forward_retries: int = 3

    @classmethod
    def from_env(cls, env: dict[str, str] | None = None) -> "BridgeConfig":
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

        max_bytes = int(src.get("MAX_NTFY_PAYLOAD_BYTES", src.get("INLINE_TEXT_LIMIT", "3800")))
        max_bytes = max(512, min(max_bytes, HARD_NTFY_LIMIT_BYTES))

        return cls(
            sc_http_url=sc_http_url,
            sc_ws_url=sc_ws_url,
            sc_user=src["SC_USER"],
            sc_pass=src["SC_PASS"],
            ntfy_url=ntfy_url,
            ntfy_topic=src.get("NTFY_TOPIC", "sys-clip").strip() or "sys-clip",
            ntfy_token=src.get("NTFY_TOKEN", "").strip(),
            ntfy_user=src.get("NTFY_USER", "").strip(),
            ntfy_pass=src.get("NTFY_PASS", ""),
            inline_text=parse_bool_env(src.get("BRIDGE_INLINE_TEXT"), default=False),
            ntfy_no_cache=parse_bool_env(src.get("NTFY_NO_CACHE"), default=True),
            max_payload_bytes=max_bytes,
            sync_on_connect=parse_bool_env(src.get("SYNC_ON_CONNECT"), default=True),
            forward_retries=max(1, int(src.get("FORWARD_RETRIES", "3"))),
        )


def _encode_json(payload: dict[str, Any]) -> bytes:
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")


def _trim_to_json_budget(
    base_payload: dict[str, Any],
    field_name: str,
    original_value: str,
    max_bytes: int,
) -> tuple[dict[str, Any], bytes]:
    """Binary-search string prefix so final serialized UTF-8 JSON fits strictly within max_bytes."""
    lo, hi = 0, len(original_value)
    best_payload = dict(base_payload, **{field_name: ""})
    best_bytes = _encode_json(best_payload)
    if len(best_bytes) > max_bytes:
        return best_payload, best_bytes

    while lo <= hi:
        mid = (lo + hi) // 2
        candidate = dict(base_payload, **{field_name: original_value[:mid]})
        encoded = _encode_json(candidate)
        if len(encoded) <= max_bytes:
            best_payload = candidate
            best_bytes = encoded
            lo = mid + 1
        else:
            hi = mid - 1

    return best_payload, best_bytes


def build_ntfy_payload(
    clip_type: str,
    clipboard: str,
    file_name: str,
    clip_hash: str,
    *,
    inline_text: bool = False,
    max_payload_bytes: int = 3800,
    now_ts: int | None = None,
) -> bytes:
    """
    Build a strictly size-bounded UTF-8 JSON payload for ntfy.
    By default (inline_text=False), emits signal-only metadata without clipboard plaintext.
    """
    budget = max(256, min(max_payload_bytes, HARD_NTFY_LIMIT_BYTES))
    ts = int(time.time()) if now_ts is None else now_ts
    text_bytes_len = len(clipboard.encode("utf-8")) if clip_type == "Text" else 0

    safe_file = file_name
    base_payload: dict[str, Any] = {
        "schema": "clip.v2",
        "mode": "inline" if inline_text else "signal",
        "type": clip_type,
        "text": "",
        "truncated": clip_type == "Text",
        "text_bytes": text_bytes_len,
        "file": safe_file,
        "sha256": clip_hash,
        "ts": ts,
    }

    encoded = _encode_json(base_payload)
    if len(encoded) > budget and safe_file:
        base_payload, encoded = _trim_to_json_budget(base_payload, "file", safe_file, budget)

    if not inline_text or clip_type != "Text":
        return encoded

    full_payload = dict(base_payload, text=clipboard, truncated=False)
    full_encoded = _encode_json(full_payload)
    if len(full_encoded) <= budget:
        return full_encoded

    truncated_payload = dict(base_payload, text="", truncated=True)
    return _encode_json(truncated_payload)


def parse_signalr_frames(raw_frame: str) -> list[dict[str, Any]]:
    frames: list[dict[str, Any]] = []
    for part in raw_frame.split(SIGNALR_RS):
        if not part.strip():
            continue
        frames.append(json.loads(part))
    return frames


def parse_signalr_handshake(raw_frame: str) -> list[dict[str, Any]]:
    """
    Validate the SignalR handshake response and return any piggybacked trailing frames
    that arrived in the same WebSocket packet.
    """
    frames = parse_signalr_frames(raw_frame)
    if not frames:
        raise RuntimeError("Empty SignalR handshake response")

    handshake = frames[0]
    error_msg = handshake.get("error")
    if error_msg:
        raise RuntimeError(f"SignalR handshake rejected: {error_msg}")

    return frames[1:]


class SyncClipboardBridge:
    def __init__(self, config: BridgeConfig) -> None:
        self.config = config
        self.sc_auth = build_basic_auth(config.sc_user, config.sc_pass)
        self.ntfy_auth, self.ntfy_auth_mode = build_ntfy_auth(
            config.ntfy_token, config.ntfy_user, config.ntfy_pass
        )
        self.last_pushed_hash: str | None = None

    def build_ntfy_headers(self) -> dict[str, str]:
        headers = {
            "X-Priority": "2",
            "X-Tags": "clipboard",
        }
        if self.config.ntfy_no_cache:
            headers["X-Cache"] = "no"
        if self.ntfy_auth:
            headers["Authorization"] = self.ntfy_auth
        return headers

    async def fetch_and_forward(self, client: httpx.AsyncClient) -> bool:
        resp = await client.get(
            f"{self.config.sc_http_url}/SyncClipboard.json",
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
            clip_type=clip_type,
            clipboard=clipboard,
            file_name=file_name,
            clip_hash=clip_hash,
            inline_text=self.config.inline_text,
            max_payload_bytes=self.config.max_payload_bytes,
        )

        headers = self.build_ntfy_headers()
        last_exc: Exception | None = None
        for attempt in range(1, self.config.forward_retries + 1):
            try:
                push_resp = await client.post(
                    f"{self.config.ntfy_url}/{self.config.ntfy_topic}",
                    content=payload_bytes,
                    headers=headers,
                    timeout=5.0,
                )
                push_resp.raise_for_status()
                # P1 fix: commit dedup hash ONLY after ntfy confirms 2xx
                self.last_pushed_hash = clip_hash
                log.info(
                    "Forwarded %s -> ntfy/%s (mode=%s, bytes=%d, hash=%s...)",
                    clip_type,
                    self.config.ntfy_topic,
                    "inline" if self.config.inline_text else "signal",
                    len(payload_bytes),
                    clip_hash[:8],
                )
                return True
            except Exception as exc:
                last_exc = exc
                if attempt < self.config.forward_retries:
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
        Handle a single decoded SignalR JSON frame.
        Returns False if the server sent a Close frame (type 7) and caller should reconnect.
        """
        msg_type = msg.get("type")
        if msg_type == 6:
            await ws.send(json.dumps({"type": 6}) + SIGNALR_RS)
            return True
        if msg_type == 7:
            log.warning("SignalR close frame received: error=%s", msg.get("error"))
            return False
        if msg_type == 1 and str(msg.get("target", "")).lower() == "remoteprofilechanged":
            try:
                await self.fetch_and_forward(http_client)
            except Exception as exc:
                log.warning("Forward failed: %s", exc)
        return True

    async def process_ws_session(
        self,
        ws: Any,
        http_client: httpx.AsyncClient,
        *,
        is_reconnect: bool,
    ) -> None:
        """Execute SignalR handshake, state recovery sync, and frame loop for one connection."""
        await ws.send(json.dumps({"protocol": "json", "version": 1}) + SIGNALR_RS)
        handshake_raw = await ws.recv()
        trailing_frames = parse_signalr_handshake(handshake_raw)
        log.info("SignalR handshake ok (trailing_frames=%d)", len(trailing_frames))

        # P1 fix: recover missed clipboard updates on reconnect (and initial connect if enabled)
        if is_reconnect or self.config.sync_on_connect:
            try:
                await self.fetch_and_forward(http_client)
            except Exception as exc:
                log.warning("State recovery sync failed: %s", exc)

        for frame in trailing_frames:
            if not await self.handle_signalr_message(frame, ws, http_client):
                return

        async for raw_frame in ws:
            for frame in parse_signalr_frames(raw_frame):
                if not await self.handle_signalr_message(frame, ws, http_client):
                    return

    async def run_forever(self) -> None:
        log.info(
            "Bridge started (sc=%s, ws=%s, ntfy=%s/%s, auth=%s, mode=%s, no_cache=%s)",
            self.config.sc_http_url,
            self.config.sc_ws_url,
            self.config.ntfy_url,
            self.config.ntfy_topic,
            self.ntfy_auth_mode,
            "inline" if self.config.inline_text else "signal",
            self.config.ntfy_no_cache,
        )
        backoff = 2
        has_connected_before = False

        async with httpx.AsyncClient() as http_client:
            while True:
                try:
                    log.info("Connecting to %s", self.config.sc_ws_url)
                    async with websockets.connect(
                        self.config.sc_ws_url,
                        additional_headers={"Authorization": self.sc_auth},
                        ping_interval=30,
                        ping_timeout=15,
                    ) as ws:
                        backoff = 2
                        was_reconnect = has_connected_before
                        has_connected_before = True
                        await self.process_ws_session(ws, http_client, is_reconnect=was_reconnect)
                except Exception as exc:
                    log.warning("WebSocket disconnected (%s), retrying in %ds...", exc, backoff)
                    await asyncio.sleep(backoff)
                    backoff = min(backoff * 2, 60)


if __name__ == "__main__":
    asyncio.run(SyncClipboardBridge(BridgeConfig.from_env()).run_forever())
