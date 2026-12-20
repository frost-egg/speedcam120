# 스피드 캠 (SpeedCam 120) — Native Android Camera2 High-Speed

안드로이드 네이티브 **Camera2 High-Speed API (`CameraConstrainedHighSpeedCaptureSession`)** 를 사용해 **120fps / 240fps** 실시간 카메라 프레임을 직접 분석하고, 하드웨어 나노초 타임스탬프(`Image.timestamp`)로 공의 구속(`km/h`)을 측정해 한국어 음성(TTS)으로 즉시 읽어주는 안드로이드 프로젝트입니다.

> **빌드 환경 안내**: 현재 실행 환경에는 JRE(Java 17 런타임)만 설치되어 있고 `javac`, Android SDK, Gradle이 없어 이곳에서 `.apk` 바이너리를 직접 컴파일하지 않았습니다. 대신 아래의 **GitHub Actions 무료 클라우드 빌드**를 통해 Android Studio 설치 없이도 몇 분 안에 실제 설치 가능한 `SpeedCam120.apk`를 바로 다운로드할 수 있도록 워크플로우(`.github/workflows/build-apk.yml`)를 포함해 두었습니다.

## 주요 기능

- **고속 카메라 자동 협상**: `StreamConfigurationMap.getHighSpeedVideoFpsRanges()`를 조회해 `240fps → 120fps → 60fps → 30fps` 우선순위로 자동 설정하며, 기기/조명 조건상 고속 YUV 세션이 거부되면 일반 세션(`60/30fps`)으로 자동 폴백합니다.
- **실시간 진단 HUD**: 상단에 현재 세션 모드(`HS`/`STD`), 실측 FPS, 목표 FPS, 해상도, 기기가 노출하는 지원 FPS 목록을 표시합니다.
- **초경량 Y-Plane(휘도) 분석**: RGB 변환 없이 `YUV_420_888`의 `planes[0]`(Y 채널)에서 `Zone 1`·`Zone 2` 영역만 Top-K 클러스터 에너지 차분을 계산합니다.
- **하드웨어 나노초 타임스탬프**: `Image.timestamp`(ns) 기반으로 `dt_sec = |t2 - t1| / 1e9`, `speed = (distance_m / dt_sec) * 3.6` 계산을 수행합니다.
- **드래그 가능한 Zone 1 / Zone 2**: 손가락으로 구간 위치를 자유롭게 이동할 수 있으며, `좌↔우`(세로 밴드) / `상↕하`(가로 밴드) 전환을 지원합니다.
- **즉시 한국어 TTS + 효과음**: 구간 1 감지 틱(`TONE_PROP_BEEP`), 측정 완료 차임(`TONE_PROP_ACK`), 한국어 `TextToSpeech` 구속 안내(`"92.4 킬로미터"`)를 제공합니다.

## 방법 1: Android Studio 없이 APK 바로 만들기 (GitHub Actions 권장)

1. GitHub(https://github.com)에서 **새 저장소(Repository)** 를 생성합니다. (Public 또는 Private 모두 가능)
2. 이 압축 파일(`SpeedCam120-Android.zip`)을 압축 해제한 **내부 파일 전체**(`.github/workflows/build-apk.yml` 포함)를 저장소에 업로드하고 `main` 브랜치에 push 합니다.
3. GitHub 저장소 상단의 **Actions** 탭으로 이동하면 `Build Debug APK` 워크플로우가 자동으로 실행됩니다.
4. 약 3~5분 후 빌드가 완료되면 해당 실행 항목 맨 아래 **Artifacts** 섹션에서 **`SpeedCam120-debug-apk`** 를 클릭해 다운로드합니다.
5. 다운로드한 압축 파일을 풀면 나오는 **`SpeedCam120.apk`** 를 안드로이드 폰으로 옮겨 설치하세요. (최초 설치 시 "출처를 알 수 없는 앱 설치 허용" 필요)

## 방법 2: 로컬 Android Studio에서 빌드

1. Android Studio(Ladybug 이상 권장)에서 압축 해제한 `SpeedCam120` 폴더를 엽니다.
2. Gradle 동기화가 완료되면 상단 메뉴 **Build → Build Bundle(s) / APK(s) → Build APK(s)** 를 클릭합니다.
3. 생성된 `app/build/outputs/apk/debug/app-debug.apk`를 기기에 설치하거나 USB 연결 후 **Run** 합니다.

## 하드웨어 및 측정 팁 (중요)

- **120/240fps 지원 여부**: Camera2 High-Speed 모드는 스마트폰 제조사가 **서드파티 앱에 `highSpeedVideoFpsRanges`를 공개한 기기**에서만 실제 120/240fps 라이브 프레임으로 동작합니다. 갤럭시/픽셀 등 같은 브랜드라도 모델과 OS 버전에 따라 60fps 또는 30fps로 제한될 수 있습니다. 앱 상단의 `지원 고속:` 배지에서 본인 기기의 실제 지원 범위를 바로 확인할 수 있습니다.
- **조명 조건**: 고속 프레임에서는 셔터 스피드가 매우 짧아져 실내가 어두우면 노이즈가 커지거나 프레임이 자동 저하됩니다. 밝은 야외나 충분한 조명 아래에서 측정하는 것을 권장합니다.
- **배경 고정**: 삼각대나 거치대에 폰을 고정하고, `Zone 1`과 `Zone 2` 사이 실제 거리를 줄자로 측정해 거리 슬라이더에 정확히 입력하세요.
