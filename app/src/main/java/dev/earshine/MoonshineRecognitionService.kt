package dev.earshine

import ai.moonshine.voice.Transcriber
import ai.moonshine.voice.TranscriptEvent
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.PerformanceHintManager
import android.os.Process
import android.os.RemoteException
import android.speech.RecognitionService
import android.speech.RecognitionSupport
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * System speech-to-text provider backed by Moonshine's quantized streaming
 * model, running fully on-device.
 *
 * Any app can use it through [SpeechRecognizer.createSpeechRecognizer] with
 * this component, and it shows up in system voice-input pickers via the
 * `android.speech.RecognitionService` intent filter.
 *
 * Default behavior matches the platform recognizer: one utterance per
 * session, endpointed by Moonshine's built-in VAD, with live partials when
 * [RecognizerIntent.EXTRA_PARTIAL_RESULTS] is set. A segmented session
 * ([RecognizerIntent.EXTRA_SEGMENTED_SESSION]) keeps listening and delivers
 * one segment per completed line until the caller stops it.
 */
class MoonshineRecognitionService : RecognitionService() {

    // Guards all reads/writes of [session]; the field is handed off between
    // the main thread (start/stop/cancel) and each session's worker thread
    // (clearing itself on exit), and an unsynchronized check-then-act there
    // could null out a freshly started session, leaving its mic unreachable
    // by onCancel.
    private val sessionLock = Any()
    private var session: Session? = null

