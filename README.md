<p align="center">
  <img src="docs/icon.png" width="112" alt="Rafale icon">
</p>

<h1 align="center">Rafale</h1>

<p align="center">
  A fast, good‑looking download manager for <b>macOS</b>, <b>Windows</b> and <b>Android</b>,<br>
  with a browser extension that catches your downloads before the "Save as" dialog.
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-MIT-8b7bff" alt="MIT license"></a>
  <img src="https://img.shields.io/badge/extension-Chrome%20%C2%B7%20Brave%20%C2%B7%20Edge%20%C2%B7%20Opera-45b4f8" alt="Chromium browsers">
  <img src="https://img.shields.io/badge/languages-EN%20%C2%B7%20FR%20%C2%B7%20ES%20%C2%B7%20PT-3ecf7a" alt="Languages">
</p>

<p align="center"><a href="README.fr.md">Lire en français</a></p>

---

## Themes

Six presets shared by every app and the extension — **Night**, **Dawn**, **Forest**, **Graphite**, **Light**, **High contrast** — plus **Automatic** (follows the system's light/dark mode). On Android, **Material You** takes its colors from your wallpaper. Every preset is checked for WCAG contrast; the palette lives in [`docs/themes.json`](docs/themes.json).

<p align="center">
  <img src="docs/screenshots/themes/extension-themes.png" width="760" alt="The six themes in the extension popup">
</p>

## What's in this repository

| Part | Status |
| --- | --- |
| [`extension/`](extension) — browser extension (Chromium, Manifest V3) | ✅ Available |
| [`macos/`](macos) — macOS app (SwiftUI + aria2) | ✅ Available |
| [`android/`](android) — Android app (Kotlin, Compose) | ✅ Available |
| [`windows/`](windows) — Windows app (WPF, .NET 10) | ✅ Available |

## macOS

<p align="center">
  <img src="docs/screenshots/themes/macos-aurore.png" width="760" alt="Rafale on macOS, Dawn theme">
</p>
<p align="center">
  <img src="docs/screenshots/themes/macos-foret-stats.png" width="760" alt="Statistics on macOS, Forest theme">
</p>

- **Up to 16 connections per file** through [aria2](https://aria2.github.io/), pause / resume, speed limit, simultaneous downloads, automatic sorting into folders by file type.
- **Captured downloads** arrive in a small floating panel: download now or keep for later.
- **Torrents** (magnet links and `.torrent` files) with µTorrent‑style settings and per‑file selection; Rafale can be the default magnet handler.
- **Video streams** (HLS) saved to MP4 through ffmpeg when it is installed.
- **Cloud storage**: S3‑compatible, WebDAV, FTP/FTPS, SFTP and SCP — automatic upload, download straight to a storage, manual upload to several storages, and one list of everything uploaded. Secrets live in the macOS Keychain.
- **Statistics** by day and file type, **search** (⌘F), notifications, SHA‑256 of finished files.
- English, French, Spanish and Portuguese.

### Build and install

Requires macOS 14+ and Xcode command line tools.

```sh
brew install aria2            # ffmpeg too, for video streams
cd macos
./make-app.sh                 # builds and installs ~/Applications/Rafale.app
./make-dmg.sh                 # or: builds dist/Rafale-<version>.dmg (drag Rafale to Applications)
```

On first launch Rafale registers the browser connector; then load the extension (see below). The app is signed ad hoc, or with a local code‑signing identity named **Rafale Dev** if one exists in your keychain (recommended, so Keychain access survives rebuilds).

## Windows

<p align="center">
  <img src="docs/screenshots/themes/windows-foret.png" width="760" alt="Rafale on Windows, Forest theme">
</p>
<p align="center">
  <img src="docs/screenshots/themes/windows-stats-clair.png" width="760" alt="Statistics on Windows, Light theme">
</p>

The same app as on macOS — aria2 engine, captured‑download panel, torrents, cloud storage (secrets protected with DPAPI), statistics, search (Ctrl+F) — as a native WPF app for Windows 10/11 (x64 and ARM64). Closing the window keeps Rafale running in the notification area. It installs per user, without admin rights, and registers `rafale://`, `magnet:`, `.torrent` and the browser connector under HKCU.

### Build and install

Requires the .NET 10 SDK (builds from Windows, macOS or Linux).

```sh
cd windows
vendor/get-aria2.sh   # official aria2 1.37.0 build, checksum-verified
cd src
dotnet publish -c Release -r win-arm64 --self-contained -p:PublishSingleFile=true -o ../dist   # or -r win-x64
```

Then on Windows: `powershell -ExecutionPolicy Bypass -File dist\install.ps1` installs to `%LOCALAPPDATA%\Programs\Rafale` and adds a Start menu shortcut. Or build an installer with `setup/make-setup.sh` → `dist/RafaleSetup-<version>.exe` (per-user, no admin, uninstallable from Installed apps; `/S` for silent).

## Android

<p align="center">
  <img src="docs/screenshots/android-fold-home.png" width="720" alt="Rafale on a foldable, unfolded">
</p>

- **Segmented downloads** with pause, resume, retries and a speed limit; progress in the notification shade with Pause / Resume / Cancel.
- **Torrents** (magnet links and `.torrent` files) with µTorrent‑style settings: seeding ratio and time, port, DHT, LSD, encryption, connection and upload limits, file selection, sequential download.
- **Opens from anywhere**: share a link to Rafale, open a `.torrent` from a file manager, tap a magnet link.
- **Cloud storage**: S3‑compatible (AWS, Cloudflare R2, Backblaze B2, MinIO), WebDAV, FTP/FTPS, SFTP and SCP. Send finished downloads automatically, download straight into a storage, or send files by hand to several storages at once — and manage every uploaded file in one place. Secrets are encrypted with the Android Keystore.
- **Statistics** by day and by file type, **search** across names and links, a two‑column layout on foldables and tablets.
- English, French, Spanish and Portuguese.

### Catching browser downloads

| Mode | Browsers | How |
| --- | --- | --- |
| Without root | Firefox | Settings → Downloads → *External download manager* → Rafale |
| Without root | any | Share the link to Rafale |
| Root (Xposed / LSPosed / Vector module) | Brave, Chrome, Edge, Vivaldi, Opera, Samsung Internet, Firefox | Enable the Rafale module, tick the browsers in its scope, force‑stop them. Downloads go straight to Rafale; the browser shows nothing. |

### Build

Requires the Android SDK (minSdk 31) and JDK 17+.

```sh
cd android
./gradlew assembleDebug      # → app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest  # S3 signature test vectors; RAFALE_IT=1 also runs the live storage tests
```

## The browser extension

<p align="center">
  <img src="docs/screenshots/popup-en.png" width="320" alt="Extension popup">
</p>

- **Catches downloads before the "Save as" dialog.** The browser shows nothing; Rafale opens its own confirmation instead.
- **Minimum size.** Small files (under 1 MB by default) stay in the browser — except `.torrent` files, which always go to Rafale.
- **Right‑click → Download with Rafale** on any link, image, video or audio.
- **Video streams.** HLS streams (`.m3u8`) playing on the page are listed in the popup, one click to save them.
- **Logged‑in downloads keep working.** The download's cookies, referrer and user agent are passed along.
- **If Rafale isn't running, nothing breaks.** The browser simply downloads the file itself.
- English, French, Spanish and Portuguese, following the browser's language.

### Install (developer mode, until the store listing is live)

1. Download or clone this repository.
2. Open `chrome://extensions` (Brave: `brave://extensions`, Edge: `edge://extensions`, Opera: `opera://extensions`).
3. Turn on **Developer mode**, click **Load unpacked** and pick the `extension` folder.
4. Launch the Rafale app once: it registers the connector the extension talks to. The popup should then say **Connected to Rafale**.

### How it works

```
browser download ──► extension ──(native messaging: com.liamj74.rafale)──► Rafale app ──► downloads the file
```

The extension uses the browser's [native messaging](https://developer.chrome.com/docs/extensions/develop/concepts/native-messaging) to reach the app installed on the same computer. There is no server in between. See [PRIVACY.md](PRIVACY.md) for exactly what is passed and why each permission is needed.

### Build the store package

```sh
./scripts/pack-extension.sh   # → dist/rafale-extension-<version>.zip
```

The script drops the `key` field (which only pins the extension ID for unpacked installs), since stores assign their own ID.

## License

[MIT](LICENSE)
