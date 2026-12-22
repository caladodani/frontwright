# Frontwright

An independent grand-strategy engine for Android (with a desktop build), written in Kotlin on LibGDX. It loads script, data and art files from a copy of Hearts of Iron IV that you legally own, at runtime.

## Disclaimer

Frontwright is an unofficial project. It is **not affiliated with, endorsed by or supported by Paradox Interactive**. It **requires a legally owned copy** of the game whose files you point it at, and it **ships no game assets**: no scripts, text, maps, images, fonts or sounds. "Hearts of Iron" and "Paradox Interactive" are trademarks of Paradox Interactive AB, used here only to say which files the engine can read. Do not redistribute game files, and do not publish builds or forks that contain them. Check that your use complies with the Paradox Interactive User Agreement.

## Status

Experimental hobby project, not a finished game and not a replacement for the original.

- Map with country, state and province views, menus and windows interpreted from the game's `.gui` and `.gfx` files.
- National focuses, events and decisions run from your script files. Coverage is partial.
- Economy (production, construction, research, trade), land, naval and air warfare, AI, diplomacy and peace conferences, save slots.
- Many rules are simplified, so numbers and behaviour differ from the original.
- The UI has English and Brazilian Portuguese strings for the engine's own texts.
- DLC content is assumed to be owned when loading files. Only use content you own.

The internal package name is `io.cwmobile` and debug properties start with `cw.`.

## Point it at your game files

A valid data folder contains `common/`, `history/`, `map/` and `localisation/`.

**Desktop**

```
./gradlew :desktop:run -Pcw.dataRoot="/path/to/Hearts of Iron IV"
```

**Android**

1. Install the APK: `adb install -r android/build/outputs/apk/debug/android-debug.apk`
2. Copy your own files to the device with one of the scripts (they need `adb`):
   - Windows: `.\scripts\push_data.ps1 -Source "C:\path\to\Hearts of Iron IV"`
   - Bash: `scripts/push_data.sh "/path/to/Hearts of Iron IV"`

   Files go to `/sdcard/Android/data/io.cwmobile/files/gamedata`. The full set is about 2 GB. `-BaseOnly` / `--base-only` copies only the data folders, without art.
3. Start the app. If something is missing it says what, and offers a Retry button.

Some device makers restrict writes to `Android/data`; use a file manager if the push fails.

## Build

Requirements: JDK 17 (`JAVA_HOME`) and, for the Android module, the Android SDK (`ANDROID_HOME`) with API 36.1. The Gradle wrapper is included.

```
./gradlew build :android:assembleDebug
```

Tests that need game data are skipped unless you set `-Pcw.dataRoot=...` or `CW_DATA_ROOT`.

## Layout

- `core`: parser, data loaders, map, game logic and UI (platform independent).
- `desktop`: LWJGL3 launcher.
- `android`: Android launcher, manifest and resources.

See [ARCHITECTURE.md](ARCHITECTURE.md) for design notes.

## Licence

MIT, see [LICENSE](LICENSE). The licence covers only the code in this repository, not any game files you use with it. LibGDX and the Gradle wrapper are under the Apache License 2.0.
