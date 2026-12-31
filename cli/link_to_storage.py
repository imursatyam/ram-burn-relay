#!/usr/bin/env python3
"""Download a video link with yt-dlp and upload it to a free file host.

Run this on your own computer/phone (Termux, macOS, Linux, or Windows) to get a
direct shareable download link without using Google Drive.

Requirements:
  - Python 3.10+ (stdlib only for uploading)
  - yt-dlp (`pip install -U yt-dlp`)

Notes:
  - Does NOT bypass CAPTCHAs, login walls, or rate limits.
  - Uploaded files on free public hosts are typically accessible to anyone with
    the link; do not upload private or sensitive media.
"""

from __future__ import annotations

import argparse
import json
import mimetypes
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
from urllib.error import HTTPError, URLError
from urllib.parse import urlparse
from urllib.request import Request, urlopen
import uuid

USER_AGENT = "link-to-storage/0.1"


def is_http_url(value: str) -> bool:
    parsed = urlparse((value or "").strip())
    return parsed.scheme.lower() in {"http", "https"} and bool(parsed.netloc)


def encode_multipart(
    fields: dict[str, str],
    file_field: str,
    file_path: Path,
) -> tuple[bytes, str]:
    """Build a multipart/form-data request body using only the stdlib."""
    boundary = f"----LinkToStorage{uuid.uuid4().hex}"
    chunks: list[bytes] = []

    for name, value in fields.items():
        chunks.append(f"--{boundary}\r\n".encode("utf-8"))
        chunks.append(
            f'Content-Disposition: form-data; name="{name}"\r\n\r\n'.encode("utf-8")
        )
        chunks.append(f"{value}\r\n".encode("utf-8"))

    mime_type = mimetypes.guess_type(file_path.name)[0] or "application/octet-stream"
    safe_name = file_path.name.replace('"', "_")
    chunks.append(f"--{boundary}\r\n".encode("utf-8"))
    chunks.append(
        f'Content-Disposition: form-data; name="{file_field}"; filename="{safe_name}"\r\n'.encode(
            "utf-8"
        )
    )
    chunks.append(f"Content-Type: {mime_type}\r\n\r\n".encode("utf-8"))
    chunks.append(file_path.read_bytes())
    chunks.append(b"\r\n")
    chunks.append(f"--{boundary}--\r\n".encode("utf-8"))

    body = b"".join(chunks)
    content_type = f"multipart/form-data; boundary={boundary}"
    return body, content_type


def download_media(url: str, out_dir: Path, cookies_from_browser: str = "") -> Path:
    ytdlp = shutil.which("yt-dlp")
    if not ytdlp:
        raise RuntimeError("yt-dlp is not installed. Run: pip install -U yt-dlp")

    cmd = [
        ytdlp,
        "--no-warnings",
        "--no-playlist",
        "--restrict-filenames",
        "-f",
        "bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/b",
        "-o",
        str(out_dir / "%(id)s.%(ext)s"),
        "--print",
        "after_move:filepath",
    ]
    if cookies_from_browser:
        cmd.extend(["--cookies-from-browser", cookies_from_browser])
    cmd.append(url)

    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    if proc.returncode != 0:
        err = (proc.stderr or proc.stdout or "").strip()
        raise RuntimeError(f"Download failed:\n{err}")

    lines = [line.strip() for line in proc.stdout.splitlines() if line.strip()]
    if not lines:
        raise RuntimeError("yt-dlp finished without reporting an output file.")

    path = Path(lines[-1])
    if not path.is_file():
        raise RuntimeError(f"Expected downloaded file not found: {path}")
    return path


