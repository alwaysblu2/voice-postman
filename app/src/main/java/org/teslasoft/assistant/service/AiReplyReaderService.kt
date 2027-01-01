/**************************************************************************
 * 음성우체부 (VoicePost) — AI 앱 답변 읽어주기 (AccessibilityService)
 *
 * 사용자가 문장을 보낸 AI 앱의 화면에서 새로 나타난 답변 텍스트를 읽어 TTS로 읽어 줍니다.
 * - 대기 중이 아닐 때는 자기 자신(음성우체부) 패키지만 이벤트를 받습니다.
 * - 답변을 기다리는 동안에는 그 대상 AI 앱 패키지 하나만 이벤트를 받습니다.
 *   (packageNames = null 로 모든 앱을 감시하지 않습니다.)
 * - 읽기가 끝나거나 취소되거나 90초가 지나면 다시 자기 자신 패키지로 돌립니다.
 * - 읽은 화면 내용은 메모리에서 바로 TTS로만 넘기며 어디에도 저장하거나 전송하지 않습니다.
 * - 답변 텍스트가 1.5초 동안 바뀌지 않을 때만 최종으로 읽습니다(디바운스).
 * - ver10: "응" 1자 짧은 답변도 읽고, 오디오 모드는 세션 내내 고정합니다.
 * - 대기 1회당 답변 하나만 읽습니다.
 * - 읽어 줄 목소리는 사용자가 '목소리 고르기'에서 고른 한국어 음성을 사용합니다.
 **************************************************************************/

package org.teslasoft.assistant.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.teslasoft.assistant.ui.activities.VoicePostMainActivity
import org.teslasoft.assistant.util.AiPostOffice
import org.teslasoft.assistant.util.AiReplyReader
import org.teslasoft.assistant.util.DuplicateGuard
import org.teslasoft.assistant.util.AudioRouteController
import org.teslasoft.assistant.util.VoiceSettings
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.Executor

class AiReplyReaderService : AccessibilityService() {

    private data class TextHit(
        val text: String,
        val inScroll: Boolean,
        val top: Int,
        val order: Int
    )

    private val handler = Handler(Looper.getMainLooper())
    private var pendingVoiceHubFinal: String? = null
    private val speakHubFinal = object : Runnable {
        override fun run() {
            val text = pendingVoiceHubFinal ?: return
            if (com.achim.chathub.core.VoicePriority.isBusy() || speaking || AiReplyReader.isSpeakDeferred()) {
                handler.postDelayed(this, 500L)
                return
            }
            pendingVoiceHubFinal = null
            speakAloud(text)
        }
    }
    private val mainExecutor = Executor { runnable -> handler.post(runnable) }
    private val whitespaceRegex = Regex("\\s+")

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsInitFailed = false
    private var pendingSpeak: String? = null // legacy single-slot; prefer speakQueue
    /** ver4: 연이은 답변을 순서대로 낭독하는 큐 (덮어쓰지 않음) */
    private val speakQueue: ArrayDeque<String> = ArrayDeque()
    private var activeSpeakText: String = ""
    private var lastChunkUtteranceId: String = ""
    private var speaking = false
    private var audioFocusRequest: AudioFocusRequest? = null
    private var modeChangedListener: Any? = null

    private var pendingCandidate = ""
    private var pendingNorm = ""
    private var lastReadNorm = ""
    private var lastReadAt = 0L

    // A reply wait must never treat the answer that was already on screen as new.
    // Capture that screen as a baseline, then wait until the delivered text has
    // actually been sent before looking for a reply candidate.
    private var watchTarget: String? = null
    private var watchSessionId = 0L
    private var inputWriteSessionId = 0L
    private var targetPollAttempts = 0
    private var baselineCaptured = false
    private val baselineNorms = HashSet<String>()
    /** ver10: 기준선에 있던 글의 개수. 짧은 글은 개수가 늘어난 만큼만 새 글로 본다. */
    private val baselineCounts = HashMap<String, Int>()
    /** 이미 읽어 준 답변 정규화 집합 — 같은 내용 재낭독 방지 */
    private val spokenNorms = HashSet<String>()
    /** ver10: 이미 읽어 준 짧은 글의 개수. 같은 "응"이 새로 또 오면 개수 증가로 구분한다. */
    private val spokenCounts = HashMap<String, Int>()
    private var deliveredInputSeen = false
    private var sentObserved = false

    private var insertScheduled = false
    private var autoSendScheduled = false
    private var scanScheduled = false
    private var insertScheduledSessionId = 0L
    private var autoSendScheduledSessionId = 0L
    private var scanScheduledSessionId = 0L
    private var commitScheduledSessionId = 0L

    private val scanRunnable = Runnable {
        scanScheduled = false
        if (isStaleSession(scanScheduledSessionId)) return@Runnable
        scanActiveWindow()
    }
    private val commitRunnable = Runnable {
        if (isStaleSession(commitScheduledSessionId)) return@Runnable
        commitPendingCandidate()
    }
    private val insertRunnable = Runnable {
        insertScheduled = false
        if (isStaleSession(insertScheduledSessionId)) return@Runnable
        insertPendingText()
    }
    private val autoSendRunnable = Runnable {
        autoSendScheduled = false
        if (isStaleSession(autoSendScheduledSessionId)) return@Runnable
        clickSendButton()
    }
    private val callRetryRunnable = Runnable {
        val engine = tts
        if (ttsReady && engine != null) {
            pendingSpeak = null
            drainSpeakQueue()
        } else if (speakQueue.isEmpty() && pendingSpeak.isNullOrEmpty()) {
            AiReplyReader.setSpeakDeferred(false)
        }
    }

    private var insertAttempts = 0
    private var lastInsertFailure = AiReplyReader.Failure.INPUT_NOT_FOUND
    private var autoSendAttempts = 0
    // v5.1 send state: one ACTION_CLICK, then (only with evidence the text
    // is still unsent) one gesture tap. Never re-click on uncertainty.
    private var sendActionClicks = 0
    private var sendGestureUsed = false
    private var sendClickedAt = 0L
    private var targetMissingSince = 0L
    // v5.2 (c): paste is a one-shot fallback per delivery, and only after a
    // successful ACTION_SET_TEXT has had time to become visible. Pasting
    // right after a set-text whose verification read a stale tree appended
    // the clipboard copy glued to the inserted text ("문장문장").
    private var deliveryGuardKey = ""
    private var pasteAttempted = false
    private var setTextFirstMissAt = 0L

    private fun isStaleSession(scheduledId: Long): Boolean {
        return scheduledId == 0L || AiReplyReader.sessionId() != scheduledId
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private val targetListener: (String?, Long) -> Unit = { target, sessionId ->
        handler.post { applyPackageFilter(target, sessionId) }
    }

    // v5.3/v5.4: poll getWindows() right after a launch request instead of
    // depending only on window-change events. When the same AI app is
    // already in front, no window event fires, which stalled a second
    // send to the same AI in LAUNCH_REQUESTED.
    private val targetPollRunnable = object : Runnable {
        override fun run() {
            val target = AiReplyReader.activeTarget() ?: return
            if (isStaleSession(watchSessionId)) return
            if (targetRoot(target) != null) {
                noteTargetPresent(target)
                targetPollAttempts = 0
                if (AiReplyReader.pendingDeliveryText().isNotEmpty()) {
                    scheduleInsert(80L, allowDelayShorten = true)
                } else if (AiReplyReader.isDeliveryConfirmed() &&
                    !AiReplyReader.isSendConfirmed()
                ) {
                    scheduleAutoSend(150L, allowDelayShorten = false)
                }
                return
            }
            noteTargetMissing()
            targetPollAttempts++
            val stillWaitingDelivery = AiReplyReader.pendingDeliveryText().isNotEmpty() ||
                (AiReplyReader.isDeliveryConfirmed() && !AiReplyReader.isSendConfirmed())
            if (stillWaitingDelivery &&
                (AiReplyReader.needsUserOpen() || targetPollAttempts <= MAX_TARGET_POLL_ATTEMPTS)
            ) {
                val delay = if (AiReplyReader.needsUserOpen()) TARGET_POLL_OPEN_WAIT_MS else TARGET_POLL_MS
                handler.postDelayed(this, delay)
            }
        }
    }

    private val timeoutRunnable = Runnable {
        // activeTarget() clears the wait and notifies targetListener(null) after 90 seconds.
        val active = AiReplyReader.activeTarget()
        if (active == null) {
            applyPackageFilter(null, 0L)
        } else {
            scheduleTimeout(active)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            val info = serviceInfo
            if (info != null) {
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
                info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                info.flags = info.flags or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                info.notificationTimeout = 300L
            }
        } catch (_: Exception) {
            // keep the XML configuration if the runtime update is not possible
        }
        AiReplyReader.setTargetListener(targetListener)
        AiReplyReader.setStopHandler({ stopByUser() })
        AiReplyReader.setTargetVisibleHandler { pkg -> targetRoot(pkg) != null }
        AiReplyReader.setCurrentWindowHandler { currentActiveAppPackage() }
        AiReplyReader.setReturnToPackageHandler { pkg -> returnToAppPackage(pkg) }
        // v5.3 fallback launch path: if the overlay button's startActivity
        // is refused, the accessibility service tries starting the app.
        AiReplyReader.setLaunchHandler { pkg ->
            try {
                val intent = packageManager.getLaunchIntentForPackage(pkg)
                    ?: return@setLaunchHandler false
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
                true
            } catch (_: Exception) {
                false
            }
        }
        registerAudioModeListener()
        applyPackageFilter(AiReplyReader.peekTarget(), AiReplyReader.sessionId())
    }

    private fun registerAudioModeListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (modeChangedListener != null) return
        try {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
            val listener = AudioManager.OnModeChangedListener { mode ->
                val callActive = mode == AudioManager.MODE_IN_CALL ||
                    mode == AudioManager.MODE_RINGTONE ||
                    mode == AudioManager.MODE_CALL_SCREENING ||
                    (mode == AudioManager.MODE_IN_COMMUNICATION && !AiReplyReader.isOwnCommMode())
                if (callActive && speaking) {
                    deferCurrentSpeechForCall()
                }
            }
            am.addOnModeChangedListener(mainExecutor, listener)
            modeChangedListener = listener
        } catch (_: Exception) {
            // Polling check inside actuallySpeak still guards calls.
        }
    }

