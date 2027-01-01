package com.achim.chathub.transport

/**
 * PC 담당과 폰 AI 앱 담당을 나눠 보내는 전송 라우터.
 *
 * - PC 담당: `pcOnline`이 꺼져 있으면 false(호출자가 대기열에 쌓는다),
 *   켜져 있으면 `pcDelegate`(메모리 전송)로 기록한다.
 * - 그 외: `appDelegate`(접근성 AI 앱 전달)로 보낸다.
 * `isConnected`는 항상 true라 PC가 꺼져 있어도 폰 채팅방·승인 알림은 동작한다.
 */
class HybridTransport(
    private val pcDelegate: TransportInterface = InMemoryTransport(),
    private val appDelegate: TransportInterface,
    private val isPcReceiver: (String) -> Boolean,
    var pcOnline: Boolean = true
) : TransportInterface {

    override val isConnected: Boolean
        get() = true

    override suspend fun connect(): Boolean = true

    override suspend fun sendTask(taskId: String, receiverId: String, payload: String): Boolean {
        if (isPcReceiver(receiverId)) {
            if (!pcOnline) return false
            return pcDelegate.sendTask(taskId, receiverId, payload)
        }
        return appDelegate.sendTask(taskId, receiverId, payload)
    }

    override suspend fun disconnect() = Unit
}
