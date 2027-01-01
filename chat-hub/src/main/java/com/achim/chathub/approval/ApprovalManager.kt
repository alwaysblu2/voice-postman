package com.achim.chathub.approval

import com.achim.chathub.data.model.ApprovalRequest
import com.achim.chathub.data.model.ApprovalStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.UUID

sealed class ApprovalEvent {
    data class Requested(val request: ApprovalRequest) : ApprovalEvent()
    data class Decided(val decision: ApprovalDecision) : ApprovalEvent()
}

data class ApprovalDecision(
    val request: ApprovalRequest,
    val approved: Boolean,
    val reason: String,
    val decidedAt: Instant
)

/**
 * 승인 요청 보관·결정·알림 시점 관리.
 *
 * 통화 중(또는 통화 여부를 알 수 없을 때)에는 알림을 보내지 않고 요청만 보류한다.
 * 무응답 거절 타이머는 실제로 알림이 나간 뒤에만 시작하므로 통화 보류 시간은
 * 제한 시간에 포함되지 않는다.
 */
class ApprovalManager(
    private val scope: CoroutineScope,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Instant = { Instant.now() },
    private val callStateProvider: CallStateProvider = CallStateProvider.CLEAR,
    private val callPollMillis: Long = DEFAULT_CALL_POLL_MILLIS,
    private val postCallDelayMillis: Long = DEFAULT_POST_CALL_DELAY_MILLIS
) {
    private val mutex = Mutex()
    private val pendingMap = LinkedHashMap<String, ApprovalRequest>()
    private val timeoutJobs = HashMap<String, Job>()
    private val heldIds = LinkedHashSet<String>()
    private var callWatcher: Job? = null
    private val _pending = MutableStateFlow<List<ApprovalRequest>>(emptyList())
    val pending: StateFlow<List<ApprovalRequest>> = _pending
    private val _decisions = MutableStateFlow<List<ApprovalDecision>>(emptyList())
    val decisions: StateFlow<List<ApprovalDecision>> = _decisions
    private val _events = MutableSharedFlow<ApprovalEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<ApprovalEvent> = _events.asSharedFlow()

    suspend fun request(request: ApprovalRequest): ApprovalRequest = mutex.withLock {
        val stored = request.copy(
            requestId = request.requestId.ifBlank { idGenerator() },
            status = ApprovalStatus.PENDING,
            createdAt = clock(),
            decidedAt = null,
            decidedBy = null
        )
        pendingMap[stored.requestId] = stored
        _pending.value = pendingMap.values.toList()
        if (callStateProvider.isInCallOrUnknown()) {
            heldIds.add(stored.requestId)
            ensureCallWatcherLocked()
        } else {
            startTimeoutLocked(stored.requestId)
            _events.tryEmit(ApprovalEvent.Requested(stored))
        }
        stored
    }

    suspend fun approve(requestId: String): Boolean =
        decide(requestId, approved = true, reason = "승인", decidedBy = "user")

    suspend fun reject(requestId: String, reason: String = "거절"): Boolean =
        decide(requestId, approved = false, reason = reason, decidedBy = "user")

    private suspend fun expire(requestId: String) {
        decide(requestId, approved = false, reason = "응답 없음(시간 초과)", decidedBy = "timeout")
    }

    private suspend fun decide(
        requestId: String,
        approved: Boolean,
        reason: String,
        decidedBy: String
    ): Boolean {
        val decision = mutex.withLock {
            val request = pendingMap.remove(requestId) ?: return false
            timeoutJobs.remove(requestId)?.cancel()
            heldIds.remove(requestId)
            val decidedAt = clock()
            val updated = request.copy(
                status = if (approved) ApprovalStatus.APPROVED else ApprovalStatus.REJECTED,
                decidedAt = decidedAt,
                decidedBy = decidedBy
            )
            _pending.value = pendingMap.values.toList()
            val made = ApprovalDecision(updated, approved, reason, decidedAt)
            _decisions.value = (_decisions.value + made).takeLast(MAX_DECISIONS)
            made
        }
        _events.tryEmit(ApprovalEvent.Decided(decision))
        return true
    }

    private fun startTimeoutLocked(requestId: String) {
        timeoutJobs[requestId] = scope.launch {
            delay(timeoutMillis)
            expire(requestId)
        }
    }

    private fun ensureCallWatcherLocked() {
        if (callWatcher?.isActive == true) return
        callWatcher = scope.launch { watchCallState() }
    }

    private suspend fun watchCallState() {
        while (callStateProvider.isInCallOrUnknown()) {
            delay(callPollMillis)
        }
        delay(postCallDelayMillis)
        releaseHeld()
    }

    /** 보류된 요청을 한 번만 알리고 각자의 무응답 타이머를 시작한다. */
    private suspend fun releaseHeld() {
        mutex.withLock {
            if (callStateProvider.isInCallOrUnknown()) {
                callWatcher = null
                ensureCallWatcherLocked()
                return
            }
            val ids = heldIds.toList()
            heldIds.clear()
            ids.forEach { id ->
                val request = pendingMap[id] ?: return@forEach
                if (request.status == ApprovalStatus.PENDING) {
                    startTimeoutLocked(id)
                    _events.tryEmit(ApprovalEvent.Requested(request))
                }
            }
            callWatcher = null
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 30_000L
        const val DEFAULT_CALL_POLL_MILLIS = 1_000L
        const val DEFAULT_POST_CALL_DELAY_MILLIS = 3_000L
        const val MAX_DECISIONS = 100
    }
}