def parse_tmpfiles_url(raw_json: str) -> str:
    data = json.loads(raw_json)
    if data.get("status") != "success":
        raise RuntimeError(f"tmpfiles upload failed: {raw_json}")
    url = str(data.get("data", {}).get("url") or "").strip()
    if not url:
        raise RuntimeError(f"tmpfiles response missing URL: {raw_json}")
    # Convert viewer URL https://tmpfiles.org/<id>/file to direct download https://tmpfiles.org/dl/<id>/file
    if url.startswith("https://tmpfiles.org/") and not url.startswith("https://tmpfiles.org/dl/"):
        return url.replace("https://tmpfiles.org/", "https://tmpfiles.org/dl/", 1)
    if url.startswith("http://tmpfiles.org/") and not url.startswith("http://tmpfiles.org/dl/"):
        return url.replace("http://tmpfiles.org/", "https://tmpfiles.org/dl/", 1)
    return url


def upload_file(file_path: Path, host: str, expire: str = "24h", timeout: int = 120) -> str:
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
    elif host == "0x0":
        endpoint = "https://0x0.st"
        fields = {}
        file_field = "file"
    else:
        raise ValueError(f"Unsupported host: {host}")

    body, content_type = encode_multipart(fields, file_field, file_path)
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


def process_url(
    url: str,
    host: str,
    expire: str,
    cookies_from_browser: str = "",
    keep_local: bool = False,
) -> str:
    if not is_http_url(url):
        raise ValueError(f"Not a valid HTTP/HTTPS URL: {url}")

    with tempfile.TemporaryDirectory(prefix="link2storage_") as tmp:
        tmp_dir = Path(tmp)
        print(f"[1/2] Downloading: {url}", file=sys.stderr)
        media_path = download_media(url, tmp_dir, cookies_from_browser=cookies_from_browser)
        size_mb = media_path.stat().st_size / (1024 * 1024)
        print(f"[2/2] Uploading {media_path.name} ({size_mb:.1f} MB) -> {host} ...", file=sys.stderr)
        share_url = upload_file(media_path, host=host, expire=expire)

        if keep_local:
            dest = Path.cwd() / media_path.name
            shutil.copy2(media_path, dest)
            print(f"Saved local copy: {dest}", file=sys.stderr)

        return share_url


def build_parser() -> argparse.ArgumentParser:
    p = argparse.ArgumentParser(
        prog="link_to_storage.py",
        description="Download a video link with yt-dlp and upload it to a free file host.",
    )
    p.add_argument(
        "url",
        nargs="?",
        default="",
        help="Video URL to process. Omit to enter interactive paste-a-link mode.",
    )
    p.add_argument(
        "--host",
        choices=["litterbox", "tmpfiles", "catbox", "0x0"],
        default="litterbox",
        help="Free storage host (default: litterbox, temporary auto-expiring links).",
    )
    p.add_argument(
        "--expire",
        choices=["1h", "12h", "24h", "72h"],
        default="24h",
        help="Expiration for litterbox uploads (default: 24h).",
    )
    p.add_argument(
        "--cookies-from-browser",
        default="",
        help="Optional local browser name for yt-dlp (e.g. chrome, firefox) if sign-in is required on your machine.",
    )
    p.add_argument(
        "--keep",
        action="store_true",
        help="Keep a copy of the downloaded file in the current directory.",
    )
    return p


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)

    if args.url:
        try:
            share_url = process_url(
                args.url.strip(),
                host=args.host,
                expire=args.expire,
                cookies_from_browser=args.cookies_from_browser,
                keep_local=args.keep,
            )
            print(share_url)
            return 0
        except Exception as exc:
            print(f"Error: {exc}", file=sys.stderr)
            return 1

    print(f"Paste a video URL to download & upload to {args.host} (empty line or Ctrl+C to quit):")
    while True:
        try:
            raw = input("> ").strip()
        except (EOFError, KeyboardInterrupt):
            print()
            return 0
        if not raw:
            return 0
        try:
            share_url = process_url(
                raw,
                host=args.host,
                expire=args.expire,
                cookies_from_browser=args.cookies_from_browser,
                keep_local=args.keep,
            )
            print(f"Uploaded link: {share_url}\n")
        except Exception as exc:
            print(f"Error: {exc}\n", file=sys.stderr)


if __name__ == "__main__":
    raise SystemExit(main())
