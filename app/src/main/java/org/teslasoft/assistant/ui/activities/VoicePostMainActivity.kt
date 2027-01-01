/**************************************************************************
 * 음성우체부 (VoicePost) — 메인 화면
 *
 * API 키·로그인·온보딩 없이 바로 열리는 화면입니다.
 *  1) 큰 마이크 버튼: 눌러서 한국어로 말하기 / 다시 누르면 중지
 *  2) 인식된 문장 입력·편집창
 *  3) AI 앱으로 보내기 (지정 1개면 바로 전송, 2개 이상이면 고르는 바텀시트)
 *  4) 답변 읽어주기 상태 표시 + 읽기 정지 버튼
 *  5) 우체국 설정 / 목소리 고르기 (한국어 TTS 음성 선택) / 소리 방식 고르기 (ver10)
 *  6) 말버릇·중복어 정리 스위치 + 단어 교정 사전 (VoiceTextCleaner, 오프라인)
 *  7) 원터치 답변 스타일 칩 (짧게 3줄 / 결론부터 / 쉽게 설명 / 핵심 요약)
 **************************************************************************/

package org.teslasoft.assistant.ui.activities

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.achim.chathub.core.VoicePriority
import com.achim.chathub.ui.ChatHubActivity
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import org.teslasoft.assistant.R
import org.teslasoft.assistant.service.FloatingVoiceService
import org.teslasoft.assistant.ui.fragments.dialogs.AiTargetPickerSheet
import org.teslasoft.assistant.util.AiPostOffice
import org.teslasoft.assistant.util.AiReplyReader
import org.teslasoft.assistant.util.AudioRouteController
import org.teslasoft.assistant.util.SpeechErrorMessages
import org.teslasoft.assistant.util.VoiceSettings
import org.teslasoft.assistant.util.VoiceTextCleaner

class VoicePostMainActivity : AppCompatActivity() {

    private lateinit var btnMic: MaterialButton
    private lateinit var tvMicStatus: TextView
    private lateinit var etMessage: EditText
    private lateinit var tvTargets: TextView
    private lateinit var tvReaderStatus: TextView
    private lateinit var btnStopSpeech: MaterialButton
    private lateinit var tvVoiceSummary: TextView
    private lateinit var tvAudioModeSummary: TextView
    /** 미리듣기/보고 읽기가 직접 시작한 오디오 세션인지 (끝나면 정리). */
    private var ownsAudioSession = false
    private lateinit var swCleanFillers: SwitchMaterial
    private lateinit var btnDict: MaterialButton
    private lateinit var chipGroupStyle: ChipGroup

    private val handler = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var isListening = false
    private var stopRequested = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingVoicePicker = false
    private var pendingVoicePreview = false
    private var pendingContinuousStart = false

