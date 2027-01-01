package com.achim.chathub.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

/** Coordinates voice activity with chat dispatch in the same app process. */
object VoicePriority {
    private val owners = MutableStateFlow<Set<String>>(emptySet())

    @Synchronized
    fun setBusy(owner: String, busy: Boolean) {
        owners.value = if (busy) owners.value + owner else owners.value - owner
    }

    fun isBusy(): Boolean = owners.value.isNotEmpty()

    suspend fun awaitIdle() {
        owners.first { it.isEmpty() }
    }
}
