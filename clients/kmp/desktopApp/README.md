# Convx Desktop (Windows) — alpha host

A Compose Desktop host for the shared KMP modules, mirroring `clients/kmp/androidHost`.
It reuses the shared Koin modules and screens (`catalog-presentation`, `playback-*`,
`library-data`, `account-*`, `innertube`) and supplies Windows adapters:

| Concern | Adapter |
| --- | --- |
| Audio | `DesktopPlaybackController` — ffmpeg decodes the stream to PCM, played through `javax.sound` |
| Session storage | `DesktopSecureSessionStore` — encrypted with Windows DPAPI |
| Databases | Room + bundled SQLite under `%APPDATA%\Convx` |

## Build

Requires JDK 21.

    ./gradlew -p clients/kmp :desktopApp:run                    # run from source
    ./gradlew -p clients/kmp :desktopApp:createDistributable    # portable app folder
    ./gradlew -p clients/kmp :desktopApp:packageMsi             # installer (needs WiX 3 on PATH)

Or run the **Desktop (Windows) build** workflow from the Actions tab; it downloads ffmpeg,
bundles it, and uploads the result as an artifact.

## ffmpeg

Playback needs `ffmpeg.exe`. It is looked up in this order: `CONVX_FFMPEG`, the packaged app's
resources (`resources/windows/ffmpeg.exe` at build time), the working directory, then `PATH`.

## Not in this alpha

Interactive sign-in (needs an embedded browser), crossfade/AutoMix, equalizer, sleep timer,
volume control, downloads, local-file library, Listen Together, and Android's other screens.
Liquid-glass backdrop effects are also off on desktop upstream (Skiko stack overflow, see
`docs/KMP_MIGRATION_STATUS.md`).

This host was written without being compiled or run on Windows, so expect compile fixes on the
first build.
