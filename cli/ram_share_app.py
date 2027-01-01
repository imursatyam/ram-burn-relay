#!/usr/bin/env python3
"""In-RAM video-to-public-link web app (zero disk writes).

Paste a video URL in the browser UI -> `yt-dlp -o -` streams the video straight
into RAM (up to --max-mb) -> uploads the bytes directly to a free temporary
file host -> returns a public direct link you can paste into any AI chat.

Run this on your own PC/laptop or phone (Termux):
  pip install -U yt-dlp
  python3 ram_share_app.py

Zero extra pip dependencies (Python 3.10+ stdlib only for the server & upload).
Does NOT bypass CAPTCHAs, login walls, or rate limits.
"""

from __future__ import annotations

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import shutil
import subprocess
import sys
import threading
from typing import Any
from urllib.error import HTTPError, URLError
from urllib.parse import urlparse
from urllib.request import Request, urlopen
import uuid

USER_AGENT = "ram-link-relay/0.1"
ALLOWED_HOSTS = {"litterbox", "tmpfiles", "catbox", "0x0"}
ALLOWED_EXPIRY = {"1h", "12h", "24h", "72h"}
DEFAULT_MAX_MB = 100


def is_http_url(value: str) -> bool:
    parsed = urlparse((value or "").strip())
    return parsed.scheme.lower() in {"http", "https"} and bool(parsed.netloc)


def encode_multipart_bytes(
    fields: dict[str, str],
    file_field: str,
    filename: str,
    data: bytes,
    mime_type: str = "video/mp4",
) -> tuple[bytes, str]:
    """Build a multipart/form-data body purely in RAM."""
    boundary = f"----RamLinkRelay{uuid.uuid4().hex}"
    safe_name = filename.replace('"', "_")
    chunks: list[bytes] = []

    for name, value in fields.items():
        chunks.append(f"--{boundary}\r\n".encode("utf-8"))
        chunks.append(
            f'Content-Disposition: form-data; name="{name}"\r\n\r\n'.encode("utf-8")
        )
        chunks.append(f"{value}\r\n".encode("utf-8"))

    chunks.append(f"--{boundary}\r\n".encode("utf-8"))
    chunks.append(
        f'Content-Disposition: form-data; name="{file_field}"; filename="{safe_name}"\r\n'.encode(
            "utf-8"
        )
    )
    chunks.append(f"Content-Type: {mime_type}\r\n\r\n".encode("utf-8"))
    chunks.append(data)
    chunks.append(b"\r\n")
    chunks.append(f"--{boundary}--\r\n".encode("utf-8"))

    return b"".join(chunks), f"multipart/form-data; boundary={boundary}"


def parse_tmpfiles_url(raw_json: str) -> str:
    payload = json.loads(raw_json)
    if payload.get("status") != "success":
        raise RuntimeError(f"tmpfiles upload failed: {raw_json}")
    url = str(payload.get("data", {}).get("url") or "").strip()
    if not url:
        raise RuntimeError(f"tmpfiles response missing URL: {raw_json}")
    if url.startswith("https://tmpfiles.org/") and not url.startswith("https://tmpfiles.org/dl/"):
        return url.replace("https://tmpfiles.org/", "https://tmpfiles.org/dl/", 1)
    if url.startswith("http://tmpfiles.org/") and not url.startswith("http://tmpfiles.org/dl/"):
        return url.replace("http://tmpfiles.org/", "https://tmpfiles.org/dl/", 1)
    return url


