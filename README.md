<p align="center">
  <img src="docs/brand/myspoti-logo-512.png" alt="Myspoti-ex" width="96" height="96">
</p>

<h1 align="center">Myspoti-ex (SPOTIFY_ANDROID)</h1>

<p align="center">
  <strong>한음 · 나무위키 한글 발음과 오프라인 사전 변환, YouTube 혼합 목록을 더한 Android용 Myspoti 포크</strong>
</p>

<p align="center">
  <a href="https://github.com/ForUltraplayer/SPOTIFY_ANDROID/releases/latest"><img src="https://img.shields.io/github/v/release/ForUltraplayer/SPOTIFY_ANDROID?label=Release&color=22c55e" alt="Latest Release"></a>
  <img src="https://img.shields.io/badge/Platform-Android%2010%2B-3DDC84" alt="Android 10+">
  <img src="https://img.shields.io/badge/Language-Kotlin-7F52FF" alt="Kotlin">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-GPL--3.0-blue" alt="GPL-3.0 License"></a>
</p>

<p align="center">
  한국어 · <a href="README.en.md">English</a><br>
  <a href="#특징">특징</a> ·
  <a href="#설치">설치</a> ·
  <a href="#업데이트-및-로그인">업데이트 · 로그인</a> ·
  <a href="#세부-레퍼런스">세부 레퍼런스</a> ·
  <a href="#소스에서-빌드">빌드</a> ·
  <a href="#면책">면책</a> ·
  <a href="#원본-및-라이선스">라이선스</a>
</p>

---