    override fun onStartListening(recognizerIntent: Intent, callback: Callback) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            callback.safeError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
            return
        }
        val language = recognizerIntent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)
        if (language != null &&
            LANGUAGE_PREFIXES.none { language.startsWith(it, ignoreCase = true) }
        ) {
            callback.safeError(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)
            return
        }
        synchronized(sessionLock) {
            val previous = session
            previous?.cancel()
            session = Session(recognizerIntent, callback, previous?.thread)
                .also { it.thread.start() }
        }
    }

    override fun onStopListening(callback: Callback) {
        synchronized(sessionLock) { session?.requestStop() }
    }

    override fun onCancel(callback: Callback) {
        cancelSession()
    }

    override fun onCheckRecognitionSupport(
        recognizerIntent: Intent,
        supportCallback: SupportCallback,
    ) {
        val languages = Models.DEFAULT.languages
        supportCallback.onSupportResult(
            RecognitionSupport.Builder()
                .setInstalledOnDeviceLanguages(languages)
                .setSupportedOnDeviceLanguages(languages)
                .build()
        )
    }

    override fun onDestroy() {
        cancelSession()
        super.onDestroy()
    }

    private fun cancelSession() {
        synchronized(sessionLock) {
            session?.cancel()
            session = null
        }
    }

    /**
     * A session is running, has been asked to wind down gracefully (finish
     * the current line, deliver results, then stop), or has been cancelled
     * (drop everything, delivering nothing). Modeled as one field instead of
     * two independent booleans so the audio loop's exit condition and the
     * "were we cancelled" checks can never disagree.
     */
    private enum class SessionState { RUNNING, STOPPING, CANCELLED }

    private inner class Session(
        intent: Intent,
        private val callback: Callback,
        private val previousThread: Thread?,
    ) {
        private val wantPartials =
            intent.getBooleanExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
        private val segmented = intent.hasExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION)

        // How long speech must stay absent after a completed line before the
        // utterance is considered finished. Moonshine's VAD already needs a
        // short pause to complete a line, so this stacks on top of that.
        private val endSilenceMs = intent.getIntExtra(
            RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
            DEFAULT_END_SILENCE_MS,
        ).toLong()

        private val state = AtomicReference(SessionState.RUNNING)

        // State below is confined to [thread]: the transcriber invokes its
        // listeners synchronously from inside addAudioToStream/stopStream,
        // so transcript events run on the same worker thread as the audio
        // loop and no extra synchronization is needed.
        private var begun = false
        private var completedText = ""
        private var lineActive = false
        private var lastCompletedAt = 0L
        private var partial = ""
        private var lastRmsAt = 0L

        // Real-time factor: engine processing time / audio time. 0.12 means
        // the engine keeps up using 12% of realtime (~8x headroom); >1 means
        // it can't keep up. Smoothed with an EMA, plus the session peak. Null
        // until the first batch is flushed, so "no measurement yet" isn't
        // conflated with an (impossible) zero-cost measurement.
        private var rtfEma: Double? = null
        private var rtfPeak = 0.0

        val thread = Thread({ run() }, "EarshineRecognition")

        fun requestStop() {
            state.compareAndSet(SessionState.RUNNING, SessionState.STOPPING)
        }

        fun cancel() {
            state.set(SessionState.CANCELLED)
        }

        private fun run() {
            // Favor this thread in scheduling and keep it off the little
            // cores under contention; inference runs synchronously on it.
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

            // If this session replaced a still-running one, wait for it to
            // let go of the microphone first: two concurrent AudioRecords in
            // one app can trip concurrent-capture silencing, and two
            // inference loops would contend for the big cores.
            try {
                previousThread?.join(PREV_SESSION_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }

            val transcriber: Transcriber
            val streamHandle: Int
            try {
                transcriber = MoonshineEngine.get(this@MoonshineRecognitionService)
                streamHandle = transcriber.createStream()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to prepare Moonshine engine", e)
                callback.safeError(SpeechRecognizer.ERROR_SERVER)
                return
            }
            val listener = Consumer<TranscriptEvent> { event ->
                if (state.get() != SessionState.CANCELLED) onTranscriptEvent(event, streamHandle)
            }
            var hintSession: PerformanceHintManager.Session? = null
            var audioRecord: AudioRecord? = null
            try {
                // ADPF: tell the power governor this thread does periodic work
                // with a deadline, so clocks ramp up during a session instead
                // of reacting lazily to load.
                hintSession = getSystemService(PerformanceHintManager::class.java)
                    ?.createHintSession(
                        intArrayOf(Process.myTid()),
                        BASE_FLUSH_MS * 1_000_000L,
                    )
                transcriber.addListener(listener)
                transcriber.startStream(streamHandle)

                audioRecord = createAudioRecord() ?: run {
                    callback.safeError(SpeechRecognizer.ERROR_AUDIO)
                    return
                }
                audioRecord.startRecording()
                callback.safe { readyForSpeech(Bundle()) }

                val chunk = ShortArray(CHUNK_SAMPLES)
                // Audio is batched app-side before each engine call: the
                // native decoder runs once per flush, so growing the batch
                // under load lowers decode frequency (the engine's own
                // transcription_interval is the 0.3 s floor).
                val batch = FloatArray(MAX_FLUSH_MS * SAMPLE_RATE / 1000)
                var batchFill = 0
                val startedAt = System.currentTimeMillis()

                fun flush() {
                    if (batchFill == 0) return
                    val t0 = System.nanoTime()
                    transcriber.addAudioToStream(
                        streamHandle,
                        batch.copyOf(batchFill),
                        SAMPLE_RATE,
                    )
                    val procNanos = System.nanoTime() - t0
                    hintSession?.reportActualWorkDuration(procNanos)
                    val inst =
                        (procNanos / 1e6) / (batchFill / (SAMPLE_RATE / 1000.0))
                    rtfEma = rtfEma?.let { RTF_EMA_ALPHA * inst + (1 - RTF_EMA_ALPHA) * it } ?: inst
                    if (inst > rtfPeak) rtfPeak = inst
                    batchFill = 0
                }

                while (state.get() == SessionState.RUNNING) {
                    val read = audioRecord.read(chunk, 0, chunk.size)
                    if (read <= 0) {
                        Log.w(TAG, "AudioRecord.read returned $read")
                        callback.safeError(SpeechRecognizer.ERROR_AUDIO)
                        return
                    }
                    if (batchFill + read > batch.size) flush()
                    for (i in 0 until read) {
                        batch[batchFill + i] = chunk[i] / PCM_16BIT_MAX
                    }
                    batchFill += read
                    maybeEmitRms(batch, batchFill - read, batchFill)
                    if (batchFill >= flushThresholdSamples()) flush()
                    if (!segmented) {
                        val now = System.currentTimeMillis()
                        if (!begun && now - startedAt > NO_SPEECH_TIMEOUT_MS) {
                            callback.safeError(SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                            return
                        }
                        // Endpoint only after speech has stayed absent for the
                        // grace period; a new line starting in the meantime
                        // keeps the session going and appends to the result.
                        if (begun && !lineActive &&
                            now - lastCompletedAt > endSilenceMs
                        ) {
                            requestStop()
                        }
                    }
                }

                audioRecord.stop()
                // A cancelled session's results are never delivered, so don't
                // burn an inference pass on its leftover audio.
                if (state.get() != SessionState.CANCELLED) flush()
                // Flushes buffered audio through the model; completed-line
                // events for any trailing speech fire from inside this call.
                transcriber.stopStream(streamHandle)

                if (state.get() == SessionState.CANCELLED) return
                callback.safe { endOfSpeech() }
                if (segmented) {
                    callback.safe { endOfSegmentedSession() }
                } else {
                    val text = currentText()
                    if (text.isEmpty()) {
                        callback.safeError(SpeechRecognizer.ERROR_NO_MATCH)
                    } else {
                        callback.safe { results(resultsBundle(text)) }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Recognition session failed", e)
                callback.safeError(SpeechRecognizer.ERROR_CLIENT)
            } finally {
                try {
                    audioRecord?.release()
                } catch (_: Exception) {
                }
                hintSession?.close()
                transcriber.removeListener(listener)
                transcriber.freeStream(streamHandle)
                synchronized(sessionLock) {
                    if (session === this) session = null
                }
            }
        }

        private fun onTranscriptEvent(event: TranscriptEvent, streamHandle: Int) {
            when (event) {
                is TranscriptEvent.LineStarted -> {
                    if (event.streamHandle != streamHandle) return
                    lineActive = true
                    if (!begun) {
                        begun = true
                        callback.safe { beginningOfSpeech() }
                    }
                }
                is TranscriptEvent.LineTextChanged -> {
                    if (event.streamHandle != streamHandle) return
                    partial = event.line.text ?: ""
                    if (wantPartials) {
                        callback.safe { partialResults(resultsBundle(currentText())) }
                    }
                }
                is TranscriptEvent.LineCompleted -> {
                    if (event.streamHandle != streamHandle) return
                    val text = event.line.text?.trim().orEmpty()
                    partial = ""
                    if (text.isNotEmpty()) {
                        if (segmented) {
                            callback.safe { segmentResults(resultsBundle(text)) }
                        } else {
                            completedText = "$completedText $text".trim()
                        }
                    }
                    lineActive = false
                    lastCompletedAt = System.currentTimeMillis()
                }
                else -> Unit
            }
        }

        private fun currentText(): String = "$completedText $partial".trim()

        /** Batch size backs off as measured load rises. */
        private fun flushThresholdSamples(): Int {
            val ema = rtfEma
            val ms = when {
                ema == null || ema < 0.5 -> BASE_FLUSH_MS
                ema < 0.8 -> MID_FLUSH_MS
                else -> MAX_FLUSH_MS
            }
            return ms * (SAMPLE_RATE / 1000)
        }

        private fun maybeEmitRms(samples: FloatArray, start: Int, end: Int) {
            val now = System.currentTimeMillis()
            if (now - lastRmsAt < RMS_INTERVAL_MS) return
            lastRmsAt = now
            var sumSquares = 0.0
            for (i in start until end) {
                sumSquares += samples[i].toDouble() * samples[i]
            }
            val rms = sqrt(sumSquares / (end - start).coerceAtLeast(1))
            // Map amplitude onto the loose 0..10 dB-ish scale that
            // RecognitionListener.onRmsChanged consumers expect.
            val db = if (rms > 0) 20 * log10(rms) else -60.0
            val level = max(-2.0, min(10.0, (db + 45.0) / 4.0))
            callback.safe { rmsChanged(level.toFloat()) }
        }

        private fun resultsBundle(text: String): Bundle = Bundle().apply {
            putStringArrayList(
                SpeechRecognizer.RESULTS_RECOGNITION,
                arrayListOf(text),
            )
            putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, FULL_CONFIDENCE_SCORE)
            rtfEma?.let { ema ->
                putFloat(EXTRA_RTF, ema.toFloat())
                putFloat(EXTRA_RTF_PEAK, rtfPeak.toFloat())
            }
        }
    }

    private fun createAudioRecord(): AudioRecord? {
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return null
        return try {
            val record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                // Roomy buffer so a slow inference step never drops audio.
                max(minBuffer, AUDIO_BUFFER_SECONDS * SAMPLE_RATE * Short.SIZE_BYTES),
            )
            if (record.state == AudioRecord.STATE_INITIALIZED) {
                record
            } else {
                record.release()
                null
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "Microphone permission missing", e)
            null
        }
    }

    private fun Callback.safe(block: Callback.() -> Unit) {
        try {
            block()
        } catch (e: RemoteException) {
            Log.w(TAG, "Client went away", e)
        }
    }

    private fun Callback.safeError(code: Int) = safe { error(code) }

    companion object {
        private const val TAG = "EarshineService"
        private const val SAMPLE_RATE = MoonshineEngine.SAMPLE_RATE
        private const val CHUNK_SAMPLES = SAMPLE_RATE / 10 // 100 ms
        private const val PCM_16BIT_MAX = 32768f

        // Recognition confidence is not modeled; every result reports full
        // confidence. Hoisted so results/partials (up to a few per second)
        // don't each allocate their own one-element array for a constant.
        private val FULL_CONFIDENCE_SCORE = floatArrayOf(1.0f)
        private const val AUDIO_BUFFER_SECONDS = 2
        private const val PREV_SESSION_JOIN_TIMEOUT_MS = 3_000L
        private const val NO_SPEECH_TIMEOUT_MS = 8_000L
        private const val DEFAULT_END_SILENCE_MS = 1_200
        private const val RMS_INTERVAL_MS = 100L
        private const val RTF_EMA_ALPHA = 0.05
        private const val BASE_FLUSH_MS = 300
        private const val MID_FLUSH_MS = 600
        private const val MAX_FLUSH_MS = 1_000

        /**
         * Float extras on partial/final result bundles: smoothed and peak
         * real-time factor (processing time / audio time; 1.0 = can barely
         * keep up). Absent until the first measurement.
         */
        const val EXTRA_RTF = "dev.earshine.RTF"
        const val EXTRA_RTF_PEAK = "dev.earshine.RTF_PEAK"
        private val LANGUAGE_PREFIXES =
            Models.DEFAULT.languages.map { it.substringBefore('-') }
    }
}