def download_to_ram(
    url: str,
    max_bytes: int,
    cookies_from_browser: str = "",
    timeout: int = 120,
) -> tuple[bytes, str]:
    """Stream video bytes from `yt-dlp -o -` directly into memory."""
    ytdlp = shutil.which("yt-dlp")
    if not ytdlp:
        raise RuntimeError("yt-dlp is not installed. Run: pip install -U yt-dlp")

    cmd = [
        ytdlp,
        "--no-warnings",
        "--no-playlist",
        "--quiet",
        "-f",
        "b[ext=mp4]/b",
        "-o",
        "-",
    ]
    if cookies_from_browser:
        cmd.extend(["--cookies-from-browser", cookies_from_browser])
    cmd.append(url)

    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    timed_out = threading.Event()

    def _kill_on_timeout() -> None:
        timed_out.set()
        try:
            proc.kill()
        except OSError:
            pass

    watchdog = threading.Timer(timeout, _kill_on_timeout)
    watchdog.daemon = True
    watchdog.start()

    buf = bytearray()
    try:
        assert proc.stdout is not None
        while True:
            chunk = proc.stdout.read(64 * 1024)
            if timed_out.is_set():
                proc.wait(timeout=5)
                raise RuntimeError("Timed out while streaming video into RAM.")
            if not chunk:
                break
            buf.extend(chunk)
            if len(buf) > max_bytes:
                watchdog.cancel()
                proc.kill()
                proc.wait(timeout=5)
                raise RuntimeError(
                    f"Video exceeded the in-RAM limit ({max_bytes // (1024 * 1024)} MB)."
                )
        _, stderr_bytes = proc.communicate(timeout=timeout)
        if timed_out.is_set():
            raise RuntimeError("Timed out while streaming video into RAM.")
    except subprocess.TimeoutExpired as exc:
        proc.kill()
        proc.wait(timeout=5)
        raise RuntimeError("Timed out while streaming video into RAM.") from exc
    finally:
        watchdog.cancel()

    if proc.returncode != 0:
        err = (stderr_bytes or b"").decode("utf-8", errors="replace").strip()
        raise RuntimeError(err or "yt-dlp failed to fetch the video.")

    if not buf:
        raise RuntimeError("yt-dlp returned empty video bytes.")

    return bytes(buf), "video.mp4"


def upload_bytes(
    data: bytes,
    filename: str,
    host: str,
    expire: str = "1h",
    timeout: int = 120,
) -> str:
    """Upload in-memory video bytes directly to the selected free host."""
    if host not in ALLOWED_HOSTS:
        raise ValueError(f"Unsupported host: {host}")
    if host == "litterbox" and expire not in ALLOWED_EXPIRY:
        raise ValueError(f"Unsupported expiry: {expire}")

    if host == "litterbox":
        endpoint = "https://litterbox.catbox.moe/resources/internals/api.php"
        fields = {"reqtype": "fileupload", "time": expire}
        file_field = "fileToUpload"
    elif host == "catbox":
        endpoint = "https://catbox.moe/user/api.php"
        fields = {"reqtype": "fileupload"}
        file_field = "fileToUpload"
    elif host == "tmpfiles":
        endpoint = "https://tmpfiles.org/api/v1/upload"
        fields = {}
        file_field = "file"
    else:  # 0x0
        endpoint = "https://0x0.st"
        fields = {}
        file_field = "file"

    body, content_type = encode_multipart_bytes(fields, file_field, filename, data)
    req = Request(
        endpoint,
        data=body,
        headers={
            "Content-Type": content_type,
            "User-Agent": USER_AGENT,
        },
        method="POST",
    )

    try:
        with urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8", errors="replace").strip()
    except HTTPError as exc:
        detail = exc.read().decode("utf-8", errors="replace").strip()
        raise RuntimeError(f"Upload failed (HTTP {exc.code}): {detail or exc.reason}") from exc
    except (URLError, TimeoutError, OSError) as exc:
        raise RuntimeError(f"Upload failed: {exc}") from exc

    if host == "tmpfiles":
        return parse_tmpfiles_url(raw)
    if not is_http_url(raw):
        raise RuntimeError(f"Unexpected response from {host}: {raw}")
    return raw


