package dev.earshine

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/**
 * Voice input method: what a keyboard's mic key switches to. Streams
 * recognition through [MoonshineRecognitionService] as a segmented session,
 * showing the in-progress line as composing (underlined) text and committing
 * it when Moonshine completes the line. Runs until the user switches back to
 * their keyboard.
 */
class VoiceInputMethodService : InputMethodService() {

    private var recognizer: SpeechRecognizer? = null
    private var statusText: TextView? = null
    private var listening = false

    override fun onCreate() {
        super.onCreate()
        recognizer = SpeechRecognizer.createSpeechRecognizer(
            this,
            ComponentName(this, MoonshineRecognitionService::class.java),
        ).also { it.setRecognitionListener(listener) }
    }

    override fun onDestroy() {
        recognizer?.destroy()
        recognizer = null
        super.onDestroy()
    }

    // Inflating with a null root is the documented pattern for IME input
    // views: the parent doesn't exist yet and the window applies its own
    // layout params.
    @SuppressLint("InflateParams")
    override fun onCreateInputView(): View {
        // IME windows use the platform theme; the layout's Material3
        // attributes only resolve against our own theme.
        val themedContext = ContextThemeWrapper(this, R.style.Theme_Earshine)
        val view = LayoutInflater.from(themedContext).inflate(R.layout.ime_view, null)
        // IME windows are edge-to-edge on 35+; keep the bar above the
        // gesture/navigation area.
        val basePadding = view.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.updatePadding(bottom = basePadding + bottom)
            insets
        }
        statusText = view.findViewById(R.id.imeStatus)
        view.findViewById<View>(R.id.imeKeyboardButton).setOnClickListener {
            stopListening()
            // If there is no previous IME to return to, at least get out of
            // the way instead of leaving a dead voice bar on screen.
            if (!switchToPreviousInputMethod()) requestHideSelf(0)
        }
        return view
    }

    override fun onStartInputView(editorInfo: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(editorInfo, restarting)
        startListening()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        stopListening()
        super.onFinishInputView(finishingInput)
    }

    // The candidates/extract UI would cover the text being dictated into.
    override fun onEvaluateFullscreenMode(): Boolean = false

    private fun startListening() {
        if (listening) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            statusText?.text = getString(R.string.ime_needs_mic)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // Presence of this extra puts our service in continuous
            // (segmented) mode: one result per completed line, no auto-stop.
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, "")
        }
        recognizer?.startListening(intent)
        listening = true
        statusText?.text = getString(R.string.status_listening)
    }

    private fun stopListening() {
        if (!listening) return
        listening = false
        recognizer?.cancel()
        currentInputConnection?.finishComposingText()
    }

    private val listener = object : RecognitionListener {
        // Client-side SpeechRecognizer delivers callbacks through a handler,
        // so partials/segments queued before a cancel() can still arrive
        // after stopListening() has finished the composing text; dropping
        // them keeps cancelled text from reappearing in the editor.
        override fun onPartialResults(partialResults: Bundle?) {
            if (!listening) return
            val text = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull() ?: return
            currentInputConnection?.setComposingText(text, 1)
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            if (!listening) return
            val text = segmentResults
                .getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
            if (!text.isNullOrBlank()) {
                // commitText replaces any composing region, finalizing the line.
                currentInputConnection?.commitText("$text ", 1)
            }
        }

        override fun onEndOfSegmentedSession() {
            listening = false
            if (isInputViewShown) startListening()
        }

        override fun onError(error: Int) {
            listening = false
            currentInputConnection?.finishComposingText()
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                -> if (isInputViewShown) startListening()
                else -> statusText?.text = getString(R.string.status_error, error)
            }
        }

        override fun onReadyForSpeech(params: Bundle?) {
            statusText?.text = getString(R.string.status_listening)
        }

        override fun onBeginningOfSpeech() {
            statusText?.text = getString(R.string.status_hearing_speech)
        }

        override fun onResults(results: Bundle?) {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }
}
