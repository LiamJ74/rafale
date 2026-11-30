# Privacy policy — Rafale browser extension

_Last updated: 30 November 2026_

The Rafale extension sends downloads from your browser to the Rafale app installed **on the same computer**. It has no server, no account, no analytics and no tracking.

## What the extension handles

When you start a download (or choose **Download with Rafale** from the right‑click menu, or pick a detected video stream), the extension passes the following to the Rafale app on your computer through the browser's native messaging channel:

- the download URL, the page it came from (referrer) and the suggested file name and size;
- the cookies the browser holds **for that download URL only**, and the browser's user agent, so that downloads requiring a login keep working in Rafale.

This data never leaves your computer through the extension. Rafale then downloads the file from its original website, as your browser would have.

## What is stored

- Your extension settings (interception on/off, minimum size, theme) in the browser's local extension storage.
- The list of video stream URLs detected in each open tab, in session storage. It is cleared when the tab navigates or closes.

Nothing else is stored, and nothing is sold, shared or sent to the developer or any third party.

## Permissions and why they are needed

| Permission | Why |
| --- | --- |
| `downloads` | See a new download before the "Save as" dialog and hand it to Rafale instead. |
| `nativeMessaging` | Talk to the Rafale app installed on your computer. |
| `cookies` | Forward the cookies of the download URL so protected downloads still work. |
| `contextMenus` | The "Download with Rafale" right‑click entry. |
| `webRequest` + access to all sites | Detect video streams (`.m3u8`) on the page you are watching. Requests are only read, never modified or blocked. |
| `storage` | Remember your settings. |

## Contact

Questions: open an issue at https://github.com/LiamJ74/rafale/issues
