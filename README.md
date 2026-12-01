# Aether Browser

**Aether Browser** is a lightweight, privacy-first Android browser and local censorship-bypass engine built with **Flutter** and **Native Android (Kotlin)**. Engineered specifically to run smoothly without frame drops or aggressive OS process kills on budget and mid-range Android devices, Aether pairs an editorial Obsidian & Warm Bone interface with hardened WebView isolation, a zero-permission media/HLS downloader, an `AES-256-GCM` hardware-backed private vault, a built-in gesture cinema player, and bilingual **English (default) & Turkish** support.

---

## Important Clarification: Aether Is NOT a VPN

Aether does **not** connect to remote VPN servers, does **not** route your traffic through third-party proxies, does **not** hide or change your public IP address, and has **zero servers, zero accounts, and zero logs**.

Instead, Aether bypasses DNS poisoning and SNI-based Deep Packet Inspection (DPI) **100% locally on your device**:

1. **In-App Loopback Bypass (`LocalDpiProxyServer` + `ProxyController`)**: Binds an ephemeral `127.0.0.1` loopback proxy with RFC 8484 DNS-over-HTTPS (`DohResolver`) and TLS `ClientHello` / HTTP `Host` packet fragmentation (`TCP_NODELAY`) for WebView browsing and downloads—without creating a TUN interface.
2. **Optional System-Wide On-Device Protection (`AetherVpnService` + `AetherTunEngine`, `:tunnel` process)**: Uses Android's `VpnService` local TUN API strictly on-device so other installed apps also benefit from encrypted DoH (Cloudflare `1.1.1.1`, Quad9 `9.9.9.9`, Google `8.8.8.8`), QUIC-to-TCP fallback, and local SNI packet splitting. Outbound sockets connect **directly from your device** to destination servers—never through an external VPN server.

---

## Download APK

