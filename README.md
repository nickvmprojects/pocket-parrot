# Pocket Parrot 🦜

A floating bubble for Android that turns what you say in English or Brazilian Portuguese into spoken **Canadian French**, to practise for TEF/TCF Canada.

**Download the latest APK:** https://github.com/nickvmprojects/pocket-parrot/releases/latest

## Use it
1. Install the `pocket-parrot-v….apk` from the latest release (allow your browser to install unknown apps the first time).
2. Open the app, paste your Claude API key, tap **Test**.
3. Grant the four permissions, then tap **Start bubble**.
4. Tap the bubble, speak, tap again. It keeps listening through pauses until your second tap (grey mic with "…" = it can't hear you; after 15 s of silence it stops by itself). It says it back in French and shows a card. Error cards have a ✕ to close them.
   **Say it yourself (v0.12):** tap **🎤 Try it** on a translation card and say the French. Words turn green, amber or red; tap a word to hear it slowly, **Hear me** plays your try then the correct version, **Tip** explains the weakest word. Scoring uses Azure Speech (free tier; key and region in Settings); without a key the phone's own recognition checks which words it understood. Words missed twice go to the French instructor's Review.
5. Switch companion: hold the bubble, the crew fans out; slide onto one and let go. It takes over and starts listening. The blond kid translates English, the dark-haired kid translates Portuguese. (TalkBack: "Switch companion" action.)
6. Close: tap the bubble 7 times fast, drag it onto the ✕, or tap **Stop** in the notification. After a reboot, open the app and tap Start again.
7. **Claude note taker** (ginger kid, spiral glasses): switch to him and say an idea for one of your projects. Claude picks the project, a card shows it (Confirm · Later · Change · Undo; tap a button twice; nothing is filed until you choose), and it's added under "Pending" in that project's file in the private repo `nickvmprojects/ideas`. Needs a fine-grained GitHub token for only that repo (Contents: read and write) in Settings. Ideas are saved on the phone first and upload by themselves when you're back online.
8. **Idea reviewer** (two pairs of glasses, red badge = ideas waiting): tap him, or pick him from the fan, to open a full-screen list of every idea waiting for a decision: ideas you sent with **Later** on the note taker card, unanswered or offline ones, and everything in Unsorted on GitHub. Go one by one or pick any; choose the project, edit the summary, fix the words (your original words are kept), then Confirm or Discard (two taps each).
9. Settings shows this month's Claude spend against a $1.00 budget (all companions combined). At 100% Claude features pause until the 1st. Also set a spend limit in the Anthropic Console.

## How it's built
- Kotlin, no third-party libraries (the note taker's background upload uses the platform JobScheduler; the GitHub token is encrypted with an Android Keystore key). Overlay owned by a foreground service (`microphone|mediaPlayback`) started from the visible app, so it keeps mic rights in the background.
- Speech → text: Android `SpeechRecognizer` (on-device first, en-CA). Translation: Claude API (`claude-haiku-5-5`). Text → speech: Android TTS, `fr-CA`, with ducking audio focus.
- Code layout: `BubbleService` is the shared host (overlay, crew fan, mic, TTS, Claude client, spend meter); each character is a `CompanionModule` (`Companion.kt`, listed in `Crew`). Frames: `res/drawable-nodpi/bubble_<companion>_<frame>.png`.
- Every push to `main` builds a signed APK with GitHub Actions and publishes a Release (the 3 newest are kept).

## About the signing key
`app/release.keystore` is committed on purpose, with its password in `app/build.gradle.kts`. It signs **only this app**, so every build installs over the previous one. The risk: someone could sign a fake "Pocket Parrot" update. Only install APKs from this repo's Releases page.

The API key is never in the repo. It's stored only in the app's private storage on the phone.
