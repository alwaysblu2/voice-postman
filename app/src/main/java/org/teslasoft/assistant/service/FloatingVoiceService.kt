package org.teslasoft.assistant.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.teslasoft.assistant.R
import org.teslasoft.assistant.ui.activities.VoicePostMainActivity
import org.teslasoft.assistant.util.AiPostOffice
import org.teslasoft.assistant.util.AiReplyReader
import org.teslasoft.assistant.util.DuplicateGuard
import org.teslasoft.assistant.util.AudioRouteController
import org.teslasoft.assistant.util.VoiceSettings
import org.teslasoft.assistant.util.VoiceTextCleaner
import java.util.concurrent.Executor

/**
 * v5.4 continuous mode: mic toggle on = keep listening over whichever app is
 * front. Speech accumulates as a draft (3.5s silence tolerance, continued
 * speech keeps appending); on "보내줘" it strips the command and asks
 * "누구에게 전달할까요?", and the spoken nickname picks the AI app to launch,
 * insert, auto-send, and read the reply from. "○○한테 보내줘" mid-conversation
 * asks "이건 ○○한테 보낼까요?" first. "대화 끝" / "대화 종료" stops everything.
 * While sending/waiting/reading/speaking prompts or during a phone call,
 * listening pauses so the phone does not record its own voice or interrupt calls.
 */
