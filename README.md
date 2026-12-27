# Screen Recorder

Minimal Android screen recorder. Plain Java, no libraries, no ads, no internet permission. Android 10 or newer.

**Download:** [ScreenRecorder.apk](https://github.com/chestnumber2-lab/screen-recorder/releases/latest) (one file suits every phone)

- Sound: none, microphone, the phone's own sound, or both
- Quick Settings tile to start and stop from any screen
- 3-2-1 countdown, pause and resume
- H.264 MP4 up to 1080p, saved in Movies/Screen Recorder

Calls, and apps that block it, can't be recorded with phone sound. A recording saves itself and stops at about 3.9 GB (over an hour).

## Code

| File | What it does |
|---|---|
| `MainActivity` | the one screen |
| `CaptureActivity` | see-through: permissions, the screen-capture prompt and the countdown number |
| `RecorderTile` | Quick Settings tile |
| `RecorderService` | countdown, notification, saving. `COUNT_FROM` sets the countdown |
| `Recording` | the engine: encoders and MP4 writing. Quality is set in `openVideo` |
| `Timeline`, `AudioMixer` | cutting out pauses, keeping sound in sync |

`build.sh` builds without Gradle. Every push to `main` builds the APK, records test videos on Android 10, 13, 14 and 15 emulators, and publishes the release only if they pass.

Raise `versionCode` in the manifest for each new version. The APK is signed with the shared debug key in this repo, so make a private key before any Play Store release.
