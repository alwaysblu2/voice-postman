package com.achim.chathub.transport

/**
 * PC 담당 수신자만 게이트하는 전송 래퍼.
 *
 * PC가 꺼져 있으면(`pcOnline=false`) PC 담당에게 가는 지시만 실패로 돌려주고,
 * 나머지 수신자는 delegate로 그대로 보낸다. 전역 `isConnected`는 건드리지 않아
 * 폰 채팅방·승인 알림은 PC 상태와 무관하게 동작한다.
 */
class GatedTransport(
    private val delegate: TransportInterface = InMemoryTransport(),
    private val isPcReceiver: (String) -> Boolean,
    var pcOnline: Boolean = true
) : TransportInterface {

    val inner: TransportInterface
        get() = delegate

    override val isConnected: Boolean
        get() = delegate.isConnected

    override suspend fun connect(): Boolean = delegate.connect()

    override suspend fun sendTask(taskId: String, receiverId: String, payload: String): Boolean {
        if (!pcOnline && isPcReceiver(receiverId)) return false
        return delegate.sendTask(taskId, receiverId, payload)
    }

    override suspend fun disconnect() = delegate.disconnect()
}
