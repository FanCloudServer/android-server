import asyncio
import base64
import hashlib
import json
import logging
import os
import random
import time
from collections.abc import Callable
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
MAX_CONTENT_HASH_LEN = 128

PROFILE_TYPE_MAP: dict[int | str, str] = {
    0: "Text",
    1: "File",
    2: "Image",
    3: "Group",
    "0": "Text",
    "1": "File",
    "2": "Image",
    "3": "Group",
    "text": "Text",
    "file": "File",
    "image": "Image",
    "group": "Group",
}


def parse_bool_env(value: str | None, default: bool = False) -> bool:
    if value is None or not value.strip():
        return default
    return value.strip().lower() in {"1", "true", "yes", "on"}


def http_to_ws_url(url: str) -> str:
    if url.startswith("https://"):
        return "wss://" + url[len("https://") :]
    if url.startswith("http://"):
        return "ws://" + url[len("http://") :]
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


def compute_clip_hash(
    clip_type: str,
    clipboard: str,
    file_name: str,
    content_hash: str = "",
) -> str:
    """Matches ClipboardLoopGuard.computeHash() on Android (and Rust syncclipboard-bridge)."""
    suffix = content_hash.strip().upper() if clip_type != "Text" and content_hash.strip() else ""
    raw = f"{clip_type}|{clipboard}|{file_name}{suffix}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


def normalize_profile_type(raw: Any) -> str:
    if isinstance(raw, bool) or raw is None:
        return "Text"
    if isinstance(raw, int):
        return PROFILE_TYPE_MAP.get(raw, "Text")
    if isinstance(raw, str):
        stripped = raw.strip()
        if not stripped:
            return "Text"
        return PROFILE_TYPE_MAP.get(stripped.lower(), stripped)
    return "Text"


def _pick_first_present(data: dict[str, Any], *keys: str) -> Any:
    for key in keys:
        if key in data and data[key] is not None:
            return data[key]
    return None


def _pick_str(data: dict[str, Any], *keys: str) -> str:
    for key in keys:
        if key in data and isinstance(data[key], str):
            return data[key]
    return ""


def _pick_bool(data: dict[str, Any], *keys: str) -> bool | None:
    for key in keys:
        val = data.get(key)
        if isinstance(val, bool):
            return val
    return None


def _pick_non_negative_int(data: dict[str, Any], *keys: str) -> int | None:
    for key in keys:
        val = data.get(key)
        if isinstance(val, int) and not isinstance(val, bool) and val >= 0:
            return val
    return None


@dataclass(frozen=True)
class ClipboardSnapshot:
    clip_type: str
    clipboard: str
    file_name: str
    content_hash: str
    has_data: bool
    size: int | None
    signal_hash: str

    @property
    def dedup_key(self) -> str:
        """
        Include official content_hash when available so overwriting a file/image
        with the same file_name still triggers a new notification.
        """
        if self.content_hash:
            return f"{self.signal_hash}:{self.content_hash}"
        return self.signal_hash