    private fun unregisterAudioModeListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = modeChangedListener as? AudioManager.OnModeChangedListener ?: return
        modeChangedListener = null
        try {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager
            am?.removeOnModeChangedListener(listener)
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun deferCurrentSpeechForCall() {
        val textToHold = activeSpeakText
        try {
            tts?.stop()
        } catch (_: Exception) {
            // ignore
        }
        abandonAudioFocus()
        speaking = false
        AiReplyReader.setSpeaking(false)
        if (textToHold.isNotBlank()) {
            pendingSpeak = textToHold
            AiReplyReader.setSpeakDeferred(true)
            handler.removeCallbacks(callRetryRunnable)
            handler.postDelayed(callRetryRunnable, CALL_RETRY_MS)
        }
    }

    /**
     * Strict package filter: watch ONLY the single AI app we are waiting for a reply from.
     * When idle (or after reading, cancelling or timing out), watch ONLY VoicePost itself.
     * packageNames is never set to null (which would mean every app on the phone).
     */
    private fun applyPackageFilter(target: String?, sessionId: Long = 0L) {
        // Reset per SendSession, not per package: a second send to the
        // SAME AI is a new session and must clear every flag/baseline.
        if (watchTarget != target || (sessionId != 0L && watchSessionId != sessionId) ||
            (target == null && watchSessionId != 0L)
        ) {
            watchTarget = target
            watchSessionId = sessionId
            inputWriteSessionId = 0L
            targetPollAttempts = 0
            handler.removeCallbacks(targetPollRunnable)
            handler.removeCallbacks(insertRunnable)
            handler.removeCallbacks(autoSendRunnable)
            handler.removeCallbacks(scanRunnable)
            insertScheduled = false
            autoSendScheduled = false
            scanScheduled = false
            insertScheduledSessionId = 0L
            autoSendScheduledSessionId = 0L
            scanScheduledSessionId = 0L
            commitScheduledSessionId = 0L
            baselineCaptured = false
            baselineNorms.clear()
            baselineCounts.clear()
            spokenNorms.clear()
            spokenCounts.clear()
            speakQueue.clear()
            pendingSpeak = null
            deliveredInputSeen = false
            sentObserved = false
            autoSendAttempts = 0
            sendActionClicks = 0
            sendGestureUsed = false
            sendClickedAt = 0L
            targetMissingSince = 0L
            deliveryGuardKey = ""
            pasteAttempted = false
            setTextFirstMissAt = 0L
            AiReplyReader.setGestureActive(false)
            cancelPendingCandidate()
        }
        try {
            val info = serviceInfo ?: return
            info.packageNames = if (!target.isNullOrEmpty()) {
                arrayOf(target)
            } else {
                // Idle: watch VoicePost plus designated AI apps only, so we
                // know which AI app is currently on screen in continuous mode.
                (listOf(packageName) + AiPostOffice.getDesignatedPackages(this))
                    .distinct()
                    .toTypedArray()
            }
            setServiceInfo(info)
        } catch (_: Exception) {
            // the per-event package check in onAccessibilityEvent still enforces the filter
        }
        if (!target.isNullOrEmpty() && AiReplyReader.pendingDeliveryText().isNotEmpty()) {
            insertAttempts = 0
            autoSendAttempts = 0
            targetMissingSince = 0L
            AiReplyReader.setStage(AiReplyReader.Stage.LAUNCH_REQUESTED)
            scheduleInsert(120L, allowDelayShorten = true)
            handler.removeCallbacks(targetPollRunnable)
            handler.postDelayed(targetPollRunnable, TARGET_POLL_MS)
        } else if (!target.isNullOrEmpty() && AiReplyReader.isDeliveryConfirmed() &&
            !AiReplyReader.isSendConfirmed()
        ) {
            // Resume after the user opened the app: text is already in the
            // input, so go straight back to the send step.
            autoSendAttempts = 0
            targetMissingSince = 0L
            scheduleAutoSend(250L, allowDelayShorten = true)
            handler.removeCallbacks(targetPollRunnable)
            handler.postDelayed(targetPollRunnable, TARGET_POLL_MS)
        }
        scheduleTimeout(target)
    }

    private fun scheduleTimeout(target: String?) {
        try {
            handler.removeCallbacks(timeoutRunnable)
            if (!target.isNullOrEmpty()) {
                val limit = if (AiReplyReader.isWaitForReply()) {
                    AiReplyReader.TIMEOUT_MS
                } else {
                    AiReplyReader.DELIVERY_TIMEOUT_MS
                }
                handler.postDelayed(timeoutRunnable, limit + 1000L)
            }
        } catch (_: Exception) {
            // ignore
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val eventType = event.eventType
        if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            syncForegroundFromWindows()
            // A window appeared/disappeared (target app opened, keyboard, ...).
            val target = AiReplyReader.activeTarget() ?: return
            if (targetRoot(target) != null) {
                noteTargetPresent(target)
                captureBaselineIfNeeded(target)
                if (AiReplyReader.pendingDeliveryText().isNotEmpty()) {
                    scheduleInsert(80L, allowDelayShorten = false)
                } else if (AiReplyReader.isDeliveryConfirmed() &&
                    !AiReplyReader.isSendConfirmed()
                ) {
                    scheduleAutoSend(150L, allowDelayShorten = false)
                }
            }
            return
        }
        if (eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            return
        }
        val pkg = event.packageName?.toString() ?: return
        if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (AiPostOffice.getDesignatedPackages(this).contains(pkg)) {
                AiReplyReader.setForegroundPackage(pkg)
            } else if (pkg != packageName) {
                // Non-designated app came to front: clear stale AI foreground state.
                AiReplyReader.setForegroundPackage(null)
            }
        }
        if (pkg == packageName) return
        val target = AiReplyReader.activeTarget() ?: return
        if (pkg != target) return
        if (targetRoot(target) != null) {
            noteTargetPresent(target)
        }
        captureBaselineIfNeeded(target)
        if (AiReplyReader.pendingDeliveryText().isNotEmpty()) {
            // Do not cancel-and-delay an already-pending insert on noisy events.
            scheduleInsert(80L, allowDelayShorten = false)
            return
        }
        if (AiReplyReader.isDeliveryConfirmed() && !AiReplyReader.isSendConfirmed()) {
            // Respect an in-flight SEND_CONFIRM_WAIT_MS instead of starving/shortening it.
            scheduleAutoSend(150L, allowDelayShorten = false)
            return
        }
        if (!AiPostOffice.isReplyReaderEnabled(this)) return

        scheduleScan(SCAN_DELAY_MS)
    }

