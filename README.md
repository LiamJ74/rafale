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

## What's in this repository

| Part | Status |
| --- | --- |
| [`extension/`](extension) — browser extension (Chromium, Manifest V3) | ✅ Available |
| macOS app (SwiftUI + aria2) | 🚧 Being finished, coming to this repo |
| Windows app (WPF, .NET) | 🚧 Being finished, coming to this repo |
| Android app (Kotlin, Compose) | 🚧 Being finished, coming to this repo |

## The browser extension

<p align="center">
  <img src="docs/screenshots/popup-en.png" width="320" alt="Extension popup">
</p>

- **Catches downloads before the "Save as" dialog.** The browser shows nothing; Rafale opens its own confirmation instead.
- **Minimum size.** Small files (under 1 MB by default) stay in the browser.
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
