/**************************************************************************
 * 음성우체부 (VoicePost) — 답변 읽어주기 대기 상태 (메모리 전용)
 *
 * AI 앱으로 문장을 보내는 데 성공하면 "지금 이 패키지의 새 답변을 기다리는 중"을
 * 앱 프로세스 안에서만 기억합니다(저장 안 함, 타임아웃 90초).
 * 읽은 화면 내용은 어디에도 저장하거나 전송하지 않습니다.
 **************************************************************************/

package org.teslasoft.assistant.util

import android.os.SystemClock

object AiReplyReader {
    const val TIMEOUT_MS = 90_000L
    const val DELIVERY_TIMEOUT_MS = 30_000L
    private const val DUPLICATE_QUEUE_WINDOW_MS = 20_000L

    /** Why insertion/auto-send gave up, so the floating window can show it. */
    enum class Failure {
        INPUT_NOT_FOUND,
        INSERT_FAILED,
        SEND_BUTTON_NOT_FOUND,
        TARGET_NOT_FOREGROUND,
        TIMEOUT
    }

    /**
     * Delivery pipeline stages (v5.1). "Clicked" and "actually sent" are
     * separate stages: a click request alone never counts as sent.
     */
    enum class Stage {
        DRAFTING,
        AWAITING_TARGET,
        READY,
        LAUNCH_REQUESTED,
        TARGET_WINDOW,
        INPUTTING,
        SEND_READY,
        SEND_CLICKED,
        WAITING_REPLY,
        READING,
        DONE,
        FAILED
    }

    @Volatile
    private var targetPackage: String? = null

    @Volatile
    private var sentText: String = ""

    @Volatile
    private var startedAt: Long = 0L

    @Volatile
    private var waitForReply: Boolean = true

    @Volatile
    private var deliveryPending: Boolean = false

    @Volatile
    private var speaking: Boolean = false
    private var playbackComplete: Boolean = false
    private var hasSpokenThisSession: Boolean = false

    @Volatile
    private var deliveryConfirmed: Boolean = false

    @Volatile
    private var sendConfirmed: Boolean = false

    @Volatile
    private var continuousMode: Boolean = false

    @Volatile
    private var foregroundPackage: String? = null

    @Volatile
    private var failure: Failure? = null

    @Volatile
    private var stage: Stage = Stage.READY

    /** True when the target app window is missing and the user should tap "AI 앱 열기". */
    @Volatile
    private var needsUserOpen: Boolean = false

    /**
     * One delivery, gathered into a single object (v5.3): when it ends the
     * whole session is discarded instead of clearing fields one by one,
     * which is how stale target/flags blocked a second send to the same AI.
     */
    data class SendSession(
        val id: Long,
        val targetPackage: String,
        val text: String,
        val startedAt: Long,
        val waitForReply: Boolean,
        val deliverText: Boolean
    )

    @Volatile
    private var session: SendSession? = null
    private var nextSessionId = 0L

    @Volatile
    private var ownCommMode: Boolean = false

    @Volatile
    private var speakDeferred: Boolean = false

    @Volatile
    private var gestureActive: Boolean = false

    private var listener: ((String?, Long) -> Unit)? = null
    private var launchHandler: ((String) -> Boolean)? = null
    private var stopHandler: (() -> Unit)? = null
    private var stateListener: (() -> Unit)? = null
    private var targetVisibleHandler: ((String) -> Boolean)? = null
    private var currentWindowHandler: (() -> String?)? = null
    private var returnToPackageHandler: ((String) -> Boolean)? = null

