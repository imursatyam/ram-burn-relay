#!/usr/bin/env python3
"""In-RAM burn-after-N-views relay server (default: 2 views, zero disk writes).

Stores uploaded media strictly in memory. Each download increments the view
counter; once `views >= max_views` (or TTL expires, or DELETE is called), the
bytes are immediately dropped from RAM and future requests return HTTP 410 Gone.

Run locally or on any small server:
  python3 burn_relay.py --port 8788 --max-views 2 --ttl-seconds 600

Zero external dependencies (Python 3.10+ standard library only).
"""

from __future__ import annotations

import argparse
import dataclasses
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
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
            item = StoredItem(
                data=data,
                content_type=content_type or "application/octet-stream",
                filename=(filename or "media.mp4").replace('"', "_").replace("\r", "").replace("\n", ""),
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


HTML_UI = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <title>Burn Relay (2-View In-RAM)</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0; min-height: 100vh; display: grid; place-items: center;
      padding: 24px; background: #0d1016; color: #eef2f7;
      font-family: system-ui, -apple-system, Segoe UI, sans-serif;
    }
    .card {
      width: 100%; max-width: 520px; padding: 28px;
      background: #151a24; border: 1px solid #252d3d; border-radius: 16px;
      box-shadow: 0 20px 50px rgba(0,0,0,.4);
    }
    h1 { margin: 0 0 6px; font-size: 22px; }
    p.sub { margin: 0 0 18px; color: #9aa5b8; font-size: 14px; line-height: 1.45; }
    label { display: block; font-size: 13px; color: #c7d0df; margin: 12px 0 6px; }
    input, button {
      width: 100%; padding: 11px 12px; border-radius: 10px;
      border: 1px solid #2e374b; background: #0d1016; color: #eef2f7; font-size: 14px;
    }
    .row { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
    button {
      margin-top: 16px; background: #3b82f6; border-color: #3b82f6;
      font-weight: 600; cursor: pointer;
    }
    button.danger { background: #7f1d1d; border-color: #991b1b; }
    button.secondary { background: #212938; border-color: #33405a; }
    .out {
      display: none; margin-top: 16px; padding: 14px; border-radius: 12px;
      background: #0d1016; border: 1px solid #252d3d; word-break: break-all; font-size: 14px;
    }
    .out.err { border-color: #7f1d1d; background: #241316; color: #fecaca; }
    .out a { color: #60a5fa; }
    .meta { margin-top: 6px; font-size: 12px; color: #9aa5b8; }
  </style>
</head>
<body>
  <main class="card">
    <h1>Burn Relay</h1>
    <p class="sub">Upload a video or file strictly into RAM. It self-destructs after <strong>2 views</strong> (or immediately when you click Destroy).</p>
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
  <script>
    const form = document.getElementById('f');
    const out = document.getElementById('out');
    const btn = document.getElementById('go');
    const copyBtn = document.getElementById('copy');
    const destroyBtn = document.getElementById('destroy');
    let lastViewUrl = '';
    let lastDeleteUrl = '';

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
    });
  </script>
</body>
</html>
"""


def make_handler(
    store: BurnStore,
    default_max_views: int,
    default_ttl_seconds: int,
) -> type[BaseHTTPRequestHandler]:
    class BurnHandler(BaseHTTPRequestHandler):
        def _send_json(self, status: int, payload: dict[str, Any]) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self) -> None:  # noqa: N802
            path = urlparse(self.path).path
            if path in {"/", "/index.html"}:
                raw = HTML_UI.encode("utf-8")
                self.send_response(200)
                self.send_header("Content-Type", "text/html; charset=utf-8")
                self.send_header("Cache-Control", "no-store")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)
                return

            if path == "/health":
                self._send_json(200, {"ok": True, "active_items": store.active_count()})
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
                self.send_response(200)
                self.send_header("Content-Type", ctype)
                self.send_header("Content-Disposition", f'inline; filename="{fname}"')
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
            if path != "/upload":
                self._send_json(404, {"ok": False, "error": "Not found"})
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
            data = self.rfile.read(length)

            try:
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

            self._send_json(
                201,
                {
                    "ok": True,
                    "view_path": f"/v/{token}",
                    "delete_path": f"/d/{item.delete_token}",
                    "max_views": item.max_views,
                    "ttl_seconds": ttl_seconds,
                    "size_bytes": len(data),
                },
            )

        def do_DELETE(self) -> None:  # noqa: N802
            path = urlparse(self.path).path
            if path.startswith("/d/"):
                self._handle_destroy(path[3:].strip("/"))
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
        description="In-RAM burn-after-N-views media relay server (default: 2 views).",
    )
    p.add_argument("--host", default="127.0.0.1", help="Bind address (default: 127.0.0.1)")
    p.add_argument("--port", type=int, default=8788, help="Port to listen on (default: 8788)")
    p.add_argument("--max-views", type=int, default=DEFAULT_MAX_VIEWS, help="Default max views per link (default: 2)")
    p.add_argument("--ttl-seconds", type=int, default=DEFAULT_TTL_SECONDS, help="Default TTL in seconds (default: 600)")
    p.add_argument("--max-mb", type=int, default=DEFAULT_MAX_MB, help="Max size per item in MB (default: 64)")
    p.add_argument("--max-total-mb", type=int, default=DEFAULT_MAX_TOTAL_MB, help="Total RAM cap in MB (default: 256)")
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    store = BurnStore(
        max_item_bytes=max(1, args.max_mb) * 1024 * 1024,
        max_total_bytes=max(1, args.max_total_mb) * 1024 * 1024,
    )
    server = ThreadingHTTPServer(
        (args.host, args.port),
        make_handler(store, args.max_views, args.ttl_seconds),
    )
    print(
        f"Burn Relay running at http://{args.host}:{args.port} "
        f"(default {args.max_views} views, {args.ttl_seconds}s TTL, RAM-only)"
    )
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
