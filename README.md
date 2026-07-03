# Earshine ✨🌙👂✨

An on-device Android **speech-to-text provider** backed by
[Moonshine](https://github.com/moonshine-ai/moonshine)'s int8-quantized
streaming model. It implements `android.speech.RecognitionService`, so any
app can use it through the standard `SpeechRecognizer` API, and it appears in
system voice-input pickers. All recognition happens locally; nothing leaves
the device.

## Why it's fast and light

- **Engine**: the official `ai.moonshine:moonshine-voice` library — a C++
  core over ONNX Runtime with prebuilt arm64 binaries. The inference hot path
  is entirely compiled native code.
- **Model**: `tiny-streaming-en` (34M params, ~51 MB on disk), Moonshine's
  int8-quantized `.ort` export made for mobile. The streaming architecture
  decodes incrementally with KV caches, so partial results cost milliseconds
  instead of re-transcribing the utterance.
- **Memory**: models are loaded with `loadFromFiles`, letting ONNX Runtime
  **memory-map** the `.ort` flatbuffers — weights stay on disk and are paged
  in on demand rather than sitting on the heap. The transcriber is loaded
  once per process and shared across sessions, and per-line audio buffers are
  not copied back over JNI (`return_audio_data=false`).
- Moonshine takes raw 16 kHz PCM directly (no mel-spectrogram frontend to
  compute app-side) and has built-in VAD for endpointing.
- The recognition thread runs at urgent-audio priority and registers an ADPF
  performance-hint session so CPU clocks ramp during recognition.
- Partial-result cadence is adaptive: audio is decoded every 0.3 s while the
  measured real-time factor stays low, backing off to 1 s batches under load
  instead of falling behind.

## Performance metric

The service measures a real-time factor (engine processing time / audio
time) around every native inference call and ships it on result bundles as
float extras `dev.earshine.RTF` (EMA-smoothed) and `dev.earshine.RTF_PEAK`
(session worst). 0.12 means the engine needs 12% of realtime; above 1.0 it
can't keep up. The demo app displays this live. As a rule of thumb, if the
smoothed value stays under ~0.3 on your device, the ~2.5×-heavier
`base-streaming-en` model should still run in realtime.

## Building

```sh
scripts/fetch-models.sh      # ~51 MB into app/src/main/assets (once)
./gradlew :app:assembleDebug   # or :app:assembleRelease (R8-minified)
```

Release builds are signed with the release keystore when the
`EARSHINE_KEYSTORE_FILE` / `EARSHINE_KEYSTORE_PASSWORD` / `EARSHINE_KEY_ALIAS`
/ `EARSHINE_KEY_PASSWORD` environment variables are set, and fall back to the
debug key otherwise so a local `adb install` just works. Pushing a `v*` tag
runs `.github/workflows/release.yml`, which builds a signed APK from repo
secrets and attaches it to a GitHub release.

Requirements: JDK 17–21 for Gradle (`export JAVA_HOME=...`), Android SDK
(platform 35). If you skip `fetch-models.sh`, the APK still works — it
downloads the same files from `download.moonshine.ai` on first launch
instead of unpacking them from assets.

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

`tiny-streaming-en` is the default. For higher accuracy at ~2× the size and
compute, `base-en` (non-streaming) or `base-streaming-en` also work:
run `scripts/fetch-models.sh base-en` and update `Models.DEFAULT` in
`app/src/main/java/dev/earshine/ModelStore.kt` (name, arch constant, file
list — see the script header). Non-English base models exist too, but the
service currently advertises English only.
