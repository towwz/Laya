## Laya for macOS (Apple Silicon) — towwz/Laya port

An unofficial macOS port of [impin2rex/Laya](https://github.com/impin2rex/Laya) with the features of the
[04pril/Laya](https://github.com/04pril/Laya) iOS fork. GPL-3.0; the source of this build is the tag above.

### What this build adds
- **App-only WireGuard (Settings → App → Connection):** import a `.conf`; only Laya's traffic (sign-in,
  API, audio, downloads, images, the Tidal/Qobuz check) goes through it. If the tunnel is down Laya stays
  offline rather than connecting directly. The profile is kept only in your macOS keychain.
- **YouTube mode (Settings → Playback):** search and play from ordinary YouTube where YouTube Music is
  restricted; lossless sources still come first.
- macOS media keys, Control Center and AirPods controls; output follows the system's device.
- Lyrics fonts, Home section editor, liked-song downloads, `laya://` links for Shortcuts, Korean.

### Install
1. Download `Laya-<version>-macos-arm64.dmg` and drag Laya to Applications.
2. This build is not notarized (no paid Apple developer account). If macOS refuses to open it, run
   `xattr -cr /Applications/Laya.app` once, or allow it in System Settings → Privacy & Security.
3. Later updates install themselves from this repository's releases (Settings → Automatic updates).

Checksums are in `SHA256SUMS`. Apple Silicon only.
