<p align="center">
  <img src="docs/brand/myspoti-logo-512.png" alt="Myspoti-ex" width="96" height="96">
</p>

<h1 align="center">Myspoti-ex (SPOTIFY_ANDROID)</h1>

<p align="center">
  <strong>Myspoti Android fork with Haneum/Namuwiki Hangul readings, offline pronunciation fallback, and YouTube mixed playlists</strong>
</p>

<p align="center">
  <a href="https://github.com/ForUltraplayer/SPOTIFY_ANDROID/releases/latest"><img src="https://img.shields.io/github/v/release/ForUltraplayer/SPOTIFY_ANDROID?label=Release&color=22c55e" alt="Latest Release"></a>
  <img src="https://img.shields.io/badge/Platform-Android%2010%2B-3DDC84" alt="Android 10+">
  <img src="https://img.shields.io/badge/Language-Kotlin-7F52FF" alt="Kotlin">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue" alt="GPL-3.0 License"></a>
</p>

<p align="center">
  <a href="README.md">한국어</a> · English<br>
  <a href="#highlights">Highlights</a> ·
  <a href="#installation">Installation</a> ·
  <a href="#updates-and-login">Updates &amp; Login</a> ·
  <a href="#reference">Reference</a> ·
  <a href="#building-from-source">Build</a> ·
  <a href="#disclaimer">Disclaimer</a> ·
  <a href="#origin-and-license">License</a>
</p>

---