def parse_profile_snapshot(data: dict[str, Any]) -> ClipboardSnapshot:
    """
    Parse both SyncClipboard 3.3.6 ProfileDto (type/text/dataName/hash/hasData/size)
    and legacy WebDAV/v2 snapshots (Type/Clipboard/File).
    """
    clip_type = normalize_profile_type(_pick_first_present(data, "type", "Type"))
    clipboard = _pick_str(data, "text", "Text", "clipboard", "Clipboard")
    file_name = _pick_str(data, "dataName", "DataName", "file", "File")
    content_hash = _pick_str(data, "hash", "Hash").strip().upper()[:MAX_CONTENT_HASH_LEN]

    explicit_has_data = _pick_bool(data, "hasData", "HasData")
    if explicit_has_data is not None:
        has_data = explicit_has_data
    else:
        # Legacy snapshots omit hasData; treat non-Text items with a file name as external data.
        has_data = clip_type != "Text" and bool(file_name)

    size = _pick_non_negative_int(data, "size", "Size")
    signal_hash = compute_clip_hash(clip_type, clipboard, file_name, content_hash)

    return ClipboardSnapshot(
        clip_type=clip_type,
        clipboard=clipboard,
        file_name=file_name,
        content_hash=content_hash,
        has_data=has_data,
        size=size,
        signal_hash=signal_hash,
    )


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
    handshake_timeout_sec: float = 10.0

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

        sc_user = (src.get("SC_USER") or "").strip()
        sc_pass = src.get("SC_PASS") or ""
        if not sc_user or not sc_pass:
            raise RuntimeError("Missing required env vars: SC_USER and SC_PASS")

        max_bytes = int(src.get("MAX_NTFY_PAYLOAD_BYTES", src.get("INLINE_TEXT_LIMIT", "3800")))
        max_bytes = max(512, min(max_bytes, HARD_NTFY_LIMIT_BYTES))
        handshake_timeout = max(2.0, min(float(src.get("SIGNALR_HANDSHAKE_TIMEOUT_SEC", "10.0")), 60.0))

        return cls(
            sc_http_url=sc_http_url,
            sc_ws_url=sc_ws_url,
            sc_user=sc_user,
            sc_pass=sc_pass,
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
            handshake_timeout_sec=handshake_timeout,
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
    content_hash: str = "",
    has_data: bool = False,
    size: int | None = None,
) -> bytes:
    """
    Build a strictly size-bounded UTF-8 JSON payload for ntfy.
    By default (inline_text=False), emits signal-only metadata without clipboard plaintext.
    External text (has_data=True) is never inlined because snapshot text is only a preview.
    """
    budget = max(256, min(max_payload_bytes, HARD_NTFY_LIMIT_BYTES))
    ts = int(time.time()) if now_ts is None else now_ts
    safe_type = normalize_profile_type(clip_type)
    safe_content_hash = content_hash.strip().upper()[:MAX_CONTENT_HASH_LEN]

    preview_utf8_len = len(clipboard.encode("utf-8")) if safe_type == "Text" else 0
    resolved_size = size if (size is not None and size >= 0) else preview_utf8_len
    if safe_type == "Text" and has_data and resolved_size > 0:
        # Use server-reported length as a lower bound so Android auto-write can skip oversized external text.
        text_bytes_len = max(preview_utf8_len, resolved_size)
    else:
        text_bytes_len = preview_utf8_len

    safe_file = file_name
    base_payload: dict[str, Any] = {
        "schema": "clip.v2",
        "mode": "inline" if inline_text else "signal",
        "type": safe_type,
        "text": "",
        "truncated": safe_type == "Text",
        "text_bytes": text_bytes_len,
        "size": resolved_size,
        "has_data": bool(has_data),
        "content_hash": safe_content_hash,
        "file": safe_file,
        "sha256": clip_hash,
        "ts": ts,
    }

    encoded = _encode_json(base_payload)
    if len(encoded) > budget and safe_file:
        base_payload, encoded = _trim_to_json_budget(base_payload, "file", safe_file, budget)
    if len(encoded) > budget and safe_content_hash:
        base_payload = dict(base_payload, content_hash="")
        encoded = _encode_json(base_payload)

    if not inline_text or safe_type != "Text" or has_data:
        return encoded

    full_payload = dict(base_payload, text=clipboard, truncated=False)
    full_encoded = _encode_json(full_payload)
    if len(full_encoded) <= budget:
        return full_encoded

    truncated_payload = dict(base_payload, text="", truncated=True)
    return _encode_json(truncated_payload)


def is_retryable_status(status_code: int) -> bool:
    """Retry only transient HTTP errors (408, 429, 5xx); never blind-retry 401/403/4xx."""
    return status_code in {408, 429} or status_code >= 500


def parse_retry_after_seconds(headers: Any, max_delay: float = 30.0) -> float | None:
    if not headers or not hasattr(headers, "get"):
        return None
    raw = headers.get("Retry-After") or headers.get("retry-after")
    if raw is None:
        return None
    try:
        val = float(str(raw).strip())
        if val < 0:
            return None
        return min(val, max_delay)
    except ValueError:
        return None


def parse_signalr_frames(raw_frame: str | bytes) -> list[dict[str, Any]]:
    text = raw_frame.decode("utf-8") if isinstance(raw_frame, bytes) else raw_frame
    frames: list[dict[str, Any]] = []
    for part in text.split(SIGNALR_RS):
        if not part.strip():
            continue
        frames.append(json.loads(part))
    return frames


