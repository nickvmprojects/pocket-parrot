# Pocket Parrot 🦜

A floating bubble for Android that turns what you say in English into spoken **Canadian French**, to practise for TEF/TCF Canada.

**Download the latest APK:** https://github.com/nickvmprojects/pocket-parrot/releases/latest

## Use it
1. Install the `pocket-parrot-v….apk` from the latest release (allow your browser to install unknown apps the first time).
2. Open the app, paste your Claude API key, tap **Test**.
3. Grant the four permissions, then tap **Start bubble**.
4. Tap the bubble, speak English (or Portuguese — hold the bubble 2 s to switch), tap again. It says it back in French and shows a card.
5. Close: drag the bubble onto the ✕, or tap **Stop** in the notification. After a reboot, open the app and tap Start again.

## How it's built
- Kotlin, no third-party libraries. Overlay owned by a foreground service (`microphone|mediaPlayback`) started from the visible app, so it keeps mic rights in the background.
- Speech → text: Android `SpeechRecognizer` (on-device first, en-CA). Translation: Claude API (`claude-haiku-5-5`). Text → speech: Android TTS, `fr-CA`, with ducking audio focus.
- Every push to `main` builds a signed APK with GitHub Actions and publishes a Release (the 3 newest are kept).

## About the signing key
`app/release.keystore` is committed on purpose, with its password in `app/build.gradle.kts`. It signs **only this app**, so every build installs over the previous one. The risk: someone could sign a fake "Pocket Parrot" update. Only install APKs from this repo's Releases page.

The API key is never in the repo. It's stored only in the app's private storage on the phone.
