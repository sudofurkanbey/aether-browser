# Aether Browser

Aether is an Android browser built with Flutter and Kotlin. It combines Android WebView with a local loopback proxy, DNS over HTTPS (DoH), optional Android VPN service, media downloads, an encrypted vault, bookmarks, and a reading list. The interface is available in English and Turkish.

## Privacy and security

Aether does not provide a remote VPN server or conceal your public IP address. The optional Android VPN service uses a local tunnel; websites, your network provider, DNS providers, and other services can still receive information about connections. DoH sends DNS queries to the selected provider. Address-bar suggestions in normal tabs send the entered text to Google's suggestion service.

Normal browsing stores tabs, frequent domains, settings, bookmarks, and reading-list entries locally. The security shield filters built-in tracker, ad, analytics, and crypto-miner domains and keeps a bounded in-memory list of recent events. Downloaded files and explicitly saved data can persist. Private tabs are excluded from saved tabs, frequent-domain tracking, and tab previews, require WebView profile support with third-party cookies disabled, wipe profile cookies/web storage before profile deletion on close, and enable `FLAG_SECURE` (and Recents screenshot blocking on Android 13+) while open (as does the Private Vault folder). Deletion and isolation have not been verified across all devices. Private browsing does not make activity anonymous.

The vault encrypts media files and thumbnails with per-file AES-256-GCM keys (Format v2) sealed by an RSA-2048 OAEP keypair, allowing deposits (such as Android Share Sheet imports and private-tab downloads) to write ciphertext even while the vault is locked. The RSA private key is encrypted with the vault Data Encryption Key (DEK): when PIN protection is enabled, the DEK is wrapped with a key derived via PBKDF2-HMAC-SHA256 from the user's PIN (and optionally a `BIOMETRIC_STRONG` Android Keystore cipher bound to `BiometricPrompt.CryptoObject` and invalidated on biometric enrollment changes); when PIN protection is off, the DEK is wrapped with an Android Keystore AES key. Locking or backgrounding clears the in-memory DEK and private key, and cold start / shutdown cleans up temporary `vault_preview`, `vault_staging`, and `wv_downloads` cache directories. Legacy Format v1 vault files are transparently migrated to Format v2 upon unlock. Hardware Keystore backing still depends on the device; do not treat the vault as a substitute for full device security.

WebView disables file and content access, denies WebRTC/camera/mic/geolocation permission requests, blocks mixed content and third-party cookies, cancels SSL errors, authenticates internal JS bridge calls with a per-tab cryptographic nonce, verifies widget VPN toggle broadcasts with an app-private token, ignores `FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY` external intents, and blocks loopback/private-IP requests in `WebViewClient` as well as the local proxy. Network filtering and private-address checks reduce exposure, but they are not a guarantee that every malicious site, request, or leak will be blocked. Security review and testing are ongoing.

## Features

- Browser tabs, customizable quick access, SQLite bookmarks and reading list, find in page, desktop user agent, and reader mode.
- Local DNS and connection handling with configurable DoH and DPI fragmentation; effectiveness depends on the network and WebView support.
- Media detection and downloads, including HLS handling, pause/resume where supported, and Android media remuxing where compatible.
- Encrypted private vault, optional PIN and biometric access, and local media player.
- Android Quick Settings tile and home screen widget for the optional local VPN service.

Media probes and downloads require the local proxy and do not forward captured authorization headers. Some authenticated media and servers that redirect probes may therefore be unavailable. Private-tab downloads do not use the normal profile's cookies and are automatically routed encrypted into the private vault (rather than public Downloads); explicitly downloaded vault files can remain until deleted from the vault.

## Performance

No reproducible device benchmarks are currently published for idle memory, memory with multiple tabs, cold start, or low-end devices. Smooth rendering, process survival, bandwidth, and memory consumption vary with the device, Android/WebView versions, pages, and network. Android may terminate either application process under memory pressure.

For a reproducible report, record the commit, build variant, APK ABI, device model and RAM, Android and WebView versions, battery/thermal state, network, test pages, tab count, and number of runs. Report medians and ranges. Measure a release APK with `stat -c '%s' path/to/app-release.apk`; measure app and tunnel processes using `adb shell dumpsys meminfo com.aether.browser` and `adb shell dumpsys meminfo com.aether.browser:tunnel`; use repeated `adb shell am force-stop com.aether.browser` followed by `adb shell am start -W -n com.aether.browser/.MainActivity` for cold-start timings. Capture the conditions and whether the tunnel is enabled for every measurement. Confirm actual process names with `adb shell pidof` or `adb shell ps -A` first.

## Build from source

Requirements: Flutter SDK with Dart `>=3.0.0 <4.0.0`, Android SDK, and JDK 17.

```bash
flutter pub get
flutter analyze --no-fatal-infos lib
flutter build apk --debug
flutter build apk --release
```

Configure `android/key.properties` with a release signing key before distributing a release. When release credentials are absent, the release build is unsigned. Keep keystores and credentials outside version control.

## Code layout

- `lib/`: Flutter browser shell and screens.
- `android/app/src/main/kotlin/com/aether/browser/MainActivity.kt`: Android and Flutter bridge, WebView and tab lifecycle.
- `core/network/`: local proxy, DoH, and Android VPN service.
- `core/security/`: WebView configuration and filtering.
- `core/downloader/`: downloads, media processing, and vault.
- `core/storage/`: local SQLite persistence.

## License

[MIT](LICENSE)