HTML_PAGE = """<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <title>RAM Link Relay</title>
  <style>
    :root { color-scheme: dark; }
    * { box-sizing: border-box; }
    body {
      margin: 0; min-height: 100vh; display: grid; place-items: center;
      padding: 24px; background: #0d1016; color: #eef2f7;
      font-family: system-ui, -apple-system, Segoe UI, sans-serif;
    }
    .card {
      width: 100%; max-width: 540px; padding: 28px;
      background: #151a24; border: 1px solid #252d3d; border-radius: 16px;
      box-shadow: 0 20px 50px rgba(0,0,0,.4);
    }
    h1 { margin: 0 0 6px; font-size: 22px; }
    p.sub { margin: 0 0 20px; color: #9aa5b8; font-size: 14px; line-height: 1.45; }
    label { display: block; font-size: 13px; color: #c7d0df; margin: 14px 0 6px; }
    input, select, button {
      width: 100%; padding: 11px 12px; border-radius: 10px;
      border: 1px solid #2e374b; background: #0d1016; color: #eef2f7; font-size: 14px;
    }
    .row { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
    button {
      margin-top: 18px; background: #3b82f6; border-color: #3b82f6;
      font-weight: 600; cursor: pointer;
    }
    button:disabled { opacity: .6; cursor: wait; }
    button.secondary { margin-top: 10px; background: #212938; border-color: #33405a; }
    .out {
      display: none; margin-top: 18px; padding: 14px; border-radius: 12px;
      background: #0d1016; border: 1px solid #252d3d; word-break: break-all; font-size: 14px;
    }
    .out.err { border-color: #7f1d1d; background: #241316; color: #fecaca; }
    .out a { color: #60a5fa; }
    .meta { margin-top: 6px; font-size: 12px; color: #9aa5b8; }
  </style>
</head>
<body>
  <main class="card">
    <h1>RAM Link Relay</h1>
    <p class="sub">Streams a video link straight into RAM (no disk write) and uploads it to a free temporary host to give you a public link.</p>
    <form id="f">
      <label for="url">Video URL</label>
      <input id="url" type="url" placeholder="https://www.instagram.com/reel/..." required>
      <div class="row">
        <div>
          <label for="host">Host</label>
          <select id="host">
            <option value="litterbox" selected>Litterbox (auto-expire)</option>
            <option value="tmpfiles">tmpfiles.org</option>
            <option value="catbox">Catbox</option>
            <option value="0x0">0x0.st</option>
          </select>
        </div>
        <div>
          <label for="expire">Expiry (Litterbox)</label>
          <select id="expire">
            <option value="1h" selected>1 hour</option>
            <option value="12h">12 hours</option>
            <option value="24h">24 hours</option>
            <option value="72h">72 hours</option>
          </select>
        </div>
      </div>
      <button id="go" type="submit">Fetch in RAM &amp; Create Link</button>
    </form>
    <div id="out" class="out"></div>
    <button id="copy" class="secondary" type="button" style="display:none">Copy Public Link</button>
  </main>
  <script>
    const form = document.getElementById('f');
    const out = document.getElementById('out');
    const btn = document.getElementById('go');
    const copyBtn = document.getElementById('copy');
    let lastLink = '';

    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      btn.disabled = true;
      btn.textContent = 'Streaming in RAM & uploading...';
      out.style.display = 'none';
      copyBtn.style.display = 'none';
      out.className = 'out';
      out.textContent = '';

      try {
        const res = await fetch('/api/relay', {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({
            url: document.getElementById('url').value.trim(),
            host: document.getElementById('host').value,
            expire: document.getElementById('expire').value,
          }),
        });
        const data = await res.json();
        out.style.display = 'block';
        if (!data.ok) {
          out.className = 'out err';
          out.textContent = data.error || 'Relay failed.';
          return;
        }
        lastLink = data.public_url;
        const a = document.createElement('a');
        a.href = data.public_url;
        a.target = '_blank';
        a.rel = 'noopener noreferrer';
        a.textContent = data.public_url;
        out.appendChild(a);
        const meta = document.createElement('div');
        meta.className = 'meta';
        meta.textContent = `Uploaded ${data.size_mb.toFixed(2)} MB via RAM to ${data.host} (nothing written to disk).`;
        out.appendChild(meta);
        copyBtn.style.display = 'block';
      } catch (err) {
        out.style.display = 'block';
        out.className = 'out err';
        out.textContent = String(err);
      } finally {
        btn.disabled = false;
        btn.textContent = 'Fetch in RAM & Create Link';
      }
    });

    copyBtn.addEventListener('click', async () => {
      if (!lastLink) return;
      await navigator.clipboard.writeText(lastLink);
      copyBtn.textContent = 'Copied!';
      setTimeout(() => (copyBtn.textContent = 'Copy Public Link'), 1500);
    });
  </script>
</body>
</html>
"""


