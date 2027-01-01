package org.teslasoft.assistant.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.achim.chathub.core.VoiceExchange

/** Keeps one hub request associated with the existing VoicePost reply session. */
object VoiceHubLink {
    private data class Pending(val request: VoiceExchange.Request, val sessionId: Long)
    private var pending: Pending? = null
    private val handler = Handler(Looper.getMainLooper())

    fun install(context: Context) {
        val app = context.applicationContext
        VoiceExchange.send = { request -> start(app, request) }
    }

    @Synchronized
    private fun start(context: Context, request: VoiceExchange.Request): Boolean {
        if (!AiPostOffice.isReplyReaderEnabled(context)) return false
        if (AiReplyReader.activeTarget() != null) return false
        val instruction = if (request.isLeader && request.reportToVoice) {
            request.text + "\n팀장 역할로 답하세요. 팀원에게 맡길 필요가 있으면 [위임:팀원 이름] 다음 줄에 지시를 쓰세요. 최종 보고가 준비되면 [최종] 다음 줄에 짧은 보고를 쓰세요."
        } else request.text
        if (!AiReplyReader.awaitReply(request.targetPackage, instruction)) return false
        pending = Pending(request, AiReplyReader.sessionId())
        if (!AiPostOffice.launchApp(context, request.targetPackage)) {
            pending = null
            AiReplyReader.clear()
            return false
        }
        val sessionId = AiReplyReader.sessionId()
        handler.postDelayed({
            synchronized(this) {
                val current = pending
                if (current != null && current.sessionId == sessionId) {
                    pending = null
                    if (AiReplyReader.sessionId() == sessionId) AiReplyReader.clear()
                    VoiceExchange.publish(VoiceExchange.Reply(
                        current.request, "", "답변 시간 초과 또는 앱 전환 미확인"
                    ))
                }
            }
        }, AiReplyReader.TIMEOUT_MS + 5_000L)
        return true
    }

    /** Called by the existing reply reader before it clears its session. */
    @Synchronized
    fun accept(target: String, sessionId: Long, text: String): VoiceExchange.Reply? {
        val current = pending ?: return null
        if (current.sessionId != sessionId || current.request.targetPackage != target) {
            pending = null
            return null
        }
        pending = null
        return VoiceExchange.Reply(current.request, text)
    }
}
