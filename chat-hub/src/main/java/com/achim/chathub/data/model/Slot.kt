package com.achim.chathub.data.model

import java.time.Instant

enum class SlotStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    FAILED;

    val isTerminal: Boolean
        get() = this == COMPLETED || this == FAILED
}

/**
 * 하나의 작업을 담당자별 하위 작업으로 나눈 단위.
 *
 * [attemptId]는 재시도 구분 번호이며 중복 판정 키와는 별개의 개념이다.
 * 전송 실패 후 같은 내용을 재시도하면 [nextAttempt]로 번호만 올린다.
 */
data class Slot(
    val slotId: String,
    val taskId: String,
    val assignee: String,
    val instruction: String,
    val status: SlotStatus = SlotStatus.PENDING,
    val attemptId: Int = 1,
    val hopCount: Int = 0,
    val createdAt: Instant = Instant.now(),
    val updatedAt: Instant = Instant.now()
) {
    fun start(now: Instant = Instant.now()): Slot =
        copy(status = SlotStatus.RUNNING, updatedAt = now)

    fun nextAttempt(
        instruction: String = this.instruction,
        hopCount: Int = this.hopCount,
        now: Instant = Instant.now()
    ): Slot = copy(
        instruction = instruction,
        status = SlotStatus.PENDING,
        attemptId = attemptId + 1,
        hopCount = hopCount,
        updatedAt = now
    )

    fun complete(now: Instant = Instant.now()): Slot =
        copy(status = SlotStatus.COMPLETED, updatedAt = now)

    fun fail(now: Instant = Instant.now()): Slot =
        copy(status = SlotStatus.FAILED, updatedAt = now)
}
