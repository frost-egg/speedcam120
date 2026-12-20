package com.speedcam120.app.audio

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Native Korean TextToSpeech + ToneGenerator feedback for instant hands-free ball speed announcements.
 */
class SpeedAnnouncer(context: Context) : TextToSpeech.OnInitListener {

    private var tts: TextToSpeech? = TextToSpeech(context.applicationContext, this)
    private var ttsReady = false
    private var toneGenerator: ToneGenerator? = try {
        ToneGenerator(AudioManager.STREAM_MUSIC, 85)
    } catch (_: RuntimeException) {
        null
    }

    @Volatile
    var isVoiceEnabled: Boolean = true

    @Volatile
    var isBeepEnabled: Boolean = true

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            val result = engine.setLanguage(Locale.KOREAN)
            ttsReady = result != TextToSpeech.LANG_MISSING_DATA &&
                result != TextToSpeech.LANG_NOT_SUPPORTED
            engine.setSpeechRate(1.12f)
            engine.setPitch(1.0f)
        }
    }

    fun playStartTick() {
        if (!isBeepEnabled) return
        try {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 55)
        } catch (_: RuntimeException) {
        }
    }

    fun playMeasureChime() {
        if (!isBeepEnabled) return
        try {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_ACK, 130)
        } catch (_: RuntimeException) {
        }
    }

    fun speakSpeedKmh(speedKmh: Double) {
        if (!isVoiceEnabled || !ttsReady) return
        val spoken = if (speedKmh >= 100.0) {
            "${speedKmh.roundToInt()} 킬로미터"
        } else {
            String.format(Locale.US, "%.1f 킬로미터", speedKmh)
        }
        tts?.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "speed_${System.nanoTime()}")
    }

    fun release() {
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        try {
            toneGenerator?.release()
        } catch (_: Exception) {
        }
        toneGenerator = null
    }
}