    /**
     * Queues [sentText] for direct insertion into [targetPackage]'s input field.
     * When [waitForReply] is true, the same target is then watched for its reply.
     */
    @Synchronized
    fun awaitReply(
        targetPackage: String,
        sentText: String,
        waitForReply: Boolean = true,
        deliverText: Boolean = true
    ): Boolean {
        // v5.2: queueing the same text for the same app again while the
        // first delivery is still being inserted/sent must not restart the
        // pipeline (that re-inserted the sentence). A genuinely new send of
        // the same words is allowed once the previous one was sent, failed,
        // or is older than the duplicate window.
        if (deliverText && sentText.isNotBlank() &&
            targetPackage == this.targetPackage &&
            DuplicateGuard.normalize(sentText) == DuplicateGuard.normalize(this.sentText) &&
            (deliveryPending || (deliveryConfirmed && !sendConfirmed)) &&
            SystemClock.elapsedRealtime() - startedAt < DUPLICATE_QUEUE_WINDOW_MS
        ) {
            return false
        }
        nextSessionId++
        session = SendSession(
            nextSessionId, targetPackage, sentText,
            SystemClock.elapsedRealtime(), waitForReply,
            deliverText && sentText.isNotBlank()
        )
        this.targetPackage = targetPackage
        this.sentText = sentText
        this.startedAt = SystemClock.elapsedRealtime()
        this.waitForReply = waitForReply
        this.deliveryPending = deliverText && sentText.isNotBlank()
        this.deliveryConfirmed = false
        this.sendConfirmed = false
        this.failure = null
        this.needsUserOpen = false
        this.speakDeferred = false
        this.playbackComplete = false
        this.hasSpokenThisSession = false
        this.gestureActive = false
        this.stage = if (deliveryPending) Stage.LAUNCH_REQUESTED else Stage.WAITING_REPLY
        listener?.invoke(targetPackage, session?.id ?: 0L)
        notifyState()
        return true
    }

    /** Text still waiting to be inserted into the target app's input field, if any. */
    @Synchronized
    fun pendingDeliveryText(): String {
        if (!deliveryPending) return ""
        // While waiting for the user to tap "AI 앱 열기", do not expire the
        // delivery; the floating window caps the total wait instead.
        if (!needsUserOpen &&
            SystemClock.elapsedRealtime() - startedAt > DELIVERY_TIMEOUT_MS
        ) {
            deliveryPending = false
            if (failure == null) failure = Failure.TIMEOUT
            if (!waitForReply) {
                resetLocked(keepFailure = true)
            }
            return ""
        }
        return sentText
    }

    @Synchronized
    fun markDelivered() {
        if (!deliveryPending) return
        deliveryPending = false
        deliveryConfirmed = true
        needsUserOpen = false
        stage = Stage.SEND_READY
        // Keep the target briefly even when reply reading is off: the service
        // still has to tap Send and confirm that the text left the input.
        // activeTarget() clears it after DELIVERY_TIMEOUT_MS.
        notifyState()
    }

    @Synchronized
    fun isWaitForReply(): Boolean = waitForReply

    @Synchronized
    fun isDeliveryConfirmed(): Boolean = deliveryConfirmed

    @Synchronized
    fun markSendConfirmed() {
        if (sendConfirmed) return
        sendConfirmed = true
        needsUserOpen = false
        gestureActive = false
        playbackComplete = false
        hasSpokenThisSession = false
        speaking = false
        stage = Stage.WAITING_REPLY
        notifyState()
    }

    @Synchronized
    fun setStage(value: Stage) {
        if (stage == value) return
        stage = value
        notifyState()
    }

    @Synchronized
    fun stage(): Stage = stage

    @Synchronized
    fun setNeedsUserOpen(value: Boolean) {
        if (needsUserOpen == value) return
        needsUserOpen = value
        if (value) {
            gestureActive = false
        } else if (failure == Failure.TARGET_NOT_FOREGROUND) {
            failure = null
        }
        notifyState()
    }

    @Synchronized
    fun needsUserOpen(): Boolean = needsUserOpen

