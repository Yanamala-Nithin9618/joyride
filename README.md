# <img src="docs/icon.svg" width="40" height="40" align="absmiddle" alt=""> Joyride

An experimental port of OpenAI's Skydive to Android. **[Install Here](https://github.com/Z5GIT/joyride/releases/latest)**

[![Discord](https://img.shields.io/discord/1544483755685585028?label=Discord&logo=discord&logoColor=white&color=5865F2)](https://discord.gg/qYBbGmwBhr)

https://github.com/user-attachments/assets/b813320c-8d24-4f45-96f4-c1636f3f0c61

[Install the latest APK](https://github.com/Z5GIT/joyride/releases/latest) on an ARM64 phone running Android 13 or later.

## How to use

1. Unpack the Joyride package.
2. Sign in with ChatGPT, or choose **روش‌های دیگر** and configure Gemini, OpenRouter, ZoomJo, or an OpenAI-compatible custom API.
3. Tap **Enable app access**, then turn on [**Joyride Controls**](docs/controls.jpg) in Android’s Accessibility settings.
4. Tap **Start**.

Alternative providers use the enabled Joyride Accessibility service to capture screenshots and perform actions; they do not request the separate MediaProjection screen-sharing dialog. They use a screenshot-and-action loop with a vision-capable model. Gemini uses its `generateContent` API. OpenRouter uses the OpenAI-compatible Chat Completions API with image input. ZoomJo and custom endpoints use an OpenAI-compatible `/chat/completions` endpoint and must accept image input. Each provider keeps its own encrypted configuration. For ZoomJo and custom endpoints, enter the HTTPS API base URL and model ID. API keys are encrypted with Android Keystore.

To launch from Quick Settings, open the **•••** menu, choose **Add to Quick Settings**, and confirm. Tap the Joyride tile to start a session. When it shows **Active**, tap it again to stop sharing.

To add a home screen widget, open the **•••** menu and choose [**Add Widget to Home**](docs/widget.png). Tap Joy in the widget to start a session. The widget stays empty until the session ends and Joy returns.

During a ChatGPT session, Joyride shares screen and microphone streams with OpenAI. With an alternative provider, Joyride automatically restarts speech recognition after each response; it sends screenshots and recognized speech text to the selected API, then uses Android text-to-speech for the reply. This is an automatic turn-based loop, not a full-duplex realtime audio stream. Alternative providers must support vision and the documented action JSON format. Return to Joyride and tap **Stop** to end a session. Sessions end automatically after 10 minutes.

راهنمای فارسی اتصال چندمدلی: [MULTIPROVIDER_FA.md](MULTIPROVIDER_FA.md)

## Develop

Use JDK 21, Android SDK 37, Build Tools 37.0.0 or 36.0.0, and Node 24+. Set `JAVA_HOME` and `ANDROID_HOME`.

For a debug build, run `./gradlew assembleDebug` and install `app/build/outputs/apk/debug/app-debug.apk`.

```sh
./gradlew testDebugUnitTest lintRelease
node --test tests/*.test.mjs
./gradlew connectedDebugAndroidTest  # Set ANDROID_SERIAL first
```

The [device benchmark](docs/benchmark.md) runs locally without a ChatGPT account.

## Release

Bump `versionCode` and `versionName` in `app/build.gradle.kts`. Point `SKYDROID_KEY_DIR` (default `~/.local/share/skydroid`) at the original `release.p12` (alias `skydroid`) and its one-line `password` file.

Run `./scripts/release.sh` to test, sign, and verify. Attach `joyride.apk` and `joyride.apk.sha256` from `app/build/outputs/apk/release/` to a private GitHub Release.

### Automated releases (this fork)

Every push to `main` — or a manual **Actions → Android Release → Run workflow** — runs the kernel and unit tests, lint, builds a signed release APK, and publishes it to [Releases](https://github.com/Z5GIT/joyride/releases) with `joyride.apk` and `joyride.apk.sha256`. CI signing reads the `SKYDROID_KEYSTORE_BASE64` (PKCS#12 `release.p12`, alias `skydroid`) and `SKYDROID_PASSWORD` repository secrets. For a local release with the same key, decode the keystore to `release.p12` and export `SKYDROID_STORE` and `SKYDROID_PASSWORD`.

---

[MIT License](LICENSE). Made by [fun.inc](https://fun.inc/). Not affiliated with OpenAI.
