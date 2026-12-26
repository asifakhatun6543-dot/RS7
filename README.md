# RS7ride

An experimental Android AI voice & computer-use assistant powered by **Other AI** — supporting **ChatGPT (Skydive)**, **Google Gemini (Live AI)**, **OpenRouter**, and **Custom OpenAI-Compatible APIs**. **[Download Latest APK](https://github.com/asifakhatun6543-dot/RS7/releases/latest/download/RS7ride.apk)**

Works on 32-bit and 64-bit ARM devices running **Android 13 or later**.

## Features

- **Multi-AI Provider Support**
  - **ChatGPT (Skydive):** Real-time WebRTC voice & screen control via ChatGPT OAuth.
  - **Google Gemini (Live AI):** Real-time WebSocket streaming (`gemini-live-1`) with 16kHz mic input, 24kHz audio output, live JPEG screen frames, and tool calling.
  - **OpenRouter & Custom AI:** Connect any vision-capable model via OpenRouter or a custom OpenAI-compatible Base URL, with Android Speech-to-Text and expressive Text-to-Speech.
- **Voice Reasoning & Phone Control:** Ask reasoning or general knowledge questions by voice and hear spoken answers, or let RS7 tap, swipe, type text, navigate back, and open apps via Android Accessibility.
- **Expressive Voice Styles:** Choose between **Sweet & Warm**, **Calm & Soothing**, **Bold & Intense**, and **Playful & Expressive**.
- **Quick Launch:** Start sessions from the app, **Quick Settings** tile, or **Home Screen Widget**.

## How to Use

1. Install the **RS7ride** APK on an Android 13+ device.
2. Choose your AI provider on the sign-in screen (or anytime via **••• → AI Provider & API Keys**):
   - **Sign in with ChatGPT** for Skydive.
   - **Sign in with Gemini** using a Google AI Studio API key (`gemini-live-1`).
   - **More** to configure **OpenRouter**, **Custom AI**, or switch **RS7 Voice Style**.
3. Tap **Enable app access** and turn on **RS7ride Controls** in Android **Settings → Accessibility**.
   - On Samsung Galaxy: **Accessibility → Installed apps → RS7ride Controls**.
4. Tap **Start** and grant microphone and screen-sharing permissions.

## Develop & Build

Requirements:
- **JDK 21** (`JAVA_HOME`)
- **Android SDK 37** with Build Tools **36.0.0** or **37.0.0** (`ANDROID_HOME`)
- **Node.js 24+**

Build a debug APK:
```sh
./gradlew assembleDebug
```
Output APK: `app/build/outputs/apk/debug/app-debug.apk`

Run tests:
```sh
node --test tests/*.test.mjs
./gradlew testDebugUnitTest lintRelease
```

---

[MIT License](LICENSE). An experiment by **RS7 Ptv**. Not affiliated with any AI.
