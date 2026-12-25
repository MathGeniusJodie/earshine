package dev.earshine

import ai.moonshine.voice.Transcriber
import ai.moonshine.voice.TranscriberOption
import android.content.Context
import androidx.annotation.WorkerThread

/**
 * Process-wide holder for the loaded Moonshine transcriber.
 *
 * Loading takes a moment (model provisioning on the very first run, then a
 * memory-mapped session load), so the transcriber is created once and shared
 * by all recognition sessions. Concurrent sessions each get their own native
 * stream from it; the model weights are shared, mmap-backed pages.
 */
object MoonshineEngine {
    /** Input sample rate (Hz) the Moonshine models expect. */
    const val SAMPLE_RATE = 16_000

    @Volatile
    private var transcriber: Transcriber? = null

    val isLoaded: Boolean
        get() = transcriber != null

    @WorkerThread
    fun get(context: Context, onProgress: (String) -> Unit = {}): Transcriber {
        // Fast path without the monitor: sessions after the first only read
        // the volatile field.
        transcriber?.let { return it }
        return synchronized(this) { transcriber ?: load(context, onProgress) }
    }

    private fun load(context: Context, onProgress: (String) -> Unit): Transcriber {
        val appContext = context.applicationContext
        val spec = Models.DEFAULT
        val dir = ModelProvisioner.ensure(appContext, spec, onProgress)
        onProgress("Loading model…")
        val loaded = Transcriber(
            listOf(
                // Don't copy each line's PCM back across JNI; we never use it.
                TranscriberOption("return_audio_data", "false"),
                // Emit partial text every 0.3 s of new audio (default 0.5 s).
                // Only affects update cadence/CPU, not final-line quality.
                TranscriberOption("transcription_interval", "0.3"),
                // On by default, and runs an extra model we never use the
                // output of. scripts/build-moonshine.sh also leaves its
                // weights out of the library.
                TranscriberOption("identify_speakers", "false"),
            )
        )
        // loadFromFiles lets OnnxRuntime mmap the .ort weights instead of
        // holding byte[] copies like loadFromMemory/loadFromAssets would.
        loaded.loadFromFiles(dir.absolutePath, spec.arch)
        // Run one silent inference so ORT allocates its buffers and the
        // mmapped weights are paged in; otherwise the first real chunk of a
        // session pays that cost (visible as a huge latency/RTF spike).
        onProgress("Warming up…")
        loaded.transcribeWithoutStreaming(FloatArray(SAMPLE_RATE), SAMPLE_RATE) // 1 s of silence
        transcriber = loaded
        return loaded
    }
}
