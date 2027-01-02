#!/usr/bin/env python3
"""In-RAM burn-after-N-views relay server (v1.3.0).

Features:
- Pure in-RAM storage (zero disk writes), 2-view default self-destruct, TTL expiry.
- Hardened headers against stored XSS (nosniff, CSP sandbox, safe inline allowlist).
- Two-side 6-digit OTP device pairing (hard max 4 devices: phone + AI models).
- Optional --upload-token / --require-pairing for strict locked-down instances.
- Direct Share in-RAM inbox so a paired phone can push links straight to connected AI.

Zero external dependencies (Python 3.10+ standard library only).
"""

from __future__ import annotations

import argparse
import dataclasses
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
import re
import secrets
import sys
import threading
import time
from typing import Any
from urllib.parse import urlparse


DEFAULT_MAX_VIEWS = 2
DEFAULT_TTL_SECONDS = 600
DEFAULT_MAX_MB = 64
DEFAULT_MAX_TOTAL_MB = 256
DEFAULT_MAX_DEVICES = 4
OTP_TTL_SECONDS = 300
MAX_OTP_ATTEMPTS = 5
MAX_INBOX_ITEMS = 50

SAFE_INLINE_PREFIXES = ("video/", "audio/")
SAFE_INLINE_EXACT = {"image/png", "image/jpeg", "image/webp", "image/gif"}
SAFE_FILENAME_RE = re.compile(r"[^A-Za-z0-9._ -]+")


def is_safe_inline_mime(content_type: str) -> bool:
    ctype = (content_type or "").split(";", 1)[0].strip().lower()
    if ctype in SAFE_INLINE_EXACT:
        return True
    return any(ctype.startswith(prefix) for prefix in SAFE_INLINE_PREFIXES)


def sanitize_filename(name: str) -> str:
    cleaned = SAFE_FILENAME_RE.sub("_", (name or "media.mp4").strip()).strip(" .")
    if not cleaned:
        return "media.mp4"
    return cleaned[:120]


@dataclasses.dataclass
class StoredItem:
    data: bytes
    content_type: str
    filename: str
    max_views: int
    views: int
    expires_at: float
    delete_token: str


class BurnStore:
    """Thread-safe, in-RAM store enforcing view limits and TTL expiration."""

    def __init__(self, max_item_bytes: int, max_total_bytes: int) -> None:
        self._lock = threading.Lock()
        self._items: dict[str, StoredItem] = {}
        self._delete_index: dict[str, str] = {}
        self._total_bytes = 0
        self.max_item_bytes = max_item_bytes
        self.max_total_bytes = max_total_bytes

    def _evict_expired_locked(self, now: float) -> None:
        expired = [k for k, v in self._items.items() if now >= v.expires_at]
        for k in expired:
            self._remove_locked(k)

    def _remove_locked(self, token: str) -> bool:
        item = self._items.pop(token, None)
        if item is None:
            return False
        self._delete_index.pop(item.delete_token, None)
        self._total_bytes -= len(item.data)
        return True

    def reserve(self, size: int) -> bool:
        """Atomically reserve RAM budget before reading an upload body."""
        if size <= 0 or size > self.max_item_bytes:
            return False
        now = time.monotonic()
        with self._lock:
            self._evict_expired_locked(now)
            reserved = getattr(self, "_reserved_bytes", 0)
            if self._total_bytes + reserved + size > self.max_total_bytes:
                return False
            self._reserved_bytes = reserved + size
            return True

    def release(self, size: int) -> None:
        """Release previously reserved RAM bytes."""
        with self._lock:
            reserved = getattr(self, "_reserved_bytes", 0)
            self._reserved_bytes = max(0, reserved - size)

    def has_capacity(self, size: int) -> bool:
        """Check per-item and total RAM budget before reading an upload body."""
        if size <= 0 or size > self.max_item_bytes:
            return False
        now = time.monotonic()
        with self._lock:
            self._evict_expired_locked(now)
            reserved = getattr(self, "_reserved_bytes", 0)
            return self._total_bytes + reserved + size <= self.max_total_bytes

    def put(
        self,
        data: bytes,
        content_type: str,
        filename: str,
        max_views: int,
        ttl_seconds: int,
    ) -> tuple[str, StoredItem]:
        size = len(data)
        if size == 0:
            raise ValueError("Empty upload.")
        if size > self.max_item_bytes:
            raise OverflowError(
                f"File exceeds per-item limit ({self.max_item_bytes // (1024 * 1024)} MB)."
            )

        now = time.monotonic()
        with self._lock:
            self._evict_expired_locked(now)
            if self._total_bytes + size > self.max_total_bytes:
                raise OverflowError("Server RAM budget is full; try again after active links expire.")

            token = secrets.token_urlsafe(18)
            delete_token = secrets.token_urlsafe(18)
            raw_mime = (content_type or "application/octet-stream").split(";", 1)[0].strip().lower()
            item = StoredItem(
                data=data,
                content_type=raw_mime or "application/octet-stream",
                filename=sanitize_filename(filename),
                max_views=max_views,
                views=0,
                expires_at=now + ttl_seconds,
                delete_token=delete_token,
            )
            self._items[token] = item
            self._delete_index[delete_token] = token
            self._total_bytes += size
            return token, item

    def take_view(self, token: str) -> tuple[bytes, str, str, int, int] | None:
        """Atomically record one view and return bytes; deletes on final view."""
        now = time.monotonic()
        with self._lock:
            self._evict_expired_locked(now)
            item = self._items.get(token)
            if item is None:
                return None

            item.views += 1
            remaining = max(0, item.max_views - item.views)
            data = item.data
            ctype = item.content_type
            fname = item.filename
            max_views = item.max_views

            if item.views >= item.max_views:
                self._remove_locked(token)

            return data, ctype, fname, remaining, max_views

    def destroy_by_delete_token(self, delete_token: str) -> bool:
        with self._lock:
            token = self._delete_index.get(delete_token)
            if not token:
                return False
            return self._remove_locked(token)

    def active_count(self) -> int:
        with self._lock:
            self._evict_expired_locked(time.monotonic())
            return len(self._items)


