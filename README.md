# RAM Burn Relay

**Ephemeral, in-RAM media relay for AI agents — with a strict 2-view self-destruct limit.**

Share a video or link from your phone or laptop → stream it strictly in RAM (zero disk writes) → get a **burn-after-2-views** URL (`/v/<token>`) that an AI agent fetches once and destroys immediately (`DELETE /d/<delete_token>`).

```text
Your Phone / PC (home network)          In-RAM Burn Relay                AI Agent / VM
──────────────────────────────    ─────────────────────────────    ──────────────────────────
 Video file or URL                POST /upload (RAM only)          GET /v/<token> (once)
 (Android APK / CLI / Web UI) ──► max_views = 2, TTL = 600s    ──► X-Views-Remaining: 1 -> 0
                                  View 3+ => 410 Gone              DELETE /d/<delete_token>
                                  Zero disk writes                 Removes temp file after use
```

## Why?
- **No permanent public links** — unlike permanent file hosts, links automatically wipe from RAM after **2 views**, TTL expiration, or manual destroy.
- **Zero disk writes** — uploaded media lives only in memory with strict per-item and total RAM caps.
- **AI-agent ready** — ships with an open [`skill/SKILL.md`](skill/SKILL.md) so any coding/AI agent knows how to consume a burn link in one `GET` without wasting views.
- **Cross-platform** — Linux, macOS, Windows, and Android (`lite` zero-dep ~25 KB APK + `full` APK with embedded `yt-dlp` via `youtubedl-android`, the same engine used by Seal).

## Repository Layout

| Path | Description |
|---|---|
| [`server/burn_relay.py`](server/burn_relay.py) | Zero-dependency in-RAM 2-view self-destruct relay server + web UI |
| [`cli/ram_share_app.py`](cli/ram_share_app.py) | Local web UI that streams `yt-dlp -o -` straight into RAM and uploads |
| [`cli/link_to_storage.py`](cli/link_to_storage.py) | Interactive paste-a-link CLI for Litterbox / tmpfiles / Catbox / 0x0 |
| [`android/`](android/) | Native Android app (`lite` zero-dep flavor & `full` embedded `yt-dlp` flavor) |
| [`skill/SKILL.md`](skill/SKILL.md) | Agent Skill for consuming & destroying burn links safely |

## Quick Start

### 1. Run the 2-view Burn Relay server (zero pip packages)
```bash
python3 server/burn_relay.py --host 127.0.0.1 --port 8788 --max-views 2 --ttl-seconds 600
```
Open `http://127.0.0.1:8788` to upload a file in RAM and get:
- A **View Link** (`/v/<token>`) — returns `200`, `200`, then **`410 Gone`**
- A **Destroy Now** button / endpoint (`DELETE /d/<delete_token>`)

### 2. Run the in-RAM desktop relay UI (needs `yt-dlp`)
```bash
pip install -U yt-dlp
python3 cli/ram_share_app.py
```

### 3. Android APK
Download from [GitHub Releases](../../releases) (built automatically on `v*` tags):
- **`RamLinkRelay-lite.apk`** (~25 KB, zero external dependencies — direct `https://` video URLs, public `og:video`, picked/shared `video/*`, and Burn Relay)
- **`RamLinkRelay-full-ytdlp.apk`** (embeds `yt-dlp` on-device via [`youtubedl-android`](https://github.com/yausername/youtubedl-android) — same engine as [Seal](https://github.com/JunkFood02/Seal), no redirects to external apps)

## Multi-OS Releases
Pushing a tag (`git tag v1.1.0 && git push --tags`) triggers [`.github/workflows/release.yml`](.github/workflows/release.yml) to build and publish:
- **Linux** (`x86_64`): `burn-relay-linux-x64`, `ram-share-linux-x64`, `link-to-storage-linux-x64`
- **macOS** (`arm64`): `burn-relay-macos-arm64`, `ram-share-macos-arm64`, `link-to-storage-macos-arm64`
- **Windows** (`x86_64`): `burn-relay-windows-x64.exe`, `ram-share-windows-x64.exe`, `link-to-storage-windows-x64.exe`
- **Android**: `RamLinkRelay-lite.apk`, `RamLinkRelay-full-ytdlp.apk`

## Run Tests
```bash
python3 -m unittest -v server/test_burn_relay.py
python3 -m unittest -v cli/test_ram_share_app.py cli/test_link_to_storage.py
```

## Notes & Responsible Use
- This project does **not** bypass CAPTCHAs, login walls, or HTTP 429 rate limits.
- When exposing `burn_relay.py` over the internet, put it behind HTTPS (your own reverse proxy or tunnel).
- Core Python/CLI/skill/lite code license is currently unspecified (no license granted yet; see [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) for the `full` Android flavor's `youtubedl-android`, GPL-3.0).

## License
No open-source license file is currently set (all rights reserved by default until a license is chosen). See [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) for third-party dependencies.