A fork of the Android Spotify client [Myspoti](https://github.com/kota-zo/myspoti) (GPL-3.0) that displays Korean (Hangul) pronunciation beneath Japanese song lyrics. Everything runs standalone in the app with no PC or external server required. Current stable version: **`2.4.1-hangul.7`**.

See [SPOTIFY_PC](https://github.com/ForUltraplayer/SPOTIFY_PC) for the Windows desktop companion and [README_UPSTREAM.md](README_UPSTREAM.md) for Myspoti's original features.

<p align="center">
  <img src="docs/screenshots/banner.jpg" alt="Myspoti base UI (home, player, artist, album)" width="100%">
</p>
<p align="center">
  <sub>Upstream Myspoti base UI preview. In this fork, Hangul pronunciation appears directly under each Japanese line in the lyrics view.</sub>
</p>

> [!WARNING]
> **Unofficial hobby project**: Maintenance and updates are not guaranteed. It retains Myspoti's ad-blocking and download-source extensions, which conflict with Spotify's Terms of Use—please read the [Disclaimer](#disclaimer) before using it.

## Highlights

- **Haneum & Namuwiki line-by-line matching**: Aligns online Hangul pronunciation with lyrics only when 85%+ of Japanese lines match. Caches matched sources for instant repeat playback, falls back to stripping `feat.` / lead artist / cover suffixes, and retries failed lookups up to 3 times (2 s apart).
- **On-device offline pronunciation fallback**: Converts missing lines with an on-device dictionary (off by default), following Haneum/Namuwiki conventions (long vowels dropped, `っ` as final `ㅅ`, `ん` as final `ㄴ`).
- **Per-song lyric sync & title copy**: Adjust timing in **가사 싱크 조절** (0.25 s and 1 s steps, ±60 s) from the lyrics menu, and long-press the song title in the lyrics view to copy it.
- **YouTube mixed playlists**: Mix YouTube and YouTube Music links into Spotify playlists or phone lists, edit the order locally on-device, and export/import lists as JSON files.
- **Standalone install & free accounts**: Installs as a separate package (`app.myspoti.hangul`, launcher name **Myspoti-ex**) on Android 10+. Works with free Spotify accounts and follows the phone's language (12 languages).

## Installation

1. Download and open `Myspoti-Hangul-2.4.1-hangul.7.apk` from [GitHub Releases](https://github.com/ForUltraplayer/SPOTIFY_ANDROID/releases/tag/v2.4.1-hangul.7). Allow app installs if Android prompts you. (Optional: verify integrity against `SHA256SUMS.txt` in the same release.)
2. Sign in with **Log in with Spotify**.
3. Play a song and open the lyrics view to see Hangul pronunciation beneath each Japanese line.

## Updates and Login

### Updates

- **`hangul.9` and later**: The app checks for new stable releases and prompts you to update.
- **`hangul.5` and earlier**: Download and install the `2.4.1-hangul.7` APK once over the existing app (no need to uninstall). Future updates will then be announced in-app.

Builds up to `hangul.5` only check pre-releases, so they cannot detect `hangul.9` or later published as regular releases.

### Login

> [!TIP]
> If social login fails, sign in with **email + Spotify password**.

- Google login has failed in testing. Apple and Facebook are untested.
- Use your **Spotify account password**, not your Google or Apple password. You can set one on the [Spotify password reset page](https://www.spotify.com/password-reset/).
- If you used Apple's Hide My Email, sign in with the relay email address Apple generated.
- Facebook login works only for accounts that are already linked.

## Reference

<details>
<summary><strong>YouTube links &amp; mixed playlists</strong></summary>

**Adding a link**

- Spotify playlist page `+` → **YouTube 링크 추가** (Add YouTube link)
- Playlist `⋮` menu → **YouTube 링크 추가**
- Library `+` → **YouTube 링크 추가** (pick a phone list or a Spotify playlist)
- Phone list `⋮` menu → **YouTube 링크 추가**

Paste a YouTube or YouTube Music address. The optional lyric-search title and artist are used to look up lyrics; when left blank, the video title and channel are used. For cover videos, entering the original title and artist finds lyrics more reliably. Private or removed videos are reported when added.

**Order and playback**

- YouTube links and phone files appear alongside Spotify tracks as one unified list, starting after the Spotify tracks.
- Use the sort menu (`⇅`) → **순서 직접 편집 (이 기기)** (edit order on this device) with up/down buttons, and **Spotify 순서로** to restore Spotify's order.
- Custom order stays on this phone only. Playlist order on Spotify's servers never changes, even when reordering only Spotify tracks.
- YouTube plays audio only (no video). Next, Previous, shuffle, and repeat follow the on-screen order.
- A local file in a playlist plays from this phone when present, and is skipped otherwise.
- When offline or with **데이터 절약** (data saver) enabled on mobile data, only downloaded tracks and phone files play in on-screen order; non-downloaded Spotify tracks and YouTube links are skipped. Connectivity is checked when playback starts, so tap a track again after network changes.
- Swipe an item left to remove it from the list.

**List files**

- Phone list `⋮` → **파일로 내보내기** saves a JSON file; Library `+` → **목록 파일 가져오기** creates a new list without overwriting existing ones.
- On another phone, only YouTube links play; phone file paths point to the original device's storage.

</details>

<details>
<summary><strong>Known issues</strong></summary>

- Songs without online Hangul pronunciation will not display any.
- Automatic pronunciation may differ from how kanji are actually sung.
- Google login may fail (see [Login](#login) above).
- YouTube links and custom mixed order stay on this phone only; they do not appear on other devices or in the official Spotify app.
- Sign-in-required or age-restricted videos may not play. YouTube audio quality is independent of Spotify's quality setting.
- After network access is blocked and restored, a Spotify track may pause right after starting or fail to start. Press play once more if paused, or restart the app if it will not start. Real airplane mode has not been tested.
- Navigating mixed playlists via Bluetooth or lock-screen controls has not been tested separately.

</details>

## Building from Source

Requires JDK 17 and Android SDK 37.

```powershell
.\build-hangul.ps1 -JavaHome 'path to JDK' -AndroidSdk 'path to Android SDK'
```

Release builds require signing config (`MYSPOTI_KEYSTORE`, `MYSPOTI_KEYSTORE_PASSWORD`, `MYSPOTI_KEY_ALIAS`, `MYSPOTI_KEY_PASSWORD` environment variables or a signing properties file). The version is defined in `release.json`.

| Path | Role |
|---|---|
| `base/` | Myspoti source + Hangul pronunciation modifications |
| `base/app/.../data/api/HangulReadingEngine.java` | Source lookup and matching |
| `base/app/.../data/api/HangulReadings.kt` | App integration and caching |
| `build-hangul.ps1` | Release APK build |

See [upstream maintenance](docs/MAINTENANCE.md) (Korean) for release detection, isolated merge candidates, and verified promotion. Package/signing contract changes and unresolved conflicts block promotion.

## Disclaimer

- This is an unofficial hobby project, provided as is without any warranty. Maintenance, updates, and issue replies happen when time allows and may stop without notice. Spotify changes can break features at any time.
- This project is not affiliated with, endorsed by, or sponsored by Spotify AB. Spotify is a trademark of Spotify AB.
- The ad-blocking and download-source extensions of the original Myspoti are retained as is. Blocking ads violates the [Spotify Terms of Use](https://www.spotify.com/us/legal/end-user-agreement/), and Spotify may restrict accounts that do so. Use it at your own risk.
- Lyrics and Hangul readings belong to their respective rights holders. This project does not distribute lyrics; they are only looked up and cached on your own device.
- YouTube playback is subject to the YouTube Terms of Service.
- Parts will be taken down upon request from a rights holder. Please reach out via [Issues](https://github.com/ForUltraplayer/SPOTIFY_ANDROID/issues).

## Origin and License

Licensed under [GPL-3.0](LICENSE), matching upstream [Myspoti](https://github.com/kota-zo/myspoti). Third-party notices—including Kuromoji 0.9.0 (IPADIC), jsoup, Beat This!, ONNX Runtime, Spotui, and BitChord—are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and [README_UPSTREAM.md](README_UPSTREAM.md).