    private fun syncForegroundFromWindows() {
        val windows = try {
            windows
        } catch (_: Exception) {
            return
        } ?: return
        for (window in windows) {
            try {
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION && window.isActive) {
                    val pkg = window.root?.packageName?.toString()
                    if (!pkg.isNullOrEmpty() && pkg != packageName) {
                        val designated = AiPostOffice.getDesignatedPackages(this)
                        AiReplyReader.setForegroundPackage(if (designated.contains(pkg)) pkg else null)
                    }
                    return
                }
            } catch (_: Exception) {
                // ignore transient window disappearance
            }
        }
    }

    /** Returns the package of the application window currently shown to the user. */
    private fun currentActiveAppPackage(): String? {
        val windows = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!windows.isNullOrEmpty()) {
            var fallback: String? = null
            for (window in windows) {
                try {
                    if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val pkg = window.root?.packageName?.toString()?.takeIf { it.isNotEmpty() } ?: continue
                    if (window.isActive) return pkg
                    if (window.isFocused && fallback == null) fallback = pkg
                    if (fallback == null) fallback = pkg
                } catch (_: Exception) {
                    // ignore transient window disappearance
                }
            }
            if (fallback != null) return fallback
        }
        return try {
            rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    /** Brings the original app window (or home screen) back to the front. */
    private fun returnToAppPackage(pkg: String): Boolean {
        return try {
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val homePkg = packageManager.resolveActivity(homeIntent, 0)?.activityInfo?.packageName
            if (pkg == homePkg) {
                return performGlobalAction(GLOBAL_ACTION_HOME)
            }
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(intent)
                true
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun scheduleInsert(delayMs: Long, allowDelayShorten: Boolean = true) {
        val sid = AiReplyReader.sessionId()
        if (sid == 0L) return
        if (insertScheduled && insertScheduledSessionId == sid && !allowDelayShorten) {
            return
        }
        handler.removeCallbacks(insertRunnable)
        insertScheduled = true
        insertScheduledSessionId = sid
        handler.postDelayed(insertRunnable, delayMs)
    }

    private fun scheduleScan(delayMs: Long) {
        val sid = AiReplyReader.sessionId()
        if (sid == 0L) return
        handler.removeCallbacks(scanRunnable)
        scanScheduled = true
        scanScheduledSessionId = sid
        handler.postDelayed(scanRunnable, delayMs)
    }

    /**
     * v5.1 foreground judgment: rootInActiveWindow alone is not enough (the
     * active window can be the keyboard, system UI, or our own overlay).
     * Look through getWindows() for a normal application window of the target
     * package, preferring active/focused ones, and return a FRESH root from
     * that window. Nodes from an older tree are never reused for clicking.
     */
    private fun targetRoot(target: String): AccessibilityNodeInfo? {
        val windows = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!windows.isNullOrEmpty()) {
            var best: AccessibilityNodeInfo? = null
            var bestScore = -1
            var otherAppActive = false
            for (window in windows) {
                try {
                    if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = window.root ?: continue
                    val pkg = root.packageName?.toString()
                    if (pkg == target) {
                        var score = 0
                        if (window.isActive) score += 4
                        if (window.isFocused) score += 2
                        if (score > bestScore) {
                            bestScore = score
                            best = root
                        }
                    } else if (!pkg.isNullOrEmpty() && pkg != packageName && window.isActive) {
                        otherAppActive = true
                    }
                } catch (_: Exception) {
                    // Window disappeared while listing; skip it.
                }
            }
            if (best != null) {
                // Accept an active/focused target window, or a target window
                // when no other app is active (keyboard/overlay on top).
                if (bestScore > 0 || !otherAppActive) return best
                return null
            }
        }
        // Fallback: active window root, only when it really is the target.
        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return null
        val rootPkg = try {
            root.packageName?.toString()
        } catch (_: Exception) {
            null
        }
        return if (rootPkg == target) root else null
    }

    /** Target window missing: after a short grace, ask the user to tap "AI 앱 열기". */
    private fun noteTargetMissing() {
        val now = SystemClock.elapsedRealtime()
        if (targetMissingSince == 0L) targetMissingSince = now
        if (now - targetMissingSince > TARGET_OPEN_GRACE_MS) {
            AiReplyReader.setNeedsUserOpen(true)
        }
    }

    private fun noteTargetPresent(target: String) {
        targetMissingSince = 0L
        AiReplyReader.setNeedsUserOpen(false)
        AiReplyReader.setForegroundPackage(target)
    }

    /**
     * Inserts the dictated text directly into the target app's input field.
     * Clipboard paste alone is unreliable because many AI apps do not read the
     * clipboard automatically; ACTION_SET_TEXT writes into the editable node.
     */
    private fun insertPendingText() {
        val text = AiReplyReader.pendingDeliveryText()
        if (text.isEmpty()) return
        val target = AiReplyReader.activeTarget() ?: return
        val currentSessionId = AiReplyReader.sessionId()
        val guardKey = target + "|" + DuplicateGuard.normalize(text)
        if (guardKey != deliveryGuardKey) {
            deliveryGuardKey = guardKey
            pasteAttempted = false
            setTextFirstMissAt = 0L
        }
        val root = targetRoot(target)
        if (root == null) {
            lastInsertFailure = AiReplyReader.Failure.TARGET_NOT_FOREGROUND
            noteTargetMissing()
            retryInsert()
            return
        }
        noteTargetPresent(target)
        AiReplyReader.setStage(AiReplyReader.Stage.INPUTTING)
        captureBaseline(root)

        val input = findBestInput(root)
        if (input == null) {
            lastInsertFailure = AiReplyReader.Failure.INPUT_NOT_FOUND
            retryInsert()
            return
        }

        val current = try {
            input.text?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val hint = try {
            input.hintText?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        // v5.2 (c): already in the input (ignoring spacing/punctuation the
        // target app may have reformatted) -> never append a second copy.
        if (current != hint && DuplicateGuard.containsNormalized(current, text)) {
            deliveredInputSeen = true
            markDeliveredOnce()
            // Let the accessibility tree settle after insertion before
            // looking for a FRESH send-button node.
            scheduleAutoSend(SEND_SETTLE_MS, allowDelayShorten = true)
            return
        }

        // If ACTION_SET_TEXT already returned true in this session, give the
        // app tree SET_TEXT_VISIBLE_WAIT_MS to redraw before trying the
        // one-shot paste fallback (fixes the v5.3 infinite recheck deadlock).
        val wroteThisSession = inputWriteSessionId == currentSessionId && currentSessionId != 0L
        if (wroteThisSession) {
            if (verifyInsertedText(target, text)) {
                deliveredInputSeen = true
                markDeliveredOnce()
                scheduleAutoSend(SEND_SETTLE_MS, allowDelayShorten = true)
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (setTextFirstMissAt == 0L) setTextFirstMissAt = now
            if (now - setTextFirstMissAt < SET_TEXT_VISIBLE_WAIT_MS) {
                scheduleInsert(SET_TEXT_RECHECK_MS, allowDelayShorten = true)
                return
            }
            // Wait expired and fresh tree still lacks the text: fall through
            // to the one-shot paste fallback (or fail loudly if already pasted).
        } else {
            try {
                input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                input.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (_: Exception) {
                // Some custom inputs accept ACTION_SET_TEXT without focus/click.
            }

            // v5.3/v5.4: replace the whole input, never append to what is there.
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    text
                )
            }
            val setOk = try {
                input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            } catch (_: Exception) {
                false
            }
            if (setOk) inputWriteSessionId = currentSessionId
            if (setOk && verifyInsertedText(target, text)) {
                deliveredInputSeen = true
                markDeliveredOnce()
                scheduleAutoSend(SEND_SETTLE_MS, allowDelayShorten = true)
                return
            }
            if (setOk) {
                val now = SystemClock.elapsedRealtime()
                if (setTextFirstMissAt == 0L) setTextFirstMissAt = now
                if (now - setTextFirstMissAt < SET_TEXT_VISIBLE_WAIT_MS) {
                    scheduleInsert(SET_TEXT_RECHECK_MS, allowDelayShorten = true)
                    return
                }
            }
        }

        // Fallback for inputs that reject ACTION_SET_TEXT (or silently ignore it)
        // but accept paste. One paste per delivery, only after a fresh re-read.
        if (pasteAttempted) {
            lastInsertFailure = AiReplyReader.Failure.INSERT_FAILED
            retryInsert()
            return
        }
        val freshRoot = targetRoot(target)
        val freshInput = freshRoot?.let { findBestInput(it) }
        val freshCurrent = try {
            freshInput?.text?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val freshHint = try {
            freshInput?.hintText?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (freshCurrent != freshHint &&
            DuplicateGuard.containsNormalized(freshCurrent, text)
        ) {
            deliveredInputSeen = true
            markDeliveredOnce()
            scheduleAutoSend(SEND_SETTLE_MS, allowDelayShorten = true)
            return
        }
        pasteAttempted = true
        val pasteTarget = freshInput ?: input
        // Clear first (and select-all if any residual text remains) so
        // ACTION_PASTE replaces instead of appending onto existing text.
        val cleared = try {
            val clearArgs = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, ""
                )
            }
            pasteTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
        } catch (_: Exception) {
            false
        }
        if (!cleared && freshCurrent.isNotEmpty() && freshCurrent != freshHint) {
            try {
                val selArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, freshCurrent.length)
                }
                pasteTarget.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selArgs)
            } catch (_: Exception) {
                // ignore
            }
        }
        val pasteOk = try {
            pasteTarget.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (_: Exception) {
            false
        }
        if (pasteOk && verifyInsertedText(target, text)) {
            deliveredInputSeen = true
            markDeliveredOnce()
            scheduleAutoSend(SEND_SETTLE_MS, allowDelayShorten = true)
        } else {
            // Never paste again for this delivery: a retry re-checks the
            // input contents first, so a late-appearing paste cannot double.
            lastInsertFailure = AiReplyReader.Failure.INSERT_FAILED
            retryInsert()
        }
    }

    /** Marks delivery and re-arms the one-shot paste guard for the next text. */
    private fun markDeliveredOnce() {
        pasteAttempted = false
        setTextFirstMissAt = 0L
        AiReplyReader.markDelivered()
    }

    /** Verifies insertion against a FRESH target-window tree, never stale nodes. */
    private fun verifyInsertedText(target: String, text: String): Boolean {
        val freshRoot = targetRoot(target) ?: return false
        val candidates = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        collectInputs(freshRoot, 0, intArrayOf(0), candidates)
        return candidates.any { (_, node) ->
            try {
                DuplicateGuard.containsNormalized(node.text?.toString().orEmpty(), text)
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun captureBaselineIfNeeded(target: String) {
        if (baselineCaptured) return
        val root = targetRoot(target) ?: return
        captureBaseline(root)
    }

    private fun captureBaseline(root: AccessibilityNodeInfo) {
        if (baselineCaptured) return
        val hits = ArrayList<TextHit>()
        try {
            collectTexts(root, false, 0, intArrayOf(0), hits)
        } catch (_: Exception) {
            return
        }
        for (hit in dedupHits(hits)) {
            val norm = normalize(hit.text.trim())
            if (norm.isEmpty()) continue
            // ver10: 짧은 기존 글도 개수까지 기록한다. 그래야 기존 "응"은
            // 안 읽고, 새로 또 온 "응"은 개수 증가로 읽을 수 있다.
            baselineCounts[norm] = (baselineCounts[norm] ?: 0) + 1
            if (norm.length >= 4) baselineNorms.add(norm)
        }
        baselineCaptured = true
    }

    /**
     * 같은 글이 부모/자식 노드에 중복으로 잡히는 경우를 하나로 합친다.
     * 같은 내용+같은 세로 위치면 같은 화면 글자로 본다.
     */
    private fun dedupHits(hits: List<TextHit>): List<TextHit> {
        val seen = HashSet<Pair<String, Int>>()
        val out = ArrayList<TextHit>()
        for (hit in hits) {
            val norm = normalize(hit.text.trim())
            if (norm.isEmpty()) continue
            if (seen.add(norm to hit.top)) out.add(hit)
        }
        return out
    }


    private fun markSpoken(text: String) {
        val norm = normalize(text)
        if (norm.length >= 4) spokenNorms.add(norm)
        // 문단 단위도 등록해 부분 재등장 시 스킵
        for (part in text.split(Regex("[\n\r]+"))) {
            val p = normalize(part)
            if (p.length >= 8) spokenNorms.add(p)
        }
    }

    /**
     * ver10: 후보로 확정된 글의 문단별 개수를 기록한다. commit에서 한 번만 부른다
     * (actuallySpeak의 markSpoken과 겹쳐 세면 같은 짧은 답변이 두 번 온 경우를 놓친다).
     */
    private fun noteSpokenCandidate(text: String) {
        for (part in text.split(Regex("[\n\r]+"))) {
            val norm = normalize(part.trim())
            if (norm.isEmpty()) continue
            spokenCounts[norm] = (spokenCounts[norm] ?: 0) + 1
        }
    }

    private fun isBaselineText(norm: String): Boolean {
        if (baselineNorms.contains(norm)) return true
        // Avoid swallowing whole new paragraphs just because they share a short
        // phrase with an earlier message on screen.
        return baselineNorms.any { base ->
            base.length >= MIN_CANDIDATE_LEN &&
                norm.length >= BASELINE_SUBSTRING_MIN_LEN &&
                (norm.contains(base) || base.contains(norm))
        }
    }

    private fun updateSentObserved(root: AccessibilityNodeInfo) {
        if (sentObserved) return
        val sentNorm = normalize(AiReplyReader.sentText())
        if (sentNorm.isEmpty()) return

        // The dictated text appearing as a normal chat bubble means it was sent.
        val hits = ArrayList<TextHit>()
        try {
            collectTexts(root, false, 0, intArrayOf(0), hits)
        } catch (_: Exception) {
            // ignore and try the input-field signal below
        }
        if (hits.any { hit ->
                val norm = normalize(hit.text)
                !isBaselineText(norm) && (
                    norm == sentNorm ||
                        (sentNorm.length >= 12 && norm.contains(sentNorm)) ||
                        (norm.length >= 12 && sentNorm.contains(norm))
                    )
            }
        ) {
            sentObserved = true
            AiReplyReader.markSendConfirmed()
            return
        }

        // Or: the text was verified in the input field and has now left it,
        // which is what happens when the user taps Send.
        if (deliveredInputSeen) {
            val input = findBestInput(root)
            val current = try {
                input?.text?.toString().orEmpty()
            } catch (_: Exception) {
                ""
            }
            if (!DuplicateGuard.containsNormalized(current, AiReplyReader.sentText())) {
                sentObserved = true
                AiReplyReader.markSendConfirmed()
            }
        }
    }

    private fun scheduleAutoSend(delayMs: Long, allowDelayShorten: Boolean = true) {
        val sid = AiReplyReader.sessionId()
        if (sid == 0L) return
        if (autoSendScheduled && autoSendScheduledSessionId == sid && !allowDelayShorten) {
            return
        }
        handler.removeCallbacks(autoSendRunnable)
        autoSendScheduled = true
        autoSendScheduledSessionId = sid
        handler.postDelayed(autoSendRunnable, delayMs)
    }

    /**
     * v5.1/v5.4 send pipeline: after the dictated text is verified in the input,
     * wait for the tree to settle, re-query a FRESH target window and send
     * button, check enabled/visible/clickable, click ONCE, then confirm the
     * actual send from screen evidence (bubble appears / input cleared).
     * On uncertainty we never re-click immediately (duplicate risk); only
     * when the text is still sitting in the input after a wait do we use the
     * one dispatchGesture fallback tap inside the fresh button bounds.
     */
    private fun clickSendButton() {
        if (sentObserved) return
        val target = AiReplyReader.activeTarget() ?: return
        val sentText = AiReplyReader.sentText()
        if (sentText.isBlank()) return
        val root = targetRoot(target)
        if (root == null) {
            noteTargetMissing()
            retryAutoSend(AiReplyReader.Failure.TARGET_NOT_FOREGROUND)
            return
        }
        noteTargetPresent(target)

        updateSentObserved(root)
        if (sentObserved) return

        val input = findBestInput(root)
        val current = try {
            input?.text?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val textStillInInput = input != null &&
            DuplicateGuard.containsNormalized(current, sentText)
        if (!textStillInInput || input == null) {
            // Input not showing our text: either still redrawing, or the send
            // already happened without a visible bubble yet. Wait and check
            // again instead of clicking anything.
            retryAutoSend()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (sendActionClicks > 0 || sendGestureUsed) {
            // Already tapped. The text still being in the input after a
            // proper wait is evidence it did NOT send.
            val remaining = SEND_CONFIRM_WAIT_MS - (now - sendClickedAt)
            if (remaining > 0L) {
                scheduleAutoSend(remaining.coerceAtLeast(250L), allowDelayShorten = true)
                return
            }
            if (!sendGestureUsed) {
                val button = findSendButton(root, input)
                if (button != null && gestureTapNode(button)) {
                    sendGestureUsed = true
                    sendClickedAt = now
                    AiReplyReader.setStage(AiReplyReader.Stage.SEND_CLICKED)
                    scheduleAutoSend(SEND_CONFIRM_WAIT_MS, allowDelayShorten = true)
                    return
                }
                // Gesture could not even be dispatched: fall through to fail.
            }
            AiReplyReader.markFailure(AiReplyReader.Failure.SEND_BUTTON_NOT_FOUND)
            return
        }

        val sendButton = findSendButton(root, input)
        if (sendButton == null) {
            retryAutoSend(AiReplyReader.Failure.SEND_BUTTON_NOT_FOUND)
            return
        }
        AiReplyReader.setStage(AiReplyReader.Stage.SEND_READY)
        if (clickNodeOrParent(sendButton)) {
            sendActionClicks++
            sendClickedAt = now
            AiReplyReader.setStage(AiReplyReader.Stage.SEND_CLICKED)
            // Confirm from screen evidence; do not assume the click sent it.
            scheduleAutoSend(SEND_CONFIRM_WAIT_MS, allowDelayShorten = true)
        } else {
            // ACTION_CLICK was not performed at all, so nothing was sent:
            // the one gesture fallback is safe here.
            if (gestureTapNode(sendButton)) {
                sendGestureUsed = true
                sendClickedAt = now
                AiReplyReader.setStage(AiReplyReader.Stage.SEND_CLICKED)
                scheduleAutoSend(SEND_CONFIRM_WAIT_MS, allowDelayShorten = true)
            } else {
                retryAutoSend(AiReplyReader.Failure.SEND_BUTTON_NOT_FOUND)
            }
        }
    }

    /** One coordinate tap inside the node's screen bounds (fallback only). */
    private fun gestureTapNode(node: AccessibilityNodeInfo): Boolean {
        val bounds = Rect()
        try {
            node.getBoundsInScreen(bounds)
        } catch (_: Exception) {
            return false
        }
        if (bounds.isEmpty) return false
        val sid = AiReplyReader.sessionId()
        val path = Path().apply {
            moveTo(bounds.exactCenterX(), bounds.exactCenterY())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        AiReplyReader.setGestureActive(true)
        val dispatched = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        AiReplyReader.setGestureActive(false)
                        if (isStaleSession(sid)) return
                        // Completion only means the tap happened; the send
                        // itself is confirmed from screen evidence later.
                        scheduleAutoSend(SEND_CONFIRM_WAIT_MS, allowDelayShorten = false)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        AiReplyReader.setGestureActive(false)
                        if (isStaleSession(sid)) return
                        scheduleAutoSend(400L, allowDelayShorten = false)
                    }
                },
                handler
            )
        } catch (_: Exception) {
            false
        }
        if (!dispatched) AiReplyReader.setGestureActive(false)
        return dispatched
    }

    private fun retryAutoSend(
        reason: AiReplyReader.Failure = AiReplyReader.Failure.SEND_BUTTON_NOT_FOUND
    ) {
        if (reason == AiReplyReader.Failure.TARGET_NOT_FOREGROUND && AiReplyReader.needsUserOpen()) {
            // Keep session alive while waiting for the user to tap "○○ 앱 열기".
            handler.removeCallbacks(targetPollRunnable)
            handler.postDelayed(targetPollRunnable, TARGET_POLL_OPEN_WAIT_MS)
            return
        }
        autoSendAttempts++
        if (autoSendAttempts <= MAX_AUTO_SEND_ATTEMPTS) {
            scheduleAutoSend(400L, allowDelayShorten = true)
        } else if (!sentObserved) {
            AiReplyReader.markFailure(reason)
        }
    }

    private fun findSendButton(
        root: AccessibilityNodeInfo,
        input: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        val inputBounds = Rect()
        try {
            input.getBoundsInScreen(inputBounds)
        } catch (_: Exception) {
            return null
        }
        val candidates = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        collectSendButtons(root, inputBounds, 0, intArrayOf(0), candidates)
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun collectSendButtons(
        node: AccessibilityNodeInfo?,
        inputBounds: Rect,
        depth: Int,
        counter: IntArray,
        out: ArrayList<Pair<Int, AccessibilityNodeInfo>>
    ) {
        if (node == null || depth > MAX_TREE_DEPTH || counter[0] >= MAX_TREE_NODES) return
        counter[0]++

        try {
            if (node.isVisibleToUser && node.isEnabled && !node.isEditable) {
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                val visibleLabel = listOf(
                    node.text?.toString().orEmpty(),
                    node.contentDescription?.toString().orEmpty(),
                    node.hintText?.toString().orEmpty()
                ).joinToString(" ").lowercase(Locale.KOREAN)
                val fullLabel = (visibleLabel + " " + node.viewIdResourceName.orEmpty())
                    .lowercase(Locale.KOREAN)
                val cls = node.className?.toString().orEmpty()
                val excludedWords = listOf(
                    "음성", "마이크", "녹음", "첨부", "파일", "사진", "카메라", "갤러리",
                    "추가", "검색", "중지", "취소", "닫기", "voice", "microphone", "record",
                    "attach", "file", "photo", "camera", "gallery", "add", "search",
                    "stop", "cancel", "close"
                )
                val sendWords = listOf(
                    "보내기", "전송", "메시지 보내기", "질문 보내기", "send", "submit"
                )
                val hasVisibleSendLabel = sendWords.any { visibleLabel.contains(it) }
                val hasSendLabel = hasVisibleSendLabel || sendWords.any { fullLabel.contains(it) }
                // Do not reject an explicit send button just because its resource
                // id happens to contain a word like "add" (e.g. add_message_send)
                // or "voice" (e.g. voice_or_send).
                val isExcluded = if (hasVisibleSendLabel) {
                    excludedWords.any { visibleLabel.contains(it) }
                } else {
                    excludedWords.any { fullLabel.contains(it) }
                }
                val centerY = bounds.centerY()
                val alignPad = dp(40)
                val belowPad = if (hasSendLabel) dp(76) else dp(40)
                val alignedWithInput = centerY >= inputBounds.top - alignPad &&
                    centerY <= inputBounds.bottom + belowPad
                val rightSide = bounds.centerX() > inputBounds.centerX()
                val minSize = dp(10)
                val maxSize = dp(120)
                val plausibleSize = bounds.width() in minSize..maxSize && bounds.height() in minSize..maxSize
                val hasClickAction = try {
                    node.actionList.any {
                        it.id == AccessibilityNodeInfo.ACTION_CLICK
                    }
                } catch (_: Exception) {
                    false
                }
                val buttonLike = node.isClickable || hasClickAction ||
                    cls.contains("Button", ignoreCase = true) ||
                    cls.contains("ImageView", ignoreCase = true)

                if (!isExcluded && buttonLike && plausibleSize && alignedWithInput && rightSide) {
                    var score = 0
                    if (hasVisibleSendLabel) score += 600
                    else if (hasSendLabel) score += 500
                    if (node.isClickable) score += 80
                    if (cls.contains("Button", ignoreCase = true)) score += 60
                    // Icon-only send buttons are normally the rightmost control
                    // on the same row as the input field.
                    score += (bounds.centerX() / 10).coerceIn(0, 200)
                    score -= kotlin.math.abs(centerY - inputBounds.centerY()) / 10
                    if (hasSendLabel || bounds.centerX() >= inputBounds.right - dp(48)) {
                        out.add(score to node)
                    }
                }
            }
        } catch (_: Exception) {
            // Skip nodes that disappear while the target app is drawing.
        }

        val childCount = try {
            node.childCount
        } catch (_: Exception) {
            0
        }
        for (i in 0 until childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            }
            if (child != null) collectSendButtons(child, inputBounds, depth + 1, counter, out)
        }
    }

    /**
     * Clicks the node or its FIRST clickable ancestor only. Climbing to a
     * large common parent can trigger unrelated actions, so ancestors with
     * huge bounds stop the climb.
     */
    private fun clickNodeOrParent(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        val maxAncestor = dp(240)
        while (current != null && depth < 4) {
            try {
                val bounds = Rect()
                current.getBoundsInScreen(bounds)
                if (bounds.width() > maxAncestor || bounds.height() > maxAncestor) return false
                if (current.isClickable && current.isEnabled && current.isVisibleToUser &&
                    current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                ) {
                    return true
                }
                if (current.isClickable) return false
            } catch (_: Exception) {
                // Try the parent; many icon buttons put the click handler there.
            }
            current = try {
                current.parent
            } catch (_: Exception) {
                null
            }
            depth++
        }
        return false
    }

    private fun retryInsert() {
        if (lastInsertFailure == AiReplyReader.Failure.TARGET_NOT_FOREGROUND &&
            AiReplyReader.needsUserOpen()
        ) {
            // Pause retry burn while waiting for the user to tap "○○ 앱 열기".
            handler.removeCallbacks(targetPollRunnable)
            handler.postDelayed(targetPollRunnable, TARGET_POLL_OPEN_WAIT_MS)
            return
        }
        insertAttempts++
        if (insertAttempts <= MAX_INSERT_ATTEMPTS &&
            AiReplyReader.pendingDeliveryText().isNotEmpty()
        ) {
            scheduleInsert(500L, allowDelayShorten = true)
        } else if (AiReplyReader.pendingDeliveryText().isNotEmpty()) {
            // Give up loudly: the floating window shows this reason.
            AiReplyReader.markFailure(lastInsertFailure)
        }
    }

    private fun findBestInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val candidates = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        collectInputs(root, 0, intArrayOf(0), candidates)
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun collectInputs(
        node: AccessibilityNodeInfo?,
        depth: Int,
        counter: IntArray,
        out: ArrayList<Pair<Int, AccessibilityNodeInfo>>
    ) {
        if (node == null || depth > MAX_TREE_DEPTH || counter[0] >= MAX_TREE_NODES) return
        counter[0]++

        try {
            val cls = node.className?.toString().orEmpty()
            val editable = node.isEditable ||
                cls.contains("EditText", ignoreCase = true) ||
                cls.contains("AutoCompleteTextView", ignoreCase = true)
            if (editable && node.isEnabled && node.isVisibleToUser && !node.isPassword) {
                var score = 0
                if (node.isFocused) score += 100
                if (node.isFocusable) score += 10
                if (cls.contains("EditText", ignoreCase = true)) score += 20

                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                // Chat inputs normally sit near the bottom and span most of the width.
                score += (bounds.top / 100).coerceIn(0, 30)
                score += (bounds.width() / 100).coerceIn(0, 20)

                val label = listOf(
                    node.hintText?.toString().orEmpty(),
                    node.contentDescription?.toString().orEmpty(),
                    node.viewIdResourceName.orEmpty()
                ).joinToString(" ").lowercase(Locale.KOREAN)
                val chatWords = listOf(
                    "메시지", "질문", "입력", "무엇", "채팅", "message", "ask", "chat", "prompt"
                )
                if (chatWords.any { label.contains(it) }) score += 60
                if (label.contains("검색") || label.contains("search")) score -= 80

                out.add(score to node)
            }
        } catch (_: Exception) {
            // Skip nodes that disappear while the target app is drawing.
        }

        val childCount = try {
            node.childCount
        } catch (_: Exception) {
            0
        }
        for (i in 0 until childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            }
            if (child != null) collectInputs(child, depth + 1, counter, out)
        }
    }

    private fun scanActiveWindow() {
        // ver4: 낭독 중에도 새 답변 후보를 계속 수집한다 (현재 낭독은 끊지 않음).
        if (!AiPostOffice.isReplyReaderEnabled(this)) {
            cancelPendingCandidate()
            return
        }
        val target = AiReplyReader.activeTarget()
        if (target == null) {
            cancelPendingCandidate()
            return
        }
        val root = targetRoot(target) ?: return
        captureBaseline(root)
        updateSentObserved(root)
        if (!sentObserved) {
            // The dictated text is still only sitting in the input field (or has
            // not arrived yet). Anything readable now is the previous answer.
            cancelPendingCandidate()
            return
        }

        val candidate = findCandidate(root)
        if (candidate.isEmpty()) {
            cancelPendingCandidate()
            return
        }
        val norm = normalize(candidate)
        if (norm == lastReadNorm) return
        if (norm == pendingNorm) return

        pendingCandidate = candidate
        pendingNorm = norm
        commitScheduledSessionId = AiReplyReader.sessionId()
        handler.removeCallbacks(commitRunnable)
        handler.postDelayed(commitRunnable, DEBOUNCE_MS)
    }

    private fun findCandidate(root: AccessibilityNodeInfo): String {
        val hits = ArrayList<TextHit>()
        val counter = intArrayOf(0)
        try {
            collectTexts(root, false, 0, counter, hits)
        } catch (_: Exception) {
            return ""
        }
        val sentNorm = normalize(AiReplyReader.sentText())
        val deduped = dedupHits(hits)
        val treeHasScroll = deduped.any { it.inScroll }
        val seenCounts = HashMap<String, Int>()
        val fresh = ArrayList<TextHit>()
        for (hit in deduped) {
            val stripped = hit.text.trim()
            val norm = normalize(stripped)
            if (norm.isEmpty()) continue
            val occurrence = (seenCounts[norm] ?: 0) + 1
            seenCounts[norm] = occurrence
            if (sentNorm.isNotEmpty() && isSentText(norm, sentNorm)) continue
            // 이미 읽은 긴 글의 '조각'만 스킵. 이전 답변을 포함하는 더 긴 새 답변은 허용.
            val fragmentOfSpoken = spokenNorms.any { spoken ->
                spoken.length >= 12 && norm.length < spoken.length && spoken.contains(norm)
            }
            if (norm.length >= MIN_CANDIDATE_LEN) {
                // 긴 글: 기존 판정 그대로 (기준선/읽은 글 집합)
                if (isBaselineText(norm)) continue
                if (spokenNorms.contains(norm)) continue
                if (fragmentOfSpoken) continue
                fresh.add(hit.copy(text = stripped))
            } else {
                // ver10 짧은 글(1~19자): 길이로 버리지 않고 종류로 제외한다.
                // 대화 스크롤 영역 안의 글만 보고(스크롤을 못 찾는 앱은 예외),
                // 시간·날짜·상태 문구·UI 라벨은 제외하며, 기준선 개수와
                // 이미 읽은 개수를 합친 것보다 새로 늘어난 만큼만 새 글로 본다.
                // 그래서 기존 "응"은 안 읽고, 새로 또 온 "응"은 읽으며,
                // 읽은 뒤 화면 갱신만으로는 다시 읽지 않는다.
                if (treeHasScroll && !hit.inScroll) continue
                if (isNonReplyShortText(norm)) continue
                if (fragmentOfSpoken) continue
                val known = (baselineCounts[norm] ?: 0) + (spokenCounts[norm] ?: 0)
                if (occurrence <= known) continue
                fresh.add(hit.copy(text = stripped))
            }
        }
        if (fresh.isEmpty()) return ""
        // A reply is often split into one accessibility node per paragraph.
        // Join the new paragraphs in screen order (DFS order tie-breaker)
        // instead of reading only the last one.
        val scrollHits = fresh.filter { it.inScroll }
        val pool = if (scrollHits.isNotEmpty()) scrollHits else fresh
        val ordered = pool.sortedWith(compareBy<TextHit>({ it.top }, { it.order }))
        val parts = ArrayList<String>()
        for (hit in ordered) {
            val norm = normalize(hit.text)
            if (parts.any {
                    val pNorm = normalize(it)
                    pNorm == norm || pNorm.contains(norm)
                }
            ) continue
            parts.removeAll {
                val pNorm = normalize(it)
                pNorm.length >= MIN_PARAGRAPH_NODE_LEN && norm.contains(pNorm)
            }
            parts.add(hit.text)
        }
        // ver10: 최소 길이 게이트 없음. "응" 1자도 후보가 된다.
        // (1.5초 무변화 디바운스와 새 글 판정이 오독을 막는다.)
        return parts.joinToString("\n")
    }

    /**
     * 짧은 글 중 답변이 아닌 것: 시간·날짜 표기, "생각 중" 같은 상태 문구,
     * 버튼/메뉴/역할 라벨, 글자 없는 기호. 길이와 무관하게 제외한다.
     */
    private fun isNonReplyShortText(norm: String): Boolean {
        if (norm.none { it.isLetterOrDigit() }) return true
        if (TIME_ONLY_REGEX.matches(norm)) return true
        if (DATE_ONLY_REGEX.matches(norm)) return true
        if (RELATIVE_TIME_REGEX.matches(norm)) return true
        if (STATUS_TEXT_REGEX.matches(norm)) return true
        if (norm in UI_LABEL_WORDS) return true
        return false
    }

    private fun isSentText(norm: String, sentNorm: String): Boolean {
        if (norm == sentNorm) return true
        // ver10: 내가 보낸 긴 문장 안에 "응" 같은 짧은 조각이 들어 있다는
        // 이유만으로 짧은 답변을 버리지 않는다. 조각 판정은 6자 이상만.
        if (norm.length >= MIN_PARAGRAPH_NODE_LEN &&
            sentNorm.length >= 12 && sentNorm.contains(norm)
        ) return true
        return false
    }

    private fun collectTexts(
        node: AccessibilityNodeInfo?,
        inScroll: Boolean,
        depth: Int,
        counter: IntArray,
        out: ArrayList<TextHit>
    ) {
        if (node == null || depth > MAX_TREE_DEPTH || counter[0] >= MAX_TREE_NODES) return
        val order = counter[0]++

        val cls = try {
            node.className?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        val scrollable = inScroll || isScrollContainer(node, cls)

        val text = try {
            node.text?.toString()
        } catch (_: Exception) {
            null
        }
        if (!text.isNullOrBlank() && !isExcludedNode(node, cls, text)) {
            val bounds = Rect()
            try {
                node.getBoundsInScreen(bounds)
            } catch (_: Exception) {
                // Keep traversal order when bounds are unavailable.
            }
            out.add(TextHit(text, scrollable, bounds.top, order))
        }

        val childCount = try {
            node.childCount
        } catch (_: Exception) {
            0
        }
        for (i in 0 until childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            }
            if (child != null) {
                collectTexts(child, scrollable, depth + 1, counter, out)
            }
        }
    }

    private fun isScrollContainer(node: AccessibilityNodeInfo, cls: String): Boolean {
        try {
            if (node.isScrollable) return true
        } catch (_: Exception) {
            // ignore
        }
        return cls.contains("ScrollView") ||
            cls.contains("RecyclerView") ||
            cls.contains("ListView") ||
            cls.contains("ViewPager") ||
            cls.contains("NestedScroll") ||
            cls.contains("WebView")
    }

    private fun isExcludedNode(node: AccessibilityNodeInfo, cls: String, text: String): Boolean {
        try {
            if (node.isEditable) return true
        } catch (_: Exception) {
            // ignore
        }
        if (cls.contains("EditText") || cls.contains("AutoCompleteTextView") || cls.contains("SearchView")) return true
        if (cls.endsWith("Button") || cls.endsWith("ImageButton") || cls.endsWith("CheckBox") ||
            cls.endsWith("Switch") || cls.endsWith("RadioButton") || cls.endsWith("ToggleButton") ||
            cls.endsWith("Chip")
        ) return true
        val hint = try {
            node.hintText?.toString()
        } catch (_: Exception) {
            null
        }
        if (!hint.isNullOrBlank() && hint == text) return true
        val id = try {
            node.viewIdResourceName.orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (id.contains("edit", ignoreCase = true) ||
            id.contains("input", ignoreCase = true) ||
            id.contains("hint", ignoreCase = true)
        ) return true
        return false
    }

    private fun normalize(s: String): String {
        return s.replace(whitespaceRegex, " ").trim().lowercase(Locale.KOREAN)
    }

    private fun cancelPendingCandidate() {
        handler.removeCallbacks(commitRunnable)
        commitScheduledSessionId = 0L
        pendingCandidate = ""
        pendingNorm = ""
    }

    private fun commitPendingCandidate() {
        val target = AiReplyReader.activeTarget() ?: AiReplyReader.peekTarget()
        if (target == null) {
            cancelPendingCandidate()
            return
        }
        if (!AiPostOffice.isReplyReaderEnabled(this)) {
            cancelPendingCandidate()
            return
        }
        val text = pendingCandidate
        val norm = pendingNorm
        if (text.isEmpty() || norm.isEmpty()) return
        if (norm == lastReadNorm) return
        // 큐에 이미 같은 본문이 있으면 중복 적재 안 함
        if (speakQueue.any { normalize(it) == norm }) return
        if (normalize(activeSpeakText) == norm) return

        val now = SystemClock.elapsedRealtime()
        // 낭독 중이 아닐 때만 짧은 간격 제한 (큐 적재는 허용)
        if (!speaking && lastReadAt > 0L && now - lastReadAt < MIN_READ_INTERVAL_MS) {
            commitScheduledSessionId = AiReplyReader.sessionId()
            handler.removeCallbacks(commitRunnable)
            handler.postDelayed(commitRunnable, MIN_READ_INTERVAL_MS - (now - lastReadAt))
            return
        }

        // Pass an existing reply to the hub only when it matches its session.
        val hubReply = org.teslasoft.assistant.util.VoiceHubLink.accept(target, AiReplyReader.sessionId(), text)
        pendingCandidate = ""
        pendingNorm = ""
        lastReadNorm = norm
        lastReadAt = now
        // ver4: clear로 감시를 끊지 않음. 연이은 답변을 위해 기한만 연장.
        AiReplyReader.bumpWatchDeadline()
        markSpoken(text)
        noteSpokenCandidate(text)
        if (hubReply == null) {
            enqueueSpeak(text)
        } else {
            com.achim.chathub.core.VoiceExchange.publish(hubReply)
            val finalText = text.trim().takeIf {
                hubReply.request.isLeader && hubReply.request.reportToVoice && it.startsWith("[최종]")
            }?.removePrefix("[최종]")?.trim()
            if (!finalText.isNullOrEmpty()) {
                enqueueSpeak(finalText)
            }
        }
    }

    private fun speakAloud(text: String) {
        enqueueSpeak(text)
    }

    /** 새 답변을 큐 뒤에 넣고, 낭독 중이 아니면 즉시 시작한다. 진행 중 낭독은 끊지 않는다. */
    private fun enqueueSpeak(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        val norm = normalize(body)
        if (norm.isEmpty()) return
        if (speakQueue.any { normalize(it) == norm }) return
        if (speaking && normalize(activeSpeakText) == norm) return
        speakQueue.addLast(body)
        drainSpeakQueue()
    }

    private fun drainSpeakQueue() {
        if (speaking) return
        val next = speakQueue.pollFirst() ?: run {
            AiReplyReader.setSpeakDeferred(false)
            return
        }
        val engine = tts
        if (engine != null && ttsReady) {
            actuallySpeak(engine, next)
            return
        }
        if (ttsInitFailed) {
            speakQueue.clear()
            return
        }
        // TTS 준비 전이면 다시 앞에 넣고 초기화
        speakQueue.addFirst(next)
        pendingSpeak = next
        AiReplyReader.setSpeakDeferred(true)
        ensureTts()
    }

    private fun ensureTts() {
        if (tts != null || ttsInitFailed) return
        try {
            tts = TextToSpeech(applicationContext, TextToSpeech.OnInitListener { status ->
                handleTtsInit(status)
            })
        } catch (_: Exception) {
            ttsInitFailed = true
            pendingSpeak = null
            AiReplyReader.setSpeakDeferred(false)
        }
    }

    private fun handleTtsInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ttsInitFailed = true
            pendingSpeak = null
            AiReplyReader.setSpeakDeferred(false)
            return
        }
        val engine = tts
        if (engine == null) {
            ttsInitFailed = true
            pendingSpeak = null
            AiReplyReader.setSpeakDeferred(false)
            return
        }
        // Use the Korean voice chosen in the voice picker (or the default Korean voice).
        if (!VoiceSettings.applyVoice(engine, applicationContext)) {
            ttsInitFailed = true
            pendingSpeak = null
            AiReplyReader.setSpeakDeferred(false)
            return
        }
        try {
            engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) {
                    // nothing to do
                }

                override fun onDone(utteranceId: String) {
                    if (utteranceId == lastChunkUtteranceId) {
                        handler.post { onSpeechFinished() }
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String) {
                    // 중간 청크 오류는 건너뛰고 마지막 청크에서만 종료
                    if (utteranceId == lastChunkUtteranceId || lastChunkUtteranceId.isEmpty()) {
                        handler.post { onSpeechFinished() }
                    }
                }

                override fun onError(utteranceId: String, errorCode: Int) {
                    if (utteranceId == lastChunkUtteranceId || lastChunkUtteranceId.isEmpty()) {
                        handler.post { onSpeechFinished() }
                    }
                }
            })
        } catch (_: Exception) {
            ttsInitFailed = true
            pendingSpeak = null
            AiReplyReader.setSpeakDeferred(false)
            return
        }
        applyModeAudioAttributes(engine)
        ttsReady = true
        pendingSpeak = null
        drainSpeakQueue()
    }

    private fun applyModeAudioAttributes(engine: TextToSpeech) {
        try {
            // ver10: 선택한 오디오 모드와 usage를 일치시킨다.
            // 블루투스/조용하게 = 통화 usage, 스피커 = 미디어 usage.
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
            engine.setAudioAttributes(
                AudioRouteController.speechAudioAttributes(applicationContext, am)
            )
        } catch (_: Exception) {
            // Keep default routing.
        }
    }

    private fun requestSpeechAudioFocus() {
        try {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
            // ver10: 오디오 포커스도 세션 모드와 같은 usage로 요청한다.
            val attrs = AudioRouteController.speechAudioAttributes(applicationContext, am)
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req)
        } catch (_: Exception) {
            // Audio focus is best-effort.
        }
    }

    private fun abandonAudioFocus() {
        val req = audioFocusRequest ?: return
        audioFocusRequest = null
        try {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager
            am?.abandonAudioFocusRequest(req)
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun inPhoneCall(): Boolean {
        return try {
            val mode = (getSystemService(AUDIO_SERVICE) as? AudioManager)?.mode
                ?: return false
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_CALL_SCREENING ||
                (mode == AudioManager.MODE_IN_COMMUNICATION && !AiReplyReader.isOwnCommMode())
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 빈 줄·목록 기호만 있는 줄은 건너뛰고, 문장 단위로 이어 읽는다.
     * 빈 청크가 TTS 오류를 내며 낭독이 멈추는 것을 막는다.
     */
    private fun splitIntoTtsChunks(text: String): List<String> {
        val maxLen = try {
            minOf(TTS_CHUNK_MAX_LEN, TextToSpeech.getMaxSpeechInputLength() - 100)
                .coerceAtLeast(500)
        } catch (_: Exception) {
            TTS_CHUNK_MAX_LEN
        }
        val cleaned = sanitizeForTts(text)
        if (cleaned.isEmpty()) return emptyList()
        if (cleaned.length <= maxLen) return listOf(cleaned)
        val chunks = ArrayList<String>()
        var remaining = cleaned
        while (remaining.isNotEmpty()) {
            if (remaining.length <= maxLen) {
                chunks.add(remaining)
                break
            }
            var cut = remaining.lastIndexOf('\n', maxLen)
            if (cut < maxLen / 3) {
                cut = maxOf(
                    remaining.lastIndexOf('.', maxLen),
                    remaining.lastIndexOf('!', maxLen),
                    remaining.lastIndexOf('?', maxLen),
                    remaining.lastIndexOf('。', maxLen)
                )
            }
            if (cut < maxLen / 3) {
                cut = remaining.lastIndexOf(' ', maxLen)
            }
            if (cut <= 0) cut = maxLen
            val part = remaining.substring(0, cut + 1).trim()
            if (part.isNotEmpty()) chunks.add(part)
            remaining = remaining.substring(cut + 1).trim()
        }
        return chunks.filter { it.isNotBlank() }.ifEmpty { listOf(cleaned.take(maxLen)) }
    }

    /** 빈 줄 제거, 목록 기호(•·- * 숫자.) 제거 후 본문만 남긴다. */
    private fun sanitizeForTts(text: String): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<String>()
        val bullet = Regex(
            """^[\s\u00A0]*(?:[•●○■□▪▫‣∙·]|[-*–—]|\d+[.)]|[a-zA-Z][.)])\s+"""
        )
        for (raw in lines) {
            var line = raw.trim()
            if (line.isEmpty()) continue
            line = bullet.replaceFirst(line, "").trim()
            if (line.isEmpty()) continue
            out.add(line)
        }
        return out.joinToString("\n").trim()
    }

    private fun actuallySpeak(engine: TextToSpeech, text: String) {
        // Never talk over a phone call/ring: hold the reply and retry shortly.
        if (inPhoneCall()) {
            // 진행하려던 항목을 큐 앞에 보존
            if (speakQueue.none { normalize(it) == normalize(text) }) {
                speakQueue.addFirst(text)
            }
            pendingSpeak = text
            AiReplyReader.setSpeakDeferred(true)
            handler.removeCallbacks(callRetryRunnable)
            handler.postDelayed(callRetryRunnable, CALL_RETRY_MS)
            return
        }
        try {
            // ver10: 듣던 모드 그대로 읽는다. SCO를 풀거나 미디어로 바꾸지 않는다.
            // 세션이 없으면(메인 화면 전송 등) 여기서 세션을 시작해 모드를 확정한다.
            try {
                val am = getSystemService(AUDIO_SERVICE) as? AudioManager
                if (am != null) {
                    AudioRouteController.rememberCurrentVolume(applicationContext, am)
                    AudioRouteController.preparePlayback(applicationContext, am)
                    AiReplyReader.setOwnCommMode(AudioRouteController.isOwnCommMode())
                }
            } catch (_: Exception) { }
            try {
                VoiceSettings.applyVoice(engine, applicationContext)
            } catch (_: Exception) {
                // keep the engine's current voice
            }
            applyModeAudioAttributes(engine)
            requestSpeechAudioFocus()
            val chunks = splitIntoTtsChunks(text)
            if (chunks.isEmpty()) {
                abandonAudioFocus()
                speaking = false
                activeSpeakText = ""
                AiReplyReader.setSpeaking(false)
                return
            }
            activeSpeakText = text
            markSpoken(text)
            lastChunkUtteranceId = "${UTTERANCE_ID}_${chunks.size - 1}"
            speaking = true
            AiReplyReader.setSpeaking(true)
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            var anyQueued = false
            var lastQueuedId = ""
            for (index in chunks.indices) {
                val chunk = chunks[index].trim()
                if (chunk.isEmpty()) continue
                val mode = if (!anyQueued) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                val id = "${UTTERANCE_ID}_$index"
                val result = engine.speak(chunk, mode, params, id)
                if (result == TextToSpeech.SUCCESS) {
                    anyQueued = true
                    lastQueuedId = id
                }
            }
            if (lastQueuedId.isNotEmpty()) lastChunkUtteranceId = lastQueuedId
            if (!anyQueued) {
                abandonAudioFocus()
                speaking = false
                activeSpeakText = ""
                lastChunkUtteranceId = ""
                AiReplyReader.setSpeaking(false)
            }
        } catch (_: Exception) {
            abandonAudioFocus()
            speaking = false
            activeSpeakText = ""
            AiReplyReader.setSpeaking(false)
        }
    }

    private fun onSpeechFinished() {
        if (!speaking) return
        speaking = false
        activeSpeakText = ""
        lastChunkUtteranceId = ""
        abandonAudioFocus()
        AiReplyReader.setSpeaking(false)
        if (speakQueue.isNotEmpty()) {
            handler.post { drainSpeakQueue() }
            return
        }
        // ver9: 낭독 큐 비면 대기 표시 해제 신호
        AiReplyReader.markPlaybackComplete()
        if (AiPostOffice.isContinuousMode(this)) return
        // ver10: 연속 대화가 아니면 여기서 오디오 세션을 정리한다.
        // (연속 대화에서는 FloatingVoiceService가 다음 청취 전에 정리한다.)
        try {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager
            if (am != null) AudioRouteController.rememberCurrentVolume(applicationContext, am)
            AudioRouteController.endSession(am)
            AiReplyReader.setOwnCommMode(false)
        } catch (_: Exception) { }
        if (!AiPostOffice.isReturnAfterReadEnabled(this)) return
        bringAppToFront()
    }

    /** Called from the main screen's "읽기 정지" button through AiReplyReader.requestStop(). */
    private fun stopByUser() {
        try {
            handler.removeCallbacks(scanRunnable)
            handler.removeCallbacks(commitRunnable)
            handler.removeCallbacks(insertRunnable)
            handler.removeCallbacks(autoSendRunnable)
            handler.removeCallbacks(targetPollRunnable)
            handler.removeCallbacks(callRetryRunnable)
            insertScheduled = false
            autoSendScheduled = false
            scanScheduled = false
            pendingSpeak = null
            speakQueue.clear()
            activeSpeakText = ""
            lastChunkUtteranceId = ""
            cancelPendingCandidate()
            tts?.stop()
        } catch (_: Exception) {
            // ignore
        }
        abandonAudioFocus()
        speaking = false
        AiReplyReader.setGestureActive(false)
        AiReplyReader.setSpeakDeferred(false)
        AiReplyReader.setSpeaking(false)
        // ver10: 사용자가 멈추면 오디오 세션도 정리한다.
        try {
            AudioRouteController.endSession(getSystemService(AUDIO_SERVICE) as? AudioManager)
            AiReplyReader.setOwnCommMode(false)
        } catch (_: Exception) { }
    }

    private fun bringAppToFront() {
        try {
            val intent = Intent(this, VoicePostMainActivity::class.java)
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            )
            startActivity(intent)
        } catch (_: Exception) {
            // ignore: returning to the app is optional
        }
    }

    override fun onInterrupt() {
        try {
            tts?.stop()
        } catch (_: Exception) {
            // ignore
        }
        abandonAudioFocus()
        speaking = false
        AiReplyReader.setGestureActive(false)
        AiReplyReader.setSpeaking(false)
    }

    override fun onDestroy() {
        handler.removeCallbacks(speakHubFinal)
        pendingVoiceHubFinal = null
        unregisterAudioModeListener()
        AiReplyReader.setTargetListener(null)
        AiReplyReader.setStopHandler(null)
        AiReplyReader.setLaunchHandler(null)
        AiReplyReader.setTargetVisibleHandler(null)
        AiReplyReader.setCurrentWindowHandler(null)
        AiReplyReader.setReturnToPackageHandler(null)
        handler.removeCallbacks(targetPollRunnable)
        handler.removeCallbacks(callRetryRunnable)
        try {
            handler.removeCallbacks(scanRunnable)
            handler.removeCallbacks(commitRunnable)
            handler.removeCallbacks(insertRunnable)
            handler.removeCallbacks(autoSendRunnable)
            handler.removeCallbacks(timeoutRunnable)
        } catch (_: Exception) {
            // ignore
        }
        try {
            tts?.stop()
        } catch (_: Exception) {
            // ignore
        }
        try {
            tts?.shutdown()
        } catch (_: Exception) {
            // ignore
        }
        abandonAudioFocus()
        try {
            AudioRouteController.endSession(getSystemService(AUDIO_SERVICE) as? AudioManager)
            AiReplyReader.setOwnCommMode(false)
        } catch (_: Exception) { }
        tts = null
        ttsReady = false
        pendingSpeak = null
        activeSpeakText = ""
        AiReplyReader.setGestureActive(false)
        AiReplyReader.setSpeakDeferred(false)
        AiReplyReader.setSpeaking(false)
        super.onDestroy()
    }

    companion object {
        private const val SCAN_DELAY_MS = 200L
        /** ver9: 1.5초 무변화면 완료 */
        private const val DEBOUNCE_MS = 1500L
        private const val MIN_READ_INTERVAL_MS = 1500L
        /** 이 길이 이상이면 긴 글 판정, 미만이면 짧은 글 판정(ver10). 최소 길이가 아니다. */
        private const val MIN_CANDIDATE_LEN = 20
        private const val MIN_PARAGRAPH_NODE_LEN = 6
        private val TIME_ONLY_REGEX =
            Regex("""^(오전|오후|am|pm)?\s*\d{1,2}:\d{2}(:\d{2})?\s*(am|pm)?$""")
        private val DATE_ONLY_REGEX =
            Regex("""^(\d{4}\s*[.\-/년]\s*\d{1,2}\s*[.\-/월]\s*\d{1,2}\s*일?\.?|\d{1,2}\s*월\s*\d{1,2}\s*일(\s*\([월화수목금토일]\))?)$""")
        private val RELATIVE_TIME_REGEX =
            Regex("""^(\d+\s*(초|분|시간|일|주|달|개월|년)\s*전|방금\s*전)$""")
        private val STATUS_TEXT_REGEX =
            Regex("""^((생각|답변\s*생성|생성|입력|작성|처리|검색|로딩|불러오는|답변하는|말하는|기다리는)\s*중(입니다|이에요|예요)?|(thinking|generating|typing|loading|searching))[.…·\s]*$""")
        /** 답변 아래 액션 라벨·역할 라벨 등 대화 글이 아닌 짧은 글자. */
        private val UI_LABEL_WORDS = setOf(
            "복사", "공유", "좋아요", "싫어요", "다시 생성", "재생성", "수정", "삭제",
            "신고", "더보기", "접기", "펼치기", "번역", "듣기", "음성으로 듣기",
            "정지", "중지", "인용", "저장", "북마크", "사용자", "assistant", "user",
            "you", "copy", "share", "like", "dislike", "regenerate", "edit",
            "delete", "report", "more", "translate", "listen", "stop", "save",
            "bookmark", "Muse", "chatgpt", "gemini", "perplexity", "copilot",
            "클로드", "챗지피티", "제미나이", "퍼플렉시티", "코파일럿"
        )
        private const val BASELINE_SUBSTRING_MIN_LEN = 40
        private const val MAX_TREE_DEPTH = 60
        private const val MAX_TREE_NODES = 2500
        private const val MAX_INSERT_ATTEMPTS = 40
        private const val MAX_AUTO_SEND_ATTEMPTS = 30
        private const val SEND_SETTLE_MS = 350L
        private const val SEND_CONFIRM_WAIT_MS = 1400L
        private const val TARGET_OPEN_GRACE_MS = 2500L
        private const val SET_TEXT_VISIBLE_WAIT_MS = 1500L
        private const val SET_TEXT_RECHECK_MS = 400L
        private const val TTS_CHUNK_MAX_LEN = 3500
        private const val UTTERANCE_ID = "voicepost_reply_reader"
        private const val TARGET_POLL_MS = 300L
        private const val TARGET_POLL_OPEN_WAIT_MS = 1000L
        private const val MAX_TARGET_POLL_ATTEMPTS = 40
        private const val CALL_RETRY_MS = 2000L
    }
}

