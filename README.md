<p align="center">
  <img src="assets/cat_icon.png" width="160" alt="Cat icon" />
</p>

<h1 align="center">Cat</h1>

<p align="center">
  Android video/audio downloader, forked from Seal.
</p>

<p align="center">
  <img src="https://img.shields.io/badge/version-2.0.0--alpha.5-blue" alt="version" />
  <img src="https://img.shields.io/badge/yt--dlp-2026.08.19-green" alt="yt-dlp" />
  <img src="https://img.shields.io/badge/ffmpeg-8.1.3-green" alt="ffmpeg" />
  <img src="https://img.shields.io/badge/Android-7.0%2B-3DDC84" alt="requires Android 7.0+" />
  <img src="https://img.shields.io/badge/license-GPL--3.0-orange" alt="GPL-3.0" />
</p>

> Note: Some files might be missing when tried to compile locally. アプリの中で何かが壊れてるかもしれないけど、自分で確認する時間がない

## What makes Cat different from Seal

- **Cat branding** — new name, launcher icons, notification icons, and store listings.
- **Reworked download engine** — queue with in-app per-task pause / resume / retry, concurrent-download limit, and smarter handling of network loss. Manual pauses are never auto-touched.
- **Queue controls** — Paused filter, Resume all, Retry failed, and Clear completed (queue entries only; files and history are kept). Status labels explain user pauses, network waits, and retries.
- **Safer URL entry** — validates HTTP(S) links, accepts whitespace-separated batches, and removes exact duplicates before queueing.
- **Auto-resume on reconnect** — downloads paused by a network drop resume by themselves once connectivity is back. Toggle in Settings > Network (on by default).
- **More network controls** — network-type restriction (Any / Wi-Fi only / Mobile only), pause-delay before a loss counts as a drop, and configurable aria2c connections.
- **Verified storage transfers (opt-in Shizuku)** — per-task staging, no-overwrite reservations, SHA-256 copy verification, and a app-private durable transfer journal preserve source files on failure. Pending transfers resume without re-downloading. SAF remains the fallback; access and performance depend on device/provider policy. Download directory settings show live Shizuku status and a destination-access test.
- **Relocatable FFmpeg libraries** — bundled ELF RUNPATHs use `$ORIGIN`, not another app's Termux directory. Payload extraction is staged and content-identified; Troubleshooting offers FFmpeg/FFprobe environment, executable-path, exit-code and linker-error diagnostics plus safe library repair.
- **Format picking tweaks** — optional list view and an MP4-only filter (falls back to all formats when a site has no MP4).
- **Save info file** — optional `.txt` alongside each download with title, description, and tags.
- **Smarter notifications** — separate success / error sounds plus vibration and LED toggles.
- **Updater defaults changed** — stable yt-dlp channel with daily checks and auto-update on, instead of nightly / weekly.
- **Appearance defaults changed** — dark theme on by default.
- **History & library extras** — saved videos / comment sets in the database, richer history tracking, and video-info export.
- **Nags you can't silence by accident** — battery-optimization reminder re-appears on every launch until it's actually disabled, since background downloads depend on it.

Some patches are taken from @Sealplus, plus my own patches.

<!-- ## Screenshots

> Placeholders — real captures coming soon. Swap each file in `screenshots/` to replace.

| | | |
|---|---|---|
| <img src="screenshots/shot-1.png" width="180" alt="screenshot 1" /> | <img src="screenshots/shot-2.png" width="180" alt="screenshot 2" /> | <img src="screenshots/shot-3.png" width="180" alt="screenshot 3" /> |
| <img src="screenshots/shot-4.png" width="180" alt="screenshot 4" /> | <img src="screenshots/shot-5.png" width="180" alt="screenshot 5" /> | <img src="screenshots/shot-6.png" width="180" alt="screenshot 6" /> |
| <img src="screenshots/shot-7.png" width="180" alt="screenshot 7" /> | <img src="screenshots/shot-8.png" width="180" alt="screenshot 8" /> | <img src="screenshots/shot-9.png" width="180" alt="screenshot 9" /> | -->

## To-do

- [x] Implement Shizuku for more flexible file storing other than Internal (e.g External SSD or OTG USB)
- [x] Auto-resume on reconnect + Shizuku moves (needs on-device check)
- [x] Bulk resume / retry + clear completed
- [ ] Continue automatically after reboot
- [ ] Scheduling + proactive duplicate check
- [x] History search
- [ ] Queue ETA + format memory
- [x] Upgrade default yt-dlp binary from 2025.11.12 to 2026.08.19
- [x] Upgrade ffmpeg jniLibs to the latest existing Termux build 7.1.1 to 8.1.3

## Build and test

Use JDK 21 (set `JAVA_HOME` or select it as Android Studio's Gradle JDK) and the Android SDK. The app compiles against SDK 35; the library modules also need SDK 34.

```powershell
.\gradlew.bat :app:testGenericDebugUnitTest :ffmpeg:testDebugUnitTest :app:assembleGenericDebug -PnoSplits
python tools/native/test_native_paths.py
python tools/native/native_paths.py
python tools/native/verify_payload.py --git-ref 86eb2503d75e0cf43aecef252195c869969a54e0
```

Kotlin 2.0.21, KSP 2.0.21-1.0.28, and Room 2.7.2 are aligned in the [version catalog](gradle/libs.versions.toml). KSP2 and Kotlin DAO generation are enabled, with Room's schema-directory configuration, so Windows project paths containing spaces work without moving the checkout. See the [official Room release notes](https://developer.android.com/jetpack/androidx/releases/room) for Kotlin 2.0 / KSP2 support. The tests cover command recovery, network waits, manual pauses, bulk queue actions, URL validation, and the Paused filter. On-device pause/resume and network-switch testing is still recommended.

## Storage and native-path safety notes

- Pause/cancel during file transfer closes the remote operation and retains the transfer journal. Retry resumes that transfer only. Do not manually clear staging files while a transfer is pending.
- FAT/SAF do not offer a portable atomic no-replace rename: the engine reserves a unique empty destination, verifies a private stage, commits only to the owned reservation, verifies again, journals completion, then deletes the source. A reserved/partially committed destination can be visible during copying. Verification costs extra reads/copies; speed is not guaranteed.
- Shizuku shell/root access is destination- and device-specific. It never elevates the app-UID yt-dlp process, so direct custom-command output cannot rely on Shizuku privileges.
- FFmpeg executables remain in the APK native-library directory; extracted shared libraries remain in app-private `noBackupFiles`. `$ORIGIN` fixes sibling-library resolution, while the exact downloader `LD_LIBRARY_PATH` connects those two locations. No executable code, symbols, dependency names or codecs were removed by the path patch.
- A few pre-existing optional archive aliases/dependencies are outside FFmpeg/FFprobe's startup graph. They are preserved and explicitly audited rather than removed or fabricated; see [native-path notes](tools/native/README.md). Real-device storage, permissions, linker namespaces and optional codec behavior still require on-device testing.

## License

See [LICENSE](./LICENSE).
