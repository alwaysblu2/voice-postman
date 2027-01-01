package com.achim.chathub.core

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** 전달 차단 사유. */
enum class LoopBlockReason(val description: String) {
    PAUSED("사용자 수동 일시정지 상태"),
    SELF_FORWARD("자기 자신에게 전달 시도"),
    MAX_HOPS_EXCEEDED("최대 전달 홉 초과"),
    TASK_EXPIRED("작업 만료"),
    MISSING_CONTENT_HASH("본문 해시 누락")
}

sealed class LoopGuardDecision {
    object Allowed : LoopGuardDecision()
    data class Blocked(val reason: LoopBlockReason) : LoopGuardDecision()
}

/**
 * 무한 루프 차단 계약.
 *
 * - 최대 전달 홉 기본 3
 * - 자기 자신에게 전달 차단
 * - 자동 재귀 호출 금지(라우터는 스스로를 재호출하지 않는다)
 * - 사용자 수동 일시정지가 항상 최우선
 * - 작업 만료 기본 30분(Task.expiresAt)
 *
 * 같은 본문 재전송은 허용한다(중복 차단 없음).
 */
interface LoopGuard {
    /**
     * 전달 가능 여부를 판정한다.
     * 검사 순서: 수동 일시정지 → 자기 자신 전달 → 최대 홉 → 해시 누락 → 만료.
     */
    fun evaluate(
        taskId: String,
        senderId: String,
        receiverId: String,
        contentHash: String,
        hopCount: Int
    ): LoopGuardDecision

    /** 지시서 초안 시그니처. [evaluate] 결과가 Allowed일 때만 true. */
    fun canForward(
        taskId: String,
        senderId: String,
        receiverId: String,
        contentHash: String,
        hopCount: Int
    ): Boolean = evaluate(taskId, senderId, receiverId, contentHash, hopCount) == LoopGuardDecision.Allowed

    /** 작업 만료 시각을 등록한다(기본 +30분 값은 Task.expiresAt). */
    fun registerTask(taskId: String, expiresAt: Instant)

    fun clearTask(taskId: String)

    fun pauseAll()

    fun resume()

    val isPaused: Boolean
}

/** 기본 구현. 상태는 ConcurrentHashMap으로 스레드 안전하게 관리한다. */
class DefaultLoopGuard(
    private val pauseController: PauseController,
    private val maxHops: Int = DEFAULT_MAX_HOPS,
    private val clock: () -> Instant = { Instant.now() }
) : LoopGuard {

    private val taskExpiry = ConcurrentHashMap<String, Instant>()

    override fun evaluate(
        taskId: String,
        senderId: String,
        receiverId: String,
        contentHash: String,
        hopCount: Int
    ): LoopGuardDecision {
        if (pauseController.isPaused) return LoopGuardDecision.Blocked(LoopBlockReason.PAUSED)
        if (senderId == receiverId) return LoopGuardDecision.Blocked(LoopBlockReason.SELF_FORWARD)
        if (hopCount > maxHops) return LoopGuardDecision.Blocked(LoopBlockReason.MAX_HOPS_EXCEEDED)
        if (contentHash.isBlank()) return LoopGuardDecision.Blocked(LoopBlockReason.MISSING_CONTENT_HASH)
        val expiresAt = taskExpiry[taskId]
        if (expiresAt != null && clock().isAfter(expiresAt)) {
            return LoopGuardDecision.Blocked(LoopBlockReason.TASK_EXPIRED)
        }
        return LoopGuardDecision.Allowed
    }

    override fun registerTask(taskId: String, expiresAt: Instant) {
        taskExpiry[taskId] = expiresAt
    }

    override fun clearTask(taskId: String) {
        taskExpiry.remove(taskId)
    }

    override fun pauseAll() {
        pauseController.pause()
    }

    override fun resume() {
        pauseController.resume()
    }

    override val isPaused: Boolean
        get() = pauseController.isPaused

    companion object {
        const val DEFAULT_MAX_HOPS = 3
    }
}
