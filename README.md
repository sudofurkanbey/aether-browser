# Aether Browser

Aether is an Android browser built with Flutter and Kotlin. It combines Android WebView with a local loopback proxy, DNS over HTTPS (DoH), optional Android VPN service, media downloads, an encrypted vault, bookmarks, and a reading list. The interface is available in English and Turkish.

## Privacy and security

Aether does not provide a remote VPN server or conceal your public IP address. The optional Android VPN service uses a local tunnel; websites, your network provider, DNS providers, and other services can still receive information about connections. DoH sends DNS queries to the selected provider. Address-bar suggestions in normal tabs send the entered text to Google's suggestion service.

Normal browsing stores tabs, frequent domains, settings, bookmarks, and reading-list entries locally. The security shield keeps a bounded in-memory list of recent events. Downloaded files and explicitly saved data can persist. Private tabs are excluded from saved tabs, frequent-domain tracking, and tab previews. Private tabs require WebView profile support and use separate site storage. Deletion and isolation have not been verified across devices. Private browsing does not make activity anonymous.

The vault uses AES-256-GCM with an Android Keystore key. Hardware backing depends on the device. Its optional PIN and biometric controls gate access in the application; the key is not configured to require user authentication for each cryptographic operation. Do not treat the PIN as an independent encryption key or the vault as a substitute for a device lock.

WebView disables file and content access, blocks mixed content and third-party cookies, and cancels SSL errors. Network filtering and private-address checks are present, but they are not a guarantee that every malicious site, request, or leak will be blocked. Security review and testing are ongoing.

## Features

- Browser tabs, customizable quick access, SQLite bookmarks and reading list, find in page, desktop user agent, and reader mode.
- Local DNS and connection handling with configurable DoH and DPI fragmentation; effectiveness depends on the network and WebView support.
- Media detection and downloads, including HLS handling, pause/resume where supported, and Android media remuxing where compatible.
- Encrypted private vault, optional PIN and biometric access, and local media player.
- Android Quick Settings tile and home screen widget for the optional local VPN service.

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
