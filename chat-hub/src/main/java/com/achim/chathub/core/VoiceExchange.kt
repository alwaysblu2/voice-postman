package com.achim.chathub.core

import com.achim.chathub.transport.TransportInterface
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** In-process bridge. The host supplies the existing VoicePost delivery path. */
object VoiceExchange {
    data class Request(
        val taskId: String,
        val receiverId: String,
        val targetPackage: String,
        val text: String,
        val isLeader: Boolean,
        val reportToVoice: Boolean
    )

    data class Reply(val request: Request, val text: String, val error: String? = null)

    @Volatile
    var send: ((Request) -> Boolean)? = null

    private val mutableReplies = MutableSharedFlow<Reply>(extraBufferCapacity = 16)
    val replies = mutableReplies.asSharedFlow()

    fun publish(reply: Reply) = mutableReplies.tryEmit(reply)
}

class VoiceExchangeTransport(
    private val resolvePackage: (String) -> String?,
    private val isLeader: (String) -> Boolean,
    private val reportToVoice: () -> Boolean
) : TransportInterface {
    override val isConnected: Boolean get() = VoiceExchange.send != null
    override suspend fun connect() = isConnected
    override suspend fun disconnect() = Unit
    override suspend fun sendTask(taskId: String, receiverId: String, payload: String): Boolean {
        val target = resolvePackage(receiverId) ?: return false
        return VoiceExchange.send?.invoke(
            VoiceExchange.Request(taskId, receiverId, target, payload, isLeader(receiverId), reportToVoice())
        ) ?: false
    }
}
