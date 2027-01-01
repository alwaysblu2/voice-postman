package com.achim.chathub.transport

import java.util.concurrent.CopyOnWriteArrayList

class InMemoryTransport(
    override var isConnected: Boolean = true
) : TransportInterface {
    private val sent = CopyOnWriteArrayList<Triple<String, String, String>>()

    val sentTasks: List<Triple<String, String, String>>
        get() = sent.toList()

    override suspend fun connect(): Boolean {
        isConnected = true
        return true
    }

    override suspend fun sendTask(taskId: String, receiverId: String, payload: String): Boolean {
        if (!isConnected) return false
        sent.add(Triple(taskId, receiverId, payload))
        return true
    }

    override suspend fun disconnect() {
        isConnected = false
    }
}