Pre-built release APKs are published on the [GitHub Releases](https://github.com/sudofurkanbey/aether-browser/releases) page.

---

## Key Features

- **100% On-Device DPI Fragmentation & DoH**: Bypass ISP DNS hijacking and TLS SNI inspection locally (`adaptive_sni`, `aggressive_micro`, `passive_doh` modes) with Quick Settings Tile and Home Screen Widget support.
- **Resilient Zero-Permission Media & HLS Downloader (`ScopedDownloadManager` + `HlsMp4Remuxer`)**:
  - Sniffs `.mp4`, `.webm`, `.m3u8` (including master playlists, disguised manifests, `AES-128` encrypted segments, and fMP4 `#EXT-X-MAP`), and JSON media endpoints.
  - Supports instant **Cancel**, **Pause / Resume** (HTTP `Range: bytes=N-` and HLS segment-level resume on interrupted downloads), and **lossless `.ts` → `.mp4` remuxing** via Android's built-in `MediaExtractor` + `MediaMuxer` (zero FFmpeg bloat, with automatic `.ts` fallback for incompatible streams).
  - Proxy-first fetch profiles with automatic header adaptation, multi-chunk HTTP range recovery, and in-page Chromium WebView fallback (`AES-CBC` WebCrypto + `fetchSmart` retry).
  - Writes directly to `MediaStore.Downloads` (`Download/Aether/`) with **zero storage permissions requested**.
- **Hardware-Backed Encrypted Vault (`AetherVaultManager`)**:
  - Dedicated **Normal** (public `Download/Aether/`) and **Private Vault** folders with visual thumbnail grids.
  - Private files and their thumbnails (`.thumb`) are encrypted with `AndroidKeyStore` **AES-256-GCM** inside app-private `.nomedia` storage, invisible to Android MediaStore/Gallery.
  - Optional **PBKDF2-HMAC-SHA256** (120,000 iterations) PIN lock with brute-force lockout protection, **Biometric Unlock (`BiometricPrompt` — fingerprint/face)**, configurable **background auto-lock timeout** (`Immediate`, `1 min`, `5 min`, `Off`), and **Android Share Sheet import** (`Share -> Aether Secret Vault` for `image/*` & `video/*` with zero storage permissions).
- **Everyday Browser Experience & Incognito Isolation**:
  - Customizable SQLite **Popular Sites** (add, remove, drag-to-reorder, restore defaults) & **Reading List**.
  - **Private / Incognito Tabs** using `androidx.webkit` `ProfileStore` isolation (zero history/domain tracking and zero RAM tab preview snapshots).
  - Floating **Find in Page** bar with live match counter & prev/next navigation, **Desktop Site Mode** (preserving hardened Chrome 128 User-Agent), dark **Obsidian & Warm Bone Reader Mode**, and proper **Android system back-button** in-app navigation (with double-back exit guard on home).
- **Unified Cinema Player (In-Site & Local Downloads)**:
  - Built-in native hardware `MediaPlayer` + `TextureView` (`AetherLocalVideoPlayer`) and full-screen HTML5 Cinema bridge.
  - Tactile gesture resistance (dead-zone protection + edge exclusion) to prevent accidental changes: double-tap `±10s` seek, left/right damped vertical swipe for brightness & volume, horizontal swipe-hold speed boost (`1.5x–3.0x`), and long-press `2.0x`.
- **Bilingual Interface (`English` & `Türkçe`)**:
  - Launches in **English** by default with instant switching between **English** and **Türkçe** in **Settings**.
- **Zero-Trust WebView & Network Security (`MalwareShieldEngine`)**:
  - Host/socket-level tracker, ad network, and cryptominer blocking + drive-by `.apk`/`.dex`/`.sh` download quarantine.
  - Hardened WebView (`allowFileAccess = false`, `allowContentAccess = false`, `MIXED_CONTENT_NEVER_ALLOW`, third-party cookies disabled, explicit `onReceivedSslError` cancellation, WebRTC ICE sanitization).
  - SSRF protection blocking private/loopback/CGNAT/metadata IPs on both the loopback proxy and DoH resolver, strict canonical path validation, lockscreen Quick Tile protection, and `data_extraction_rules.xml` disabling cloud backup/transfer of private data.
- **ACID SQLite Local Persistence (`AetherLocalStore`)**: Stores open tabs, inactive-tab auto-close policies, frequent domains, language, and browser preferences reliably on disk.

---

## Architecture Overview

- `lib/` — Flutter UI (`Obsidian & Warm Bone` design system):
  - `lib/main.dart` — Browser shell, multi-tab omnibox with fast autocomplete, floating Find-in-Page bar, anchored floating card long-press menu, web cinema overlay, and system back navigation.
  - `lib/ui/aether_i18n.dart` — Lightweight reactive EN/TR localization helper.
  - `lib/ui/aether_downloads_screen.dart` — Dual-folder visual media card grid, Vault PIN + Biometric lock & auto-lock UI, pause/resume/cancel download controls, and move/export workflow.
  - `lib/ui/aether_local_player_screen.dart` — Built-in video player & zoomable image viewer for Normal and Vault media.
  - `lib/ui/aether_tabs_screen.dart` & `lib/ui/aether_settings_screen.dart` — Swipe-to-close static-snapshot + Private tab grid and language/DPI/DoH/shield settings.
- `android/app/src/main/kotlin/com/aether/browser/`:
  - `MainActivity.kt` — `FlutterFragmentActivity` PlatformView bridges (`webview`, `local_player`), `BiometricPrompt` + background auto-lock lifecycle, `VaultShareActivity` Share Sheet handler, MethodChannel API, and hardened `@JavascriptInterface`.
  - `core/network/` — `LocalDpiProxyServer.kt`, `DohResolver.kt`, `DpiPacketSplitter.kt`, `AetherVpnService.kt`, `AetherTunEngine.kt`, `AetherTunnelState.kt`, `AetherVpnTileService.kt`, `AetherVpnWidgetProvider.kt`.
  - `core/security/` — `MalwareShieldEngine.kt`.
  - `core/downloader/` — `MediaSnifferEngine.kt`, `ScopedDownloadManager.kt`, `HlsMp4Remuxer.kt`, `AetherVaultManager.kt`.
  - `core/player/` — `AetherLocalVideoPlayer.kt`.
  - `core/storage/` — `AetherLocalStore.kt`.

---

## Build from Source

### Prerequisites
- Flutter SDK (`>= 3.0.0 < 4.0.0` Dart SDK)
- Android SDK & JDK 17

### Steps
```bash
flutter pub get
flutter analyze --no-fatal-infos lib
flutter build apk --debug
# Or for release builds, configure android/key.properties locally (gitignored) and run:
# flutter build apk --release
```

### Security Disclosure & Signing Hygiene
- Release keystores (`*.jks`, `*.keystore`, `key.properties`), SDK paths (`local.properties`), and local runtime databases (`*.db`) are excluded via `.gitignore`.
- Debug fallback signing in `android/app/build.gradle.kts` is used strictly when `android/key.properties` is absent for local open-source compilation.

---

## License

Licensed under the [MIT License](LICENSE).
