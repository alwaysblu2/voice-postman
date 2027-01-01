/**************************************************************************
 * 음성우체부 (VoicePost) — 한국어 음성 인식 오류 안내 문구
 **************************************************************************/

package org.teslasoft.assistant.util

import android.content.Context
import android.speech.SpeechRecognizer
import org.teslasoft.assistant.R

object SpeechErrorMessages {
    fun message(context: Context, error: Int): String {
        val resId = when (error) {
            SpeechRecognizer.ERROR_NO_MATCH -> R.string.speech_error_no_match
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> R.string.speech_error_timeout
            SpeechRecognizer.ERROR_AUDIO -> R.string.speech_error_audio
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> R.string.speech_error_permissions
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> R.string.speech_error_network
            SpeechRecognizer.ERROR_SERVER,
            SpeechRecognizer.ERROR_SERVER_DISCONNECTED,
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> R.string.speech_error_server
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> R.string.speech_error_recognizer_busy
            SpeechRecognizer.ERROR_CLIENT -> R.string.speech_error_client
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> R.string.speech_error_language
            else -> R.string.speech_error_unknown
        }
        return context.getString(resId)
    }
}
