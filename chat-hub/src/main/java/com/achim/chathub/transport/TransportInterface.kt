package com.achim.chathub.transport

/**
 * 전송 계층 계약. 이번 1차 초안에는 인터페이스만 둔다.
 *
 * 후속 단계에서 기존 음성우체부의 전송 흐름을 감싸는 어댑터나,
 * PC 로컬 네트워크 클라이언트(인증 통신, PC 포트는 인터넷에 직접 노출하지 않음)가
 * 이 인터페이스를 구현한다. 인증 토큰은 안전한 저장소에 두고 로그에 남기지 않는다.
 */
interface TransportInterface {
    val isConnected: Boolean

    suspend fun connect(): Boolean

    /** 작업 ID와 최소 문맥 payload를 담당 AI에게 보낸다. */
    suspend fun sendTask(taskId: String, receiverId: String, payload: String): Boolean

    suspend fun disconnect()
}
