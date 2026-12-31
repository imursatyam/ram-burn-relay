# Third-Party Notices

- **`yt-dlp`** (https://github.com/yt-dlp/yt-dlp) — The Unlicense. Used as an external CLI tool by `cli/ram_share_app.py` and `cli/link_to_storage.py`, and bundled inside the `full` Android flavor via `youtubedl-android`.
- **`youtubedl-android`** (`io.github.junkfood02.youtubedl-android:library:0.18.1` & `common:0.18.1`, https://github.com/yausername/youtubedl-android) — **GNU GPL-3.0**. Only linked into the Android `full` product flavor (`RamLinkRelay-full-ytdlp.apk`). The `lite` flavor, Python server, CLI tools, and skill do not link against it.
- Inspiration for embedded on-device `yt-dlp` on Android: **[Seal](https://github.com/JunkFood02/Seal)** (GPL-3.0). We do not use Seal's name or branding.