안드로이드 Spotify 앱 [Myspoti](https://github.com/kota-zo/myspoti)(GPL-3.0)를 기반으로, 일본어 노래의 한글 발음을 가사 줄 단위로 함께 보여 주는 버전입니다. PC나 별도 서버 없이 앱 하나로 동작하며, 현재 정식 버전은 **`2.4.1-hangul.7`**입니다.

Windows용 데스크톱 버전은 [SPOTIFY_PC](https://github.com/ForUltraplayer/SPOTIFY_PC)에서, 원본 Myspoti의 기본 기능은 [원본 README](README_UPSTREAM.md)에서 확인할 수 있습니다.

<p align="center">
  <img src="docs/screenshots/banner.jpg" alt="Myspoti 기본 화면 (홈, 플레이어, 아티스트, 앨범)" width="100%">
</p>
<p align="center">
  <sub>원본 Myspoti의 기본 화면 예시입니다. 이 포크에서는 가사 화면의 각 일본어 줄 아래에 한글 발음이 함께 표시됩니다.</sub>
</p>

> [!WARNING]
> **비공식 취미 프로젝트**: 유지보수와 업데이트를 보장하지 않습니다. 원본 Myspoti의 광고 차단 및 다운로드 확장 기능이 그대로 포함되어 있어 Spotify 이용 약관에 어긋날 수 있으므로, 사용 전 아래 [면책](#면책) 내용을 먼저 읽어 주세요.

## 특징

- **한음 · 나무위키 한글 발음 매칭**: 온라인 한글 발음 자료를 가사와 줄 단위로 맞추며, 일본어 줄의 85% 이상이 일치할 때만 적용합니다. 한 번 찾은 자료는 기억해 다음 재생 때 바로 표시하고, 못 찾으면 `feat.` 제거 · 대표 가수 · 커버곡 제목 정리로 재검색합니다(실패 시 2초 간격 최대 3회 재시도).
- **기기 내 오프라인 자동 발음**: 자료에 없는 줄을 기기 내 사전으로 변환합니다(기본 꺼짐). 장음 생략, `っ`→`ㅅ` 받침, `ん`→`ㄴ` 받침 등 한음 · 나무위키 표기 관례를 따릅니다.
- **가사 싱크 조절 · 제목 복사**: 가사 화면 메뉴의 **가사 싱크 조절**에서 곡별로 0.25초 · 1초 단위(±60초)로 싱크를 맞추고, 가사 화면에서 제목을 길게 눌러 복사할 수 있습니다.
- **YouTube 링크 혼합 목록**: YouTube · YouTube Music 주소를 Spotify 플레이리스트나 휴대폰 목록에 섞어 한 목록처럼 재생하고, 이 기기 안에서 순서를 직접 편집하거나 JSON 파일로 내보내고 가져올 수 있습니다.
- **독립 설치 · 무료 계정 지원**: 원본 Myspoti와 별도 패키지(`app.myspoti.hangul`)로 설치되며 홈 화면에는 **Myspoti-ex**로 표시됩니다. Android 10 이상에서 무료 Spotify 계정으로도 동작하며, 휴대폰 언어(12개 언어)를 따릅니다.

## 설치

1. [GitHub Releases](https://github.com/ForUltraplayer/SPOTIFY_ANDROID/releases/tag/v2.4.1-hangul.7)에서 `Myspoti-Hangul-2.4.1-hangul.7.apk`를 내려받아 엽니다. Android가 물어보면 앱 설치를 허용하세요. (선택: 같은 릴리스의 `SHA256SUMS.txt`로 파일 무결성을 확인할 수 있습니다.)
2. **Log in with Spotify**로 로그인합니다.
3. 곡을 재생하고 가사 화면을 열면 일본어 줄 아래에 한글 발음이 표시됩니다.

## 업데이트 및 로그인

### 업데이트

- **hangul.9 이후**: 앱이 새 정식 버전을 확인해 업데이트를 안내합니다.
- **hangul.5 이하**: 이번 한 번만 `2.4.1-hangul.7` APK를 받아 기존 앱 위에 그대로 덮어 설치하세요. 앱을 지울 필요는 없으며, 다음부터는 앱이 업데이트를 알려 줍니다.

`hangul.5`까지의 앱은 시험판(prerelease) 릴리스만 확인했기 때문에 정식 릴리스로 배포되는 `hangul.9` 이후 버전을 자동으로 안내하지 못합니다.

### 로그인

> [!TIP]
> 소셜 로그인이 되지 않으면 **이메일 + Spotify 비밀번호**로 로그인하세요.

- Google 로그인은 테스트 중 실패한 적이 있으며, Apple과 Facebook은 확인하지 않았습니다.
- 비밀번호는 Google · Apple 비밀번호가 아니라 **Spotify 계정 비밀번호**입니다. 아직 없다면 [비밀번호 재설정 페이지](https://www.spotify.com/password-reset/)에서 만들 수 있습니다.
- Apple 이메일 가리기를 썼다면 Apple이 생성한 중계 이메일로 로그인하세요.
- Facebook은 이미 Spotify와 연결된 계정만 사용할 수 있습니다.

## 세부 레퍼런스

<details>
<summary><strong>YouTube 링크와 혼합 목록</strong></summary>

**추가하기**

- Spotify 플레이리스트 화면의 `「+」` → **YouTube 링크 추가**
- 플레이리스트 `「⋮」` 메뉴 → **YouTube 링크 추가**
- 라이브러리 `「+」` → **YouTube 링크 추가** (휴대폰 목록이나 Spotify 플레이리스트 선택)
- 휴대폰 목록 `「⋮」` 메뉴 → **YouTube 링크 추가**

YouTube, YouTube Music 주소를 넣습니다. **가사 검색용 곡 제목**과 **가수**를 입력하면 그 정보로 가사를 찾고, 비워 두면 영상 제목과 채널명을 사용합니다. 커버 영상은 원곡 제목과 가수를 넣는 편이 가사를 잘 찾으며, 비공개이거나 삭제된 영상은 추가할 때 안내합니다.

**순서와 재생**

- YouTube 링크와 휴대폰 파일은 Spotify 곡 사이에 섞여 한 목록으로 보입니다. 처음에는 Spotify 곡 뒤에 붙습니다.
- 정렬 메뉴(`⇅`)의 **순서 직접 편집 (이 기기)**에서 위아래 버튼으로 순서를 옮기고, **Spotify 순서로**를 눌러 원래대로 되돌립니다.
- 순서는 이 휴대폰에만 저장됩니다. Spotify 서버의 플레이리스트 순서는 바뀌지 않으며, Spotify 곡끼리만 옮겨도 마찬가지입니다.
- YouTube는 영상 없이 소리만 재생합니다. 다음 곡 · 이전 곡 · 셔플 · 반복이 화면 순서를 따릅니다.
- 플레이리스트에 들어 있는 로컬 파일이 이 휴대폰에도 있으면 휴대폰 파일로 재생하고, 없으면 건너뜁니다.
- 인터넷이 끊겼거나 모바일 데이터에서 **데이터 절약**이 켜져 있으면 다운로드한 곡과 휴대폰 파일만 화면 순서대로 재생합니다. 다운로드하지 않은 Spotify 곡과 YouTube 링크는 건너뜁니다. 연결 상태는 재생을 시작할 때 확인하므로, 재생 중 연결이 바뀌면 곡을 다시 눌러야 반영됩니다.
- 항목을 왼쪽으로 밀면 목록에서 뺍니다.

**목록 파일**

- 휴대폰 목록 `「⋮」` → **파일로 내보내기**로 JSON 파일을 저장하고, 라이브러리 `「+」` → **목록 파일 가져오기**로 새 목록을 만듭니다. 기존 목록은 덮어쓰지 않습니다.
- 다른 휴대폰으로 가져가면 YouTube 링크만 재생됩니다. 휴대폰 파일은 원래 기기 안의 주소라서 재생되지 않습니다.

</details>

<details>
<summary><strong>알려진 문제</strong></summary>

- 한글 발음 자료가 없는 곡은 표시되지 않습니다.
- 자동 발음은 실제 노래의 한자 읽기와 다를 수 있습니다.
- Google 로그인이 되지 않을 수 있습니다(위 [로그인](#로그인) 참고).
- YouTube 링크와 혼합 순서는 이 휴대폰에만 저장됩니다. 다른 기기나 Spotify 공식 앱에는 보이지 않습니다.
- 로그인이 필요한 영상이나 연령 제한 영상은 재생되지 않을 수 있습니다. YouTube 음질은 Spotify 음질 설정과 무관합니다.
- 앱의 네트워크가 막혔다가 풀린 뒤 Spotify 곡이 재생 직후 멈추거나 시작되지 않을 수 있습니다. 멈추면 재생을 한 번 더 누르고, 시작되지 않으면 앱을 다시 시작하세요. 실제 비행기 모드에서는 확인하지 않았습니다.
- 블루투스 · 잠금 화면 버튼으로 혼합 목록을 오가는 동작은 따로 확인하지 않았습니다.

</details>

## 소스에서 빌드

JDK 17과 Android SDK 37이 필요합니다.

```powershell
.\build-hangul.ps1 -JavaHome 'JDK 경로' -AndroidSdk 'Android SDK 경로'
```

release 빌드에는 서명 설정(`MYSPOTI_KEYSTORE`, `MYSPOTI_KEYSTORE_PASSWORD`, `MYSPOTI_KEY_ALIAS`, `MYSPOTI_KEY_PASSWORD` 환경 변수 또는 서명 속성 파일)이 필요하며, 버전은 `release.json`에서 지정합니다.

| 경로 | 역할 |
|---|---|
| `base/` | Myspoti 소스 + 한글 발음 수정 |
| `base/app/.../data/api/HangulReadingEngine.java` | 발음 자료 조회, 원문 대조 |
| `base/app/.../data/api/HangulReadings.kt` | 앱 연결, 캐시 |
| `build-hangul.ps1` | release APK 빌드 |

원본 릴리스 감지, 별도 병합 후보 검사와 검증 후 반영 명령은 [원본 유지 관리](docs/MAINTENANCE.md)를 참고하세요. 앱 식별자와 서명 설정이 바뀌거나 충돌이 남으면 반영을 중단합니다.

## 면책

- 개인이 취미로 만든 비공식 프로젝트이며, 있는 그대로 제공하고 어떤 보증도 하지 않습니다. 유지보수, 업데이트, 문의 답변은 시간이 날 때 하며 예고 없이 멈출 수 있습니다. Spotify가 바뀌면 일부 기능이 언제든 동작하지 않을 수 있습니다.
- 이 프로젝트는 Spotify AB와 관련이 없으며 Spotify의 승인이나 보증을 받지 않았습니다. Spotify는 Spotify AB의 상표입니다.
- 원본 Myspoti의 광고 차단과 다운로드 확장 기능이 그대로 들어 있습니다. 광고 차단은 [Spotify 이용 약관](https://www.spotify.com/kr-ko/legal/end-user-agreement/)에 어긋나며 Spotify가 계정을 제한할 수 있습니다. 사용에 따른 책임은 사용자에게 있습니다.
- 가사와 한글 발음 자료의 권리는 각 권리자에게 있습니다. 이 프로젝트는 가사를 배포하지 않고 사용자의 기기에서만 조회하고 저장합니다.
- YouTube 재생에는 YouTube 이용 약관이 적용됩니다.
- 권리자가 요청하면 해당 부분을 내립니다. [이슈](https://github.com/ForUltraplayer/SPOTIFY_ANDROID/issues)로 연락해 주세요.

## 원본 및 라이선스

원본 [Myspoti](https://github.com/kota-zo/myspoti)와 같은 [GPL-3.0](LICENSE) 라이선스를 따릅니다. Kuromoji 0.9.0(IPADIC), jsoup, Beat This!, ONNX Runtime, Spotui, BitChord 등 외부 구성 요소의 고지는 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)와 [원본 README](README_UPSTREAM.md)를 참고하세요.
