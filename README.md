## Screenshots

| Search | Results |
|---|---|
| ![Search](docs/screenshots/main.jpg) | ![Results](docs/screenshots/results.jpg) |

| Playback | Dark theme |
|---|---|
| ![Playback](docs/screenshots/playing.jpg) | ![Dark theme](docs/screenshots/dark.jpg) |

## Install

1. Download the APK from the [latest release](../../releases/latest).
2. Allow installs from unknown sources and install it.
3. Connect your phone and TV to the same Wi-Fi network.
4. Search for a video and pick a result to start playback.

## Build

```bash
./gradlew assembleDebug
```

The APK is at `app/build/outputs/apk/debug/app-debug.apk`.

Requires Android 8.0+, JDK 17, and Android SDK 35. For voice search, extract `vosk-model-small-ru-0.22` into `app/src/main/assets/model-ru/` and add a `uuid` file with any text.
