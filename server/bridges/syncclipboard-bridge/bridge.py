import asyncio
import base64
import hashlib
import json
import logging
import os
import time
import httpx
import websockets

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)
log = logging.getLogger("syncclipboard-bridge")

SIGNALR_RS = "\x1e"  # SignalR JSON protocol record separator


def http_to_ws_url(url: str) -> str:
    lower = url.lower()
    if lower.startswith("https://"):
        return "wss://" + url[8:]
    if lower.startswith("http://"):
        return "ws://" + url[7:]
    return url


SC_HTTP_URL = (os.environ.get("SC_URL") or os.environ.get("SC_HTTP_URL") or "").strip().rstrip("/")
if not SC_HTTP_URL:
    raise RuntimeError("Missing required env var: SC_URL (or SC_HTTP_URL)")

SC_WS_URL = (os.environ.get("SC_WS_URL") or "").strip().rstrip("/")
if not SC_WS_URL:
    SC_WS_URL = f"{http_to_ws_url(SC_HTTP_URL)}/SyncClipboardHub"

SC_USER = os.environ["SC_USER"]
SC_PASS = os.environ["SC_PASS"]

NTFY_URL = os.environ["NTFY_URL"].strip().rstrip("/")
NTFY_TOPIC = os.environ.get("NTFY_TOPIC", "sys-clip").strip()
NTFY_TOKEN = os.environ.get("NTFY_TOKEN", "").strip()
NTFY_USER = os.environ.get("NTFY_USER", "").strip()
NTFY_PASS = os.environ.get("NTFY_PASS", "")
INLINE_TEXT_LIMIT = int(os.environ.get("INLINE_TEXT_LIMIT", "3500"))

last_pushed_hash: str | None = None


def build_basic_auth(user: str, pwd: str) -> str:
    token = base64.b64encode(f"{user}:{pwd}".encode("utf-8")).decode("ascii")
    return f"Basic {token}"


def build_ntfy_auth() -> tuple[str | None, str]:
    """Token takes precedence over username/password; both optional for public topics."""
    if NTFY_TOKEN:
        return f"Bearer {NTFY_TOKEN}", "token"
    if NTFY_USER:
        return build_basic_auth(NTFY_USER, NTFY_PASS), "basic"
    return None, "none"


def compute_clip_hash(clip_type: str, clipboard: str, file_name: str) -> str:
    """Matches ClipboardLoopGuard.computeHash() on Android."""
    raw = f"{clip_type}|{clipboard}|{file_name}".encode("utf-8")
    return hashlib.sha256(raw).hexdigest()


async def fetch_and_forward(
    client: httpx.AsyncClient,
    sc_auth_header: str,
    ntfy_auth_header: str | None,
) -> None:
    global last_pushed_hash

    resp = await client.get(
        f"{SC_HTTP_URL}/SyncClipboard.json",
        headers={"Authorization": sc_auth_header},
        timeout=5.0,
    )
    resp.raise_for_status()
    data = resp.json()

    clip_type = data.get("Type") or data.get("type") or "Text"
    clipboard = data.get("Clipboard") or data.get("clipboard") or ""
    file_name = data.get("File") or data.get("file") or ""

    clip_hash = compute_clip_hash(clip_type, clipboard, file_name)
    if clip_hash == last_pushed_hash:
        return
    last_pushed_hash = clip_hash

    text_bytes = clipboard.encode("utf-8") if clip_type == "Text" else b""
    truncated = clip_type == "Text" and len(text_bytes) > INLINE_TEXT_LIMIT
    inline_text = (clipboard[:200] if truncated else clipboard) if clip_type == "Text" else ""

    payload = {
        "schema": "clip.v1",
        "type": clip_type,
        "text": inline_text,
        "truncated": truncated,
        "file": file_name,
        "sha256": clip_hash,
        "ts": int(time.time()),
    }

    ntfy_headers = {
        "X-Priority": "2",
        "X-Tags": "clipboard",
    }
    if ntfy_auth_header:
        ntfy_headers["Authorization"] = ntfy_auth_header

    push_resp = await client.post(
        f"{NTFY_URL}/{NTFY_TOPIC}",
        content=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
        headers=ntfy_headers,
        timeout=5.0,
    )
    push_resp.raise_for_status()
    log.info("Forwarded %s -> ntfy/%s (hash=%s...)", clip_type, NTFY_TOPIC, clip_hash[:8])


async def run_bridge() -> None:
    sc_auth = build_basic_auth(SC_USER, SC_PASS)
    ntfy_auth, ntfy_auth_mode = build_ntfy_auth()
    log.info(
        "Bridge started (sc=%s, ws=%s, ntfy=%s/%s, ntfy_auth=%s)",
        SC_HTTP_URL,
        SC_WS_URL,
        NTFY_URL,
        NTFY_TOPIC,
        ntfy_auth_mode,
    )
    backoff = 2

    async with httpx.AsyncClient() as http_client:
        while True:
            try:
                log.info("Connecting to %s", SC_WS_URL)
                async with websockets.connect(
                    SC_WS_URL,
                    additional_headers={"Authorization": sc_auth},
                    ping_interval=30,
                    ping_timeout=15,
                ) as ws:
                    await ws.send(json.dumps({"protocol": "json", "version": 1}) + SIGNALR_RS)
                    handshake_raw = await ws.recv()
                    log.info("SignalR handshake ok: %s", handshake_raw.strip(SIGNALR_RS))
                    backoff = 2

                    async for raw_frame in ws:
                        for part in raw_frame.split(SIGNALR_RS):
                            if not part.strip():
                                continue
                            msg = json.loads(part)
                            msg_type = msg.get("type")

                            if msg_type == 6:
                                await ws.send(json.dumps({"type": 6}) + SIGNALR_RS)
                            elif msg_type == 1 and msg.get("target") == "RemoteProfileChanged":
                                try:
                                    await fetch_and_forward(http_client, sc_auth, ntfy_auth)
                                except Exception as exc:
                                    log.warning("Forward failed: %s", exc)
            except Exception as exc:
                log.warning("WebSocket disconnected (%s), retrying in %ds...", exc, backoff)
                await asyncio.sleep(backoff)
                backoff = min(backoff * 2, 60)


if __name__ == "__main__":
    asyncio.run(run_bridge())
