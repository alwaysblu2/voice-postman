package com.achim.chathub.core

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 사용자 수동 일시정지 제어.
 *
 * 일시정지 상태는 항상 다른 라우팅 규칙보다 우선한다(LoopGuard가 가장 먼저 검사).
 */
interface PauseController {
    val isPaused: Boolean

    fun pause()

    fun resume()
}

/** 스레드 안전한 기본 구현. 프로세스가 살아 있는 동안 상태를 유지한다. */
class DefaultPauseController(
    initiallyPaused: Boolean = false
) : PauseController {
    private val paused = AtomicBoolean(initiallyPaused)

    override val isPaused: Boolean
        get() = paused.get()

    override fun pause() {
        paused.set(true)
    }

    override fun resume() {
        paused.set(false)
    }
}
