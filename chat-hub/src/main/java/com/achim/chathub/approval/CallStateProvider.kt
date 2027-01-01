package com.achim.chathub.approval

import android.content.Context
import android.media.AudioManager

/**
 * 통화 중 여부를 묻는 계약. true면 "통화 중이거나 통화 중인지 확실하지 않다"로 본다.
 */
fun interface CallStateProvider {
    fun isInCallOrUnknown(): Boolean

    companion object {
        /** 통화가 없다고 확실한 기본값(테스트·비전화 환경). */
        val CLEAR: CallStateProvider = CallStateProvider { false }
    }
}

/**
 * AudioManager 모드로 통화를 추정한다.
 * 통화 중·전화 수신 중·통화 선별 중이면 true, 모드를 알 수 없으면 보수적으로 true.
 */
class AudioManagerCallStateProvider(
    private val audioManager: AudioManager?
) : CallStateProvider {
    constructor(context: Context) : this(
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    )

    override fun isInCallOrUnknown(): Boolean {
        val manager = audioManager ?: return true
        return try {
            when (manager.mode) {
                AudioManager.MODE_IN_CALL,
                AudioManager.MODE_RINGTONE,
                AudioManager.MODE_CALL_SCREENING -> true
                else -> false
            }
        } catch (e: Exception) {
            true
        }
    }
}
