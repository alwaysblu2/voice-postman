/**************************************************************************
 * 음성우체부 (VoicePost) — 읽어 줄 목소리(TTS 음성) 설정
 *
 * 폰에 설치된 TTS 엔진의 한국어 음성 중 사용자가 고른 목소리를
 * SharedPreferences("voicepost_tts")의 selected_voice 에 저장합니다.
 * 저장된 이름이 없으면 ko-KR 음성을 자동으로 고르고, 그것도 없으면
 * Locale.KOREA 로 읽습니다.
 **************************************************************************/

package org.teslasoft.assistant.util

import android.content.Context
import android.content.SharedPreferences
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import androidx.core.content.edit
import java.util.Locale

object VoiceSettings {
    private const val PREFS_NAME = "voicepost_tts"
    private const val KEY_VOICE = "selected_voice"
    private const val KEY_RATE = "speech_rate"
    private const val KEY_PITCH = "speech_pitch"

    // Softer defaults than the raw engine voice (v5.1): slightly slower and
    // slightly lower, so prompts/replies sound less mechanical.
    const val DEFAULT_RATE = 0.90f
    const val DEFAULT_PITCH = 0.94f
    const val MIN_RATE = 0.7f
    const val MAX_RATE = 1.2f
    const val MIN_PITCH = 0.7f
    const val MAX_PITCH = 1.2f

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Name of the voice the user picked, or "" when the default Korean voice is used. */
    fun getSelectedVoiceName(context: Context): String =
        prefs(context).getString(KEY_VOICE, "").orEmpty()

    fun setSelectedVoiceName(context: Context, name: String) {
        prefs(context).edit { putString(KEY_VOICE, name) }
    }

    fun clearSelectedVoice(context: Context) {
        prefs(context).edit { remove(KEY_VOICE) }
    }

    fun getSpeechRate(context: Context): Float =
        prefs(context).getFloat(KEY_RATE, DEFAULT_RATE).coerceIn(MIN_RATE, MAX_RATE)

    fun setSpeechRate(context: Context, rate: Float) {
        prefs(context).edit { putFloat(KEY_RATE, rate.coerceIn(MIN_RATE, MAX_RATE)) }
    }

    fun getSpeechPitch(context: Context): Float =
        prefs(context).getFloat(KEY_PITCH, DEFAULT_PITCH).coerceIn(MIN_PITCH, MAX_PITCH)

    fun setSpeechPitch(context: Context, pitch: Float) {
        prefs(context).edit { putFloat(KEY_PITCH, pitch.coerceIn(MIN_PITCH, MAX_PITCH)) }
    }

    /** Applies saved rate/pitch to [engine]. Safe to call before every speak. */
    fun applyRatePitch(engine: TextToSpeech, context: Context) {
        try {
            engine.setSpeechRate(getSpeechRate(context))
        } catch (_: Exception) {
            // keep engine default
        }
        try {
            engine.setPitch(getSpeechPitch(context))
        } catch (_: Exception) {
            // keep engine default
        }
    }

    fun isKorean(voice: Voice): Boolean {
        val locale: Locale? = try {
            voice.locale
        } catch (_: Exception) {
            null
        }
        return locale != null && locale.language.equals("ko", ignoreCase = true)
    }

    /**
     * Korean voices installed in the current TTS engine, best candidates first:
     * ko-KR first, offline voices before network voices, then by name.
     */
    fun koreanVoices(engine: TextToSpeech): List<Voice> {
        val all = try {
            engine.voices
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        return all.filter { isKorean(it) }.sortedWith(
            compareBy<Voice>(
                { if (it.locale.toLanguageTag().equals("ko-KR", ignoreCase = true)) 0 else 1 },
                { if (it.isNetworkConnectionRequired) 1 else 0 },
                { it.name.lowercase(Locale.ROOT) }
            )
        )
    }

    fun findVoiceByName(voices: List<Voice>, name: String): Voice? {
        if (name.isEmpty()) return null
        return voices.firstOrNull { it.name == name }
    }

    /** Default Korean voice: offline ko-KR first, then any offline Korean voice, then any. */
    fun pickDefaultKoreanVoice(voices: List<Voice>): Voice? {
        return voices.firstOrNull { voice ->
            !voice.isNetworkConnectionRequired &&
                voice.locale.toLanguageTag().equals("ko-KR", ignoreCase = true)
        } ?: voices.firstOrNull { voice -> !voice.isNetworkConnectionRequired }
            ?: voices.firstOrNull()
    }

    /**
     * Applies the user's saved voice (or the default Korean voice) to [engine].
     * Falls back to setLanguage(Locale.KOREA). Returns true when Korean speech is available.
     */
    fun applyVoice(engine: TextToSpeech, context: Context): Boolean {
        applyRatePitch(engine, context)
        val voices = koreanVoices(engine)
        val savedName = getSelectedVoiceName(context)
        val chosen = findVoiceByName(voices, savedName) ?: pickDefaultKoreanVoice(voices)
        if (chosen != null && selectVoice(engine, chosen)) {
            return true
        }
        return applyKoreanLocale(engine)
    }

    /** Applies one specific voice by name (used by the voice picker preview). */
    fun applyVoiceName(engine: TextToSpeech, name: String): Boolean {
        val voices = koreanVoices(engine)
        val chosen = findVoiceByName(voices, name) ?: pickDefaultKoreanVoice(voices)
        if (chosen != null && selectVoice(engine, chosen)) {
            return true
        }
        return applyKoreanLocale(engine)
    }

    private fun selectVoice(engine: TextToSpeech, voice: Voice): Boolean {
        return try {
            engine.setVoice(voice) == TextToSpeech.SUCCESS
        } catch (_: Exception) {
            false
        }
    }

    fun applyKoreanLocale(engine: TextToSpeech): Boolean {
        val result = try {
            engine.setLanguage(Locale.KOREA)
        } catch (_: Exception) {
            TextToSpeech.LANG_NOT_SUPPORTED
        }
        return result != TextToSpeech.LANG_MISSING_DATA && result != TextToSpeech.LANG_NOT_SUPPORTED
    }
}
