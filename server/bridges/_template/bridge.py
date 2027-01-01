"""Template for adding a new sidecar bridge that pushes signals into ntfy."""
import asyncio
import base64
import json
import os
import time
import httpx

NTFY_URL = os.environ.get("NTFY_URL", "https://ntfy.example.com").strip().rstrip("/")
NTFY_TOPIC = os.environ.get("NTFY_TOPIC", "sys-custom").strip()
NTFY_TOKEN = os.environ.get("NTFY_TOKEN", "").strip()
NTFY_USER = os.environ.get("NTFY_USER", "").strip()
NTFY_PASS = os.environ.get("NTFY_PASS", "")
NTFY_NO_CACHE = os.environ.get("NTFY_NO_CACHE", "true").strip().lower() in {"1", "true", "yes", "on"}


def build_ntfy_auth() -> str | None:
    if NTFY_TOKEN:
        return f"Bearer {NTFY_TOKEN}"
    if NTFY_USER:
        token = base64.b64encode(f"{NTFY_USER}:{NTFY_PASS}".encode("utf-8")).decode("ascii")
        return f"Basic {token}"
    return None


async def push_signal(client: httpx.AsyncClient, event_name: str, data: dict) -> None:
    headers = {"X-Priority": "2"}
    if NTFY_NO_CACHE:
        headers["X-Cache"] = "no"
    auth_header = build_ntfy_auth()
    if auth_header:
        headers["Authorization"] = auth_header

    payload = {
        "schema": "custom.v1",
        "event": event_name,
        "data": data,
        "ts": int(time.time()),
    }
    resp = await client.post(
        f"{NTFY_URL}/{NTFY_TOPIC}",
        content=json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8"),
        headers=headers,
        timeout=5.0,
    )
    resp.raise_for_status()


async def main() -> None:
    async with httpx.AsyncClient() as client:
        # Replace with your own webhook listener / queue consumer / cron loop
        await push_signal(client, "ping", {"status": "ok"})


if __name__ == "__main__":
    asyncio.run(main())