@dataclasses.dataclass
class PairedDevice:
    device_id: str
    name: str
    role: str
    token: str
    paired_at: int


class PairingStore:
    """Two-side 6-digit OTP pairing store with hard device limit (default: 4)."""

    def __init__(self, max_devices: int = DEFAULT_MAX_DEVICES) -> None:
        self._lock = threading.Lock()
        self.max_devices = max(1, min(4, max_devices))
        self._devices_by_token: dict[str, PairedDevice] = {}
        self._token_by_id: dict[str, str] = {}
        self._current_otp: str | None = None
        self._otp_expires_at: float = 0.0
        self._otp_attempts: int = 0

    def _clear_expired_otp_locked(self, now: float) -> None:
        if self._current_otp is not None and now >= self._otp_expires_at:
            self._current_otp = None
            self._otp_attempts = 0

    def issue_otp(self, ttl_seconds: int = OTP_TTL_SECONDS) -> tuple[str, int]:
        with self._lock:
            if len(self._devices_by_token) >= self.max_devices:
                raise OverflowError(f"Device limit reached ({self.max_devices}/{self.max_devices}). Unpair a device first.")
            otp = f"{secrets.randbelow(900000) + 100000:06d}"
            self._current_otp = otp
            self._otp_expires_at = time.monotonic() + ttl_seconds
            self._otp_attempts = 0
            return otp, ttl_seconds

    def bind(self, otp: str, device_name: str, role: str) -> dict[str, Any]:
        clean_otp = (otp or "").strip()
        clean_name = (device_name or "Device").strip()[:48] or "Device"
        clean_role = (role or "app").strip().lower()
        if clean_role not in {"app", "ai", "cli", "web"}:
            clean_role = "app"

        now = time.monotonic()
        with self._lock:
            self._clear_expired_otp_locked(now)
            if len(self._devices_by_token) >= self.max_devices:
                raise OverflowError(f"Device limit reached ({self.max_devices}/{self.max_devices}).")
            if self._current_otp is None:
                raise ValueError("No active pairing OTP. Generate a new 6-digit code first.")
            if not secrets.compare_digest(clean_otp, self._current_otp):
                self._otp_attempts += 1
                remaining = MAX_OTP_ATTEMPTS - self._otp_attempts
                if remaining <= 0:
                    self._current_otp = None
                    self._otp_attempts = 0
                    raise ValueError("Too many wrong OTP attempts. Code invalidated; generate a new one.")
                raise ValueError(f"Invalid OTP ({remaining} attempt(s) remaining).")

            # Valid single-use OTP: consume immediately.
            self._current_otp = None
            self._otp_attempts = 0

            device_id = secrets.token_hex(4)
            token = secrets.token_urlsafe(24)
            device = PairedDevice(
                device_id=device_id,
                name=clean_name,
                role=clean_role,
                token=token,
                paired_at=int(time.time()),
            )
            self._devices_by_token[token] = device
            self._token_by_id[device_id] = token
            return {
                "ok": True,
                "device_id": device_id,
                "device_name": clean_name,
                "role": clean_role,
                "device_token": token,
                "connected_devices": len(self._devices_by_token),
                "max_devices": self.max_devices,
            }

    def verify(self, token: str) -> PairedDevice | None:
        if not token:
            return None
        with self._lock:
            for stored_token, dev in self._devices_by_token.items():
                if secrets.compare_digest(token, stored_token):
                    return dev
            return None

    def list_devices(self) -> list[dict[str, Any]]:
        with self._lock:
            return [
                {
                    "id": d.device_id,
                    "name": d.name,
                    "role": d.role,
                    "paired_at": d.paired_at,
                }
                for d in self._devices_by_token.values()
            ]

    def count(self) -> int:
        with self._lock:
            return len(self._devices_by_token)

    def revoke(self, device_id: str) -> bool:
        with self._lock:
            token = self._token_by_id.pop(device_id, None)
            if not token:
                return False
            return self._devices_by_token.pop(token, None) is not None

    def has_active_otp(self) -> bool:
        with self._lock:
            self._clear_expired_otp_locked(time.monotonic())
            return self._current_otp is not None


