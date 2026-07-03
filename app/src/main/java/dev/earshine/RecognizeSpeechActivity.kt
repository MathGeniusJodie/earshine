package dev.earshine

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Handles the classic [RecognizerIntent.ACTION_RECOGNIZE_SPEECH] contract:
 * apps (and keyboards without voice-IME support) start this for a result and
 * get the recognized text back in [RecognizerIntent.EXTRA_RESULTS]. Shown as
 * a small dialog that listens immediately and finishes on the first
 * endpointed utterance.
 */
class RecognizeSpeechActivity : AppCompatActivity() {

    private var recognizer: SpeechRecognizer? = null
    private lateinit var partialText: TextView

    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startListening() else cancelAndFinish()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_recognize_speech)
        partialText = findViewById(R.id.dialogPartialText)
        findViewById<TextView>(R.id.dialogPrompt).text =
            intent.getStringExtra(RecognizerIntent.EXTRA_PROMPT)
                ?: getString(R.string.status_listening)

        recognizer = SpeechRecognizer.createSpeechRecognizer(
            this,
            ComponentName(this, MoonshineRecognitionService::class.java),
        ).also { it.setRecognitionListener(listener) }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startListening()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    override fun onStop() {
        // A voice dialog pushed to the background should not keep the mic
        // open; cancel like the platform dialog does.
        if (!isFinishing && !isChangingConfigurations) cancelAndFinish()
        super.onStop()
    }

    override fun onDestroy() {
        recognizer?.destroy()
        recognizer = null
        super.onDestroy()
    }

    private fun startListening() {
        val listenIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            intent.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE)?.let {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, it)
            }
        }
        recognizer?.startListening(listenIntent)
    }

    private fun cancelAndFinish() {
        setResult(RESULT_CANCELED)
        finish()
    }

    private val listener = object : RecognitionListener {
        override fun onPartialResults(partialResults: Bundle?) {
            partialText.text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull() ?: ""
        }

        override fun onResults(results: Bundle?) {
            val texts = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (texts.isNullOrEmpty()) {
                setResult(RecognizerIntent.RESULT_NO_MATCH)
            } else {
                setResult(
                    RESULT_OK,
                    Intent().apply {
                        putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, texts)
                        putExtra(
                            RecognizerIntent.EXTRA_CONFIDENCE_SCORES,
                            results.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)
                                ?: floatArrayOf(1.0f),
                        )
                    },
                )
            }
            finish()
        }

        override fun onError(error: Int) {
            setResult(
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    -> RecognizerIntent.RESULT_NO_MATCH
                    SpeechRecognizer.ERROR_AUDIO -> RecognizerIntent.RESULT_AUDIO_ERROR
                    SpeechRecognizer.ERROR_SERVER -> RecognizerIntent.RESULT_SERVER_ERROR
                    SpeechRecognizer.ERROR_CLIENT -> RecognizerIntent.RESULT_CLIENT_ERROR
                    else -> RESULT_CANCELED
                }
            )
            finish()
        }

        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onSegmentResults(segmentResults: Bundle) {}
        override fun onEndOfSegmentedSession() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
