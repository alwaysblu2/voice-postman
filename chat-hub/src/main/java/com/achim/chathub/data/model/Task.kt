package com.achim.chathub.data.model

import java.time.Instant

/**
 * 작업 상태 머신.
 *
 * 정상 흐름: CREATED -> ROUTED -> RUNNING -> REPORTED -> REVIEWED -> COMPLETED
 * 예외 상태: FAILED, CANCELLED, PAUSED
 */
enum class TaskStatus {
    CREATED,
    ROUTED,
    RUNNING,
    REPORTED,
    REVIEWED,
    COMPLETED,
    FAILED,
    CANCELLED,
    PAUSED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED || this == CANCELLED
}

/**
 * 허브가 관리하는 작업 한 건.
 *
 * [expiresAt] 기본값은 생성 시각 + 30분이다. [isExpired]로 만료를 판단하고,
 * 실제 차단은 LoopGuard가 함께 담당한다.
 */
data class Task(
    val taskId: String,
    val conversationId: String,
    val requesterId: String,
    val title: String = "",
    val assigneeId: String? = null,
    val status: TaskStatus = TaskStatus.CREATED,
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = createdAt,
    val expiresAt: Instant = createdAt.plusSeconds(DEFAULT_TTL_MINUTES * 60L),
    val hopCount: Int = 0,
    val reportCount: Int = 0
) {
    fun isExpired(now: Instant = Instant.now()): Boolean = now.isAfter(expiresAt)

    /** 상태 머신 규칙에 따라 [next]로 갈 수 있는지 검사한다. */
    fun canTransitionTo(next: TaskStatus): Boolean {
        if (next == status) return true
        if (status.isTerminal) return false
        if (next == TaskStatus.PAUSED || next == TaskStatus.CANCELLED || next == TaskStatus.FAILED) return true
        return when (status) {
            TaskStatus.CREATED -> next == TaskStatus.ROUTED
            TaskStatus.ROUTED -> next == TaskStatus.RUNNING || next == TaskStatus.REPORTED
            TaskStatus.RUNNING -> next == TaskStatus.REPORTED || next == TaskStatus.ROUTED
            TaskStatus.REPORTED -> next == TaskStatus.REVIEWED || next == TaskStatus.RUNNING
            TaskStatus.REVIEWED ->
                next == TaskStatus.COMPLETED || next == TaskStatus.REPORTED || next == TaskStatus.RUNNING
            TaskStatus.PAUSED ->
                next == TaskStatus.CREATED || next == TaskStatus.ROUTED ||
                    next == TaskStatus.RUNNING || next == TaskStatus.REPORTED
            TaskStatus.COMPLETED, TaskStatus.FAILED, TaskStatus.CANCELLED -> false
        }
    }

    /** 허용된 전이면 새 [Task]를, 불허면 null을 돌려준다. */
    fun transition(next: TaskStatus, now: Instant = Instant.now()): Task? {
        if (!canTransitionTo(next)) return null
        if (next == status) return this
        return copy(status = next, updatedAt = now)
    }

    companion object {
        /** 작업 만료 기본값(분). 지시서 초기 정책 30분. */
        const val DEFAULT_TTL_MINUTES: Long = 30L

        fun defaultExpiresAt(now: Instant = Instant.now()): Instant =
            now.plusSeconds(DEFAULT_TTL_MINUTES * 60L)

        fun create(
            taskId: String,
            conversationId: String,
            requesterId: String,
            title: String = "",
            ttlMinutes: Long = DEFAULT_TTL_MINUTES,
            now: Instant = Instant.now()
        ): Task = Task(
            taskId = taskId,
            conversationId = conversationId,
            requesterId = requesterId,
            title = title,
            status = TaskStatus.CREATED,
            createdAt = now,
            updatedAt = now,
            expiresAt = now.plusSeconds(ttlMinutes * 60L)
        )
    }
}