class DirectInbox:
    """In-RAM single-delivery queue for Direct Share links sent from paired app to AI."""

    def __init__(self, max_items: int = MAX_INBOX_ITEMS) -> None:
        self._lock = threading.Lock()
        self._max_items = max_items
        self._items: list[dict[str, Any]] = []

    def _evict_expired_locked(self, now: float) -> None:
        self._items = [it for it in self._items if now < it["_expires_at"]]

    def push(self, payload: dict[str, Any], ttl_seconds: int = DEFAULT_TTL_SECONDS) -> dict[str, Any]:
        now = time.monotonic()
        entry = {
            "id": secrets.token_hex(6),
            "view_url": str(payload.get("view_url") or "")[:1024],
            "delete_url": str(payload.get("delete_url") or "")[:1024],
            "host": str(payload.get("host") or "burn-relay")[:48],
            "filename": sanitize_filename(str(payload.get("filename") or "video.mp4")),
            "max_views": int(payload.get("max_views") or 0),
            "from": str(payload.get("from") or "app")[:48],
            "created_at": int(time.time()),
            "_expires_at": now + max(30, min(3600, ttl_seconds)),
        }
        with self._lock:
            self._evict_expired_locked(now)
            if len(self._items) >= self._max_items:
                self._items.pop(0)
            self._items.append(entry)
        return {k: v for k, v in entry.items() if not k.startswith("_")}

    def pop_all(self) -> list[dict[str, Any]]:
        now = time.monotonic()
        with self._lock:
            self._evict_expired_locked(now)
            items = [{k: v for k, v in it.items() if not k.startswith("_")} for it in self._items]
            self._items.clear()
            return items

    def count(self) -> int:
        with self._lock:
            self._evict_expired_locked(time.monotonic())
            return len(self._items)


