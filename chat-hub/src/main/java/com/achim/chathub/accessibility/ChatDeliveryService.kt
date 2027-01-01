package com.achim.chathub.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.achim.chathub.delivery.DeliveryBus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import android.graphics.Color
import android.graphics.PixelFormat
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 채팅방 지시를 담당 AI 앱 입력창에 넣고 전송 버튼까지 누르는 접근성 서비스.
 *
 * 음성우체부 본체 v5.4의 자동 입력·전송 로직을 재사용해 단일 대상 패키지만 감시한다.
 * 대기 중이 아닐 때는 이 앱 패키지만, 전달 중에는 대상 AI 앱 하나만 본다
 * (packageNames = null / 전체 앱 감시는 하지 않는다).
 */
class ChatDeliveryService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val whitespace = Regex("\\s+")

    // 전송 중 전체 화면 터치 차단 오버레이
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var overlayParams: WindowManager.LayoutParams? = null

    // 진행 중인 전달 1건의 상태.
    private var current: DeliveryBus.Request? = null
    private var completion: CompletableDeferred<Unit>? = null
    private var finished = false
    private var targetPackage: String? = null
    private var deliveryText: String = ""
    private var insertAttempts = 0
    private var autoSendAttempts = 0
    private var sendActionClicks = 0
    private var sendGestureUsed = false
    private var sendClickedAt = 0L
    private var deliveredInputSeen = false
    private var sendReady = false
    private var sentObserved = false
    private var pasteAttempted = false
    private var setTextFirstMissAt = 0L
    private var inputWriteSessionId = 0L
    private var deliveryGuardKey = ""
    private var targetMissingSince = 0L

    private val insertRunnable = Runnable { insertPendingText() }
    private val autoSendRunnable = Runnable { clickSendButton() }
    private val targetPollRunnable = object : Runnable {
        override fun run() {
            val target = targetPackage ?: return
            if (targetRoot(target) != null) {
                noteTargetPresent()
                if (deliveryText.isNotEmpty() && !deliveredInputSeen && !sendReady) {
                    scheduleInsert(80L)
                } else if ((deliveredInputSeen || sendReady) && !sentObserved) {
                    scheduleAutoSend(150L)
                }
                return
            }
            noteTargetMissing()
            if (!finished && (deliveredInputSeen || deliveryText.isNotEmpty())) {
                handler.postDelayed(this, TARGET_POLL_MS)
            }
        }
    }
    private val timeoutRunnable = Runnable {
        if (!finished) finish(false, "시간이 초과됐습니다")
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
            // XML 설정을 그대로 사용한다.
        }
        applyPackageFilter(null)
        scope.launch {
            for (request in DeliveryBus.requests()) {
                handleRequest(request)
            }
        }
    }

    override fun onDestroy() {
        removeSendBlockingOverlay()
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        scope.cancel()
        return super.onUnbind(intent)
    }

    private suspend fun handleRequest(request: DeliveryBus.Request) {
        resetState()
        current = request
        targetPackage = request.packageName
        deliveryText = request.text
        completion = CompletableDeferred()
        finished = false
        applyPackageFilter(request.packageName)
        showSendBlockingOverlay(request.packageName)

        if (!launchApp(request.packageName)) {
            finish(false, "앱을 열지 못했습니다")
        } else {
            scheduleInsert(250L)
            handler.postDelayed(timeoutRunnable, DELIVERY_TIMEOUT_MS)
        }
        completion?.await()
        cleanup()
    }

    private fun resetState() {
        insertAttempts = 0
        autoSendAttempts = 0
        sendActionClicks = 0
        sendGestureUsed = false
        sendClickedAt = 0L
        deliveredInputSeen = false
        sendReady = false
        sentObserved = false
        pasteAttempted = false
        setTextFirstMissAt = 0L
        inputWriteSessionId = 0L
        deliveryGuardKey = ""
        targetMissingSince = 0L
        handler.removeCallbacks(insertRunnable)
        handler.removeCallbacks(autoSendRunnable)
        handler.removeCallbacks(targetPollRunnable)
        handler.removeCallbacks(timeoutRunnable)
    }

    private fun cleanup() {
        removeSendBlockingOverlay()
        current = null
        completion = null
        finished = true
        applyPackageFilter(null)
    }

    private fun finish(success: Boolean, message: String) {
        if (finished) return
        finished = true
        removeSendBlockingOverlay()
        val req = current ?: return
        DeliveryBus.emitResult(
            DeliveryBus.Result(
                id = req.id,
                receiverId = req.receiverId,
                packageName = req.packageName,
                success = success,
                message = message
            )
        )
        completion?.complete(Unit)
        if (success) {
            // 전송 확인 후 채팅방(이 앱)으로 돌아온다.
            handler.postDelayed({ bringSelfToFront() }, RETURN_TO_CHAT_MS)
        }
    }

    private fun bringSelfToFront() {
        val intent = try {
            packageManager.getLaunchIntentForPackage(packageName)
        } catch (_: Exception) {
            null
        } ?: return
        intent.addFlags(
            android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
        )
        try {
            startActivity(intent)
        } catch (_: Exception) {
            // 앱이 꺼져 있으면 무시한다.
        }
    }

    /** 대기 중이 아닐 때는 이 앱만, 전달 중에는 대상 AI 앱 하나만 감시한다. */
    private fun applyPackageFilter(target: String?) {
        try {
            val info = serviceInfo ?: return
            info.packageNames = if (target.isNullOrEmpty()) {
                arrayOf(packageName)
            } else {
                arrayOf(target)
            }
            setServiceInfo(info)
        } catch (_: Exception) {
            // 이벤트의 packageName 검사로도 같은 필터를 강제한다.
        }
    }

    private fun launchApp(packageName: String): Boolean {
        val intent = try {
            packageManager.getLaunchIntentForPackage(packageName)
        } catch (_: Exception) {
            null
        } ?: return false
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return try {
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        val type = event.eventType
        if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            val target = targetPackage ?: return
            if (targetRoot(target) != null) {
                noteTargetPresent()
                if (deliveryText.isNotEmpty() && !deliveredInputSeen) {
                    scheduleInsert(80L)
                } else if (deliveredInputSeen && !sentObserved) {
                    scheduleAutoSend(150L)
                }
            }
            return
        }
        if (type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            return
        }
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return
        val target = targetPackage ?: return
        if (pkg != target) return
        if (targetRoot(target) != null) {
            noteTargetPresent()
        }
        if (deliveryText.isNotEmpty() && !deliveredInputSeen && !sendReady) {
            scheduleInsert(80L)
            return
        }
        if ((deliveredInputSeen || sendReady) && !sentObserved) {
            scheduleAutoSend(150L)
        }
    }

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
                    // 창이 사라지는 중이면 건너뛴다.
                }
            }
            if (best != null) {
                if (bestScore > 0 || !otherAppActive) return best
                return null
            }
        }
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

    private fun noteTargetMissing() {
        val now = SystemClock.elapsedRealtime()
        if (targetMissingSince == 0L) targetMissingSince = now
        if (now - targetMissingSince > TARGET_OPEN_GRACE_MS) {
            // 대상 앱이 계속 안 뜨면 실패로 보고한다(사용자 탭 요구 없음).
            if (!finished) finish(false, "대상 앱이 화면에 나타나지 않았습니다")
        }
    }

    private fun noteTargetPresent() {
        targetMissingSince = 0L
    }

    private fun scheduleInsert(delayMs: Long) {
        if (finished) return
        handler.removeCallbacks(insertRunnable)
        handler.postDelayed(insertRunnable, delayMs)
    }

    private fun scheduleAutoSend(delayMs: Long) {
        if (finished) return
        handler.removeCallbacks(autoSendRunnable)
        handler.postDelayed(autoSendRunnable, delayMs)
    }

    /** 대상 앱 입력창에 글자를 넣는다(ACTION_SET_TEXT, 실패 시 1회 붙여넣기). */
    private fun insertPendingText() {
        if (finished) return
        val text = deliveryText
        if (text.isEmpty()) return
        val target = targetPackage ?: return
        val guardKey = target + "|" + normalize(text)
        if (guardKey != deliveryGuardKey) {
            deliveryGuardKey = guardKey
            pasteAttempted = false
            setTextFirstMissAt = 0L
        }
        val root = targetRoot(target)
        if (root == null) {
            retryInsert("대상 앱이 화면에 나타나지 않았습니다")
            return
        }
        noteTargetPresent()

        val input = findBestInput(root)
        if (input == null) {
            retryInsert("입력창을 찾지 못했습니다")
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
        if (current != hint && containsNormalized(current, text)) {
            deliveredInputSeen = true
            scheduleAutoSend(SEND_SETTLE_MS)
            return
        }

        try {
            input.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            input.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: Exception) {
            // 일부 입력칸은 포커스/클릭 없이 SET_TEXT를 받는다.
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val setOk = try {
            input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        }
        if (setOk) inputWriteSessionId = SystemClock.elapsedRealtime()
        if (setOk && verifyInsertedText(target, text)) {
            deliveredInputSeen = true
            scheduleAutoSend(SEND_SETTLE_MS)
            return
        }
        if (setOk) {
            val now = SystemClock.elapsedRealtime()
            if (setTextFirstMissAt == 0L) setTextFirstMissAt = now
            if (now - setTextFirstMissAt < SET_TEXT_VISIBLE_WAIT_MS) {
                scheduleInsert(SET_TEXT_RECHECK_MS)
                return
            }
            // SET_TEXT는 성공했는데 화면에 글자가 안 읽히는 앱도 있다.
            // 검증이 안 되면 일단 전송 버튼 단계로 진행한다.
            sendReady = true
            scheduleAutoSend(SEND_SETTLE_MS)
            return
        }

        // ACTION_SET_TEXT가 안 먹히는 입력칸용 1회 붙여넣기 대체 경로.
        if (pasteAttempted) {
            retryInsert("입력창에 넣지 못했습니다")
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
        if (freshCurrent != freshHint && containsNormalized(freshCurrent, text)) {
            deliveredInputSeen = true
            scheduleAutoSend(SEND_SETTLE_MS)
            return
        }
        pasteAttempted = true
        val pasteTarget = freshInput ?: input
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
                    putInt(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,
                        freshCurrent.length
                    )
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
            scheduleAutoSend(SEND_SETTLE_MS)
        } else if (pasteOk) {
            sendReady = true
            scheduleAutoSend(SEND_SETTLE_MS)
        } else {
            retryInsert("입력창에 넣지 못했습니다")
        }
    }

    private fun retryInsert(reason: String) {
        insertAttempts++
        if (insertAttempts <= MAX_INSERT_ATTEMPTS) {
            scheduleInsert(500L)
        } else {
            finish(false, reason)
        }
    }

    private fun verifyInsertedText(target: String, text: String): Boolean {
        val freshRoot = targetRoot(target) ?: return false
        val candidates = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        collectInputs(freshRoot, 0, intArrayOf(0), candidates)
        return candidates.any { (_, node) ->
            try {
                containsNormalized(node.text?.toString().orEmpty(), text)
            } catch (_: Exception) {
                false
            }
        }
    }

    /** 입력칸에 넣은 문장이 실제로 전송됐는지 화면 근거로 확인한 뒤 전송 버튼을 누른다. */
    private fun clickSendButton() {
        if (finished || sentObserved) return
        val target = targetPackage ?: return
        val sentText = deliveryText
        if (sentText.isBlank()) return
        val root = targetRoot(target)
        if (root == null) {
            retryAutoSend("대상 앱이 화면에 나타나지 않았습니다")
            return
        }
        noteTargetPresent()

        updateSentObserved(root)
        if (sentObserved) return

        val input = findBestInput(root)
        val current = try {
            input?.text?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        // 입력칸에 글자가 안 읽혀도 SET_TEXT/붙여넣기가 성공했으면 전송을 시도한다.
        val wroteRecently = inputWriteSessionId > 0L &&
            SystemClock.elapsedRealtime() - inputWriteSessionId < WRITE_FRESH_MS
        val textStillInInput = input != null &&
            (containsNormalized(current, sentText) || wroteRecently)
        if (!textStillInInput) {
            retryAutoSend()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (sendActionClicks > 0 || sendGestureUsed) {
            val remaining = SEND_CONFIRM_WAIT_MS - (now - sendClickedAt)
            if (remaining > 0L) {
                scheduleAutoSend(remaining.coerceAtLeast(250L))
                return
            }
            if (!sendGestureUsed) {
                val button = findSendButton(root, input) ?: findSendButtonFallback(root, input)
                if (button != null && gestureTapNode(button)) {
                    sendGestureUsed = true
                    sendClickedAt = now
                    scheduleAutoSend(SEND_CONFIRM_WAIT_MS)
                    return
                }
            }
            retryAutoSend("전송 버튼을 찾지 못했습니다")
            return
        }

        val sendButton = findSendButton(root, input) ?: findSendButtonFallback(root, input)
        if (sendButton == null) {
            retryAutoSend("전송 버튼을 찾지 못했습니다")
            return
        }
        // 좌표 탭(제스처)을 먼저 시도한다. ACTION_CLICK이 true를 반환해도
        // 실제로는 안 먹는 앱(웹뷰/커스텀 뷰)이 많아 물리 탭이 더 확실하다.
        if (gestureTapNode(sendButton)) {
            sendGestureUsed = true
            sendClickedAt = now
            scheduleAutoSend(SEND_CONFIRM_WAIT_MS)
        } else if (clickNodeOrParent(sendButton)) {
            sendActionClicks++
            sendClickedAt = now
            scheduleAutoSend(SEND_CONFIRM_WAIT_MS)
        } else {
            retryAutoSend("전송 버튼을 찾지 못했습니다")
        }
    }

    private fun retryAutoSend(reason: String? = null) {
        autoSendAttempts++
        if (autoSendAttempts <= MAX_AUTO_SEND_ATTEMPTS) {
            scheduleAutoSend(400L)
        } else {
            finish(false, reason ?: "전송 확인에 실패했습니다")
        }
    }

    private fun updateSentObserved(root: AccessibilityNodeInfo) {
        if (sentObserved) return
        // 전송 버튼을 누르기 전에는 절대 전송 완료로 보지 않는다.
        if (sendActionClicks == 0 && !sendGestureUsed) return
        val sentNorm = normalize(deliveryText)
        if (sentNorm.isEmpty()) return

        // 보낸 문장이 일반 말풍선 텍스트로 보이면 전송된 것이다.
        val hits = ArrayList<String>()
        collectTexts(root, 0, intArrayOf(0), hits)
        if (hits.any { norm ->
                norm == sentNorm || (sentNorm.length >= 12 && norm.contains(sentNorm))
            }
        ) {
            onSendConfirmed()
            return
        }

        // 입력칸에 있던 문장이 사라졌으면 전송된 것으로 본다.
        if (deliveredInputSeen) {
            val input = findBestInput(root)
            val current = try {
                input?.text?.toString().orEmpty()
            } catch (_: Exception) {
                ""
            }
            if (input != null && !containsNormalized(current, deliveryText)) {
                onSendConfirmed()
            }
        }
    }

    private fun onSendConfirmed() {
        if (sentObserved) return
        sentObserved = true
        finish(true, "AI 앱에 전송했습니다")
    }

    private fun gestureTapNode(node: AccessibilityNodeInfo): Boolean {
        val bounds = Rect()
        try {
            node.getBoundsInScreen(bounds)
        } catch (_: Exception) {
            return false
        }
        if (bounds.isEmpty) return false
        // 넓은 컨테이너가 잡히면 오른쪽 끝(전송 아이콘 위치)을 누른다.
        val tapX = if (bounds.width() > dp(64)) {
            (bounds.right - (bounds.width() * 0.10f)).coerceAtLeast(bounds.left.toFloat() + dp(4))
        } else {
            bounds.exactCenterX()
        }
        val path = Path().apply {
            moveTo(tapX, bounds.exactCenterY())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, 60L))
            .build()
        return try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        scheduleAutoSend(SEND_CONFIRM_WAIT_MS)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        scheduleAutoSend(400L)
                    }
                },
                handler
            )
        } catch (_: Exception) {
            false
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
            // 그리기 중 사라지는 노드는 건너뛴다.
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
                val isExcluded = if (hasVisibleSendLabel) {
                    excludedWords.any { visibleLabel.contains(it) }
                } else {
                    excludedWords.any { fullLabel.contains(it) }
                }
                val centerY = bounds.centerY()
                val iconLike = cls.contains("ImageButton", ignoreCase = true) ||
                    cls.contains("ImageView", ignoreCase = true)
                // 글자 없는 화살표 아이콘 버튼은 입력창 위쪽까지 후보로 본다.
                val unlabeledIcon = !hasSendLabel && iconLike
                val alignPad = if (unlabeledIcon) dp(120) else dp(40)
                val belowPad = if (hasSendLabel) dp(76) else dp(40)
                val alignedWithInput = centerY >= inputBounds.top - alignPad &&
                    centerY <= inputBounds.bottom + belowPad
                val rightSide = bounds.centerX() > inputBounds.centerX()
                val minSize = dp(10)
                val maxSize = dp(120)
                val plausibleSize = bounds.width() in minSize..maxSize &&
                    bounds.height() in minSize..maxSize
                val hasClickAction = try {
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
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
                    score += (bounds.centerX() / 10).coerceIn(0, 200)
                    score -= kotlin.math.abs(centerY - inputBounds.centerY()) / 10
                    val farRight = bounds.centerX() >= inputBounds.right - dp(48)
                    val iconNearRight = unlabeledIcon &&
                        bounds.centerX() >= inputBounds.right - dp(96)
                    if (hasSendLabel || farRight || iconNearRight) {
                        out.add(score to node)
                    }
                }
            }
        } catch (_: Exception) {
            // 그리기 중 사라지는 노드는 건너뛴다.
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
     * 2차 후보: 라벨이 없는 아이콘 전송 버튼(퍼플렉시티 등)을 위해
     * 입력창 오른쪽·세로 범위 안의 가장 오른쪽 클릭 가능 아이콘을 고른다.
     */
    private fun findSendButtonFallback(
        root: AccessibilityNodeInfo,
        input: AccessibilityNodeInfo
    ): AccessibilityNodeInfo? {
        val inputBounds = Rect()
        try {
            input.getBoundsInScreen(inputBounds)
        } catch (_: Exception) {
            return null
        }
        val bandTop = inputBounds.top - dp(200)
        val bandBottom = inputBounds.bottom + dp(200)
        val minX = inputBounds.centerX()
        val excludedWords = listOf(
            "음성", "마이크", "녹음", "첨부", "파일", "사진", "카메라", "갤러리",
            "추가", "검색", "중지", "취소", "닫기", "voice", "microphone", "record",
            "attach", "file", "photo", "camera", "gallery", "add", "search",
            "stop", "cancel", "close"
        )
        val candidates = ArrayList<Pair<Int, AccessibilityNodeInfo>>()
        collectFallbackButtons(root, bandTop, bandBottom, minX, excludedWords,
            0, intArrayOf(0), candidates)
        return candidates.maxByOrNull { it.first }?.second
    }

    private fun collectFallbackButtons(
        node: AccessibilityNodeInfo?,
        bandTop: Int,
        bandBottom: Int,
        minX: Int,
        excludedWords: List<String>,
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
                val cls = node.className?.toString().orEmpty()
                val hasClickAction = try {
                    node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
                } catch (_: Exception) {
                    false
                }
                val buttonLike = node.isClickable || hasClickAction ||
                    cls.contains("Button", ignoreCase = true) ||
                    cls.contains("ImageView", ignoreCase = true)
                val plausibleSize = bounds.width() in dp(10)..dp(160) &&
                    bounds.height() in dp(10)..dp(160)
                val inBand = bounds.centerY() in bandTop..bandBottom &&
                    bounds.centerX() > minX
                if (buttonLike && plausibleSize && inBand && !bounds.isEmpty) {
                    val label = listOf(
                        node.text?.toString().orEmpty(),
                        node.contentDescription?.toString().orEmpty(),
                        node.hintText?.toString().orEmpty(),
                        node.viewIdResourceName.orEmpty()
                    ).joinToString(" ").lowercase(Locale.KOREAN)
                    if (excludedWords.none { label.contains(it) }) {
                        out.add(bounds.centerX() to node)
                    }
                }
            }
        } catch (_: Exception) {
            // 그리기 중 사라지는 노드는 건너뛴다.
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
                collectFallbackButtons(
                    child, bandTop, bandBottom, minX, excludedWords,
                    depth + 1, counter, out
                )
            }
        }
    }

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
                // 아이콘 버튼은 클릭 핸들러가 부모에 있는 경우가 많다.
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

    private fun collectTexts(
        node: AccessibilityNodeInfo?,
        depth: Int,
        counter: IntArray,
        out: ArrayList<String>
    ) {
        if (node == null || depth > MAX_TREE_DEPTH || counter[0] >= MAX_TREE_NODES) return
        counter[0]++
        // 입력칸에 남아 있는 글자는 보낸 말풍선이 아니므로 제외한다.
        val isInput = try {
            node.isEditable ||
                node.className?.toString().orEmpty().contains("EditText", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
        if (isInput) return
        val text = try {
            node.text?.toString()
        } catch (_: Exception) {
            null
        }
        if (!text.isNullOrBlank()) {
            val norm = normalize(text)
            if (norm.length >= 4) out.add(norm)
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
            if (child != null) collectTexts(child, depth + 1, counter, out)
        }
    }

    private fun normalize(s: String): String =
        s.replace(whitespace, " ").trim().lowercase(Locale.KOREAN)

    private fun containsNormalized(container: String, target: String): Boolean {
        val a = container.replace(whitespace, "")
        val b = target.replace(whitespace, "")
        return b.isNotEmpty() && a.contains(b)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()


    /** 전송 중 전체 화면을 덮어 사용자 터치를 막는다. AI 앱 입력·전송 제스처만 접근성으로 수행한다. */
    private fun showSendBlockingOverlay(targetPkg: String) {
        if (overlayView != null) return
        if (!Settings.canDrawOverlays(this)) {
            // 권한 없으면 터치 차단은 생략하고 전송만 진행
            return
        }
        val wm = getSystemService(WindowManager::class.java) ?: return
        windowManager = wm
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(160, 0, 0, 0))
            isClickable = true
            isFocusable = true
            // 모든 터치를 소비해 아래 앱으로 전달되지 않게 한다
            setOnTouchListener { _, _ -> true }
        }
        val label = TextView(this).apply {
            text = "전송 중…\n터치가 잠시 잠깁니다"
            setTextColor(Color.WHITE)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        root.addView(
            label,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }
        try {
            wm.addView(root, params)
            overlayView = root
            overlayParams = params
        } catch (_: Exception) {
            overlayView = null
        }
    }

    private fun removeSendBlockingOverlay() {
        val view = overlayView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
            // 이미 제거됐거나 서비스가 종료 중일 수 있다
        }
        overlayView = null
        overlayParams = null
    }

    companion object {
        private const val MAX_TREE_DEPTH = 60
        private const val MAX_TREE_NODES = 2500
        private const val MAX_INSERT_ATTEMPTS = 40
        private const val MAX_AUTO_SEND_ATTEMPTS = 30
        private const val SEND_SETTLE_MS = 350L
        private const val SEND_CONFIRM_WAIT_MS = 1400L
        private const val TARGET_OPEN_GRACE_MS = 2500L
        private const val SET_TEXT_VISIBLE_WAIT_MS = 1500L
        private const val SET_TEXT_RECHECK_MS = 400L
        private const val DELIVERY_TIMEOUT_MS = 30_000L
        private const val TARGET_POLL_MS = 300L
        private const val RETURN_TO_CHAT_MS = 900L
        private const val WRITE_FRESH_MS = 15_000L
    }
}