    private var pendingHubReport: String? = null
    private val hubLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            pendingHubReport = result.data?.getStringExtra(ChatHubActivity.EXTRA_FINAL_REPORT)?.takeIf { it.isNotBlank() }
            handler.post { speakPendingHubReport() }
        }
    }

    private fun speakPendingHubReport() {
        val report = pendingHubReport ?: return
        if (isFinishing || isDestroyed || isListening) return
        if (!ttsReady || tts == null) {
            ensureTts()
            return
        }
        val engine = tts ?: return
        beginOwnedAudioSession(engine)
        val result = engine.speak(report.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_FLUSH, null, "hub_final_report")
        if (result == TextToSpeech.SUCCESS) pendingHubReport = null
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val micGranted = result[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (micGranted && pendingContinuousStart) {
            pendingContinuousStart = false
            startContinuousVoice()
        } else if (micGranted) {
            startListening()
        } else {
            pendingContinuousStart = false
            Toast.makeText(this, getString(R.string.speech_error_permissions), Toast.LENGTH_LONG).show()
        }
    }

    private fun requestMicPermissions() {
        val permissions = arrayListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        }
        permissionLauncher.launch(permissions.toTypedArray())
    }

    private val stateListener: () -> Unit = {
        handler.post {
            updateReaderStatus()
            updateMicUi()
        }
    }

    private val statusTicker = object : Runnable {
        override fun run() {
            updateReaderStatus()
            handler.postDelayed(this, STATUS_TICK_MS)
        }
    }

    private val speechListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            VoicePriority.setBusy("voice-activity", true)
            tvMicStatus.text = getString(R.string.vp_mic_listening)
        }

        override fun onBeginningOfSpeech() {
            // nothing to do
        }

        override fun onRmsChanged(rmsdB: Float) {
            // nothing to do
        }

        override fun onBufferReceived(buffer: ByteArray?) {
            // nothing to do
        }

        override fun onEndOfSpeech() {
            isListening = false
            updateMicUi()
            if (!stopRequested) {
                tvMicStatus.text = getString(R.string.vp_mic_processing)
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!partial.isNullOrBlank()) {
                etMessage.setText(partial)
                etMessage.setSelection(partial.length)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {
            // nothing to do
        }

        override fun onError(error: Int) {
            VoicePriority.setBusy("voice-activity", false)
            isListening = false
            endOwnedAudioSession()
            val wasStopped = stopRequested
            stopRequested = false
            updateMicUi()
            if (wasStopped && (
                    error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    )
            ) {
                // The user stopped listening: keep whatever was already recognized.
                cleanEditorInPlace()
                tvMicStatus.text = if (etMessage.text.isNullOrBlank()) {
                    getString(R.string.vp_mic_idle)
                } else {
                    getString(R.string.vp_mic_done)
                }
                return
            }
            tvMicStatus.text = getString(R.string.vp_mic_idle)
            Toast.makeText(this@VoicePostMainActivity, SpeechErrorMessages.message(this@VoicePostMainActivity, error), Toast.LENGTH_LONG).show()
        }

        override fun onResults(results: Bundle?) {
            VoicePriority.setBusy("voice-activity", false)
            isListening = false
            endOwnedAudioSession()
            stopRequested = false
            updateMicUi()
            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
            if (!matches.isNullOrEmpty()) {
                // 말버릇·중복어 정리와 교정 사전을 인식 직후에 바로 적용해 결과를 보여 줍니다.
                val cleaned = cleanText(matches[0])
                val leaderCommand = Regex("""(?:팀장|뮤즈|Muse)(?:에게|한테)\s*보내\s*(?:줘요?|주세요)[.!?…\s]*$""", RegexOption.IGNORE_CASE)
                    .find(cleaned)
                if (leaderCommand != null) {
                    val request = cleaned.substring(0, leaderCommand.range.first).trim()
                    if (request.isNotEmpty()) {
                        etMessage.setText(request)
                        launchHub(request)
                        return
                    }
                }
                etMessage.setText(cleaned)
                etMessage.setSelection(cleaned.length)
                tvMicStatus.text = if (cleaned.isEmpty()) {
                    getString(R.string.vp_mic_idle)
                } else {
                    getString(R.string.vp_mic_done)
                }
            } else {
                tvMicStatus.text = getString(R.string.vp_mic_idle)
                Toast.makeText(this@VoicePostMainActivity, getString(R.string.speech_error_no_match), Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            enableEdgeToEdge()
        }
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_voice_post_main)

        btnMic = findViewById(R.id.btn_mic)
        tvMicStatus = findViewById(R.id.tv_mic_status)
        etMessage = findViewById(R.id.et_message)
        tvTargets = findViewById(R.id.tv_targets)
        tvReaderStatus = findViewById(R.id.tv_reader_status)
        btnStopSpeech = findViewById(R.id.btn_stop_speech)
        tvVoiceSummary = findViewById(R.id.tv_voice_summary)
        val btnClearText = findViewById<MaterialButton>(R.id.btn_clear_text)
        val btnSend = findViewById<MaterialButton>(R.id.btn_send_ai)
        val btnPostOffice = findViewById<MaterialButton>(R.id.btn_post_office)
        val btnVoicePicker = findViewById<MaterialButton>(R.id.btn_voice_picker)
        swCleanFillers = findViewById(R.id.sw_clean_fillers)
        btnDict = findViewById(R.id.btn_dict)
        chipGroupStyle = findViewById(R.id.chip_group_style)

        applyWindowInsets(findViewById(R.id.root))

        // 말버릇·중복어 정리 스위치 (기본 켜짐, 값은 SharedPreferences "voicepost_dict"에 저장)
        swCleanFillers.isChecked = VoiceTextCleaner.isFillerCleanEnabled(this)
        swCleanFillers.setOnCheckedChangeListener { _, isChecked ->
            VoiceTextCleaner.setFillerCleanEnabled(this, isChecked)
        }
        btnDict.setOnClickListener { showDictionaryDialog() }

        btnMic.setOnClickListener { onMicClicked() }
        btnSend.setOnClickListener { onSendClicked() }
        findViewById<View>(R.id.btn_voice_hub).setOnClickListener {
            cancelListening()
            val text = cleanText(etMessage.text?.toString().orEmpty())
            if (text.isBlank()) {
                Toast.makeText(this, "먼저 말하거나 문장을 입력하세요.", Toast.LENGTH_SHORT).show()
            } else {
                launchHub(text)
            }
        }
        btnClearText.setOnClickListener {
            etMessage.setText("")
            chipGroupStyle.clearCheck()
            tvMicStatus.text = getString(R.string.vp_mic_idle)
            try {
                tts?.stop()
            } catch (_: Exception) {
                // ignore
            }
        }
        btnStopSpeech.setOnClickListener {
            AiReplyReader.requestStop()
            try {
                tts?.stop()
            } catch (_: Exception) {
                // ignore
            }
            Toast.makeText(this, getString(R.string.speech_tts_stopped), Toast.LENGTH_SHORT).show()
            updateReaderStatus()
        }
        btnPostOffice.setOnClickListener {
            try {
                startActivity(Intent(this, AiPostOfficeActivity::class.java))
            } catch (_: Exception) {
                Toast.makeText(this, getString(R.string.speech_error_client), Toast.LENGTH_SHORT).show()
            }
        }
        btnVoicePicker.setOnClickListener { onVoicePickerClicked() }
        tvAudioModeSummary = findViewById(R.id.tv_audio_mode_summary)
        findViewById<MaterialButton>(R.id.btn_audio_mode).setOnClickListener {
            showAudioModeDialog()
        }
        setupVoiceSliders()

        // 앱 안에서 버전을 확인할 수 있게 바닥글에 붙인다.
        try {
            val footer = findViewById<TextView>(R.id.tv_footer)
            val versionName = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
            if (versionName.isNotEmpty()) {
                footer.text = getString(R.string.vp_footer) + "\n" + versionName
            }
        } catch (_: Exception) {
            // ignore
        }

        updateMicUi()
        updateReaderStatus()
        updateVoiceSummary()
        updateAudioModeSummary()
        updateTargets()
        updateDictButton()
    }

    override fun onResume() {
        handler.post { speakPendingHubReport() }
        super.onResume()
        updateMicUi()
        updateReaderStatus()
        updateVoiceSummary()
        updateAudioModeSummary()
        updateTargets()
        updateDictButton()
        AiReplyReader.setStateListener(stateListener)
        handler.removeCallbacks(statusTicker)
        handler.post(statusTicker)
    }

    override fun onPause() {
        VoicePriority.setBusy("voice-activity", false)
        super.onPause()
        AiReplyReader.setStateListener(null)
        handler.removeCallbacks(statusTicker)
        try {
            tts?.stop()
        } catch (_: Exception) {
            // ignore
        }
        endOwnedAudioSession()
    }

    override fun onDestroy() {
        VoicePriority.setBusy("voice-activity", false)
        handler.removeCallbacks(statusTicker)
        AiReplyReader.setStateListener(null)
        try {
            recognizer?.destroy()
        } catch (_: Exception) {
            // ignore
        }
        recognizer = null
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
        tts = null
        ttsReady = false
        super.onDestroy()
    }

    private fun applyWindowInsets(root: View) {
        // Below Android 11 the system already fits content inside the bars (adjustResize handles the keyboard).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    // ------------------------------------------------------------------
    // Speech to text (한국어 SpeechRecognizer)
    // ------------------------------------------------------------------

    /**
     * The mic button is the activation toggle: on = keep listening in the
     * floating window, off = stop listening and never send.
     */
    private fun onMicClicked() {
        if (AiReplyReader.isContinuousMode()) {
            try {
                startService(
                    Intent(this, FloatingVoiceService::class.java)
                        .setAction(FloatingVoiceService.ACTION_STOP)
                )
            } catch (_: Exception) {
                // Service may already be gone.
            }
            AiPostOffice.setContinuousMode(this, false)
            updateMicUi()
            return
        }
        startContinuousVoice()
    }

    private fun startListening() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(this, getString(R.string.speech_recognition_unavailable), Toast.LENGTH_LONG).show()
            return
        }
        try {
            tts?.stop()
        } catch (_: Exception) {
            // ignore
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
            Toast.makeText(this, getString(R.string.speech_error_client), Toast.LENGTH_LONG).show()
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2000L)
        }

        try {
            // ver10: 메인 화면 청취도 선택한 소리 방식의 마이크 경로를 쓴다.
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager
            if (am != null && !AudioRouteController.isSessionActive()) {
                AudioRouteController.beginSession(this, am)
                ownsAudioSession = true
                AiReplyReader.setOwnCommMode(AudioRouteController.isOwnCommMode())
            }
            stopRequested = false
            active.startListening(intent)
            isListening = true
            updateMicUi()
        } catch (_: Exception) {
            isListening = false
            updateMicUi()
            Toast.makeText(this, getString(R.string.speech_error_client), Toast.LENGTH_LONG).show()
        }
    }

    private fun updateMicUi() {
        if (!::btnMic.isInitialized) return
        if (AiReplyReader.isContinuousMode()) {
            btnMic.setText(R.string.vp_mic_on)
            btnMic.setIconResource(R.drawable.ic_microphone)
            tvMicStatus.text = getString(R.string.vp_mic_on_status)
        } else {
            btnMic.setText(R.string.vp_mic_off)
            btnMic.setIconResource(R.drawable.ic_stop_recording)
            tvMicStatus.text = getString(R.string.vp_mic_off_status)
        }
    }

    private fun cancelListening() {
        if (!isListening) {
            endOwnedAudioSession()
            return
        }
        stopRequested = true
        try {
            recognizer?.stopListening()
        } catch (_: Exception) {
            // ignore
        }
        isListening = false
        updateMicUi()
        endOwnedAudioSession()
    }

    // ------------------------------------------------------------------
    // Send to AI app
    // ------------------------------------------------------------------

    private fun launchHub(text: String) {
        hubLauncher.launch(Intent(this, ChatHubActivity::class.java)
            .putExtra(ChatHubActivity.EXTRA_VOICE_REQUEST, text))
    }

    private fun onSendClicked() {
        cancelListening()
        try {
            tts?.stop()
        } catch (_: Exception) {
            // ignore
        }
        val raw = etMessage.text?.toString().orEmpty()
        val cleaned = cleanText(raw)
        if (cleaned != raw) {
            // 보내기 직전에 정리된 문장을 입력창에도 보여 줍니다 (스타일 지시 문구는 넣지 않음).
            etMessage.setText(cleaned)
            etMessage.setSelection(cleaned.length)
        }
        val text = appendStyleInstructions(cleaned)
        val result = AiPostOffice.send(this, text)
        if (result.needsChoice) {
            AiTargetPickerSheet.show(
                this,
                AiPostOffice.getAllDesignated(this),
                AiPostOffice.getLastSlot(this)
            ) { chosen ->
                handleSendResult(AiPostOffice.sendTo(this, chosen, text))
            }
        } else {
            handleSendResult(result)
        }
    }

    private fun handleSendResult(result: AiPostOffice.SendResult) {
        if (result.message.isNotEmpty()) {
            Toast.makeText(
                this,
                result.message,
                if (result.launched) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
            ).show()
        }
        if (result.launched) {
            etMessage.setText("")
            chipGroupStyle.clearCheck()
            tvMicStatus.text = getString(R.string.vp_mic_idle)
        }
        if (result.needsSetup) {
            try {
                startActivity(Intent(this, AiPostOfficeActivity::class.java))
            } catch (_: Exception) {
                // ignore
            }
        }
        updateReaderStatus()
    }


    /**
     * v5: mic toggle on. A floating control follows the user; speaking,
     * "보내줘", nickname recipient choice, insertion, auto-send, and reply
     * reading all happen from there. "대화 끝" or toggling off stops it.
     */
    private fun startContinuousVoice() {
        cancelListening()
        val designated = AiPostOffice.getDesignated(this)
        if (designated == null) {
            Toast.makeText(this, R.string.ai_post_no_designated, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, AiPostOfficeActivity::class.java))
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingContinuousStart = true
            requestMicPermissions()
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.vp_continuous_overlay_missing, Toast.LENGTH_LONG).show()
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                // The toast above still tells the user what to allow.
            }
            return
        }
        if (!AiPostOffice.isReplyReaderServiceEnabled(this)) {
            Toast.makeText(
                this,
                R.string.vp_continuous_accessibility_missing,
                Toast.LENGTH_LONG
            ).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                // ignore
            }
            return
        }
        try {
            ContextCompat.startForegroundService(
                this,
                Intent(this, FloatingVoiceService::class.java)
            )
        } catch (_: Exception) {
            Toast.makeText(this, R.string.speech_error_client, Toast.LENGTH_LONG).show()
            return
        }
        // Do not launch the AI app here: that screen change is exactly what
        // continuous mode avoids. The floating window follows the user to
        // whichever designated AI app they open themselves.
        Toast.makeText(this, R.string.vp_continuous_started, Toast.LENGTH_LONG).show()
        handler.postDelayed({ updateMicUi() }, 600L)
    }

    // ------------------------------------------------------------------
    // 말버릇·중복어 정리 + 단어 교정 사전 + 답변 스타일 칩
    // ------------------------------------------------------------------

    /** 입력 문장에 말버릇·중복어 정리(스위치 켜짐일 때)와 교정 사전을 적용합니다. */
    private fun cleanText(raw: String): String {
        if (raw.isBlank()) return ""
        return VoiceTextCleaner.clean(
            raw = raw,
            cleanFillers = VoiceTextCleaner.isFillerCleanEnabled(this),
            applyDict = true,
            context = this
        )
    }

    /** 인식이 도중에 끝났을 때 입력창에 남아 있는 문장을 그 자리에서 정리합니다. */
    private fun cleanEditorInPlace() {
        val current = etMessage.text?.toString().orEmpty()
        if (current.isBlank()) return
        val cleaned = cleanText(current)
        if (cleaned != current) {
            etMessage.setText(cleaned)
            etMessage.setSelection(cleaned.length)
        }
    }

    private fun updateDictButton() {
        if (!::btnDict.isInitialized) return
        val count = VoiceTextCleaner.getRules(this).size
        btnDict.text = if (count > 0) {
            getString(R.string.vp_dict_btn_count_fmt, count)
        } else {
            getString(R.string.vp_dict_btn)
        }
    }

    /** 지금 눌려 있는 스타일 칩에 해당하는 지시 문구 목록 (칩 순서대로). */
    private fun selectedStyleInstructions(): List<String> {
        val checked = chipGroupStyle.checkedChipIds
        val list = ArrayList<String>()
        if (checked.contains(R.id.chip_style_short)) list.add(getString(R.string.vp_style_short_instr))
        if (checked.contains(R.id.chip_style_conclusion)) list.add(getString(R.string.vp_style_conclusion_instr))
        if (checked.contains(R.id.chip_style_easy)) list.add(getString(R.string.vp_style_easy_instr))
        if (checked.contains(R.id.chip_style_summary)) list.add(getString(R.string.vp_style_summary_instr))
        return list
    }

    /** 보낼 문장 끝에 고른 스타일 지시 문구를 한 줄씩 붙입니다. */
    private fun appendStyleInstructions(text: String): String {
        if (text.isEmpty()) return text
        val instructions = selectedStyleInstructions()
        if (instructions.isEmpty()) return text
        val out = StringBuilder(text)
        for (instruction in instructions) {
            out.append('\n').append(instruction)
        }
        return out.toString()
    }

    /** 단어 교정 사전 버튼: 규칙 목록(누르면 삭제) + 추가 버튼 다이얼로그 */
    private fun showDictionaryDialog() {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val listBox = LinearLayout(this)
        listBox.orientation = LinearLayout.VERTICAL
        listBox.setPadding(dp(24), dp(14), dp(24), dp(6))

        val hint = TextView(this)
        hint.text = getString(R.string.vp_dict_hint)
        hint.setTextColor(ContextCompat.getColor(this, R.color.text_subtitle))
        hint.textSize = 13f
        listBox.addView(hint)

        val scroll = ScrollView(this)
        scroll.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        scroll.addView(
            listBox,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )

        fun fillRows() {
            // 0번째는 안내 문구이므로 그 뒤의 규칙 행만 모두 지우고 다시 채웁니다.
            while (listBox.childCount > 1) {
                listBox.removeViewAt(1)
            }
            val rules = VoiceTextCleaner.getRules(this)
            if (rules.isEmpty()) {
                val empty = TextView(this)
                empty.text = getString(R.string.vp_dict_empty)
                empty.setTextColor(ContextCompat.getColor(this, R.color.text_subtitle))
                empty.textSize = 15f
                empty.setPadding(0, dp(14), 0, dp(14))
                listBox.addView(empty)
            } else {
                for (index in rules.indices) {
                    val rule = rules[index]
                    val row = TextView(this)
                    row.text = getString(R.string.vp_dict_rule_fmt, rule.from, rule.to)
                    row.setTextColor(ContextCompat.getColor(this, R.color.text_title))
                    row.textSize = 16f
                    row.setPadding(dp(10), dp(12), dp(10), dp(12))
                    row.isClickable = true
                    row.isFocusable = true
                    try {
                        row.background = ContextCompat.getDrawable(this, R.drawable.btn_accent_tonal_selector_v6)
                    } catch (_: Exception) {
                        // 배경을 못 입혀도 글자는 보입니다.
                    }
                    val rowParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    )
                    rowParams.topMargin = dp(6)
                    row.layoutParams = rowParams
                    row.setOnClickListener {
                        VoiceTextCleaner.removeRuleAt(this, index)
                        Toast.makeText(
                            this,
                            getString(R.string.vp_dict_removed_fmt, rule.from, rule.to),
                            Toast.LENGTH_SHORT
                        ).show()
                        updateDictButton()
                        fillRows()
                    }
                    listBox.addView(row)
                }
            }
            // 규칙이 많을 때는 목록만 스크롤되도록 높이를 제한합니다.
            val params = scroll.layoutParams
            if (params != null) {
                val target = if (rules.size > 6) dp(300) else ViewGroup.LayoutParams.WRAP_CONTENT
                if (params.height != target) {
                    params.height = target
                    scroll.layoutParams = params
                }
            }
        }
        fillRows()

        MaterialAlertDialogBuilder(this, R.style.App_MaterialAlertDialog)
            .setTitle(R.string.vp_dict_title)
            .setView(scroll)
            .setPositiveButton(R.string.vp_dict_add) { _, _ -> showAddDictRuleDialog() }
            .setNegativeButton(R.string.vp_dict_close, null)
            .show()
    }

    /** 교정 규칙 추가 다이얼로그: 인식된 말 / 바꿀 말 두 칸 */
    private fun showAddDictRuleDialog() {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()

        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        box.setPadding(dp(24), dp(8), dp(24), 0)

        val desc = TextView(this)
        desc.text = getString(R.string.vp_dict_add_desc)
        desc.setTextColor(ContextCompat.getColor(this, R.color.text_subtitle))
        desc.textSize = 13f
        box.addView(desc)

        val inputFrom = EditText(this)
        inputFrom.inputType = InputType.TYPE_CLASS_TEXT
        inputFrom.hint = getString(R.string.vp_dict_from_hint)
        inputFrom.setSingleLine(true)
        inputFrom.setTextColor(ContextCompat.getColor(this, R.color.text_title))
        inputFrom.setHintTextColor(ContextCompat.getColor(this, R.color.text_hint))
        val fromParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        fromParams.topMargin = dp(14)
        box.addView(inputFrom, fromParams)

        val inputTo = EditText(this)
        inputTo.inputType = InputType.TYPE_CLASS_TEXT
        inputTo.hint = getString(R.string.vp_dict_to_hint)
        inputTo.setSingleLine(true)
        inputTo.setTextColor(ContextCompat.getColor(this, R.color.text_title))
        inputTo.setHintTextColor(ContextCompat.getColor(this, R.color.text_hint))
        val toParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
        toParams.topMargin = dp(6)
        box.addView(inputTo, toParams)

        val dialog = MaterialAlertDialogBuilder(this, R.style.App_MaterialAlertDialog)
            .setTitle(R.string.vp_dict_add_title)
            .setView(box)
            .setPositiveButton(R.string.btn_save, null)
            .setNegativeButton(R.string.btn_cancel) { _, _ -> showDictionaryDialog() }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val from = inputFrom.text?.toString().orEmpty().trim()
                val to = inputTo.text?.toString().orEmpty().trim()
                when {
                    from.isEmpty() -> Toast.makeText(
                        this,
                        getString(R.string.vp_dict_empty_from),
                        Toast.LENGTH_SHORT
                    ).show()
                    to.isEmpty() -> Toast.makeText(
                        this,
                        getString(R.string.vp_dict_empty_to),
                        Toast.LENGTH_SHORT
                    ).show()
                    from == to -> Toast.makeText(
                        this,
                        getString(R.string.vp_dict_same_words),
                        Toast.LENGTH_SHORT
                    ).show()
                    VoiceTextCleaner.addRule(this, from, to) -> {
                        dialog.dismiss()
                        Toast.makeText(this, getString(R.string.vp_dict_saved), Toast.LENGTH_SHORT).show()
                        updateDictButton()
                        showDictionaryDialog()
                    }
                    else -> Toast.makeText(
                        this,
                        getString(R.string.vp_dict_limit_fmt, VoiceTextCleaner.MAX_RULES),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        dialog.show()
        try {
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            inputFrom.requestFocus()
        } catch (_: Exception) {
            // 키보드는 편의 기능이라 실패해도 무시합니다.
        }
    }

    private fun updateTargets() {
        tvTargets.text = AiPostOffice.summaryText(this)
    }

    // ------------------------------------------------------------------
    // Reply reader status
    // ------------------------------------------------------------------

    private fun updateReaderStatus() {
        if (!::tvReaderStatus.isInitialized) return
        if (!AiPostOffice.isReplyReaderEnabled(this)) {
            tvReaderStatus.text = getString(R.string.vp_reader_off)
            btnStopSpeech.isEnabled = false
            return
        }
        val speaking = AiReplyReader.isSpeaking()
        val target = AiReplyReader.activeTarget()
        val permissionOn = AiPostOffice.isReplyReaderServiceEnabled(this)
        val status = when {
            speaking -> getString(R.string.vp_reader_speaking)
            AiReplyReader.isPlaybackComplete() -> getString(R.string.vp_reader_idle)
            target != null && AiReplyReader.isWaitForReply() -> {
                val label = AiPostOffice.appLabel(this, target) ?: target
                getString(R.string.vp_reader_waiting_fmt, label)
            }
            !permissionOn -> getString(R.string.vp_reader_permission_missing)
            else -> getString(R.string.vp_reader_idle)
        }
        tvReaderStatus.text = status
        btnStopSpeech.isEnabled = speaking || (target != null && AiReplyReader.isWaitForReply())
    }

    // ------------------------------------------------------------------
    // Voice picker (한국어 TTS 목소리 고르기)
    // ------------------------------------------------------------------

    private fun onVoicePickerClicked() {
        if (ttsReady && tts != null) {
            showVoicePicker()
        } else {
            pendingVoicePicker = true
            ensureTts()
        }
    }

    private fun ensureTts() {
        if (tts != null) return
        try {
            tts = TextToSpeech(applicationContext) { status ->
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (status == TextToSpeech.SUCCESS) {
                        ttsReady = true
                        speakPendingHubReport()
                        val engine = tts
                        if (engine != null) {
                            try {
                                engine.setOnUtteranceProgressListener(
                                    object : UtteranceProgressListener() {
                                        override fun onStart(utteranceId: String?) = Unit
                                        override fun onDone(utteranceId: String?) {
                                            runOnUiThread { endOwnedAudioSession() }
                                        }
                                        @Deprecated("Deprecated in Java")
                                        override fun onError(utteranceId: String?) {
                                            runOnUiThread { endOwnedAudioSession() }
                                        }
                                        override fun onError(utteranceId: String, errorCode: Int) {
                                            runOnUiThread { endOwnedAudioSession() }
                                        }
                                    }
                                )
                            } catch (_: Exception) {
                                // ignore
                            }
                            if (!VoiceSettings.applyVoice(engine, this)) {
                                Toast.makeText(this, getString(R.string.speech_tts_unsupported), Toast.LENGTH_LONG).show()
                            }
                        }
                        if (pendingVoicePicker) {
                            pendingVoicePicker = false
                            showVoicePicker()
                        }
                        if (pendingVoicePreview) {
                            pendingVoicePreview = false
                            previewVoice(VoiceSettings.getSelectedVoiceName(this))
                        }
                    } else {
                        ttsReady = false
                        pendingVoicePicker = false
                        try {
                            tts?.shutdown()
                        } catch (_: Exception) {
                            // ignore
                        }
                        tts = null
                        Toast.makeText(this, getString(R.string.speech_tts_init_failed), Toast.LENGTH_LONG).show()
                    }
                }
            }
        } catch (_: Exception) {
            tts = null
            ttsReady = false
            pendingVoicePicker = false
            Toast.makeText(this, getString(R.string.speech_tts_init_failed), Toast.LENGTH_LONG).show()
        }
    }

    private fun showVoicePicker() {
        val engine = tts
        if (engine == null || !ttsReady) {
            Toast.makeText(this, getString(R.string.speech_tts_init_failed), Toast.LENGTH_LONG).show()
            return
        }
        val voices = VoiceSettings.koreanVoices(engine)
        if (voices.isEmpty()) {
            Toast.makeText(this, getString(R.string.vp_voice_none_found), Toast.LENGTH_LONG).show()
            return
        }
        val savedName = VoiceSettings.getSelectedVoiceName(this)
        val labels = ArrayList<String>()
        var checkedIndex = -1
        for (index in voices.indices) {
            val voice = voices[index]
            val networkSuffix = if (voice.isNetworkConnectionRequired) {
                getString(R.string.vp_voice_network_suffix)
            } else {
                ""
            }
            val currentSuffix = if (voice.name == savedName) {
                getString(R.string.vp_voice_current_suffix)
            } else {
                ""
            }
            labels.add(voice.name + networkSuffix + currentSuffix)
            if (voice.name == savedName) checkedIndex = index
        }

        var selectedIndex = checkedIndex
        MaterialAlertDialogBuilder(this, R.style.App_MaterialAlertDialog)
            .setTitle(R.string.vp_voice_picker_title)
            .setSingleChoiceItems(labels.toTypedArray(), checkedIndex) { _, which ->
                selectedIndex = which
                if (which in voices.indices) {
                    previewVoice(voices[which].name)
                }
            }
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val chosen = voices.getOrNull(selectedIndex)
                if (chosen != null) {
                    VoiceSettings.setSelectedVoiceName(this, chosen.name)
                    updateVoiceSummary()
                    Toast.makeText(this, getString(R.string.vp_voice_saved), Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton(R.string.vp_voice_reset) { _, _ ->
                VoiceSettings.clearSelectedVoice(this)
                updateVoiceSummary()
                Toast.makeText(this, getString(R.string.vp_voice_reset_done), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
        Toast.makeText(this, getString(R.string.vp_voice_picker_hint), Toast.LENGTH_LONG).show()
    }

    private fun previewVoice(voiceName: String) {
        if (isListening) return
        val engine = tts
        if (engine == null || !ttsReady) {
            pendingVoicePreview = true
            ensureTts()
            return
        }
        try {
            VoiceSettings.applyVoiceName(engine, voiceName)
            VoiceSettings.applyRatePitch(engine, this)
            // ver10: 미리듣기도 선택한 소리 방식(이어폰/스피커/수화기)으로 들려준다.
            beginOwnedAudioSession(engine)
            engine.speak(getString(R.string.vp_voice_preview_text), TextToSpeech.QUEUE_FLUSH, null, "voicepost_preview")
        } catch (_: Exception) {
            // ignore: preview is optional
        }
    }

    /**
     * Speech rate / pitch sliders (0.70..1.20). Defaults are softer than the
     * raw engine voice; moving a slider saves immediately and previews.
     */
    private fun setupVoiceSliders() {
        val rateBar = findViewById<SeekBar>(R.id.seek_voice_rate) ?: return
        val pitchBar = findViewById<SeekBar>(R.id.seek_voice_pitch) ?: return
        fun toProgress(value: Float): Int =
            ((value - VoiceSettings.MIN_RATE) * 100f).toInt().coerceIn(0, 50)
        rateBar.progress = toProgress(VoiceSettings.getSpeechRate(this))
        pitchBar.progress = toProgress(VoiceSettings.getSpeechPitch(this))
        rateBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    VoiceSettings.setSpeechRate(
                        this@VoicePostMainActivity,
                        VoiceSettings.MIN_RATE + progress / 100f
                    )
                }
            }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) {
                previewVoice(VoiceSettings.getSelectedVoiceName(this@VoicePostMainActivity))
            }
        })
        pitchBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    VoiceSettings.setSpeechPitch(
                        this@VoicePostMainActivity,
                        VoiceSettings.MIN_PITCH + progress / 100f
                    )
                }
            }
            override fun onStartTrackingTouch(bar: SeekBar?) = Unit
            override fun onStopTrackingTouch(bar: SeekBar?) {
                previewVoice(VoiceSettings.getSelectedVoiceName(this@VoicePostMainActivity))
            }
        })
    }

    // ------------------------------------------------------------------
    // 소리 방식 고르기 (ver10)
    // ------------------------------------------------------------------

    private fun audioModeName(mode: AudioRouteController.AudioMode): String {
        return getString(
            when (mode) {
                AudioRouteController.AudioMode.BLUETOOTH -> R.string.vp_audio_mode_name_bluetooth
                AudioRouteController.AudioMode.SPEAKER -> R.string.vp_audio_mode_name_speaker
                AudioRouteController.AudioMode.QUIET -> R.string.vp_audio_mode_name_quiet
            }
        )
    }

    private fun updateAudioModeSummary() {
        if (!::tvAudioModeSummary.isInitialized) return
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager
        val mode = AudioRouteController.selectedMode(this)
            ?: am?.let { AudioRouteController.resolveMode(this, it) }
            ?: AudioRouteController.AudioMode.SPEAKER
        tvAudioModeSummary.text =
            getString(R.string.vp_audio_mode_summary_fmt, audioModeName(mode))
    }

    private fun showAudioModeDialog() {
        val modes = listOf(
            AudioRouteController.AudioMode.BLUETOOTH,
            AudioRouteController.AudioMode.SPEAKER,
            AudioRouteController.AudioMode.QUIET
        )
        val labels = arrayOf(
            getString(R.string.vp_audio_mode_bluetooth),
            getString(R.string.vp_audio_mode_speaker),
            getString(R.string.vp_audio_mode_quiet)
        )
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager
        val current = AudioRouteController.selectedMode(this)
            ?: am?.let { AudioRouteController.resolveMode(this, it) }
        var selectedIndex = modes.indexOf(current).coerceAtLeast(0)
        MaterialAlertDialogBuilder(this, R.style.App_MaterialAlertDialog)
            .setTitle(R.string.vp_audio_mode_title)
            .setSingleChoiceItems(labels, selectedIndex) { _, which ->
                selectedIndex = which
            }
            .setPositiveButton(R.string.btn_save) { _, _ ->
                // 진행 중인 대화 경로는 바꾸지 않고 다음 대화부터 적용된다.
                AudioRouteController.setSelectedMode(this, modes[selectedIndex])
                updateAudioModeSummary()
                Toast.makeText(this, getString(R.string.vp_audio_mode_saved), Toast.LENGTH_SHORT)
                    .show()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    /** 세션이 없을 때만 직접 시작하고, TTS usage를 모드와 맞춘다. */
    private fun beginOwnedAudioSession(engine: TextToSpeech) {
        try {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
            if (!AudioRouteController.isSessionActive()) {
                AudioRouteController.beginSession(this, am)
                ownsAudioSession = true
                AiReplyReader.setOwnCommMode(AudioRouteController.isOwnCommMode())
            } else {
                AudioRouteController.ensureRoute(this, am)
            }
            engine.setAudioAttributes(AudioRouteController.speechAudioAttributes(this, am))
        } catch (_: Exception) {
            // ignore: 미리듣기는 부가 기능
        }
    }

    private fun endOwnedAudioSession() {
        if (!ownsAudioSession) return
        ownsAudioSession = false
        try {
            val am = getSystemService(AUDIO_SERVICE) as? AudioManager
            if (am != null) AudioRouteController.rememberCurrentVolume(this, am)
            AudioRouteController.endSession(am)
            AiReplyReader.setOwnCommMode(false)
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun updateVoiceSummary() {
        val saved = VoiceSettings.getSelectedVoiceName(this)
        tvVoiceSummary.text = if (saved.isEmpty()) {
            getString(R.string.vp_voice_summary_default)
        } else {
            getString(R.string.vp_voice_summary_fmt, saved)
        }
    }

    companion object {
        private const val STATUS_TICK_MS = 1000L
    }
}