HTML_UI = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <title>RAM Burn Relay (2-View In-RAM)</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0; min-height: 100vh; display: grid; place-items: center;
      padding: 24px; background: #0b1018; color: #eef2f7;
      font-family: system-ui, -apple-system, Segoe UI, sans-serif;
    }
    .wrap { width: 100%; max-width: 540px; display: grid; gap: 16px; }
    .card {
      padding: 24px; background: #121926; border: 1px solid #1f2a3e;
      border-radius: 16px; box-shadow: 0 20px 50px rgba(0,0,0,.35);
    }
    h1 { margin: 0 0 6px; font-size: 22px; }
    h2 { margin: 0 0 8px; font-size: 15px; color: #7dd3fc; }
    p.sub { margin: 0 0 14px; color: #94a3b8; font-size: 13.5px; line-height: 1.45; }
    label { display: block; font-size: 12.5px; color: #cbd5e1; margin: 10px 0 5px; }
    input, button {
      width: 100%; padding: 11px 12px; border-radius: 10px;
      border: 1px solid #253147; background: #0b1018; color: #eef2f7; font-size: 14px;
    }
    .row { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
    button {
      margin-top: 12px; background: #0ea5e9; border-color: #0ea5e9; color: #082f49;
      font-weight: 700; cursor: pointer;
    }
    button.danger { background: #7f1d1d; border-color: #991b1b; color: #fecaca; }
    button.secondary { background: #1a2436; border-color: #2d3b55; color: #e2e8f0; }
    .out {
      display: none; margin-top: 14px; padding: 12px; border-radius: 10px;
      background: #0b1018; border: 1px solid #253147; word-break: break-all; font-size: 13.5px;
    }
    .out.err { border-color: #7f1d1d; background: #241316; color: #fecaca; }
    .out a { color: #38bdf8; }
    .otp {
      font-size: 28px; font-weight: 800; letter-spacing: 6px; text-align: center;
      padding: 12px; border-radius: 10px; background: #0b1018; border: 1px dashed #38bdf8;
      color: #7dd3fc; margin-top: 10px;
    }
    .meta { margin-top: 6px; font-size: 12px; color: #94a3b8; }
  </style>
</head>
<body>
  <div class="wrap">
    <main class="card">
      <h1>RAM Burn Relay</h1>
      <p class="sub">Upload a video or file strictly into RAM. Self-destructs after <strong>2 views</strong> (or immediately when you click Destroy). Safe headers enforced.</p>
      <form id="f">
        <label for="file">Choose video or file</label>
        <input id="file" type="file" required>
        <div class="row">
          <div>
            <label for="views">Max views</label>
            <input id="views" type="number" min="1" max="10" value="2">
          </div>
          <div>
            <label for="ttl">Expires (seconds)</label>
            <input id="ttl" type="number" min="30" max="3600" value="600">
          </div>
        </div>
        <button id="go" type="submit">Upload to RAM &amp; Create Burn Link</button>
      </form>
      <div id="out" class="out"></div>
      <button id="copy" class="secondary" type="button" style="display:none">Copy View Link</button>
      <button id="destroy" class="danger" type="button" style="display:none">Destroy Link Now</button>
    </main>

    <section class="card">
      <h2>2-Side OTP Device Pairing (Max 4 Devices)</h2>
      <p class="sub">Generate a single-use 6-digit OTP and enter it in the <strong>RAM Burn Relay</strong> app or another AI agent to bind securely.</p>
      <div id="devstat" class="meta">Connected devices: loading...</div>
      <label for="admintok">Admin / Upload Token (from server terminal)</label>
      <input id="admintok" type="password" placeholder="Paste token printed in terminal">
      <button id="otpbtn" class="secondary" type="button">Generate 6-Digit Pairing OTP</button>
      <div id="otpbox" class="otp" style="display:none"></div>
      <div id="otpmeta" class="meta"></div>
    </section>
  </div>
  <script>
    const form = document.getElementById('f');
    const out = document.getElementById('out');
    const btn = document.getElementById('go');
    const copyBtn = document.getElementById('copy');
    const destroyBtn = document.getElementById('destroy');
    const otpBtn = document.getElementById('otpbtn');
    const otpBox = document.getElementById('otpbox');
    const otpMeta = document.getElementById('otpmeta');
    const adminTokInput = document.getElementById('admintok');
    const devStat = document.getElementById('devstat');
    let lastViewUrl = '';
    let lastDeleteUrl = '';

    async function refreshHealth() {
      try {
        const res = await fetch('/health');
        const h = await res.json();
        devStat.textContent = `Connected devices: ${h.connected_devices} / ${h.max_devices} • Active items in RAM: ${h.active_items} • Direct inbox: ${h.inbox_pending}`;
      } catch (e) {
        devStat.textContent = 'Connected devices: unavailable';
      }
    }
    refreshHealth();

    otpBtn.addEventListener('click', async () => {
      otpBtn.disabled = true;
      try {
        const tok = (adminTokInput.value || '').trim();
        const headers = tok ? { 'X-Upload-Token': tok } : {};
        const res = await fetch('/pair/otp', { method: 'POST', headers });
        const data = await res.json();
        if (!data.ok) {
          otpBox.style.display = 'none';
          otpMeta.textContent = data.error || 'Could not generate OTP.';
          return;
        }
        otpBox.textContent = data.otp;
        otpBox.style.display = 'block';
        otpMeta.textContent = `Single-use code • Expires in ${data.expires_in}s • Connected: ${data.connected_devices}/${data.max_devices}`;
        refreshHealth();
      } finally {
        otpBtn.disabled = false;
      }
    });

    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      const file = document.getElementById('file').files[0];
      if (!file) return;
      const views = document.getElementById('views').value || '2';
      const ttl = document.getElementById('ttl').value || '600';

      btn.disabled = true;
      btn.textContent = 'Uploading to RAM...';
      out.style.display = 'none';
      copyBtn.style.display = 'none';
      destroyBtn.style.display = 'none';
      out.className = 'out';
      out.textContent = '';

      try {
        const res = await fetch('/upload', {
          method: 'POST',
          headers: {
            'Content-Type': file.type || 'application/octet-stream',
            'X-Filename': file.name,
            'X-Max-Views': views,
            'X-TTL-Seconds': ttl,
            ...(adminTokInput.value.trim() ? { 'X-Upload-Token': adminTokInput.value.trim() } : {}),
          },
          body: file,
        });
        const data = await res.json();
        out.style.display = 'block';
        if (!data.ok) {
          out.className = 'out err';
          out.textContent = data.error || 'Upload failed.';
          return;
        }
        lastViewUrl = window.location.origin + data.view_path;
        lastDeleteUrl = window.location.origin + data.delete_path;
        const a = document.createElement('a');
        a.href = lastViewUrl;
        a.target = '_blank';
        a.rel = 'noopener noreferrer';
        a.textContent = lastViewUrl;
        out.appendChild(a);
        const meta = document.createElement('div');
        meta.className = 'meta';
        meta.textContent = `Stored in RAM only • Max ${data.max_views} views • Expires in ${data.ttl_seconds}s`;
        out.appendChild(meta);
        copyBtn.style.display = 'block';
        destroyBtn.style.display = 'block';
        refreshHealth();
      } catch (err) {
        out.style.display = 'block';
        out.className = 'out err';
        out.textContent = String(err);
      } finally {
        btn.disabled = false;
        btn.textContent = 'Upload to RAM & Create Burn Link';
      }
    });

    copyBtn.addEventListener('click', async () => {
      if (!lastViewUrl) return;
      await navigator.clipboard.writeText(lastViewUrl);
      copyBtn.textContent = 'Copied!';
      setTimeout(() => (copyBtn.textContent = 'Copy View Link'), 1500);
    });

    destroyBtn.addEventListener('click', async () => {
      if (!lastDeleteUrl) return;
      const res = await fetch(lastDeleteUrl, { method: 'DELETE' });
      const data = await res.json();
      out.className = 'out';
      out.textContent = data.ok ? 'Link destroyed from RAM.' : 'Link was already gone.';
      copyBtn.style.display = 'none';
      destroyBtn.style.display = 'none';
      lastViewUrl = '';
      lastDeleteUrl = '';
      refreshHealth();
    });
  </script>
</body>
</html>
"""


def make_handler(
    store: BurnStore,
    default_max_views: int,
    default_ttl_seconds: int,
    pairing: PairingStore | None = None,
    inbox: DirectInbox | None = None,
    upload_token: str = "",
    require_pairing: bool = False,
    public_url: str = "",
    open_uploads: bool = False,
) -> type[BaseHTTPRequestHandler]:
    pairing_store = pairing if pairing is not None else PairingStore(DEFAULT_MAX_DEVICES)
    inbox_store = inbox if inbox is not None else DirectInbox(MAX_INBOX_ITEMS)
    clean_public_url = (public_url or "").strip().rstrip("/")

    class BurnHandler(BaseHTTPRequestHandler):
        timeout = 30

        def _send_json(self, status: int, payload: dict[str, Any]) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Referrer-Policy", "no-referrer")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def _extract_bearer(self) -> str:
            auth = self.headers.get("Authorization", "").strip()
            if auth.lower().startswith("bearer "):
                return auth[7:].strip()
            return ""

        def _extract_upload_token(self) -> str:
            return (self.headers.get("X-Upload-Token", "") or self._extract_bearer()).strip()

        def _extract_device(self) -> PairedDevice | None:
            tok = (self.headers.get("X-Device-Token", "") or self._extract_bearer()).strip()
            return pairing_store.verify(tok)

        def _has_admin_token(self) -> bool:
            tok = self._extract_upload_token()
            return bool(upload_token) and secrets.compare_digest(tok, upload_token)

        def _read_json_body(self, max_bytes: int = 16 * 1024) -> dict[str, Any]:
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                return {}
            if length <= 0 or length > max_bytes:
                return {}
            raw = self.rfile.read(length)
            try:
                obj = json.loads(raw.decode("utf-8"))
                return obj if isinstance(obj, dict) else {}
            except (UnicodeDecodeError, json.JSONDecodeError):
                return {}

        def _check_upload_auth(self) -> tuple[bool, PairedDevice | None]:
            if open_uploads:
                return True, self._extract_device()
            dev = self._extract_device()
            if dev is not None:
                return True, dev
            if upload_token and self._has_admin_token():
                return True, None
            if require_pairing:
                return False, None
            if upload_token:
                return False, None
            return True, None

        def _external_base_url(self) -> str:
            if clean_public_url:
                return clean_public_url
            forwarded = self.headers.get("X-Forwarded-Proto", "").split(",", 1)[0].strip().lower()
            scheme = "https" if forwarded == "https" else "http"
            host_hdr = self.headers.get("Host", "127.0.0.1").strip()
            return f"{scheme}://{host_hdr}"

        def do_GET(self) -> None:  # noqa: N802
            path = urlparse(self.path).path
            if path in {"/", "/index.html"}:
                raw = HTML_UI.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("X-Content-Type-Options", "nosniff")
                self.send_header("Referrer-Policy", "no-referrer")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return

            if path == "/health":
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "active_items": store.active_count(),
                        "connected_devices": pairing_store.count(),
                        "max_devices": pairing_store.max_devices,
                        "inbox_pending": inbox_store.count(),
                        "pairing_required": bool(require_pairing),
                    },
                )
                return

            if path == "/devices":
                dev = self._extract_device()
                if dev is None and not self._has_admin_token():
                    self._send_json(401, {"ok": False, "error": "Paired X-Device-Token or admin token required."})
                    return
                devices = pairing_store.list_devices()
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "connected_devices": len(devices),
                        "max_devices": pairing_store.max_devices,
                        "devices": devices,
                    },
                )
                return

            if path == "/inbox/poll":
                dev = self._extract_device()
                if dev is None and not self._has_admin_token():
                    self._send_json(401, {"ok": False, "error": "Paired X-Device-Token or admin token required to poll inbox."})
                    return
                items = inbox_store.pop_all()
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "items": items,
                        "connected_devices": pairing_store.count(),
                        "max_devices": pairing_store.max_devices,
                    },
                )
                return

            if path.startswith("/v/"):
                token = path[3:].strip("/")
                result = store.take_view(token)
                if result is None:
                    self._send_json(
                        410,
                        {"ok": False, "error": "Link expired or view limit reached (destroyed)."},
                    )
                    return
                data, ctype, fname, remaining, max_views = result
                safe_inline = is_safe_inline_mime(ctype)
                serve_type = ctype if safe_inline else "application/octet-stream"
                disposition = f'inline; filename="{fname}"' if safe_inline else f'attachment; filename="{fname}"'
                self.send_response(200)
                self.send_header("Content-Type", serve_type)
                self.send_header("Content-Disposition", disposition)
                self.send_header("X-Content-Type-Options", "nosniff")
                self.send_header("Content-Security-Policy", "sandbox; default-src 'none'")
                self.send_header("Referrer-Policy", "no-referrer")
                self.send_header("Cache-Control", "no-store, no-cache, must-revalidate")
                self.send_header("Pragma", "no-cache")
                self.send_header("X-Views-Remaining", str(remaining))
                self.send_header("X-Max-Views", str(max_views))
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
                return

            self._send_json(404, {"ok": False, "error": "Not found"})

        def do_POST(self) -> None:  # noqa: N802
            path = urlparse(self.path).path
            if path.startswith("/d/"):
                self._handle_destroy(path[3:].strip("/"))
                return

            if path == "/pair/otp":
                dev = self._extract_device()
                if dev is None and not self._has_admin_token():
                    self._send_json(401, {"ok": False, "error": "Paired X-Device-Token or admin token required to issue OTP."})
                    return
                try:
                    otp, expires_in = pairing_store.issue_otp()
                except OverflowError as exc:
                    self._send_json(409, {"ok": False, "error": str(exc)})
                    return
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "otp": otp,
                        "expires_in": expires_in,
                        "connected_devices": pairing_store.count(),
                        "max_devices": pairing_store.max_devices,
                    },
                )
                return

            if path == "/pair/bind":
                body = self._read_json_body()
                otp = str(body.get("otp") or "")
                name = str(body.get("device_name") or "Device")
                role = str(body.get("role") or "app")
                try:
                    res = pairing_store.bind(otp, name, role)
                except OverflowError as exc:
                    self._send_json(409, {"ok": False, "error": str(exc)})
                    return
                except ValueError as exc:
                    self._send_json(403, {"ok": False, "error": str(exc)})
                    return
                self._send_json(200, res)
                return

            if path == "/inbox/push":
                allowed, dev = self._check_upload_auth()
                if not allowed:
                    self._send_json(401, {"ok": False, "error": "Pairing required to push Direct Share links."})
                    return
                body = self._read_json_body()
                view_url = str(body.get("view_url") or "").strip()
                if not view_url.startswith(("https://", "http://")):
                    self._send_json(400, {"ok": False, "error": "Missing valid view_url."})
                    return
                if dev is not None:
                    body["from"] = f"{dev.name} ({dev.role})"
                item = inbox_store.push(body, ttl_seconds=default_ttl_seconds)
                self._send_json(
                    201,
                    {
                        "ok": True,
                        "item": item,
                        "connected_devices": pairing_store.count(),
                        "max_devices": pairing_store.max_devices,
                    },
                )
                return

            if path != "/upload":
                self._send_json(404, {"ok": False, "error": "Not found"})
                return

            allowed, dev = self._check_upload_auth()
            if not allowed:
                self._send_json(401, {"ok": False, "error": "Unauthorized: valid X-Device-Token or X-Upload-Token required."})
                return

            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                self._send_json(400, {"ok": False, "error": "Invalid Content-Length header."})
                return

            if length <= 0:
                self._send_json(400, {"ok": False, "error": "Empty upload body."})
                return
            if length > store.max_item_bytes:
                self._send_json(
                    413,
                    {
                        "ok": False,
                        "error": f"File exceeds per-item limit ({store.max_item_bytes // (1024 * 1024)} MB).",
                    },
                )
                return
            if not store.reserve(length):
                self._send_json(
                    413,
                    {
                        "ok": False,
                        "error": "Server RAM budget is full; try again after active links expire.",
                    },
                )
                return

            try:
                max_views = int(self.headers.get("X-Max-Views", str(default_max_views)))
                max_views = max(1, min(10, max_views))
            except ValueError:
                max_views = default_max_views

            try:
                ttl_seconds = int(self.headers.get("X-TTL-Seconds", str(default_ttl_seconds)))
                ttl_seconds = max(30, min(3600, ttl_seconds))
            except ValueError:
                ttl_seconds = default_ttl_seconds

            content_type = self.headers.get("Content-Type", "application/octet-stream").split(";")[0].strip()
            filename = self.headers.get("X-Filename", "video.mp4").strip()
            try:
                data = self.rfile.read(length)
                token, item = store.put(
                    data=data,
                    content_type=content_type,
                    filename=filename,
                    max_views=max_views,
                    ttl_seconds=ttl_seconds,
                )
            except (ValueError, OverflowError) as exc:
                self._send_json(413, {"ok": False, "error": str(exc)})
                return
            finally:
                store.release(length)

            direct_share = self.headers.get("X-Direct-Share", "").strip().lower() in {"1", "true", "yes"}
            shared_to_inbox = False
            if direct_share:
                base_url = self._external_base_url()
                inbox_store.push(
                    {
                        "view_url": f"{base_url}/v/{token}",
                        "delete_url": f"{base_url}/d/{item.delete_token}",
                        "host": "burn-relay",
                        "filename": item.filename,
                        "max_views": item.max_views,
                        "from": f"{dev.name} ({dev.role})" if dev else "upload",
                    },
                    ttl_seconds=ttl_seconds,
                )
                shared_to_inbox = True

            self._send_json(
                201,
                {
                    "ok": True,
                    "view_path": f"/v/{token}",
                    "delete_path": f"/d/{item.delete_token}",
                    "max_views": item.max_views,
                    "ttl_seconds": ttl_seconds,
                    "size_bytes": len(data),
                    "direct_shared": shared_to_inbox,
                    "connected_devices": pairing_store.count(),
                    "max_devices": pairing_store.max_devices,
                },
            )

        def do_DELETE(self) -> None:  # noqa: N802
            path = urlparse(self.path).path
            if path.startswith("/d/"):
                self._handle_destroy(path[3:].strip("/"))
                return
            if path.startswith("/devices/"):
                dev = self._extract_device()
                if dev is None and not self._has_admin_token():
                    self._send_json(401, {"ok": False, "error": "Unauthorized: paired X-Device-Token or admin token required."})
                    return
                device_id = path[len("/devices/"):].strip("/")
                removed = pairing_store.revoke(device_id)
                if removed:
                    self._send_json(
                        200,
                        {
                            "ok": True,
                            "removed": device_id,
                            "connected_devices": pairing_store.count(),
                            "max_devices": pairing_store.max_devices,
                        },
                    )
                else:
                    self._send_json(404, {"ok": False, "error": "Device not found."})
                return
            self._send_json(404, {"ok": False, "error": "Not found"})

        def _handle_destroy(self, delete_token: str) -> None:
            removed = store.destroy_by_delete_token(delete_token)
            if removed:
                self._send_json(200, {"ok": True, "message": "Destroyed from RAM."})
            else:
                self._send_json(410, {"ok": False, "error": "Already destroyed or expired."})

        def log_message(self, fmt: str, *args: Any) -> None:
            sys.stderr.write(f"[burn-relay] {fmt % args}\n")

    return BurnHandler


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="burn_relay.py",
        description="In-RAM burn-after-N-views media relay server with 2-side OTP pairing.",
    )
    p.add_argument("--host", default="127.0.0.1", help="Bind address (default: 127.0.0.1)")
    p.add_argument("--port", type=int, default=8788, help="Port to listen on (default: 8788)")
    p.add_argument("--max-views", type=int, default=DEFAULT_MAX_VIEWS, help="Default max views per link (default: 2)")
    p.add_argument("--ttl-seconds", type=int, default=DEFAULT_TTL_SECONDS, help="Default TTL in seconds (default: 600)")
    p.add_argument("--max-mb", type=int, default=DEFAULT_MAX_MB, help="Max size per item in MB (default: 64)")
    p.add_argument("--max-total-mb", type=int, default=DEFAULT_MAX_TOTAL_MB, help="Total RAM cap in MB (default: 256)")
    p.add_argument("--max-devices", type=int, default=DEFAULT_MAX_DEVICES, help="Max paired devices (1-4, default: 4)")
    p.add_argument(
        "--upload-token",
        default=os.environ.get("BURN_UPLOAD_TOKEN", ""),
        help="Secret token required for pairing admin actions and (if set) uploads.",
    )
    p.add_argument(
        "--public-url",
        default=os.environ.get("BURN_PUBLIC_URL", ""),
        help="Optional public base URL (e.g. https://relay.example.com) for Direct Share links.",
    )
    p.add_argument(
        "--require-pairing",
        action="store_true",
        help="Require paired X-Device-Token for uploads and Direct Share inbox.",
    )
    p.add_argument(
        "--open-uploads",
        action="store_true",
        help="Allow uploads without pairing. Trusted LAN only.",
    )
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    store = BurnStore(
        max_item_bytes=max(1, args.max_mb) * 1024 * 1024,
        max_total_bytes=max(1, args.max_total_mb) * 1024 * 1024,
    )
    pairing = PairingStore(max_devices=args.max_devices)
    inbox = DirectInbox()
    initial_otp, otp_ttl = pairing.issue_otp()
    admin_token = args.upload_token or secrets.token_urlsafe(24)

    server = ThreadingHTTPServer(
        (args.host, args.port),
        make_handler(
            store,
            args.max_views,
            args.ttl_seconds,
            pairing=pairing,
            inbox=inbox,
            upload_token=admin_token,
            require_pairing=args.require_pairing,
            public_url=args.public_url,
            open_uploads=args.open_uploads,
        ),
    )
    print(
        f"Burn Relay running at http://{args.host}:{args.port} "
        f"(default {args.max_views} views, {args.ttl_seconds}s TTL, RAM-only)"
    )
    print(
        f"Initial 6-digit Pairing OTP: {initial_otp} "
        f"(expires in {otp_ttl}s, max {pairing.max_devices} devices)"
    )
    print(f"Admin / Upload Token: {admin_token}")
    if args.open_uploads:
        print("WARNING: --open-uploads is ON (trusted Wi-Fi only; never use with a tunnel or public server).")
    elif args.require_pairing:
        print("Strict pairing mode ON: only paired devices can upload or use Direct Share.")
    print("Press Ctrl+C to stop.")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopped.")
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
