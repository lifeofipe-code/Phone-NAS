# Phone NAS

Turn a spare Android phone, or a Windows PC, into your own private file server (NAS). Browse, upload, download and stream your files from any device at home, with no cloud fees.

By [DioXebec](https://dioxebec.com/app-phonenas) · Vibe Coded by Ipe Payyoor Manoj

## Download

Get the latest Windows installer and Android APK from the [Releases](../../releases) page.

## What's in this repository

| Folder | What it is |
| --- | --- |
| [`android/`](android) | The Android app (Kotlin, Jetpack Compose). NAS Mode turns the phone into a file server; Connect Mode reaches another NAS. |
| [`windows/`](windows) | The Windows app (Electron). Connects to a phone NAS, or makes the PC itself a NAS. Also builds the Microsoft Store package. |
| [`relay-worker/`](relay-worker) | Optional Cloudflare Worker that relays traffic so a NAS can be reached from outside the home. |

## Features

- Share the whole phone, single folders, or USB drives; on Windows, any folder or drive
- Find a NAS nearby, scan its QR code, or paste a connection link
- Gallery, video streaming, and background transfers with pause and resume
- Works on home Wi-Fi, over the NAS phone's own hotspot, or remotely through the relay
- RAID mirror across two drives, username and password protection
- No accounts, no ads, no analytics

## Building

**Android:** open `android/` in Android Studio, or run `gradlew assembleRelease`. Release signing reads `keystore.properties`, which isn't in this repository; without it, build a debug APK with `gradlew assembleDebug`.

**Windows:** in `windows/`, run `npm install`, then `npm run dist` (installer and portable) or `npm run dist:store` (Microsoft Store package; see `windows/build-tools/README.txt`).

**Relay:** in `relay-worker/`, run `npm install`, then `npx wrangler deploy`.

## Privacy and terms

- [Privacy policy](https://dioxebec.com/privacy-phonenas)
- [Terms and conditions](https://dioxebec.com/app-phonenas#terms)

## Licence

© 2026 DioXebec. All rights reserved. The source is published so people can read and review it. It isn't licensed for copying, redistribution or reuse without permission.