def make_handler(max_bytes: int, cookies_from_browser: str) -> type[BaseHTTPRequestHandler]:
    class RelayHandler(BaseHTTPRequestHandler):
        def _send_json(self, status: int, payload: dict[str, Any]) -> None:
            raw = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_GET(self) -> None:  # noqa: N802
            if self.path not in {"/", "/index.html"}:
                self._send_json(404, {"ok": False, "error": "Not found"})
                return
            raw = HTML_PAGE.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            self.wfile.write(raw)

        def do_POST(self) -> None:  # noqa: N802
            if self.path != "/api/relay":
                self._send_json(404, {"ok": False, "error": "Not found"})
                return
            host_hdr = (self.headers.get("Host") or "").strip().lower()
            host_only = host_hdr.rsplit(":", 1)[0].strip("[]")
            if host_only not in {"127.0.0.1", "localhost", "::1"}:
                self._send_json(403, {"ok": False, "error": "Forbidden Host header."})
                return
            origin = (self.headers.get("Origin") or "").strip()
            if origin:
                origin_host = (urlparse(origin).hostname or "").lower()
                if origin_host != host_only:
                    self._send_json(403, {"ok": False, "error": "Cross-site Origin rejected."})
                    return
            ctype = (self.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
            if ctype != "application/json":
                self._send_json(415, {"ok": False, "error": "Content-Type must be application/json."})
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if length <= 0 or length > 64 * 1024:
                    self._send_json(400, {"ok": False, "error": "Invalid request body size."})
                    return
                body = json.loads(self.rfile.read(length).decode("utf-8"))
            except (ValueError, json.JSONDecodeError):
                self._send_json(400, {"ok": False, "error": "Invalid JSON body."})
                return

            url = str(body.get("url") or "").strip()
            host = str(body.get("host") or "litterbox").strip()
            expire = str(body.get("expire") or "1h").strip()

            if not is_http_url(url):
                self._send_json(400, {"ok": False, "error": "Provide a valid http:// or https:// URL."})
                return
            if host not in ALLOWED_HOSTS:
                self._send_json(400, {"ok": False, "error": f"Unsupported host: {host}"})
                return
            if host == "litterbox" and expire not in ALLOWED_EXPIRY:
                self._send_json(400, {"ok": False, "error": f"Unsupported expiry: {expire}"})
                return

            try:
                data, filename = download_to_ram(
                    url,
                    max_bytes=max_bytes,
                    cookies_from_browser=cookies_from_browser,
                )
                size_mb = len(data) / (1024 * 1024)
                public_url = upload_bytes(data, filename, host=host, expire=expire)
                # Drop reference to RAM buffer immediately after upload.
                del data
                self._send_json(
                    200,
                    {
                        "ok": True,
                        "public_url": public_url,
                        "host": host,
                        "size_mb": size_mb,
                    },
                )
            except Exception as exc:
                self._send_json(502, {"ok": False, "error": str(exc)})

        def log_message(self, fmt: str, *args: Any) -> None:
            sys.stderr.write(f"[ram-relay] {fmt % args}\n")

    return RelayHandler


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="ram_share_app.py",
        description="Local web app that downloads a video into RAM and uploads it to a free public link.",
    )
    p.add_argument("--port", type=int, default=8787, help="Port to listen on (default: 8787)")
    p.add_argument("--host", default="127.0.0.1", help="Bind address (default: 127.0.0.1)")
    p.add_argument(
        "--max-mb",
        type=int,
        default=DEFAULT_MAX_MB,
        help=f"Max video size allowed in RAM in MB (default: {DEFAULT_MAX_MB})",
    )
    p.add_argument(
        "--cookies-from-browser",
        default="",
        help="Optional local browser name for yt-dlp (e.g. chrome, firefox).",
    )
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)
    max_bytes = max(1, args.max_mb) * 1024 * 1024
    server = ThreadingHTTPServer(
        (args.host, args.port),
        make_handler(max_bytes=max_bytes, cookies_from_browser=args.cookies_from_browser),
    )
    print(f"RAM Link Relay running at http://{args.host}:{args.port} (max {args.max_mb} MB in RAM)")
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
