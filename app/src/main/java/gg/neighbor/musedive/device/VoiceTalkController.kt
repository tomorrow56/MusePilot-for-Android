package gg.neighbor.musedive.device

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import gg.neighbor.musedive.core.MuseVoiceNote
import gg.neighbor.musedive.core.MuseVoiceOutcome
import gg.neighbor.musedive.core.VoiceEndDetector
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.min

enum class TalkPhase {
    IDLE,
    LISTENING,
    SENDING,
    THINKING,
    SPEAKING,
    ERROR,
}

data class TalkState(
    val phase: TalkPhase = TalkPhase.IDLE,
    val status: String = "",
    val heard: String = "",
    val reply: String = "",
    val level: Float = 0f,
)

/**
 * Handles one-tap voice turns with Muse: records 16 kHz mono PCM from Android's microphone
 * with automatic end-of-speech detection, sends it over the active Muse Noise session,
 * and speaks Muse's replies via Android TextToSpeech.
 */
class VoiceTalkController(
    private val context: Context,
    private val muse: MuseBridge,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(TalkState())
    val state: StateFlow<TalkState> = _state.asStateFlow()

    private var turnJob: Job? = null
    private val stopRecordingNow = AtomicBoolean(false)
    private val conversationActive = AtomicBoolean(false)

    @Volatile
    private var ttsReady = false
    private var tts: TextToSpeech? = null
    private var activeSpeakDeferred: CompletableDeferred<Unit>? = null

    init {
        initTts()
    }

    private fun initTts() {
        runCatching {
            tts = TextToSpeech(context.applicationContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    val engine = tts
                    val locale = Locale.getDefault()
                    val res = engine?.setLanguage(locale) ?: TextToSpeech.LANG_NOT_SUPPORTED
                    if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                        engine?.setLanguage(Locale.JAPANESE)
                    }
                    engine?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            activeSpeakDeferred?.complete(Unit)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            activeSpeakDeferred?.complete(Unit)
                        }
                    })
                    ttsReady = true
                }
            }
        }
    }

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun toggle(ensurePrepared: () -> Boolean) {
        when (_state.value.phase) {
            TalkPhase.LISTENING, TalkPhase.SENDING, TalkPhase.THINKING, TalkPhase.SPEAKING -> {
                // Tapping while active ends the continuous conversation
                cancel()
            }
            TalkPhase.IDLE, TalkPhase.ERROR -> {
                if (!hasMicPermission()) {
                    _state.value = TalkState(
                        phase = TalkPhase.ERROR,
                        status = "Microphone permission required (Setup → 04)",
                    )
                    return
                }
                if (!ensurePrepared()) {
                    _state.value = TalkState(
                        phase = TalkPhase.ERROR,
                        status = "Enable Accessibility Service & pair Muse first",
                    )
                    return
                }
                startConversation()
            }
        }
    }

    fun cancel() {
        conversationActive.set(false)
        stopRecordingNow.set(true)
        turnJob?.cancel()
        turnJob = null
        runCatching { tts?.stop() }
        activeSpeakDeferred?.complete(Unit)
        _state.value = TalkState(phase = TalkPhase.IDLE)
    }

    /**
     * Continuous conversation mode: after Muse finishes speaking its reply,
     * the microphone automatically starts listening again for the next instruction.
     * Runs until [cancel] is called (tap the floating button or Stop in the app).
     */
    private fun startConversation() {
        turnJob?.cancel()
        conversationActive.set(true)
        turnJob = scope.launch {
            while (isActive && conversationActive.get()) {
                val keepGoing = runOneTurn()
                if (!keepGoing || !conversationActive.get()) break
                // Brief pause so the tail of Muse's spoken reply is not picked up
                delay(700L)
            }
            conversationActive.set(false)
            if (_state.value.phase != TalkPhase.ERROR) {
                _state.value = TalkState(phase = TalkPhase.IDLE)
            }
        }
    }

    /**
     * Runs one voice turn (listen -> send -> speak reply).
     * Returns true when the conversation should continue, false to end it.
     */
    private suspend fun kotlinx.coroutines.CoroutineScope.runOneTurn(): Boolean {
        stopRecordingNow.set(false)
        try {
            // Wait briefly if Muse is still connecting
            var waited = 0
            while (isActive && !muse.state.value.connected && waited < 6000) {
                _state.value = TalkState(phase = TalkPhase.SENDING, status = "Connecting to Muse…")
                delay(200)
                waited += 200
            }
            if (!muse.state.value.connected) {
                showError("Not connected to Muse")
                return false
            }

            playTone(ToneGenerator.TONE_PROP_BEEP)
            _state.value = TalkState(phase = TalkPhase.LISTENING, status = "Listening…")

            val pcm = recordVoiceNote()
            if (!isActive || !conversationActive.get()) return false
            if (pcm == null) {
                // No speech detected within the max window: keep listening silently
                return true
            }
            if (pcm.size < MuseVoiceNote.SAMPLE_RATE / 4) {
                return true
            }

            playTone(ToneGenerator.TONE_PROP_ACK)
            _state.value = TalkState(phase = TalkPhase.SENDING, status = "Sending…")

            var gotReply = false
            val outcome = muse.voiceTurn(
                pcm16k = pcm,
                onHeard = { heard ->
                    _state.update {
                        it.copy(
                            phase = if (it.phase == TalkPhase.SENDING) TalkPhase.THINKING else it.phase,
                            status = "Thinking…",
                            heard = heard,
                        )
                    }
                },
                onReply = { reply ->
                    gotReply = true
                    _state.update {
                        it.copy(
                            phase = TalkPhase.SPEAKING,
                            status = reply,
                            reply = reply,
                        )
                    }
                    speakReply(reply)
                },
            )

            if (!isActive || !conversationActive.get()) return false
            return when (outcome) {
                is MuseVoiceOutcome.Replied -> {
                    // Wait for TTS to finish speaking, then loop back to listening
                    withTimeoutOrNull(20_000L) { activeSpeakDeferred?.await() }
                    true
                }
                MuseVoiceOutcome.NoReply -> {
                    if (!gotReply) {
                        _state.value = TalkState(phase = TalkPhase.THINKING, status = "No reply from Muse")
                        delay(1_500L)
                    }
                    true
                }
                is MuseVoiceOutcome.Failed -> {
                    showError(outcome.reason)
                    false
                }
            }
        } finally {
            if (!conversationActive.get() &&
                (_state.value.phase == TalkPhase.LISTENING || _state.value.phase == TalkPhase.SENDING)
            ) {
                _state.value = TalkState(phase = TalkPhase.IDLE)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun recordVoiceNote(): ShortArray? {
        val sampleRate = MuseVoiceNote.SAMPLE_RATE
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return null
        val bufBytes = maxOf(minBuf * 2, sampleRate / 5 * 2)

        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
            )
        } catch (_: Exception) {
            return null
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return null
        }

        val detector = VoiceEndDetector(sampleRate)
        val chunk = ShortArray(sampleRate / 10) // 100ms chunks
        val captured = ArrayList<Short>(sampleRate * 4)

        return try {
            recorder.startRecording()
            while (scope.isActive && !stopRecordingNow.get()) {
                val read = recorder.read(chunk, 0, chunk.size)
                if (read > 0) {
                    var sum = 0.0
                    for (i in 0 until read) {
                        val s = chunk[i]
                        captured.add(s)
                        sum += abs(s.toDouble())
                    }
                    val avg = sum / read.toDouble()
                    val normalized = min(1f, (avg / 4500.0).toFloat())
                    _state.update { it.copy(level = normalized) }

                    if (detector.feed(chunk, read)) {
                        break
                    }
                } else {
                    delay(20L)
                }
            }
            if (!detector.heardSpeech && !stopRecordingNow.get()) {
                null
            } else {
                ShortArray(captured.size) { captured[it] }
            }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            _state.update { it.copy(level = 0f) }
        }
    }

    private fun speakReply(text: String) {
        if (!ttsReady) return
        val engine = tts ?: return
        val clean = text.replace(Regex("[*_`#]+"), " ").trim()
        if (clean.isEmpty()) return
        val deferred = CompletableDeferred<Unit>()
        activeSpeakDeferred = deferred
        val id = "muse-${UUID.randomUUID()}"
        runCatching {
            engine.speak(clean, TextToSpeech.QUEUE_ADD, null, id)
        }.onFailure {
            deferred.complete(Unit)
        }
    }

    private fun playTone(tone: Int) {
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 55)
            tg.startTone(tone, 90)
            scope.launch {
                delay(200)
                runCatching { tg.release() }
            }
        }
    }

    private suspend fun showError(msg: String) {
        _state.value = TalkState(phase = TalkPhase.ERROR, status = msg)
        delay(3_500L)
        if (_state.value.phase == TalkPhase.ERROR) {
            _state.value = TalkState(phase = TalkPhase.IDLE)
        }
    }
}
