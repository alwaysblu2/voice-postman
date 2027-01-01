package com.achim.chathub.data.model

import java.time.Instant

/** 메시지 방향. IN = 수신, OUT = 발신. */
enum class MessageDirection { IN, OUT }

/**
 * 채팅방 메시지 한 건.
 *
 * - [contentHash]는 정규화된 [content] 기반 SHA-256 해시다(계산은 core의 ContentHash 사용).
 * - [hopCount]는 이 메시지가 넘어온 전달 홉 수다(최대 3).
 * - [attemptId]는 같은 내용을 재시도할 때 구분하는 식별자이며,
 *   중복 판정 키(createKey)에는 포함하지 않는다.
 */
data class Message(
    val messageId: String,
    val conversationId: String,
    val taskId: String? = null,
    val senderId: String,
    val receiverId: String? = null,
    val content: String,
    val contentHash: String,
    val createdAt: Instant = Instant.now(),
    val direction: MessageDirection = MessageDirection.IN,
    val hopCount: Int = 0,
    val attemptId: Int? = null
) {
    /** 자기 자신에게 보내는 메시지인지(루프 차단 보조 확인용). */
    fun isSelfAddressed(): Boolean = receiverId != null && senderId == receiverId
}
