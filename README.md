<p align="center">
  <img src="docs/assets/logo-512.png" alt="turnedoff logo" width="112" height="112" />
</p>

<h1 align="center">turnedoff</h1>

<p align="center">
  <strong>Offline-first AI news &amp; knowledge assistant for Android.</strong><br/>
  Sync recent news while online. Ask AI anything with zero internet connection.
</p>

<p align="center">
  <a href="https://sanplawir.github.io/turnedoff/"><strong>Download Website</strong></a> ·
  <a href="https://github.com/sanplawir/turnedoff/releases/download/v1.9.1/turnedoff-arm64.apk"><strong>Direct APK Download (v1.9.1 · 23.97 MB)</strong></a> ·
  <a href="SECURITY.md"><strong>Security Policy</strong></a>
</p>

---

## Key Features

- **Neural + Mobile Offline JARVIS Voice & Natural Device Control:**
  - **24/7 Continuous Warm `AudioRecord`:** Supports the modern 68 MB **Sherpa-ONNX Streaming Zipformer2 English** neural engine (plus the 41 MB **Vosk** fallback). Wakes on `"Jarvis Assemble"`, greets you aloud with synchronized subtitles (`"JARVIS online. Listening."`), and streams real-time dictation offline and online—including synchronized mic handoff in the in-app **Ask** tab.
  - **Dual-Mode Intent Router & Cross-App UI Automation (`JarvisIntentDispatcher` + `AppAutomationEngine` + `AppUiMemoryStore`):** Automatically keeps casual/informational questions in pure Q&A memory (zero `ACTION:` prompt tags or leaks), while automatically switching JARVIS memory to **Device Control** whenever you give an instruction. Supports natural commands (`"set an alarm for 7 in the morning"`, `"open Spotify"`, `"turn on flashlight"`, `"pause music"`, `"open Wi-Fi settings"`) AND secure cross-app UI control via optional `JarvisAccessibilityService` (`"find in notes app the title \"steam app\" and open it"`, `"open settings and tap battery"`, `"take a note buy milk"`)—learning each app's structural control IDs while strictly blocking passwords, payment/banking screens, package installers, and destructive buttons.
- **Automatic On-Device Model Detection:** Automatically scans app storage, Downloads, Documents, and MediaStore for existing `.task` / `.bin` / `.litertlm` LLM models (plus a Scoped-Storage-safe folder scanner) and auto-activates your best local model without requiring re-downloads.
- **Unrestricted Q&A + Instant Math & Auto-Learning Vault:**
  - Deterministic zero-hallucination local math (`1 + 1`, percentages, `sqrt`), local clock/date, and greetings out of the box.
  - When online, automatically fetches clean HTTPS knowledge from **Wikipedia**, **DuckDuckGo Instant Answers**, and **Google News RSS** and permanently saves it into your local SQLite FTS5 vault for offline recall later.
  - Paste any HTTPS RSS/Atom feed **or** regular webpage URL into the Offline Knowledge Vault—turnedoff auto-discovers RSS feeds or saves the webpage text directly for offline reading and JARVIS Q&A.
  - Download **Qwen 2.5 (0.5B or 1.5B)** or auto-detect/import any `.task`/`.bin` MediaPipe LLM in the **Models** tab for unrestricted independent offline thinking across coding, science, writing, and everyday chat—while transparently flagging offline status & offering **Queue for Next Sync** on breaking/live topics.
- **Smart Online Auto-Sync:** Automatically fetches clean article text over HTTPS via Android `WorkManager` from curated World, Tech, Science, Business, and Sports RSS/Atom feeds—plus custom HTTPS feeds—with Wi-Fi-only toggle, sync intervals (`2h`/`6h`/`12h`/`24h`/`Manual`), and auto-expiry (`7`/`14`/`30` days).
- **True Offline AI Chat & Search (On-Device RAG):**
  - Fast local **SQLite FTS5** search with BM25 + title + recency ranking.
  - **Dual-Mode Offline Engine:** Works instantly out of the box with the built-in zero-download **Instant Offline RAG Engine**, and supports **Google MediaPipe GenAI (`LlmInference`)** on-device generative LLMs (download curated open-weight LiteRT `.task` models like Qwen 2.5 0.5B/1.5B over Wi-Fi, or auto-detect/import any local `.task`/`.bin` model).
  - **Cited Sources & Anti-Hallucination:** Every answer links to the exact locally saved headline, source, and timestamp—and never makes up facts when no synced articles match.
- **"Ask Now, Fetch Later" Queue:** Queue unanswered questions while offline; `WorkManager` automatically fetches fresh coverage when signal returns and notifies you.
- **Ad-Free Offline Reader:** Tap any citation or cached article to read cleanly offline.
- **Automatic In-App Self-Updater:** Checks [`https://sanplawir.github.io/turnedoff/version.json`](https://sanplawir.github.io/turnedoff/version.json) over HTTPS on app launch, shows an immediate update popup, downloads & **SHA-256 verifies** the new APK inside the app, and launches the Android installer so you can update and restart seamlessly.

## Optimization & Size Breakdown

The signed release APK (`turnedoff-arm64.apk`) is optimized to **23.97 MB** (`25,138,382` bytes) with zero bloat:
- R8 code minification + resource shrinking + resource optimization enabled.
- Single `classes.dex` using native `SQLiteOpenHelper` + FTS5 and custom vector Compose icons (no heavy ORM or icon-pack bloat).
- Single `arm64-v8a` ABI filter with compressed JNI packaging (`libllm_inference_engine_jni.so` `9.78 MB` + `libsherpa-onnx-jni.so` `8.88 MB` + `libvosk.so` `3.11 MB` + `libjnidispatch.so` `42 KB`).

## Release Verification (v1.9.1)

- **File:** `turnedoff-arm64.apk`
- **SHA-256:** `38403cfea6aeb17a171bfc010c5286db14fd39d0307485f692aebd83e9ebd3e1`
- **Signing:** 4096-bit RSA, APK Signature Scheme v2 + v3

## Security & Privacy

- `cleartextTrafficPermitted="false"` enforced in `network_security_config.xml`.
- SSRF & protocol validation (`UrlSecurityValidator`) blocks `http://`, `file://`, loopback, and RFC 1918 private IPs on custom feeds, redirects, model downloads, and update manifests.
- XXE-hardened SAX XML parser with empty `EntityResolver`.
- `android:allowBackup="false"` and strict `data_extraction_rules.xml` keep chats and cached articles strictly on-device.
- Hardened GitHub Pages download site with strict Content-Security-Policy (`default-src 'self'`, zero inline scripts, zero third-party trackers).

## Building from Source

Requirements: JDK 21, Android SDK (compileSdk 36, minSdk 26).

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

For a signed release build, create a local `keystore.properties` (excluded via `.gitignore`) with `storeFile`, `storePassword`, `keyAlias`, and `keyPassword`, then run:

```bash
./gradlew :app:assembleRelease
```

## Shipping Future Updates (Triggers In-App Update Popup & Notification)

1. Increment `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Build and sign `turnedoff-arm64.apk`, upload it to a new GitHub Release tag (e.g. `v1.1.0`).
3. Update `docs/version.json` with the new `versionCode`, `versionName`, `releaseNotes`, `downloadUrl`, and `sha256`, then push to `main`.

## License

MIT License — see [LICENSE](LICENSE).
