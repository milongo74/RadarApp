package com.radarapp.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.radarapp.engine.AlertIntensity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Manages offline Spanish TTS + discontinuous navigation beeps for FIXED radars.
 *
 * Audio focus policy:
 * - Uses USAGE_ASSISTANCE_NAVIGATION_GUIDANCE + AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
 *   so car radio/music gently ducks during voice alerts without pausing or getting stuck.
 * - Strictly abandons AudioFocus in onDone/onError + watchdog timer.
 * - Discontinuous beeps run ONLY while approaching a FIXED radar (until passed),
 *   pausing automatically while TTS voice is speaking.
 */
class AlertAudioManager(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val speechAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val beepAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()

    private val ttsReady = AtomicBoolean(false)
    private val isSpeaking = AtomicBoolean(false)
    private var tts: TextToSpeech? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusWatchdogJob: Job? = null

    private var beepLoopJob: Job? = null
    @Volatile private var beepActive = false
    @Volatile private var beepIntensity = AlertIntensity.NONE
    @Volatile private var beepIntervalMs = 1350L

    private val sampleRate = 22050
    // Caution beep: moderate volume (0.48), pleasant 900 Hz tone
    private val cautionBeepPcm: ShortArray by lazy { generateSineBeepPcm(freqHz = 900.0, durationMs = 110, amplitudeRatio = 0.48) }
    // Overspeed beep: louder (0.88), sharper 1350 Hz tone played at much higher frequency
    private val overspeedBeepPcm: ShortArray by lazy { generateSineBeepPcm(freqHz = 1350.0, durationMs = 100, amplitudeRatio = 0.88) }

    init {
        // Initialize TTS asynchronously off the main thread so slow/custom car TTS engines never block startup
        scope.launch {
            runCatching { initTts() }
        }
    }

    private fun initTts() {
        tts = TextToSpeech(appContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val engine = tts ?: return@TextToSpeech
                val esLocale = Locale.forLanguageTag("es-ES")
                val res = engine.setLanguage(esLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.setLanguage(Locale.forLanguageTag("es"))
                }
                // Prefer an offline voice so it works 100% without internet
                runCatching {
                    val offlineVoice = engine.voices?.firstOrNull { v ->
                        v.locale.language.equals("es", ignoreCase = true) && !v.isNetworkConnectionRequired
                    }
                    if (offlineVoice != null) {
                        engine.voice = offlineVoice
                    }
                }
                engine.setAudioAttributes(speechAttributes)
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        isSpeaking.set(true)
                    }

                    override fun onDone(utteranceId: String?) {
                        isSpeaking.set(false)
                        abandonSpeechFocus()
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        isSpeaking.set(false)
                        abandonSpeechFocus()
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        isSpeaking.set(false)
                        abandonSpeechFocus()
                    }
                })
                ttsReady.set(true)
            }
        }
    }

    fun speak(text: String, speechRate: Float = 1.05f, urgent: Boolean = false) {
        val engine = tts
        if (engine == null || !ttsReady.get()) return

        requestSpeechFocus()
        isSpeaking.set(true)
        engine.setSpeechRate(speechRate.coerceIn(0.75f, 1.5f))

        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, UUID.randomUUID().toString())
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
        }
        val queueMode = if (urgent) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val utteranceId = params.getString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID)!!
        val res = engine.speak(text, queueMode, params, utteranceId)
        if (res != TextToSpeech.SUCCESS) {
            isSpeaking.set(false)
            abandonSpeechFocus()
        } else {
            scheduleFocusWatchdog()
        }
    }

    /**
     * Controls discontinuous alert tones for FIXED and SEATBELT_PHONE radars.
     * - NONE: stops immediately (e.g. radar passed, or clearly below 90% in prudent mode).
     * - CAUTION: moderate intensity & cadence (within 10% of speed limit, or seatbelt/phone camera).
     * - OVERSPEED: louder intensity & faster cadence (exceeding speed limit).
     */
    fun updateFixedRadarBeeps(
        intensity: AlertIntensity,
        distanceMeters: Double = 500.0
    ) {
        if (intensity == AlertIntensity.NONE) {
            stopFixedRadarBeeps()
            return
        }
        beepIntensity = intensity
        beepIntervalMs = when (intensity) {
            AlertIntensity.OVERSPEED -> if (distanceMeters <= 250.0) 480L else 620L
            AlertIntensity.CAUTION -> if (distanceMeters <= 200.0) 1050L else 1350L
            AlertIntensity.NONE -> 1350L
        }
        if (beepActive && beepLoopJob?.isActive == true) return

        beepActive = true
        beepLoopJob?.cancel()
        beepLoopJob = scope.launch {
            // Brief initial pause so opening TTS starts cleanly first
            delay(450L)
            while (isActive && beepActive) {
                if (!isSpeaking.get()) {
                    val pcm = if (beepIntensity == AlertIntensity.OVERSPEED) overspeedBeepPcm else cautionBeepPcm
                    playShortBeep(pcm)
                }
                delay(beepIntervalMs)
            }
        }
    }

    fun stopFixedRadarBeeps() {
        beepActive = false
        beepIntensity = AlertIntensity.NONE
        beepLoopJob?.cancel()
        beepLoopJob = null
    }

    /**
     * Plays a realistic test sequence (voice phrase + 2 caution beeps + 2 overspeed beeps)
     * so the driver can verify AudioFocus ducking and both beep intensity levels while car radio plays.
     */
    fun playTestAlert(speechRate: Float = 1.05f, includeBeeps: Boolean = true) {
        scope.launch {
            speak("Radar fijo a 500 metros, límite 120", speechRate = speechRate, urgent = true)
            if (includeBeeps) {
                var waited = 0L
                delay(400L)
                while (isSpeaking.get() && waited < 4500L) {
                    delay(150L)
                    waited += 150L
                }
                // 2 moderate CAUTION beeps (90%-100% of limit)
                repeat(2) {
                    playShortBeep(cautionBeepPcm)
                    delay(950L)
                }
                // 2 faster, louder OVERSPEED beeps (>100% of limit)
                repeat(2) {
                    playShortBeep(overspeedBeepPcm)
                    delay(500L)
                }
            }
        }
    }

    private fun playShortBeep(pcm: ShortArray) {
        runCatching {
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val byteLen = pcm.size * 2
            val track = AudioTrack.Builder()
                .setAudioAttributes(beepAttributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, byteLen))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            try {
                track.write(pcm, 0, pcm.size)
                track.play()
                val durationMs = (pcm.size * 1000L) / sampleRate
                Thread.sleep(durationMs + 35L)
            } finally {
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    private fun generateSineBeepPcm(freqHz: Double, durationMs: Int, amplitudeRatio: Double): ShortArray {
        val count = (sampleRate * durationMs) / 1000
        val fadeSamples = (sampleRate * 14) / 1000
        val samples = ShortArray(count)
        val amplitude = amplitudeRatio * Short.MAX_VALUE
        for (i in 0 until count) {
            val env = when {
                i < fadeSamples -> 0.5 * (1.0 - cos(PI * i / fadeSamples))
                i > count - fadeSamples -> 0.5 * (1.0 - cos(PI * (count - i) / fadeSamples))
                else -> 1.0
            }
            val angle = 2.0 * PI * i * freqHz / sampleRate
            samples[i] = (sin(angle) * amplitude * env).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return samples
    }

    private fun requestSpeechFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(speechAttributes)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener { }
                .build()
                .also { focusRequest = it }
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
    }

    private fun abandonSpeechFocus() {
        focusWatchdogJob?.cancel()
        focusWatchdogJob = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(null)
        }
    }

    private fun scheduleFocusWatchdog() {
        focusWatchdogJob?.cancel()
        focusWatchdogJob = scope.launch {
            delay(9_000L)
            if (isSpeaking.compareAndSet(true, false)) {
                abandonSpeechFocus()
            }
        }
    }

    fun shutdown() {
        stopFixedRadarBeeps()
        abandonSpeechFocus()
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        scope.cancel()
    }
}