    /**
     * The user tapped "AI 앱 열기": clear the foreground failure, extend the
     * delivery window, and re-notify the accessibility service so insertion
     * retries against the now-open app. Send-click counts are NOT reset in
     * the service, so an uncertain earlier click cannot duplicate the message.
     */
    @Synchronized
    fun resumeAfterUserOpen(): Boolean {
        val pkg = targetPackage ?: return false
        failure = null
        needsUserOpen = false
        gestureActive = false
        startedAt = SystemClock.elapsedRealtime()
        if (!deliveryConfirmed && sentText.isNotBlank()) {
            deliveryPending = true
            stage = Stage.LAUNCH_REQUESTED
        }
        listener?.invoke(pkg, session?.id ?: 0L)
        notifyState()
        return true
    }

    @Synchronized
    fun isSendConfirmed(): Boolean = sendConfirmed

    @Synchronized
    fun markFailure(value: Failure) {
        // v5.4: TARGET_NOT_FOREGROUND keeps the session alive so tapping
        // "○○ 앱 열기" can actually resume insertion/send instead of
        // hitting a wiped targetPackage. Only hard failures or MAX_WAIT_MS
        // timeout discard the session.
        if (value == Failure.TARGET_NOT_FOREGROUND && targetPackage != null) {
            needsUserOpen = true
            gestureActive = false
            failure = value
            notifyState()
            return
        }
        if (failure == null) {
            failure = value
            gestureActive = false
            stage = Stage.FAILED
            // FAILED always goes through reset(): discard the whole session
            // so the next send (even to the same AI) starts clean. The
            // failure itself stays readable for the floating window.
            val keepStage = stage
            resetLocked(keepFailure = true)
            stage = keepStage
            notifyState()
        }
    }

    @Synchronized
    fun failureReason(): Failure? = failure

    fun setContinuousMode(enabled: Boolean) {
        continuousMode = enabled
        notifyState()
    }

    fun isContinuousMode(): Boolean = continuousMode

    fun setForegroundPackage(packageName: String?) {
        foregroundPackage = packageName?.takeIf { it.isNotEmpty() }
    }

    fun foregroundPackage(): String? = foregroundPackage

    /** ver10: 우리 세션이 통화 모드(블루투스/조용하게)를 잡고 있는지. 전화 감지에서 구분용. */
    fun setOwnCommMode(active: Boolean) {
        ownCommMode = active
    }

    fun isOwnCommMode(): Boolean = ownCommMode

    fun setSpeakDeferred(deferred: Boolean) {
        speakDeferred = deferred
        notifyState()
    }

    fun isSpeakDeferred(): Boolean = speakDeferred

    fun setGestureActive(active: Boolean) {
        if (gestureActive == active) return
        gestureActive = active
        notifyState()
    }

    fun isGestureActive(): Boolean = gestureActive

    /**
     * Returns the package we are waiting for, or null when nothing is pending or the
     * wait has expired. Expired state is cleared.
     */
    @Synchronized
    fun activeTarget(): String? {
        val pkg = targetPackage ?: return null
        val limit = if (waitForReply) TIMEOUT_MS else DELIVERY_TIMEOUT_MS
        if (!needsUserOpen && SystemClock.elapsedRealtime() - startedAt > limit) {
            if (failure == null) failure = Failure.TIMEOUT
            resetLocked(keepFailure = true)
            return null
        }
        return pkg
    }

    /** Current target without checking the timeout (used when re-applying filters). */
    @Synchronized
    fun peekTarget(): String? = targetPackage

    @Synchronized
    fun sentText(): String = sentText

    @Synchronized
    fun isSpeaking(): Boolean = speaking

    @Synchronized
    fun setSpeaking(value: Boolean) {
        if (speaking == value) return
        speaking = value
        if (value) {
            speakDeferred = false
            playbackComplete = false
            hasSpokenThisSession = true
            stage = Stage.READING
            notifyState()
        } else if (stage == Stage.READING) {
            stage = Stage.WAITING_REPLY
            notifyState()
        }
    }

    /** 연이은 답변 감시 중 타임아웃을 연장한다. */
    @Synchronized
    fun bumpWatchDeadline() {
        if (targetPackage != null) {
            startedAt = SystemClock.elapsedRealtime()
            waitForReply = true
            if (!playbackComplete) {
                stage = Stage.WAITING_REPLY
            }
            notifyState()
        }
    }