def parse_signalr_handshake(raw_frame: str | bytes) -> list[dict[str, Any]]:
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
        self._forward_lock = asyncio.Lock()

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
        async with self._forward_lock:
            resp = await client.get(
                f"{self.config.sc_http_url}/SyncClipboard.json",
                headers={"Authorization": self.sc_auth},
                timeout=5.0,
            )
            resp.raise_for_status()
            data = resp.json()

            snapshot = parse_profile_snapshot(data)
            if snapshot.dedup_key == self.last_pushed_hash:
                return False

            payload_bytes = build_ntfy_payload(
                clip_type=snapshot.clip_type,
                clipboard=snapshot.clipboard,
                file_name=snapshot.file_name,
                clip_hash=snapshot.signal_hash,
                inline_text=self.config.inline_text,
                max_payload_bytes=self.config.max_payload_bytes,
                content_hash=snapshot.content_hash,
                has_data=snapshot.has_data,
                size=snapshot.size,
            )

            headers = self.build_ntfy_headers()
            last_exc: Exception | None = None
            for attempt in range(1, self.config.forward_retries + 1):
                retry_delay: float | None = None
                non_retryable = False
                try:
                    push_resp = await client.post(
                        f"{self.config.ntfy_url}/{self.config.ntfy_topic}",
                        content=payload_bytes,
                        headers=headers,
                        timeout=5.0,
                    )
                    status_code = getattr(push_resp, "status_code", 200)
                    if status_code >= 400 and not is_retryable_status(status_code):
                        non_retryable = True
                        if status_code in {401, 403}:
                            log.error(
                                "ntfy auth/permission error (HTTP %d) for topic %s; check credentials",
                                status_code,
                                self.config.ntfy_topic,
                            )
                        push_resp.raise_for_status()
                    if status_code >= 400:
                        retry_delay = parse_retry_after_seconds(getattr(push_resp, "headers", None))
                    push_resp.raise_for_status()
                    # P1 fix: commit dedup key ONLY after ntfy confirms 2xx
                    self.last_pushed_hash = snapshot.dedup_key
                    log.info(
                        "Forwarded %s -> ntfy/%s (mode=%s, has_data=%s, size=%s, bytes=%d, hash=%s...)",
                        snapshot.clip_type,
                        self.config.ntfy_topic,
                        "inline" if self.config.inline_text else "signal",
                        snapshot.has_data,
                        snapshot.size,
                        len(payload_bytes),
                        snapshot.signal_hash[:8],
                    )
                    return True
                except Exception as exc:
                    last_exc = exc
                    resp_obj = getattr(exc, "response", None)
                    exc_status = getattr(resp_obj, "status_code", None)
                    if non_retryable or (isinstance(exc_status, int) and not is_retryable_status(exc_status)):
                        raise
                    if attempt < self.config.forward_retries:
                        base_delay = 0.5 * (2 ** (attempt - 1))
                        delay = retry_delay if retry_delay is not None else min(base_delay + random.uniform(0.0, 0.25), 10.0)
                        await asyncio.sleep(delay)

            assert last_exc is not None
            raise last_exc

    async def handle_signalr_message(
        self,
        msg: dict[str, Any],
        ws: Any,
        http_client: httpx.AsyncClient,
        on_profile_changed: Callable[[], None] | None = None,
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
            if on_profile_changed is not None:
                on_profile_changed()
            else:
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
        try:
            handshake_raw = await asyncio.wait_for(
                ws.recv(),
                timeout=self.config.handshake_timeout_sec,
            )
        except TimeoutError as exc:
            raise RuntimeError(
                f"SignalR handshake timed out after {self.config.handshake_timeout_sec:.1f}s"
            ) from exc
        trailing_frames = parse_signalr_handshake(handshake_raw)
        log.info("SignalR handshake ok (trailing_frames=%d)", len(trailing_frames))

        # Coalescing background forwarder keeps the SignalR receive/ping loop non-blocking.
        wakeup = asyncio.Event()
        pending_sync = False
        session_done = False

        def request_sync() -> None:
            nonlocal pending_sync
            pending_sync = True
            wakeup.set()

        async def forward_worker() -> None:
            nonlocal pending_sync
            while True:
                await wakeup.wait()
                wakeup.clear()
                while pending_sync:
                    pending_sync = False
                    try:
                        await self.fetch_and_forward(http_client)
                    except Exception as exc:
                        log.warning("Forward failed: %s", exc)
                if session_done:
                    return

        worker_task = asyncio.create_task(forward_worker())
        try:
            # P1 fix: recover missed clipboard updates on reconnect (and initial connect if enabled)
            if is_reconnect or self.config.sync_on_connect:
                request_sync()

            for frame in trailing_frames:
                if not await self.handle_signalr_message(
                    frame, ws, http_client, on_profile_changed=request_sync
                ):
                    return

            async for raw_frame in ws:
                for frame in parse_signalr_frames(raw_frame):
                    if not await self.handle_signalr_message(
                        frame, ws, http_client, on_profile_changed=request_sync
                    ):
                        return
        finally:
            session_done = True
            wakeup.set()
            await worker_task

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
