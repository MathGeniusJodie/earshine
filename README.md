# Earshine ✨🌙👂✨

An on-device Android speech-to-text provider backed by
[Moonshine](https://github.com/moonshine-ai/moonshine). It implements `android.speech.RecognitionService`, so any
app can use it through the standard `SpeechRecognizer` API, and it appears in
system voice-input pickers. All recognition happens locally; nothing leaves
the device.

## Building

```sh
scripts/fetch-models.sh        # ~164 MB into app/src/main/assets (once)
scripts/build-moonshine.sh     # faster native library into app/src/main/jniLibs (once)
./gradlew :app:assembleDebug   # or :app:assembleRelease (R8-minified)
```

Release builds are signed with the release keystore when the
`EARSHINE_KEYSTORE_FILE` / `EARSHINE_KEYSTORE_PASSWORD` / `EARSHINE_KEY_ALIAS`
/ `EARSHINE_KEY_PASSWORD` environment variables are set, and fall back to the
debug key otherwise so a local `adb install` just works. Pushing a `v*` tag
runs `.github/workflows/release.yml`, which builds a signed APK from repo
secrets and attaches it to a GitHub release.

Requirements: JDK 17–21 for Gradle (`export JAVA_HOME=...`), Android SDK
(platform 35). The scripts also need [uv](https://docs.astral.sh/uv/), git-lfs,
unzip, cmake, ninja and Android NDK 28.2.13676358.

Both scripts are optional, but the app is slower without them.
`fetch-models.sh` rewrites the decoder to run its output layer in int8;
without it, the app downloads the original files from `download.moonshine.ai`
on first launch. `build-moonshine.sh` builds Moonshine with the changes in
`patches/`, mainly running the model on two threads instead of one per core;
without it, the app uses the library from the Moonshine AAR. Together they let
the small model keep up on a Pixel 6a about as well as the tiny one does
without them.

Constraints inherited from the upstream AAR: **arm64-v8a only** and
**minSdk 35** (Android 15). Use a physical device or an arm64 emulator image.

## Using it as a recognition provider

From another app:

```kotlin
val recognizer = SpeechRecognizer.createSpeechRecognizer(
    context,
    ComponentName("dev.earshine", "dev.earshine.MoonshineRecognitionService"),
)
recognizer.setRecognitionListener(listener)
recognizer.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
})
```

- Default sessions are single-utterance: Moonshine's VAD endpoints the
  speech, `onResults` fires, done.
- Pass `RecognizerIntent.EXTRA_SEGMENTED_SESSION` for continuous dictation:
  each completed line arrives via `onSegmentResults` until you call
  `stopListening()`.
- English only (`en*`); other `EXTRA_LANGUAGE` values get
  `ERROR_LANGUAGE_NOT_SUPPORTED`.

The bundled demo activity does exactly this against the service and also
serves as the first-run screen that provisions the model and requests the
microphone permission (the audio is captured in *this* app's process, so
Earshine itself must hold `RECORD_AUDIO`).

## Other entry points

- **Voice IME** (`VoiceInputMethodService`): a voice input method that
  keyboards with a mic key (HeliBoard, AnySoftKeyboard, …) can switch to.
  Enable it under *Settings → System → Keyboard → On-screen keyboards*. It
  runs a continuous segmented session, shows the in-progress line as
  composing text, and commits each completed line.
- **`RECOGNIZE_SPEECH` dialog** (`RecognizeSpeechActivity`): handles the
  classic `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` startActivityForResult
  contract, returning the transcript in `RecognizerIntent.EXTRA_RESULTS`.

## Swapping models

`small-streaming-en` is the default. `tiny-streaming-en` is about a third of
the size but less accurate, and `medium-streaming-en` is larger again. To
switch, run `scripts/fetch-models.sh <name>`, delete the old model from
`app/src/main/assets/models` so it isn't bundled too, and update
`Models.DEFAULT` in `app/src/main/java/dev/earshine/ModelStore.kt` (name, arch
constant, file list; see the script header). Non-English models exist too, but
the service currently advertises English only.