    /** 낭독 큐가 비었을 때 — '답변 기다리는 중' 해제 신호 */
    @Synchronized
    fun markPlaybackComplete() {
        speaking = false
        speakDeferred = false
        playbackComplete = true
        waitForReply = false
        stage = Stage.DONE
        notifyState()
    }

    @Synchronized
    fun isPlaybackComplete(): Boolean = playbackComplete

    @Synchronized
    fun hasSpokenThisSession(): Boolean = hasSpokenThisSession

    /** Discards the current SendSession whole and returns to READY. */
    @Synchronized
    fun reset(keepFailure: Boolean = true) {
        resetLocked(keepFailure)
    }

    private fun resetLocked(keepFailure: Boolean) {
        val had = targetPackage != null || session != null
        session = null
        targetPackage = null
        sentText = ""
        startedAt = 0L
        deliveryPending = false
        deliveryConfirmed = false
        sendConfirmed = false
        needsUserOpen = false
        gestureActive = false
        if (!keepFailure) failure = null
        if (stage != Stage.READING && stage != Stage.FAILED && stage != Stage.DONE) {
            stage = Stage.READY
        }
        // Keep the failure readable until the next awaitReply() so the
        // floating window can still show why it gave up.
        if (had) {
            listener?.invoke(null, 0L)
            notifyState()
        }
    }

    @Synchronized
    fun clear() {
        speakDeferred = false
        resetLocked(keepFailure = true)
        if (stage != Stage.READING) stage = Stage.READY
    }

    @Synchronized
    fun sessionId(): Long = session?.id ?: 0L

    fun setLaunchHandler(h: ((String) -> Boolean)?) {
        launchHandler = h
    }

    /** Asks the accessibility service to start [packageName] (fallback launch path). */
    fun requestLaunch(packageName: String): Boolean {
        return try {
            launchHandler?.invoke(packageName) == true
        } catch (_: Exception) {
            false
        }
    }

    fun setTargetVisibleHandler(h: ((String) -> Boolean)?) {
        targetVisibleHandler = h
    }

    /** Checks via the live accessibility window list whether [packageName] is currently on screen. */
    fun isTargetVisible(packageName: String): Boolean {
        return try {
            targetVisibleHandler?.invoke(packageName) == true
        } catch (_: Exception) {
            false
        }
    }

    fun setCurrentWindowHandler(h: (() -> String?)?) {
        currentWindowHandler = h
    }

    /** Returns the package name of the currently active application window, if visible. */
    fun currentWindowPackage(): String? {
        return try {
            currentWindowHandler?.invoke()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    fun setReturnToPackageHandler(h: ((String) -> Boolean)?) {
        returnToPackageHandler = h
    }

    /** Brings the app the user was originally viewing back to the front. */
    fun requestReturnToPackage(packageName: String): Boolean {
        if (packageName.isEmpty()) return false
        return try {
            returnToPackageHandler?.invoke(packageName) == true
        } catch (_: Exception) {
            false
        }
    }

    /** Stops the reply reading that is in progress and cancels any pending wait. */
    fun requestStop() {
        val handler = stopHandler
        if (handler != null) {
            try {
                handler.invoke()
            } catch (_: Exception) {
                // ignore
            }
        }
        clear()
    }

    @Synchronized
    fun setTargetListener(l: ((String?, Long) -> Unit)?) {
        listener = l
    }

    @Synchronized
    fun setStopHandler(h: (() -> Unit)?) {
        stopHandler = h
    }

    @Synchronized
    fun setStateListener(l: (() -> Unit)?) {
        stateListener = l
    }

    private fun notifyState() {
        val l = stateListener
        if (l != null) {
            try {
                l.invoke()
            } catch (_: Exception) {
                // ignore
            }
        }
    }
}
