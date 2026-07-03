package dev.earshine

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.concurrent.thread

/**
 * Demo and settings screen. Exercises the provider end-to-end: it talks to
 * [MoonshineRecognitionService] through the standard [SpeechRecognizer] API,
 * exactly like a third-party app would.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var metricsText: TextView
    private lateinit var partialText: TextView
    private lateinit var transcriptText: TextView
    private lateinit var scroll: ScrollView
    private lateinit var toggleButton: Button

    private var recognizer: SpeechRecognizer? = null
    private var listening = false

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                warmUpEngine()
            } else {
                statusText.text = getString(R.string.status_needs_mic)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // targetSdk 35 draws edge-to-edge; keep the content out from under
        // the status/navigation bars while preserving the layout's padding.
        val root = findViewById<View>(R.id.root)
        val basePadding = root.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(
                basePadding + bars.left,
                basePadding + bars.top,
                basePadding + bars.right,
                basePadding + bars.bottom,
            )
            insets
        }

        statusText = findViewById(R.id.statusText)
        metricsText = findViewById(R.id.metricsText)
        partialText = findViewById(R.id.partialText)
        transcriptText = findViewById(R.id.transcriptText)
        scroll = findViewById(R.id.transcriptScroll)
        toggleButton = findViewById(R.id.toggleButton)

        recognizer = SpeechRecognizer.createSpeechRecognizer(
            this,
            ComponentName(this, MoonshineRecognitionService::class.java),
        ).also { it.setRecognitionListener(recognitionListener) }

        toggleButton.setOnClickListener {
            if (listening) stopListening() else startListening()
        }

        if (hasMicPermission()) {
            warmUpEngine()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onStop() {
        // Don't keep the microphone hot while the UI is in the background;
        // a backgrounded capture would be silenced by the system anyway.
        if (listening) {
            recognizer?.cancel()
            onSessionEnded()
        }
        super.onStop()
    }

    override fun onDestroy() {
        recognizer?.destroy()
        recognizer = null
        super.onDestroy()
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * Provisions model files and loads the transcriber before the first
     * session, so tapping Listen is instant afterwards.
     */
    private fun warmUpEngine() {
        if (MoonshineEngine.isLoaded) {
            statusText.text = getString(R.string.status_ready, Models.DEFAULT.name)
            toggleButton.isEnabled = true
            return
        }
        toggleButton.isEnabled = false
        statusText.text = getString(R.string.status_preparing)
        thread(name = "EngineWarmup") {
            try {
                MoonshineEngine.get(applicationContext) { step ->
                    postToUi { statusText.text = step }
                }
                postToUi {
                    statusText.text = getString(R.string.status_ready, Models.DEFAULT.name)
                    toggleButton.isEnabled = true
                }
            } catch (e: Exception) {
                Log.e(TAG, "Engine warm-up failed", e)
                postToUi {
                    statusText.text = getString(R.string.status_load_failed, e.message)
                    // The service (re)loads the engine itself on the next
                    // session, so leave the button usable rather than
                    // dead-ending on a transient failure (e.g. no network
                    // during first-run model download).
                    toggleButton.isEnabled = true
                }
            }
        }
    }

    /** Runs [block] on the UI thread unless the activity is already gone. */
    private fun postToUi(block: () -> Unit) {
        runOnUiThread { if (!isDestroyed) block() }
    }

    private fun startListening() {
        if (!hasMicPermission()) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Models.DEFAULT.languages.first())
        }
        recognizer?.startListening(intent)
        listening = true
        toggleButton.text = getString(R.string.button_stop)
        statusText.text = getString(R.string.status_listening)
    }

    private fun stopListening() {
        recognizer?.stopListening()
        statusText.text = getString(R.string.status_finishing)
    }

    private fun showMetrics(bundle: Bundle) {
        val rtf = bundle.getFloat(MoonshineRecognitionService.EXTRA_RTF, 0f)
        if (rtf <= 0f) return
        val peak = bundle.getFloat(MoonshineRecognitionService.EXTRA_RTF_PEAK, rtf)
        metricsText.text = getString(
            R.string.metric_format,
            (rtf * 100).toInt(),
            (peak * 100).toInt(),
            1f / rtf,
        )
    }

    private fun onSessionEnded() {
        listening = false
        partialText.text = ""
        toggleButton.text = getString(R.string.button_listen)
        statusText.text = getString(R.string.status_ready, Models.DEFAULT.name)
    }

    private val recognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            statusText.text = getString(R.string.status_listening)
        }

        override fun onBeginningOfSpeech() {
            statusText.text = getString(R.string.status_hearing_speech)
        }

        override fun onRmsChanged(rmsdB: Float) {}

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            statusText.text = getString(R.string.status_finishing)
        }

        override fun onError(error: Int) {
            onSessionEnded()
            if (error != SpeechRecognizer.ERROR_NO_MATCH &&
                error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            ) {
                statusText.text = getString(R.string.status_error, error)
            }
        }

        override fun onResults(results: Bundle?) {
            val text = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            if (!text.isNullOrBlank()) {
                transcriptText.append(text + "\n")
                scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
            }
            results?.let(::showMetrics)
            onSessionEnded()
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            partialText.text = text ?: ""
            partialResults?.let(::showMetrics)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private companion object {
        const val TAG = "EarshineMain"
    }
}
