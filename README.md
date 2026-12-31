<div align="center">

# 🔥 RAM Burn Relay

**Share a video link with AI — stored in RAM only, self-destructs after 2 views.**

[![License: AGPL-3.0](https://img.shields.io/badge/License-AGPL--3.0-blue.svg?style=for-the-badge)](LICENSE)
[![CI](https://img.shields.io/github/actions/workflow/status/imursatyam/ram-burn-relay/ci.yml?branch=main&label=CI&style=for-the-badge)](https://github.com/imursatyam/ram-burn-relay/actions/workflows/ci.yml)
[![Release](https://img.shields.io/github/v/release/imursatyam/ram-burn-relay?style=for-the-badge&color=brightgreen)](https://github.com/imursatyam/ram-burn-relay/releases)
[![Platforms](https://img.shields.io/badge/OS-Android%20%7C%20Windows%20%7C%20macOS%20%7C%20Linux-8A2BE2?style=for-the-badge)](https://github.com/imursatyam/ram-burn-relay/releases)

**[Download Latest Release](https://github.com/imursatyam/ram-burn-relay/releases) · [AI Skill Guide](skill/SKILL.md) · [Report Bug](https://github.com/imursatyam/ram-burn-relay/issues)**

</div>

---

## ✨ Think of it like "WhatsApp View Once" — for AI

1. **You pick a video** on your phone (or paste a video link) in the app.
2. **It goes straight into memory (RAM)** — not saved permanently to any hard drive or Google Drive.
3. **You get a temporary secret link** that you paste to an AI (or a friend).
4. **The link destroys itself:**
   - **1st time** someone opens it → it works.
   - **2nd time** someone opens it → it works, and **immediately deletes itself forever**.
   - **3rd time** → the link is dead (`410 Gone`).
   - Tap the red **"Destroy Link Now"** button to wipe it anytime.
   - If nobody opens it, it auto-deletes after **10 minutes**.

### Two simple parts
- **The App (on your phone or PC):** Lets you pick/share a video and get the secret link.
- **The Helper Server (optional):** Counts *"1 view… 2 views… deleted!"* in memory. Don't want to run a server? Pick **Litterbox** inside the app instead — no setup needed, it just expires by time (like 1 hour) instead of 2 views.

---

## 🚀 Quick Start (Pick Your Device)

### 1. Android Phone
Download from [**Releases**](https://github.com/imursatyam/ram-burn-relay/releases):
- **`RamLinkRelay-lite.apk`** (~25 KB) — super light, zero dependencies. Works with direct `https://` video links, public `og:video` pages, and shared/picked videos.
- **`RamLinkRelay-full-ytdlp.apk`** — embeds `yt-dlp` inside the app (same engine as Seal, no redirect to other apps).

### 2. Run the 2-View Burn Server (Free, Zero Pip Packages)
```bash
python3 server/burn_relay.py --host 127.0.0.1 --port 8788 --max-views 2 --ttl-seconds 600
```
Open **`http://127.0.0.1:8788`** in your browser → upload a file → copy your **2-view link** (or hit **Destroy Link Now**).

> **Tip:** To share links over the internet, run the server behind HTTPS (e.g., your own reverse proxy or tunnel).

### 3. Desktop Web UI & CLI (Linux / macOS / Windows)
Grab the ready-made binary from [**Releases**](https://github.com/imursatyam/ram-burn-relay/releases), or run with Python:
```bash
pip install -U yt-dlp
python3 cli/ram_share_app.py
```

---

## 📦 What's Inside

| Folder | What it does |
|---|---|
| [`server/`](server/) | In-RAM 2-view self-destruct relay server + dark-mode web UI |
| [`cli/`](cli/) | Local in-RAM `yt-dlp` web UI (`ram_share_app.py`) & paste-a-link CLI (`link_to_storage.py`) |
| [`android/`](android/) | Native Android app (`lite` zero-dep flavor + `full` embedded `yt-dlp` flavor) |
| [`skill/`](skill/) | [`SKILL.md`](skill/SKILL.md) for Claude, Codex, Cursor, and other AI agents |

---

<details>
<summary><b>🔧 API & Developer Commands (click to expand)</b></summary>

### Upload & Burn API
```bash
# Upload bytes into RAM (default: 2 views, 600s TTL)
curl -X POST http://127.0.0.1:8788/upload \
  -H "Content-Type: video/mp4" \
  -H "X-Filename: clip.mp4" \
  -H "X-Max-Views: 2" \
  --data-binary @clip.mp4

# Download (View 1 -> 200 OK, View 2 -> 200 OK & wiped, View 3 -> 410 Gone)
curl -D - http://127.0.0.1:8788/v/<token> -o clip.mp4

# Destroy immediately
curl -X DELETE http://127.0.0.1:8788/d/<delete_token>
```

### Run Unit Tests
```bash
python3 -m unittest discover -s server -p "test_*.py" -v
python3 -m unittest discover -s cli -p "test_*.py" -v
```

### Multi-OS Releases
Push a tag (`git tag v1.1.0 && git push --tags`) and GitHub Actions automatically builds:
- Linux (`x86_64`), macOS (`arm64`), Windows (`x86_64`) binaries
- Android `RamLinkRelay-lite.apk` & `RamLinkRelay-full-ytdlp.apk`

</details>

---

## ⭐ Support & License

- If this helped you, **leave a ⭐ star** on GitHub — it really helps the project grow!
- [![Buy me a Chai](https://img.shields.io/badge/%E2%98%95%20Buy%20me%20a%20Chai-Support%20via%20UPI-FFDD00?style=for-the-badge&logoColor=black)](upi://pay?pa=sboy60127-1@okicici&pn=imursatyam&cu=INR) *(opens GPay, PhonePe, Paytm, or BHIM on mobile)*
- Licensed under **[GNU AGPL-3.0](LICENSE)** (free and open source; anyone who modifies or hosts it must share their source too).
- Third-party credits (including `yt-dlp` and `youtubedl-android`): see [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md).
- **Responsible use:** this tool does not bypass CAPTCHAs, login walls, or rate limits.

<div align="center">
<sub>Built in the open by <a href="https://github.com/imursatyam">@imursatyam</a></sub>
</div>