class FloatingVoiceService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { runnable -> handler.post(runnable) }
    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var rootLayout: LinearLayout? = null
    private var statusView: TextView? = null
    private var draftScroll: ScrollView? = null
    private var draftView: TextView? = null
    private var overlayContentWidthPx = 0
    private var returnOriginPackage: String? = null
    private var pauseButton: Button? = null
    private var sendButton: Button? = null
    private var openTargetButton: Button? = null
    private var routeButton: Button? = null
    private var pendingOpenTarget: AiPostOffice.Designated? = null
    private var pendingOpenText: String = ""
    private var openButtonShown = false
    private val draft = StringBuilder()
    private var layoutParams: WindowManager.LayoutParams? = null

    private var recognizer: SpeechRecognizer? = null
    private var promptTts: TextToSpeech? = null
    private var promptTtsReady = false
    private var askingToSend = false
    private var lastPromptedDraft = ""
    private var listening = false
    private var speechActive = false
    private var paused = false
    private var phase = PHASE_DRAFTING
    private var pendingText = ""
    private var pendingTarget: AiPostOffice.Designated? = null
    /** 직전 성공 수신자. 애칭 인식 실패 시 기본값으로 유지한다. */
    private var lastSuccessfulTarget: AiPostOffice.Designated? = null
    private var targetMissCount = 0
    private var partialDraftHint = ""
    /** 같은 문장 중복 발송 방지 */
    private var lastSentNorm = ""
    private var lastSentAt = 0L
    private var stuckNotified = false

    private var lastSegmentNorm = ""
    private var lastSegmentAt = 0L
    private var lastDraftAppendAt = 0L
    // v5.2 (a): every startListening() is a numbered recognition chunk and
    // its final result is applied at most once. A recognizer that delivers
    // onResults twice for one chunk, or delivers a stale final after a
    // restart, is ignored instead of appending the sentence again.
    private var recognitionSessionId = 0L
    private var handledSessionId = 0L
    private var awaitingFinalResult = false
    private var awaitingFinalSince = 0L
    private var consecutiveErrors = 0
    private var audioManager: AudioManager? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var modeChangedListener: Any? = null
    private var ownCommMode = false
    private var waitingForReply = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var partialWakeLock: PowerManager.WakeLock? = null
    private var lastWakeLockRenewAt = 0L
    private var lastSpeechActivityAt = 0L
    private var lastPromptSpoken = ""
    private var lastPromptAt = 0L
    private var deferredPrompt: Pair<String, String>? = null
    private var overlayTouchable = true
    private var waitingStartedAt = 0L
    private var destroyed = false

    private val restartRunnable = Runnable { startListening() }

    private val deferredPromptRunnable = Runnable {
        val held = deferredPrompt ?: return@Runnable
        if (destroyed || paused || waitingForReply) return@Runnable
        if (!promptTtsReady || inPhoneCall()) {
            scheduleDeferredPromptRetry()
            return@Runnable
        }
        deferredPrompt = null
        speakPrompt(held.first, held.second)
    }

    private fun scheduleDeferredPromptRetry() {
        handler.removeCallbacks(deferredPromptRunnable)
        if (!destroyed && !paused && !waitingForReply && deferredPrompt != null) {
            handler.postDelayed(deferredPromptRunnable, CALL_RETRY_MS)
        }
    }

    // v5.3/v5.4: 10 seconds of true silence turns the mic off (draft and
    // phase are kept). Never cut off mid-sentence while speech is active or
    // waiting for a final recognition chunk.
    private val idleRunnable = object : Runnable {
        override fun run() {
            if (destroyed || paused) return
            if (waitingForReply || askingToSend || inPhoneCall() ||
                AiReplyReader.isSpeaking() || AiReplyReader.isSpeakDeferred()
            ) {
                armIdleTimer()
                return
            }
            if (speechActive || awaitingFinalResult) {
                // Only hold off if we actually received speech recently (or
                // are briefly waiting for the final result after endOfSpeech).
                val elapsed = SystemClock.elapsedRealtime() - lastSpeechActivityAt
                if (speechActive && elapsed < MAX_ACTIVE_SPEECH_HOLD_MS) {
                    handler.postDelayed(this, 1000L)
                    return
                }
                if (awaitingFinalResult &&
                    SystemClock.elapsedRealtime() - awaitingFinalSince < FINAL_RESULT_WAIT_MS + 500L
                ) {
                    handler.postDelayed(this, 1000L)
                    return
                }
            }
            val idleFor = SystemClock.elapsedRealtime() - lastSpeechActivityAt
            if (lastSpeechActivityAt != 0L && idleFor >= IDLE_MIC_OFF_MS) {
                pauseMicForIdle()
                return
            }
            handler.postDelayed(this, 1000L)
        }
    }

    private fun armIdleTimer() {
        val now = SystemClock.elapsedRealtime()
        lastSpeechActivityAt = now
        if (!paused && now - lastWakeLockRenewAt > WAKE_LOCK_RENEW_INTERVAL_MS) {
            acquireWakeLock()
        }
        handler.removeCallbacks(idleRunnable)
        handler.postDelayed(idleRunnable, 1000L)
    }

    private fun pauseMicForIdle() {
        paused = true
        handler.removeCallbacks(restartRunnable)
        handler.removeCallbacks(idleRunnable)
        handler.removeCallbacks(deferredPromptRunnable)
        try { recognizer?.cancel() } catch (_: Exception) { }
        listening = false
        speechActive = false
        awaitingFinalResult = false
        endAudioSession()
        releaseWakeLock()
        updatePauseButton()
        setStatus(
            getString(
                if (draft.isNotBlank() || pendingText.isNotBlank()) {
                    R.string.vp_continuous_idle_off_draft
                } else {
                    R.string.vp_continuous_idle_off
                }
            ),
            STATE_PAUSED
        )
    }

    private fun inPhoneCall(): Boolean {
        return try {
            val am = audioManager
                ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
                ?: return false
            val mode = am.mode
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_CALL_SCREENING ||
                (mode == AudioManager.MODE_IN_COMMUNICATION && !ownCommMode)
        } catch (_: Exception) {
            false
        }
    }

    private fun registerAudioModeListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        if (modeChangedListener != null) return
        try {
            val am = audioManager
                ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
                ?: return
            val listener = AudioManager.OnModeChangedListener { mode ->
                val callActive = mode == AudioManager.MODE_IN_CALL ||
                    mode == AudioManager.MODE_RINGTONE ||
                    mode == AudioManager.MODE_CALL_SCREENING ||
                    (mode == AudioManager.MODE_IN_COMMUNICATION && !ownCommMode)
                if (callActive) {
                    onCallStarted()
                }
            }
            am.addOnModeChangedListener(mainExecutor, listener)
            modeChangedListener = listener
        } catch (_: Exception) {
            // Polling check inside speakPrompt/startListening still guards calls.
        }
    }

    private fun unregisterAudioModeListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = modeChangedListener as? AudioManager.OnModeChangedListener ?: return
        modeChangedListener = null
        try {
            audioManager?.removeOnModeChangedListener(listener)
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun onCallStarted() {
        try {
            promptTts?.stop()
        } catch (_: Exception) {
            // ignore
        }
        abandonPromptAudioFocus()
        if (askingToSend) {
            askingToSend = false
            if (lastPromptSpoken.isNotBlank()) {
                val shown = statusView?.text?.toString().orEmpty().ifBlank { lastPromptSpoken }
                deferredPrompt = lastPromptSpoken to shown
                scheduleDeferredPromptRetry()
            }
        }
        if (listening) {
            try { recognizer?.cancel() } catch (_: Exception) { }
            listening = false
            speechActive = false
            awaitingFinalResult = false
        }
        endAudioSession()
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            lastWakeLockRenewAt = SystemClock.elapsedRealtime()
            // Keep CPU running briefly for foreground mic/reply handling.
            if (partialWakeLock == null) {
                partialWakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "voicepost:continuous_cpu"
                ).apply { setReferenceCounted(false) }
            }
            partialWakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
            // Wake the screen and keep it on while the mic is active.
            // Limit: Android does not allow apps to unlock a locked phone or
            // override power-button / battery-saver screen-off policy.
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "voicepost:continuous"
                ).apply { setReferenceCounted(false) }
            }
            wakeLock?.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (_: Exception) {
            // Overlay FLAG_KEEP_SCREEN_ON still helps while visible.
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) { }
        try {
            if (partialWakeLock?.isHeld == true) partialWakeLock?.release()
        } catch (_: Exception) { }
        wakeLock = null
        partialWakeLock = null
    }

    /** During the brief send tap only, let touches pass through the overlay. */
    private fun setOverlayTouchable(touchable: Boolean) {
        if (overlayTouchable == touchable) return
        overlayTouchable = touchable
        val view = overlayView ?: return
        val params = layoutParams ?: return
        params.flags = if (touchable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        try { windowManager?.updateViewLayout(view, params) } catch (_: Exception) { }
    }

    private val waitPollRunnable = object : Runnable {
        override fun run() {
            if (destroyed || paused || !waitingForReply) return
            val failure = AiReplyReader.failureReason()
            val needsOpen = AiReplyReader.needsUserOpen() ||
                failure == AiReplyReader.Failure.TARGET_NOT_FOREGROUND
            // v5.4: NEVER freeze the overlay while "○○ 앱 열기" is needed or
            // during INPUTTING! Only pass touches through during an active
            // gesture tap or the final send-click step when the target is live.
            val stageNow = AiReplyReader.stage()
            val shouldPassThrough = !needsOpen &&
                failure == null &&
                (AiReplyReader.isGestureActive() ||
                    stageNow == AiReplyReader.Stage.SEND_READY ||
                    stageNow == AiReplyReader.Stage.SEND_CLICKED)
            setOverlayTouchable(!shouldPassThrough)

            when {
                AiReplyReader.isSpeaking() -> {
                    hideOpenTargetButton()
                    setStatus(getString(R.string.vp_continuous_reading))
                }
                AiReplyReader.isSpeakDeferred() -> {
                    hideOpenTargetButton()
                    setStatus(getString(R.string.vp_continuous_call_deferred), STATE_PAUSED)
                }
                AiReplyReader.isPlaybackComplete() ||
                    (AiReplyReader.hasSpokenThisSession() &&
                        !AiReplyReader.isSpeaking() &&
                        AiReplyReader.stage() == AiReplyReader.Stage.DONE) -> {
                    hideOpenTargetButton()
                    finishWaitingAndResume()
                    return
                }
                needsOpen && !AiReplyReader.isSendConfirmed() -> {
                    // Background launch is not guaranteed. Keep the text
                    // queued and let the user open the AI app with one tap
                    // (a real user action), then insertion/send resumes.
                    if (SystemClock.elapsedRealtime() - waitingStartedAt > MAX_WAIT_MS) {
                        hideOpenTargetButton()
                        AiReplyReader.clear()
                        finishWaitingWithMessage(getString(R.string.vp_continuous_fail_timeout))
                        return
                    }
                    showOpenTargetButton()
                    setStatus(getString(R.string.vp_continuous_need_open), STATE_PAUSED)
                }
                failure != null && !AiReplyReader.isSendConfirmed() -> {
                    hideOpenTargetButton()
                    AiReplyReader.clear()
                    finishWaitingWithMessage(failureMessage(failure))
                    return
                }
                AiReplyReader.activeTarget() == null -> {
                    finishWaitingAndResume()
                    return
                }
                !AiReplyReader.isWaitForReply() && AiReplyReader.isSendConfirmed() -> {
                    AiReplyReader.clear()
                    finishWaitingAndResume()
                    return
                }
                SystemClock.elapsedRealtime() - waitingStartedAt > MAX_WAIT_MS -> {
                    AiReplyReader.clear()
                    finishWaitingWithMessage(getString(R.string.vp_continuous_fail_timeout))
                    return
                }
                AiReplyReader.isSendConfirmed() -> {
                    hideOpenTargetButton()
                    setStatus(getString(R.string.vp_continuous_waiting_reply))
                }
                AiReplyReader.isDeliveryConfirmed() ->
                    setStatus(getString(R.string.vp_continuous_sending))
                else -> setStatus(getString(R.string.vp_continuous_inserting))
            }
            handler.postDelayed(this, WAIT_POLL_MS)
        }
    }

    private val speechListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            listening = true
            speechActive = false
            consecutiveErrors = 0
            armIdleTimer()
            if (phase == PHASE_DRAFTING) updateDraftUi()
        }

        override fun onBeginningOfSpeech() {
            com.achim.chathub.core.VoicePriority.setBusy("floating-voice", true)
            speechActive = true
            armIdleTimer()
        }

        override fun onRmsChanged(rmsdB: Float) {
            if (speechActive && rmsdB >= SPEECH_RMS_THRESHOLD) {
                lastSpeechActivityAt = SystemClock.elapsedRealtime()
            }
        }

        override fun onBufferReceived(buffer: ByteArray?) = Unit

        override fun onEndOfSpeech() {
            listening = false
            speechActive = false
            if (awaitingFinalResult) awaitingFinalSince = SystemClock.elapsedRealtime()
            if (!paused && !waitingForReply && !askingToSend) {
                setStatus(getString(R.string.vp_continuous_processing), STATE_BUSY)
                // If the final result never arrives, startListening abandons
                // this chunk after FINAL_RESULT_WAIT_MS instead of hanging.
                scheduleRestart(FINAL_RESULT_WAIT_MS + 300L)
            }
        }

        override fun onError(error: Int) {
            com.achim.chathub.core.VoicePriority.setBusy("floating-voice", false)
            listening = false
            speechActive = false
            // This chunk ended with an error; a late final for it is stale.
            awaitingFinalResult = false
            if (destroyed || paused || waitingForReply || askingToSend) return
            when (error) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                    setStatus(getString(R.string.speech_error_permissions), STATE_PAUSED)
                    paused = true
                    endAudioSession()
                    releaseWakeLock()
                    updatePauseButton()
                    return
                }
                SpeechRecognizer.ERROR_NO_MATCH,
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // Just silence/noise: keep listening without drama.
                    scheduleRestart(350L)
                    return
                }
                else -> {
                    // Speech-server / recognizer trouble: throw the recognizer
                    // away and recreate it, backing off, instead of needing an
                    // app restart.
                    consecutiveErrors++
                    destroyRecognizer()
                    val delay = minOf(8000L, 1000L shl minOf(consecutiveErrors - 1, 3))
                    setStatus(
                        getString(R.string.vp_continuous_speech_recovering, consecutiveErrors),
                        STATE_BUSY
                    )
                    scheduleRestart(delay)
                    return
                }
            }
        }

        override fun onResults(results: Bundle?) {
            com.achim.chathub.core.VoicePriority.setBusy("floating-voice", false)
            listening = false
            speechActive = false
            // v5.2 (a): one final result per recognition chunk, ever.
            if (!awaitingFinalResult || handledSessionId == recognitionSessionId) return
            awaitingFinalResult = false
            stuckNotified = false
            handledSessionId = recognitionSessionId
            if (destroyed || paused || waitingForReply) return
            consecutiveErrors = 0
            armIdleTimer()
            val candidates = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                .orEmpty()
                .filter { it.isNotBlank() }
            // 후보·부분 힌트 중 가장 긴 것을 우선(빠른 발화 앞·끝 잘림 보완)
            var raw = candidates.maxByOrNull { it.length }.orEmpty()
            if (partialDraftHint.length > raw.length + 2) {
                raw = partialDraftHint
            }
            partialDraftHint = ""
            val cleaned = DuplicateGuard.collapseExactDouble(
                VoiceTextCleaner.clean(
                    raw = raw,
                    cleanFillers = VoiceTextCleaner.isFillerCleanEnabled(this@FloatingVoiceService),
                    applyDict = true,
                    context = this@FloatingVoiceService
                ).trim()
            )
            if (cleaned.isBlank()) {
                scheduleRestart(DRAFT_RESTART_DELAY_MS)
                return
            }
            handleSegment(cleaned)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            // 부분 인식은 버리지 않고 힌트로 누적한다(최종 결과가 짧을 때 보완).
            if (!awaitingFinalResult) return
            val partial = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                ?.firstOrNull()
                .orEmpty()
            if (partial.isNotBlank()) {
                speechActive = true
                armIdleTimer()
                // 더 긴 부분 결과만 힌트로 유지(앞·끝이 잘리는 경우 보완)
                if (partial.length >= partialDraftHint.length) {
                    partialDraftHint = partial
                }
                if (phase == PHASE_DRAFTING) {
                    val shown = if (draft.isEmpty()) partial else draft.toString() + " " + partial
                    setStatus(getString(R.string.vp_continuous_hearing), STATE_LISTENING)
                    updateDraftBox(shown)
                } else if (phase == PHASE_AWAITING_TARGET) {
                    setStatus(
                        getString(R.string.vp_continuous_ask_recipient) + "\n" + partial.takeLast(40),
                        STATE_LISTENING
                    )
                }
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) = Unit
    }

    override fun onCreate() {
        super.onCreate()
        destroyed = false
        AiPostOffice.setContinuousMode(this, true)
        registerAudioModeListener()
        startAsForeground()
        acquireWakeLock()
        armIdleTimer()
        initPromptTts()
        showOverlay()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        paused = false
        acquireWakeLock()
        armIdleTimer()
        updatePauseButton()
        if (!waitingForReply && !askingToSend) scheduleRestart(250L)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        com.achim.chathub.core.VoicePriority.setBusy("floating-voice", false)
        com.achim.chathub.core.VoicePriority.setBusy("floating-prompt", false)
        destroyed = true
        unregisterAudioModeListener()
        releaseWakeLock()
        handler.removeCallbacks(idleRunnable)
        handler.removeCallbacks(restartRunnable)
        handler.removeCallbacks(waitPollRunnable)
        handler.removeCallbacks(deferredPromptRunnable)
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
            // ignore
        }
        recognizer = null
        try {
            promptTts?.stop()
            promptTts?.shutdown()
        } catch (_: Exception) {
            // ignore
        }
        promptTts = null
        abandonPromptAudioFocus()
        endAudioSession()
        returnOriginPackage = null
        // ver12: 서비스가 완전히 꺼질 때 읽기 세션도 정리한다(재시작 시 새 답변만 읽음).
        AiReplyReader.requestStop()
        removeOverlay()
        AiPostOffice.setContinuousMode(this, false)
        super.onDestroy()
    }

    private fun startAsForeground() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.vp_continuous_channel),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
            }
            manager?.createNotificationChannel(channel)
        }
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, VoicePostMainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, FloatingVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_microphone)
            .setContentTitle(getString(R.string.vp_continuous_notification_title))
            .setContentText(getString(R.string.vp_continuous_notification_text))
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(R.drawable.ic_microphone, getString(R.string.vp_continuous_stop), stopIntent)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.vp_continuous_overlay_missing, Toast.LENGTH_LONG).show()
            stopSelf()
            return
        }
        val wm = getSystemService(WindowManager::class.java) ?: run {
            stopSelf()
            return
        }
        windowManager = wm

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val root = LinearLayout(this).apply {
            rootLayout = this
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.argb(238, 24, 24, 28))
                setStroke(dp(1), Color.argb(180, 255, 255, 255))
            }
            elevation = dp(8).toFloat()
        }
        overlayContentWidthPx = dp(330)
        statusView = TextView(this).apply {
            text = getString(R.string.vp_continuous_listening)
            setTextColor(Color.WHITE)
            textSize = 16f
            maxLines = 4
            layoutParams = LinearLayout.LayoutParams(overlayContentWidthPx, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        // ver13: 현재 말한 글자만 담는 자동 확장 창 (상한 35%, 보내거나 지우면 즉시 닫힘)
        val draftScrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(Color.argb(115, 0, 0, 0))
                setStroke(dp(1), Color.argb(70, 255, 255, 255))
            }
            layoutParams = LinearLayout.LayoutParams(
                overlayContentWidthPx,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
        }
        draftView = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            draftScrollView.addView(this)
        }
        draftScroll = draftScrollView
        val buttonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        sendButton = Button(this).apply {
            text = getString(R.string.vp_continuous_send)
            isEnabled = false
            setOnClickListener { sendDraft() }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1.35f)
        }
        val clearButton = Button(this).apply {
            text = getString(R.string.vp_continuous_clear)
            setOnClickListener {
                draft.setLength(0)
                lastPromptedDraft = ""
                lastSegmentNorm = ""
                lastSegmentAt = 0L
                lastDraftAppendAt = 0L
                clearPending()
                updateDraftUi()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        pauseButton = Button(this).apply {
            text = getString(R.string.vp_continuous_mic_on)
            setOnClickListener { togglePaused() }
            layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
        }
        val closeButton = Button(this).apply {
            text = "✕"
            contentDescription = getString(R.string.vp_continuous_stop)
            // ver12: X는 읽는 중인 말을 즉시 끊고 큐를 비운 뒤 완전히 끈다.
            setOnClickListener {
                AiReplyReader.requestStop()
                stopSelf()
            }
            layoutParams = LinearLayout.LayoutParams(dp(52), dp(48))
        }
        buttonRow.addView(sendButton)
        buttonRow.addView(clearButton)
        buttonRow.addView(pauseButton)
        buttonRow.addView(closeButton)
        routeButton = Button(this).apply {
            text = routeButtonLabel()
            setOnClickListener { cycleAudioMode() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)
            )
        }
        openTargetButton = Button(this).apply {
            text = getString(R.string.vp_continuous_open_target)
            visibility = View.GONE
            setOnClickListener { onOpenTargetClicked() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52)
            )
        }
        root.addView(statusView)
        root.addView(draftScrollView)
        root.addView(openTargetButton)
        root.addView(buttonRow)
        root.addView(routeButton)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(12)
            y = dp(90)
        }
        layoutParams = params
        statusView?.let { installDrag(it, root, params) }
        try {
            wm.addView(root, params)
            overlayView = root
        } catch (_: Exception) {
            Toast.makeText(this, R.string.vp_continuous_overlay_missing, Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun installDrag(handle: View, overlayRoot: View, params: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    startX = params.x
                    startY = params.y
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (kotlin.math.abs(event.rawX - downX) < 12f &&
                        kotlin.math.abs(event.rawY - downY) < 12f
                    ) {
                        return@setOnTouchListener false
                    }
                    // Gravity is TOP|END, so moving right decreases x.
                    params.x = startX - (event.rawX - downX).toInt()
                    params.y = startY + (event.rawY - downY).toInt()
                    try {
                        windowManager?.updateViewLayout(overlayRoot, params)
                    } catch (_: Exception) {
                        // ignore
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun removeOverlay() {
        val view = overlayView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Exception) {
            // ignore
        }
        overlayView = null
        rootLayout = null
        statusView = null
        draftScroll = null
        draftView = null
        pauseButton = null
        sendButton = null
        openTargetButton = null
        routeButton = null
    }


    /**
     * Splits at the LAST voice command "보내줘" / "보내 줘" / "보내줘요" /
     * "보내주세요". Handles preceding commas/periods/no-space Korean STT
     * quirks and trailing punctuation so the command never leaks into the body.
     */
    private fun splitSendCommand(text: String): Pair<String, String>? {
        val regex = Regex("""(?:^|[\s,，.!?…])보내\s*(?:줘(?:요)?|주세요|달라(?:요)?|줄래(?:요)?|줄까(?:요)?)(?=$|[\s,，.!?~…。])""")
        val match = regex.findAll(text).lastOrNull()
            ?: Regex("""보내\s*(?:줘(?:요)?|주세요|달라(?:요)?|줄래(?:요)?|줄까(?:요)?)[\s,，.!?~…。]*$""").find(text)
            ?: return null
        val before = text.substring(0, match.range.first)
            .trim()
            .trimEnd(',', '，', '.', '…')
        val after = text.substring(match.range.last + 1)
            .trim()
            .trimStart('.', '!', '?', '~', '…', '。', ',', '，', ' ')
        return before to after
    }


    // ------------------------------------------------------------------
    // v5 voice flow state machine
    // ------------------------------------------------------------------

    private fun handleSegment(cleaned: String) {
        val bare = cleaned.trim().trimEnd('.', '!', '?', '~', '…', '。')
        val norm = DuplicateGuard.normalize(bare)

        // Exact end commands stop the whole conversation.
        if (norm == "대화끝" || norm == "대화종료") {
            stopSelf()
            return
        }

        // v5.2 (b): duplicate guard in EVERY phase. The v5 guard required
        // PHASE_DRAFTING, so a final result re-delivered after "보내줘" had
        // moved to the recipient/confirm phase was treated as a fresh
        // answer and could append the sentence to the restored draft a
        // second time. Short answers ("응", "보내줘", a nickname) are
        // exempt so confirming or re-answering still works, and the same
        // sentence said again after the window is a new, intentional chunk.
        val now = SystemClock.elapsedRealtime()
        val pendingNorm = DuplicateGuard.normalize(pendingText)
        if (norm.length >= MIN_DUPLICATE_SEGMENT_LENGTH &&
            now - lastSegmentAt < DUPLICATE_SEGMENT_WINDOW_MS &&
            (norm == lastSegmentNorm ||
                (phase != PHASE_DRAFTING && pendingNorm.isNotEmpty() && norm == pendingNorm))
        ) {
            if (!askingToSend) scheduleRestart(450L)
            return
        }
        lastSegmentNorm = norm
        lastSegmentAt = now

        when (phase) {
            PHASE_AWAITING_TARGET -> {
                if (isDecline(bare)) {
                    cancelPendingToDraft()
                    updateDraftUi()
                    scheduleRestart(450L)
                    return
                }
                // 부분 인식 힌트와 함께 애칭 매칭 (STT 변형 허용)
                var target = AiPostOffice.findByCallName(this, bare)
                if (target == null && partialDraftHint.isNotBlank()) {
                    target = AiPostOffice.findByCallName(this, partialDraftHint)
                }
                if (target == null) {
                    targetMissCount++
                    // 2회 이상 실패 시 직전 수신자를 기본값으로 유지하고 계속 듣는다
                    val fallback = lastSuccessfulTarget
                    if (targetMissCount >= 2 && fallback != null) {
                        targetMissCount = 0
                        val text = pendingText
                        clearPending()
                        setStatus(
                            getString(R.string.vp_continuous_using_last_recipient, fallback.callName),
                            STATE_BUSY
                        )
                        sendToTarget(text, fallback)
                        return
                    }
                    // 세션을 끊지 않고 다시 묻는다
                    speakPrompt(
                        getString(R.string.vp_continuous_ask_recipient_spoken),
                        getString(R.string.vp_continuous_ask_recipient)
                    )
                    scheduleRestart(450L)
                    return
                }
                targetMissCount = 0
                val text = pendingText
                clearPending()
                sendToTarget(text, target)
                return
            }
            PHASE_CONFIRM_TARGET -> {
                if (isConfirm(bare)) {
                    val target = pendingTarget
                    val text = pendingText
                    clearPending()
                    if (target != null && text.isNotBlank()) {
                        sendToTarget(text, target)
                    } else {
                        updateDraftUi()
                        scheduleRestart(450L)
                    }
                    return
                }
                if (isDecline(bare)) {
                    cancelPendingToDraft()
                    updateDraftUi()
                    scheduleRestart(450L)
                    return
                }
                // Anything else: keep it as new draft speech.
                cancelPendingToDraft()
            }
        }

        appendSegmentToDraft(cleaned, norm, now)

        // "○○한테 보내줘" at the end: confirm that recipient first.
        val nickSplit = splitNicknameSend(draft.toString())
        if (nickSplit != null) {
            val (before, target) = nickSplit
            draft.setLength(0)
            if (before.isBlank()) {
                // Just calling the AI by name: open it, keep listening.
                AiPostOffice.openApp(this, target)
                setStatus(
                    getString(R.string.vp_continuous_listening),
                    STATE_LISTENING
                )
                scheduleRestart(650L)
                return
            }
            pendingText = before
            pendingTarget = target
            phase = PHASE_CONFIRM_TARGET
            updateDraftBox(before)
            speakPrompt(
                getString(R.string.vp_continuous_confirm_target_spoken, target.callName),
                getString(R.string.vp_continuous_confirm_target, target.callName)
            )
            return
        }

        // Plain "보내줘": ask who to send to.
        val split = splitSendCommand(draft.toString())
        if (split != null) {
            val (commandText, remainder) = split
            draft.setLength(0)
            if (remainder.isNotBlank()) {
                draft.append(remainder)
                lastDraftAppendAt = now
            }
            if (commandText.isBlank()) {
                updateDraftUi()
                scheduleRestart(450L)
                return
            }
            askRecipient(commandText)
            return
        }

        if (isDecline(bare)) {
            val kept = draft.toString().removeSuffix(cleaned).trim()
            draft.setLength(0)
            draft.append(kept)
            lastPromptedDraft = kept
            updateDraftUi()
            scheduleRestart(450L)
            return
        }

        // v5.1: do not interrupt with "보낼까요?" after every sentence.
        // Keep appending while the user keeps talking; only "보내줘"
        // moves to "누구에게 전달할까요?".
        lastPromptedDraft = draft.toString()
        updateDraftUi()
        scheduleRestart(450L)
    }

    private fun isDecline(bare: String): Boolean {
        return bare in listOf("아니", "아니요", "취소", "계속", "계속 말할게", "계속 말할래")
    }

    private fun isConfirm(bare: String): Boolean {
        val norm = AiPostOffice.normalizeCallName(bare)
        return norm in listOf("보내줘", "보내줘요", "보내주세요", "응", "네", "그래", "보내", "좋아")
    }

    private fun clearPending() {
        pendingText = ""
        pendingTarget = null
        phase = PHASE_DRAFTING
    }

    private fun cancelPendingToDraft() {
        if (pendingText.isNotBlank()) {
            val restored = pendingText
            draft.setLength(0)
            draft.append(restored)
            lastPromptedDraft = restored
            lastDraftAppendAt = SystemClock.elapsedRealtime()
        }
        clearPending()
    }

    /** After "보내줘": always ask who (even with one designated AI). */
    private fun askRecipient(text: String) {
        val all = AiPostOffice.getAllDesignated(this)
        if (all.isEmpty()) {
            setStatus(getString(R.string.ai_post_no_designated), STATE_PAUSED)
            draft.setLength(0)
            draft.append(text)
            lastDraftAppendAt = SystemClock.elapsedRealtime()
            scheduleRestart(450L)
            return
        }
        // v5.3/v5.4: "보내줘" ALWAYS goes to AWAITING_TARGET and asks who,
        // even with one designated AI. Reset the repeat throttle because this
        // is a fresh user command, not a duplicate re-prompt.
        lastPromptSpoken = ""
        lastPromptAt = 0L
        pendingText = text
        pendingTarget = null
        phase = PHASE_AWAITING_TARGET
        AiReplyReader.setStage(AiReplyReader.Stage.AWAITING_TARGET)
        updateDraftBox(text)
        speakPrompt(
            getString(R.string.vp_continuous_ask_recipient_spoken),
            getString(R.string.vp_continuous_ask_recipient)
        )
    }

    /**
     * v5.2 (b): appends one recognized chunk to the draft exactly once.
     * - Cumulative re-recognition (chunk starts with the whole draft) replaces
     *   the draft instead of doubling it.
     * - A chunk the draft already ends with is not appended again while it
     *   is still recent; after the window it counts as said on purpose.
     * - A long overlap between draft tail and chunk head appends only the
     *   new remainder.
     */
    private fun appendSegmentToDraft(cleaned: String, norm: String, now: Long) {
        if (cleaned.isBlank()) return
        if (draft.isEmpty()) {
            draft.append(cleaned)
            lastDraftAppendAt = now
            return
        }
        val draftNorm = DuplicateGuard.normalize(draft.toString())
        if (norm.isNotEmpty() && draftNorm.isNotEmpty()) {
            if (draftNorm.length >= MIN_CUMULATIVE_LENGTH &&
                norm.length > draftNorm.length && norm.startsWith(draftNorm)
            ) {
                draft.setLength(0)
                draft.append(cleaned)
                lastDraftAppendAt = now
                return
            }
            if (norm.length >= MIN_DUPLICATE_SEGMENT_LENGTH && draftNorm.endsWith(norm) &&
                now - lastDraftAppendAt < DUPLICATE_SEGMENT_WINDOW_MS
            ) {
                return
            }
            val overlap = DuplicateGuard.overlapLength(draftNorm, norm)
            if (overlap >= MIN_CUMULATIVE_LENGTH && overlap < norm.length) {
                val remainder = DuplicateGuard.remainderAfterNormalizedPrefix(cleaned, overlap)
                if (remainder.isNotBlank()) {
                    draft.append(' ')
                    draft.append(remainder)
                    lastDraftAppendAt = now
                }
                return
            }
        }
        draft.append(' ')
        draft.append(cleaned)
        lastDraftAppendAt = now
    }

    /** Sends to a chosen AI: in place if it is live on screen, else launch it. */
    /**
     * 인식 결과가 오지 않아 멈춘 경우: 부분 힌트를 최종으로 반영하고 대기 플래그를 비운다.
     * 같은 문장 중복 발송은 sendToTarget에서 막는다.
     */
    private fun flushStuckRecognition() {
        val hint = partialDraftHint.trim()
        partialDraftHint = ""
        awaitingFinalResult = false
        stuckNotified = false
        listening = false
        speechActive = false
        try { recognizer?.cancel() } catch (_: Exception) { }
        com.achim.chathub.core.VoicePriority.setBusy("floating-voice", false)
        if (hint.isNotBlank() && !destroyed && !paused && !waitingForReply) {
            val cleaned = DuplicateGuard.collapseExactDouble(
                VoiceTextCleaner.clean(
                    raw = hint,
                    cleanFillers = VoiceTextCleaner.isFillerCleanEnabled(this),
                    applyDict = true,
                    context = this
                ).trim()
            )
            if (cleaned.isNotBlank()) {
                setStatus(getString(R.string.vp_continuous_recognition_flushed), STATE_BUSY)
                handleSegment(cleaned)
                return
            }
        }
        setStatus(getString(R.string.vp_continuous_recognition_retry), STATE_LISTENING)
    }

    private fun sendToTarget(text: String, target: AiPostOffice.Designated) {
        lastSuccessfulTarget = target
        targetMissCount = 0
        partialDraftHint = ""
        val body = text.trim()
        if (body.isEmpty()) return
        val norm = DuplicateGuard.normalize(body)
        val now = SystemClock.elapsedRealtime()
        if (norm.isNotEmpty() && norm == lastSentNorm && now - lastSentAt < DUPLICATE_SEND_WINDOW_MS) {
            updateDraftBox("")
            setStatus(getString(R.string.vp_continuous_duplicate_send_blocked), STATE_BUSY)
            scheduleRestart(450L)
            return
        }
        lastSentNorm = norm
        lastSentAt = now
        // A re-delivered answer must not queue the same delivery twice.
        if (waitingForReply) return
        sendButton?.isEnabled = false
        pendingOpenTarget = target
        // v5.4: check live accessibility window visibility instead of a
        // potentially stale foregroundPackage cache.
        val inFront = AiReplyReader.isTargetVisible(target.packageName)
        // ver13: 다른 AI 앱으로 화면이 넘어갈 때만 원래 보던 앱을 기억해 뒀다가 복귀한다.
        val originPkg = if (inFront) null else AiReplyReader.currentWindowPackage()
        returnOriginPackage = originPkg?.takeIf { it != target.packageName }
        val ok = if (inFront) {
            AiPostOffice.queueForTarget(this, target, text)
        } else {
            AiPostOffice.launchAndQueue(this, target, text)
        }
        if (!ok) {
            // If launch failed because it was refused in background, keep the
            // text and let the user open the app with the overlay button.
            // If a duplicate in-flight queue was rejected, do not show a fake error.
            if (AiReplyReader.activeTarget() == target.packageName) {
                draft.setLength(0)
                updateDraftBox("")
                waitingForReply = true
                waitingStartedAt = SystemClock.elapsedRealtime()
                handler.removeCallbacks(waitPollRunnable)
                handler.postDelayed(waitPollRunnable, WAIT_POLL_MS)
                return
            }
            pendingOpenText = text
            showOpenTargetButton()
            setStatus(getString(R.string.vp_continuous_need_open), STATE_PAUSED)
            scheduleRestart(1200L)
            return
        }
        // ver13: 전송을 시작하면 말한 글자 창을 즉시 닫아 이전 말이 남지 않게 한다.
        draft.setLength(0)
        updateDraftBox("")
        hideOpenTargetButton()
        waitingForReply = true
        waitingStartedAt = SystemClock.elapsedRealtime()
        vibrate(60L)
        setStatus(getString(R.string.vp_continuous_inserting), STATE_BUSY)
        handler.removeCallbacks(waitPollRunnable)
        handler.postDelayed(waitPollRunnable, WAIT_POLL_MS)
    }

    /**
     * 문장 끝의 "<애칭>한테/에게 보내줘·보내달라·보내줄래…" 패턴을 인식한다.
     * 수신자는 등록된 애칭/라벨(+STT 변형)만 인정하고, 본문 중간 단어는 수신자로 쓰지 않는다.
     * 반환: (본문, 대상). 본문이 비면 애칭만 말한 경우.
     */
    private fun splitNicknameSend(
        text: String
    ): Pair<String, AiPostOffice.Designated>? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val designated = AiPostOffice.getAllDesignated(this)
        if (designated.isEmpty()) return null

        // 보내* 명령 어미는 문장 끝에서만 본다 (중간 본문 오인 방지)
        val sendTail = Regex(
            "(?:한테|에게)\\s*보내\\s*(?:줘(?:요)?|주세요|달라(?:요)?|줄래(?:요)?|줄까(?:요)?|줘봐|줘라)?[\\s,，.!?~…。]*$"
        )
        val tailMatch = sendTail.find(trimmed) ?: return null
        val head = trimmed.substring(0, tailMatch.range.first).trim()
        if (head.isEmpty()) return null

        data class Cand(val target: AiPostOffice.Designated, val name: String, val norm: String)
        val cands = ArrayList<Cand>()
        for (target in designated) {
            for (name in listOf(target.nickname, target.label)) {
                if (name.isBlank()) continue
                val norm = AiPostOffice.normalizeCallName(name)
                if (norm.isEmpty()) continue
                cands.add(Cand(target, name, norm))
            }
        }
        // 긴 애칭 우선 → 짧은 단어가 본문에서 잘못 잡히는 일 감소
        cands.sortByDescending { it.norm.length }

        for (c in cands) {
            val exact = Regex(
                "(?:^|[\\s,，.!?…])" + Regex.escape(c.name) + "\\s*$",
                RegexOption.IGNORE_CASE
            )
            val m1 = exact.find(head)
            if (m1 != null) {
                val before = head.substring(0, m1.range.first).trim().trimEnd(',', '，', '.', '…')
                return before to c.target
            }
            val headNorm = AiPostOffice.normalizeCallName(head)
            if (headNorm == c.norm || headNorm.endsWith(c.norm)) {
                val before = stripTrailingName(head, c.name, c.norm)
                if (before != null) return before to c.target
            }
            val strippedHead = stripTrailingParticlesFromNorm(headNorm)
            if (strippedHead == c.norm ||
                (c.norm.startsWith(strippedHead) && strippedHead.length >= 2)
            ) {
                val before = stripTrailingName(head, c.name, c.norm)
                if (before != null) return before to c.target
            }
        }
        return null
    }

    /** head 끝의 애칭 구간을 걷어 본문만 남긴다. 실패 시 null. */
    private fun stripTrailingName(head: String, name: String, nameNorm: String): String? {
        val h = head.trim()
        val idx = h.lastIndexOf(name)
        if (idx >= 0 && idx + name.length >= h.length - 2) {
            return h.substring(0, idx).trim().trimEnd(',', '，', '.', '…', ' ')
        }
        val compact = StringBuilder()
        val indexMap = ArrayList<Int>()
        for (i in h.indices) {
            val ch = h[i]
            if (ch.isWhitespace() || ".,!?~…，。".indexOf(ch) >= 0) continue
            compact.append(ch.lowercaseChar())
            indexMap.add(i)
        }
        val c = compact.toString()
        if (!c.endsWith(nameNorm)) return null
        val cutCompact = c.length - nameNorm.length
        if (cutCompact <= 0) return ""
        val cutOrig = indexMap[cutCompact - 1] + 1
        return h.substring(0, cutOrig).trim().trimEnd(',', '，', '.', '…', ' ')
    }

    private fun stripTrailingParticlesFromNorm(norm: String): String {
        var s = norm
        val tails = listOf("한테", "에게", "야", "아", "이", "가", "는", "은", "을", "를", "요")
        for (t in tails) {
            if (s.endsWith(t) && s.length > t.length) {
                s = s.removeSuffix(t)
                break
            }
        }
        return s
    }


    private fun failureMessage(failure: AiReplyReader.Failure): String {
        return getString(
            when (failure) {
                AiReplyReader.Failure.INPUT_NOT_FOUND -> R.string.vp_continuous_fail_input
                AiReplyReader.Failure.INSERT_FAILED -> R.string.vp_continuous_fail_insert
                AiReplyReader.Failure.SEND_BUTTON_NOT_FOUND -> R.string.vp_continuous_fail_send_btn
                AiReplyReader.Failure.TARGET_NOT_FOREGROUND -> R.string.vp_continuous_fail_foreground
                AiReplyReader.Failure.TIMEOUT -> R.string.vp_continuous_fail_timeout
            }
        )
    }

    private fun finishWaitingWithMessage(message: String) {
        // ver10: 실패로 끝난 대화도 오디오 세션을 정리하고 다음 청취에서 다시 확정한다.
        endAudioSession()
        returnOriginPackage = null
        setOverlayTouchable(true)
        hideOpenTargetButton()
        waitingForReply = false
        handler.removeCallbacks(waitPollRunnable)
        vibrate(140L)
        setStatus(message, STATE_PAUSED)
        handler.postDelayed({
            if (!destroyed && !paused && !waitingForReply) {
                updateDraftUi()
                scheduleRestart(450L)
            }
        }, 2600L)
    }

    private fun destroyRecognizer() {
        awaitingFinalResult = false
        try {
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Exception) {
            // ignore
        }
        recognizer = null
        listening = false
    }

    private fun initPromptTts() {
        promptTts = TextToSpeech(this) { status ->
            handler.post {
                promptTtsReady = status == TextToSpeech.SUCCESS
                if (promptTtsReady) {
                    val engine = promptTts
                    if (engine != null) {
                        try {
                            VoiceSettings.applyVoice(engine, this)
                        } catch (_: Exception) {
                            // keep default voice
                        }
                        applyPromptModeAttributes(engine)
                    }
                    // If the user already said "보내줘" while TTS was starting,
                    // speak the held question immediately now.
                    val held = deferredPrompt
                    if (held != null && !destroyed && !paused && !waitingForReply && !inPhoneCall()) {
                        deferredPrompt = null
                        speakPrompt(held.first, held.second)
                    }
                }
            }
        }
        promptTts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit

            override fun onDone(utteranceId: String?) {
                handler.post { onPromptSpeechEnded() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                handler.post { onPromptSpeechEnded() }
            }

            override fun onError(utteranceId: String, errorCode: Int) {
                handler.post { onPromptSpeechEnded() }
            }
        })
    }

    private fun onPromptSpeechEnded() {
        com.achim.chathub.core.VoicePriority.setBusy("floating-prompt", false)
        askingToSend = false
        abandonPromptAudioFocus()
        armIdleTimer()
        if (!destroyed && !paused && !waitingForReply) {
            if (phase == PHASE_DRAFTING) updateDraftUi()
            scheduleRestart(250L)
        }
    }

    private fun applyPromptModeAttributes(engine: TextToSpeech) {
        try {
            // ver10: 안내 음성도 세션 모드와 같은 usage로 읽는다.
            val am = audioManager
                ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
                ?: return
            engine.setAudioAttributes(AudioRouteController.speechAudioAttributes(this, am))
        } catch (_: Exception) {
            // Keep default routing.
        }
    }

    private fun requestPromptAudioFocus() {
        try {
            val am = audioManager
                ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
                ?: return
            // ver10: 오디오 포커스도 세션 모드와 같은 usage로 요청한다.
            val attrs = AudioRouteController.speechAudioAttributes(this, am)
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

    private fun abandonPromptAudioFocus() {
        val req = audioFocusRequest ?: return
        audioFocusRequest = null
        try {
            audioManager?.abandonAudioFocusRequest(req)
        } catch (_: Exception) {
            // ignore
        }
    }

    /** Speaks a short question aloud, then resumes listening for the answer. */
    private fun speakPrompt(spoken: String, shown: String) {
        setStatus(shown, STATE_DRAFT)
        // Never talk over a phone call/ring: hold the question until it ends.
        if (inPhoneCall()) {
            deferredPrompt = spoken to shown
            scheduleDeferredPromptRetry()
            return
        }
        // Hold briefly if TTS is still initializing instead of dropping silently.
        if (!promptTtsReady) {
            deferredPrompt = spoken to shown
            scheduleDeferredPromptRetry()
            scheduleRestart(450L)
            return
        }
        // The same error re-prompt must not repeat like an alarm.
        val now = SystemClock.elapsedRealtime()
        if (spoken == lastPromptSpoken && now - lastPromptAt < 4000L) {
            scheduleRestart(450L)
            return
        }
        com.achim.chathub.core.VoicePriority.setBusy("floating-prompt", true)
        lastPromptSpoken = spoken
        lastPromptAt = now
        askingToSend = true
        // Stop listening before speaking so the mic cannot transcribe our prompt.
        if (listening) {
            try { recognizer?.cancel() } catch (_: Exception) { }
            listening = false
            speechActive = false
            awaitingFinalResult = false
        }
        // ver10: 듣던 모드 그대로 안내 음성을 읽는다(모드 전환 없음).
        routePlaybackAudio()
        val engine = promptTts
        if (engine == null) {
            com.achim.chathub.core.VoicePriority.setBusy("floating-prompt", false)
            askingToSend = false
            scheduleRestart(450L)
            return
        }
        try {
            VoiceSettings.applyVoice(engine, this)
        } catch (_: Exception) {
            // keep current voice
        }
        applyPromptModeAttributes(engine)
        requestPromptAudioFocus()
        val result = try {
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, 1.0f)
            }
            engine.speak(spoken, TextToSpeech.QUEUE_FLUSH, params, PROMPT_UTTERANCE_ID)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (result == TextToSpeech.ERROR) {
            com.achim.chathub.core.VoicePriority.setBusy("floating-prompt", false)
            abandonPromptAudioFocus()
            askingToSend = false
            scheduleRestart(450L)
        }
    }

    private fun updateDraftUi() {
        sendButton?.isEnabled = draft.isNotBlank() && !waitingForReply
        if (draft.isBlank()) {
            setStatus(getString(R.string.vp_continuous_listening), STATE_LISTENING)
            updateDraftBox("")
        } else {
            setStatus(getString(R.string.vp_continuous_draft_ready), STATE_DRAFT)
            updateDraftBox(draft.toString())
        }
    }

    /**
     * ver13: 현재 말한 한 문장 전체가 보이도록 창 높이를 자동으로 늘리고,
     * 화면의 35% 상한을 넘으면 창 안에서 스크롤한다.
     * 빈 문자열을 넘기면 이전 글을 지우고 창을 즉시 닫는다.
     */
    private fun updateDraftBox(text: String) {
        val scroll = draftScroll ?: return
        val view = draftView ?: return
        val content = text.trim()
        if (content.isEmpty()) {
            view.text = ""
            scroll.visibility = View.GONE
            scroll.scrollTo(0, 0)
            val lp = scroll.layoutParams
            if (lp != null && lp.height != LinearLayout.LayoutParams.WRAP_CONTENT) {
                lp.height = LinearLayout.LayoutParams.WRAP_CONTENT
                scroll.layoutParams = lp
            }
            rootLayout?.requestLayout()
            return
        }
        view.text = content
        scroll.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val width = overlayContentWidthPx.takeIf { it > 0 } ?: (330 * density).toInt()
        val cap = (resources.displayMetrics.heightPixels * 0.35f).toInt()
            .coerceAtLeast((120 * density).toInt())
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val lp = scroll.layoutParams
        val needsCap = view.measuredHeight > cap
        val targetHeight = if (needsCap) cap else LinearLayout.LayoutParams.WRAP_CONTENT
        if (lp != null && lp.height != targetHeight) {
            lp.height = targetHeight
            scroll.layoutParams = lp
        }
        if (needsCap) {
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        } else {
            scroll.scrollTo(0, 0)
        }
    }

    private fun sendDraft() {
        if (paused) {
            setStatus(getString(R.string.vp_continuous_mic_off_status), STATE_PAUSED)
            return
        }
        var text = draft.toString().trim()
        if (text.isEmpty() || waitingForReply) {
            if (text.isEmpty()) setStatus(getString(R.string.vp_continuous_draft_empty))
            return
        }
        draft.setLength(0)
        sendButton?.isEnabled = false
        try {
            recognizer?.cancel()
        } catch (_: Exception) {
            // ignore
        }
        listening = false
        speechActive = false
        awaitingFinalResult = false
        // v5.4: strip any trailing "보내줘" command and ALWAYS ask who to send
        // to, matching the voice "보내줘" rule (never silently guess lastTarget).
        val nickSplit = splitNicknameSend(text)
        if (nickSplit != null) {
            val (before, target) = nickSplit
            if (before.isBlank()) {
                AiPostOffice.openApp(this, target)
                updateDraftUi()
                scheduleRestart(650L)
                return
            }
            pendingText = before
            pendingTarget = target
            phase = PHASE_CONFIRM_TARGET
            lastPromptSpoken = ""
            lastPromptAt = 0L
            updateDraftBox(before)
            speakPrompt(
                getString(R.string.vp_continuous_confirm_target_spoken, target.callName),
                getString(R.string.vp_continuous_confirm_target, target.callName)
            )
            return
        }
        val cmdSplit = splitSendCommand(text)
        if (cmdSplit != null) {
            text = cmdSplit.first.trim()
            if (cmdSplit.second.isNotBlank()) {
                draft.append(cmdSplit.second)
                lastDraftAppendAt = SystemClock.elapsedRealtime()
            }
        }
        if (text.isBlank()) {
            updateDraftUi()
            scheduleRestart(450L)
            return
        }
        askRecipient(text)
    }

    private fun togglePaused() {
        paused = !paused
        updatePauseButton()
        if (paused) {
            releaseWakeLock()
            handler.removeCallbacks(idleRunnable)
            handler.removeCallbacks(restartRunnable)
            handler.removeCallbacks(waitPollRunnable)
            handler.removeCallbacks(deferredPromptRunnable)
            try {
                recognizer?.cancel()
            } catch (_: Exception) {
                // ignore
            }
            listening = false
            speechActive = false
            awaitingFinalResult = false
            try {
                promptTts?.stop()
            } catch (_: Exception) {
                // ignore
            }
            abandonPromptAudioFocus()
            endAudioSession()
            askingToSend = false
            setOverlayTouchable(true)
            setStatus(getString(R.string.vp_continuous_mic_off_status), STATE_PAUSED)
        } else {
            acquireWakeLock()
            armIdleTimer()
            if (waitingForReply) {
                handler.post(waitPollRunnable)
            } else {
                scheduleRestart(250L)
            }
        }
    }


    private fun routeButtonLabel(): String {
        val am = audioManager
            ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
        val label = if (am != null) {
            AudioRouteController.modeLabel(this, am)
        } else {
            "스피커"
        }
        return "소리: $label"
    }

    /**
     * 오버레이 버튼: 소리 방식(블루투스 이어폰→스피커→조용하게)을 바꿔 저장한다.
     * 진행 중인 대화의 경로는 바꾸지 않고 다음 대화부터 적용된다.
     */
    private fun cycleAudioMode() {
        val am = audioManager
            ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
            ?: return
        val current = AudioRouteController.selectedMode(this)
            ?: AudioRouteController.resolveMode(this, am)
        val next = when (current) {
            AudioRouteController.AudioMode.BLUETOOTH -> AudioRouteController.AudioMode.SPEAKER
            AudioRouteController.AudioMode.SPEAKER -> AudioRouteController.AudioMode.QUIET
            AudioRouteController.AudioMode.QUIET -> AudioRouteController.AudioMode.BLUETOOTH
        }
        AudioRouteController.setSelectedMode(this, next)
        routeButton?.text = routeButtonLabel()
        val nextLabel = when (next) {
            AudioRouteController.AudioMode.BLUETOOTH -> "블루투스 이어폰"
            AudioRouteController.AudioMode.SPEAKER -> "스피커"
            AudioRouteController.AudioMode.QUIET -> "조용하게(수화기)"
        }
        setStatus("소리 방식: $nextLabel — 다음 대화부터 적용됩니다", STATE_BUSY)
    }

    private fun updatePauseButton() {
        pauseButton?.text = getString(
            if (paused) R.string.vp_continuous_mic_off else R.string.vp_continuous_mic_on
        )
        sendButton?.isEnabled = !paused && draft.isNotBlank() && !waitingForReply
    }

    private fun scheduleRestart(delayMs: Long) {
        if (destroyed || paused || waitingForReply) return
        handler.removeCallbacks(restartRunnable)
        handler.postDelayed(restartRunnable, delayMs)
    }

    private fun startListening() {
        if (destroyed || paused || waitingForReply || askingToSend || listening) return
        if (AiReplyReader.isSpeaking() || AiReplyReader.isSpeakDeferred()) {
            scheduleRestart(500L)
            return
        }
        if (inPhoneCall()) {
            endAudioSession()
            scheduleRestart(CALL_RETRY_MS)
            return
        }
        if (awaitingFinalResult) {
            // Previous chunk ended speech but its final result has not
            // arrived yet. Starting a new chunk now would misattribute that
            // final (and then drop the new chunk's final as a duplicate),
            // so wait briefly; abandon the chunk only if it never delivers.
            val waited = SystemClock.elapsedRealtime() - awaitingFinalSince
            if (waited < FINAL_RESULT_WAIT_MS) {
                if (waited > STUCK_RECOGNITION_NOTIFY_MS && !stuckNotified) {
                    stuckNotified = true
                    setStatus(getString(R.string.vp_continuous_recognition_stuck), STATE_BUSY)
                }
                scheduleRestart(300L)
                return
            }
            // 인식이 멈춘 것으로 보고 대기 중 힌트/초안을 비우고 재시도
            flushStuckRecognition()
        }
        setupAudioSession()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            paused = true
            endAudioSession()
            releaseWakeLock()
            updatePauseButton()
            setStatus(getString(R.string.speech_error_permissions))
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            setStatus(getString(R.string.speech_recognition_unavailable))
            scheduleRestart(3000L)
            return
        }
        if (recognizer == null) {
            try {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this).also {
                    it.setRecognitionListener(speechListener)
                }
            } catch (_: Exception) {
                recognizer = null
            }
        }
        val active = recognizer
        if (active == null) {
            scheduleRestart(1500L)
            return
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            // ver3: 짧은 침묵으로 끊지 않음. 종료는 "보내줘" 기준(초안 누적 유지).
            // 빠른 발화 앞·끝 잘림 완화를 위해 침묵 허용을 늘린다.
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 5000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 4500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2500L)
        }
        recognitionSessionId++
        awaitingFinalResult = true
        awaitingFinalSince = SystemClock.elapsedRealtime()
        try {
            active.startListening(intent)
            listening = true
            if (phase == PHASE_DRAFTING) {
                updateDraftUi()
            }
        } catch (_: Exception) {
            listening = false
            awaitingFinalResult = false
            scheduleRestart(1500L)
        }
    }

    private fun sendWithoutChangingScreen(text: String) {
        val designated = AiPostOffice.queueForCurrentTarget(this, text)
        if (designated == null) {
            setStatus(getString(R.string.ai_post_no_designated))
            paused = true
            updatePauseButton()
            return
        }
        pendingOpenTarget = designated
        waitingForReply = true
        waitingStartedAt = SystemClock.elapsedRealtime()
        vibrate(60L)
        setStatus(getString(R.string.vp_continuous_inserting), STATE_BUSY)
        handler.removeCallbacks(waitPollRunnable)
        handler.postDelayed(waitPollRunnable, WAIT_POLL_MS)
    }

    private fun showOpenTargetButton() {
        val target = pendingOpenTarget
        openTargetButton?.text = if (target != null) {
            getString(R.string.vp_continuous_open_target_fmt, target.callName)
        } else {
            getString(R.string.vp_continuous_open_target)
        }
        openTargetButton?.visibility = View.VISIBLE
        if (!openButtonShown) {
            openButtonShown = true
            updateNotification(needsOpen = true)
        }
    }

    private fun hideOpenTargetButton() {
        openTargetButton?.visibility = View.GONE
        if (openButtonShown) {
            openButtonShown = false
            updateNotification(needsOpen = false)
        }
    }

    /**
     * Rebuilds the foreground notification. When the target app could not be
     * brought to the front from the background, the notification also gets an
     * "AI 앱 열기" action the user can tap (a real user action).
     */
    private fun updateNotification(needsOpen: Boolean) {
        try {
            val openIntent = PendingIntent.getActivity(
                this,
                0,
                Intent(this, VoicePostMainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, FloatingVoiceService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_microphone)
                .setContentTitle(getString(R.string.vp_continuous_notification_title))
                .setContentText(
                    if (needsOpen) {
                        getString(R.string.vp_continuous_need_open)
                    } else {
                        getString(R.string.vp_continuous_notification_text)
                    }
                )
                .setContentIntent(openIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
            val target = pendingOpenTarget
            if (needsOpen && target != null) {
                val launch = packageManager.getLaunchIntentForPackage(target.packageName)
                if (launch != null) {
                    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    val launchPending = PendingIntent.getActivity(
                        this,
                        2,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    builder.addAction(
                        R.drawable.ic_apps,
                        getString(R.string.vp_continuous_open_target_fmt, target.callName),
                        launchPending
                    )
                }
            }
            builder.addAction(
                R.drawable.ic_microphone,
                getString(R.string.vp_continuous_stop),
                stopIntent
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, builder.build())
        } catch (_: Exception) {
            // Notification refresh is best-effort; the overlay button remains.
        }
    }

    /**
     * User tapped "AI 앱 열기" on the overlay: a real user action, so the
     * target app can come to the front. Then resume the queued delivery, or
     * queue the kept text if the first launch never got that far.
     */
    private fun onOpenTargetClicked() {
        val target = pendingOpenTarget ?: AiPostOffice.getDesignated(this)
        if (target == null) {
            setStatus(getString(R.string.ai_post_no_designated), STATE_PAUSED)
            return
        }
        pendingOpenTarget = target
        // v5.3/v5.4: do not hide the button before the launch succeeds, and
        // try the overlay (user tap) first, then the accessibility service.
        val launched = AiPostOffice.launchApp(this, target.packageName) ||
            AiReplyReader.requestLaunch(target.packageName)
        if (!launched) {
            showOpenTargetButton()
            setStatus(getString(R.string.vp_continuous_open_failed), STATE_PAUSED)
            return
        }
        hideOpenTargetButton()
        AiPostOffice.markUsed(this, target.slot)
        if (waitingForReply && AiReplyReader.resumeAfterUserOpen()) {
            draft.setLength(0)
            updateDraftBox("")
            waitingStartedAt = SystemClock.elapsedRealtime()
            setStatus(getString(R.string.vp_continuous_inserting), STATE_BUSY)
            handler.removeCallbacks(waitPollRunnable)
            handler.postDelayed(waitPollRunnable, WAIT_POLL_MS)
            return
        }
        waitingForReply = false
        val text = pendingOpenText.ifBlank { draft.toString().trim() }
        pendingOpenText = ""
        draft.setLength(0)
        if (text.isBlank()) {
            updateDraftUi()
            scheduleRestart(650L)
            return
        }
        handler.postDelayed({
            if (!destroyed && !paused) {
                val queued = AiPostOffice.queueForTarget(this, target, text)
                if (queued || AiReplyReader.activeTarget() == target.packageName) {
                    updateDraftBox("")
                    waitingForReply = true
                    waitingStartedAt = SystemClock.elapsedRealtime()
                    setStatus(getString(R.string.vp_continuous_inserting), STATE_BUSY)
                    handler.removeCallbacks(waitPollRunnable)
                    handler.postDelayed(waitPollRunnable, WAIT_POLL_MS)
                } else {
                    pendingOpenText = text
                    showOpenTargetButton()
                    setStatus(getString(R.string.vp_continuous_open_failed), STATE_PAUSED)
                }
            }
        }, 700L)
    }

    private fun finishWaitingAndResume() {
        // ver10: 한 대화(듣기→전송→읽기)가 끝났으니 오디오 세션을 정리한다.
        // 다음 청취에서 설정된 모드를 다시 확정한다.
        endAudioSession()
        setOverlayTouchable(true)
        armIdleTimer()
        hideOpenTargetButton()
        waitingForReply = false
        handler.removeCallbacks(waitPollRunnable)
        vibrate(90L)
        setStatus(getString(R.string.vp_continuous_listening), STATE_LISTENING)
        updateDraftUi()
        // ver13: 다른 AI 앱으로 넘어갔던 전송·낭독이 끝나면 원래 보던 창으로 복귀한다.
        val origin = returnOriginPackage
        returnOriginPackage = null
        if (origin != null && AiPostOffice.isReturnAfterReadEnabled(this)) {
            AiReplyReader.requestReturnToPackage(origin)
        }
        scheduleRestart(450L)
    }


    /**
     * ver10: 청취 시작 시 오디오 세션을 확정한다. 이미 진행 중인 세션이면
     * 확정된 모드를 유지한다. 블루투스 모드인데 이어폰이 없으면 스피커로
     * 새지 않고 수화기로 폴백하며, 그 사실을 알린다.
     */
    private fun setupAudioSession() {
        if (inPhoneCall() || askingToSend) return
        try {
            val am = audioManager
                ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
                ?: return
            val wasActive = AudioRouteController.isSessionActive()
            AudioRouteController.beginSession(this, am)
            ownCommMode = AudioRouteController.isOwnCommMode()
            AiReplyReader.setOwnCommMode(ownCommMode)
            routeButton?.text = routeButtonLabel()
            if (!wasActive && AudioRouteController.isFallbackQuiet()) {
                handler.post {
                    Toast.makeText(
                        this,
                        "블루투스 이어폰이 없어 수화기로 조용하게 진행합니다",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        } catch (_: Exception) {
            ownCommMode = AudioRouteController.isOwnCommMode()
            AiReplyReader.setOwnCommMode(ownCommMode)
        }
    }

    /**
     * 재생 전: 볼륨을 기억하고 세션 경로만 재확인한다.
     * ver10부터 SCO를 풀거나 미디어 모드로 바꾸지 않는다.
     */
    private fun routePlaybackAudio() {
        try {
            val am = audioManager
                ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
                ?: return
            AudioRouteController.rememberCurrentVolume(this, am)
            AudioRouteController.preparePlayback(this, am)
            ownCommMode = AudioRouteController.isOwnCommMode()
            AiReplyReader.setOwnCommMode(ownCommMode)
        } catch (_: Exception) {
            // best-effort
        }
    }

    /** 대화가 끝났을 때만 오디오 세션을 정리한다. 전화 중이면 통화 경로는 건드리지 않는다. */
    private fun endAudioSession() {
        ownCommMode = false
        AiReplyReader.setOwnCommMode(false)
        try {
            val am = audioManager
                ?: (getSystemService(AUDIO_SERVICE) as? AudioManager).also { audioManager = it }
            if (am != null && !inPhoneCall()) {
                // 통화 중 볼륨을 우리 모드 볼륨으로 저장하지 않는다.
                AudioRouteController.rememberCurrentVolume(this, am)
            }
            AudioRouteController.endSession(am)
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun vibrate(durationMs: Long) {
        if (inPhoneCall()) return
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Vibrator::class.java)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(
                    VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE)
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(durationMs)
            }
        } catch (_: Exception) {
            // Vibration is only a status cue.
        }
    }

    private fun setStatus(text: String, state: Int = STATE_BUSY) {
        statusView?.text = text
        val density = resources.displayMetrics.density
        val color = when (state) {
            STATE_LISTENING -> Color.argb(242, 18, 92, 52)
            STATE_DRAFT -> Color.argb(242, 122, 82, 8)
            STATE_PAUSED -> Color.argb(242, 116, 28, 28)
            else -> Color.argb(242, 24, 58, 112)
        }
        rootLayout?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24f * density
            setColor(color)
            setStroke((1f * density).toInt().coerceAtLeast(1), Color.argb(200, 255, 255, 255))
        }
    }

    companion object {
        const val ACTION_STOP = "org.teslasoft.assistant.action.STOP_CONTINUOUS_VOICE"
        private const val CHANNEL_ID = "voicepost_continuous"
        private const val NOTIFICATION_ID = 4001
        private const val WAIT_POLL_MS = 450L
        private const val MAX_WAIT_MS = 100_000L
        private const val STATE_LISTENING = 1
        private const val STATE_DRAFT = 2
        private const val STATE_BUSY = 3
        private const val STATE_PAUSED = 4
        private const val PROMPT_UTTERANCE_ID = "voicepost_ask_send"
        private const val DUPLICATE_SEGMENT_WINDOW_MS = 8_000L
        private const val MIN_DUPLICATE_SEGMENT_LENGTH = 4
        private const val MIN_CUMULATIVE_LENGTH = 6
        private const val FINAL_RESULT_WAIT_MS = 4_000L
        /** 인식 중으로 이 시간 넘으면 상태 알림 */
        private const val STUCK_RECOGNITION_NOTIFY_MS = 2_500L
        /** 같은 문장 재발송 차단 창 */
        private const val DUPLICATE_SEND_WINDOW_MS = 12_000L
        private const val DRAFT_RESTART_DELAY_MS = 200L
        private const val PHASE_DRAFTING = 0
        private const val PHASE_AWAITING_TARGET = 1
        private const val PHASE_CONFIRM_TARGET = 2
        private const val IDLE_MIC_OFF_MS = 10_000L
        private const val MAX_ACTIVE_SPEECH_HOLD_MS = 25_000L
        private const val SPEECH_RMS_THRESHOLD = 4.5f
        private const val WAKE_LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 4 * 60 * 1000L
        private const val CALL_RETRY_MS = 2_000L
    }
}










