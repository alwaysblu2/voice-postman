package com.achim.chathub.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.achim.chathub.R
import com.achim.chathub.core.VoicePriority
import com.achim.chathub.core.VoiceExchange
import com.achim.chathub.core.VoiceExchangeTransport
import com.achim.chathub.data.model.ReportStatus
import com.achim.chathub.transport.TransportInterface
import com.achim.chathub.api.ChatHub
import com.achim.chathub.api.ChatHubApi
import com.achim.chathub.approval.ApprovalEvent
import com.achim.chathub.approval.ApprovalManager
import com.achim.chathub.approval.AudioManagerCallStateProvider
import com.achim.chathub.data.local.HistoryStore
import com.achim.chathub.data.local.TeamMember
import com.achim.chathub.data.local.TeamStore
import com.achim.chathub.data.model.AgentProfile
import com.achim.chathub.data.model.ApprovalAction
import com.achim.chathub.data.model.ApprovalRequest
import com.achim.chathub.data.model.ReportPacket
import com.achim.chathub.data.model.Task
import com.achim.chathub.delivery.DeliveryBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * 메인 화면.
 *
 * 위에서부터: ① 보낼 AI 선택(empty창) · 고른 AI(ai이름창) · 현재 팀장(ai팀장창)
 * ② 메시지 입력 + 작은 전송 ③ 현재 지시 제목 ④ 작업 중 팀원. 아래 기록·보고·승인,
 * 하단 좌측 설정(별도 창). 전송·승인 핵심 로직은 [ChatHubApi]/[ApprovalManager]로 유지한다.
 */
class ChatHubActivity : AppCompatActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val approvalScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var hub: ChatHubApi
    private lateinit var approvalManager: ApprovalManager
    private lateinit var transport: TransportInterface
    private lateinit var teamStore: TeamStore
    private lateinit var historyStore: HistoryStore
    private var task: Task? = null
    private var leader: TeamMember? = null
    private var members: List<TeamMember> = emptyList()
    private var selectedRecipient: TeamMember? = null
    private val workingIds = linkedSetOf<String>()
    private val approvalActions = ApprovalAction.values().toList()
    private var selectedApprovalAction: ApprovalAction = approvalActions.first()

    private lateinit var emptyBox: TextView
    private lateinit var nameBox: TextView
    private lateinit var leaderBox: TextView
    private lateinit var memberPickerList: ListView
    private lateinit var instructionInput: EditText
    private lateinit var sendButton: Button
    private lateinit var titleBox: TextView
    private lateinit var workingBox: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var messageContainer: LinearLayout
    private lateinit var reportContainer: LinearLayout
    private lateinit var approvalContainer: LinearLayout
    private lateinit var approvalActionSpinner: Spinner
    private lateinit var requestApprovalButton: Button
    private lateinit var statusText: TextView
    private lateinit var settingsButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        voiceRequestHandled = savedInstanceState?.getBoolean("voice_request_handled") ?: false
        setContentView(R.layout.activity_chat_hub)
        bindViews()
        findViewById<Button>(R.id.returnVoiceReportButton).setOnClickListener {
            showFinalReportDialog()
        }

        teamStore = TeamStore(this)
        teamStore.ensureDefaults()
        historyStore = HistoryStore(this)
        applySettingsButtonPosition()
        transport = VoiceExchangeTransport(
            resolvePackage = { id -> resolveDeliverablePackage(id) },
            isLeader = { id -> id == leader?.packageName },
            reportToVoice = { voiceRequestHandled }
        )
        approvalManager = ApprovalManager(
            scope = approvalScope,
            callStateProvider = AudioManagerCallStateProvider(this)
        )
        hub = ChatHub.create(
            transport = transport,
            hubId = "voicepost",
            maxHops = 4,
            isValidReceiver = { id -> teamStore.isAssignable(id) }
        )

        setupApprovalActionSpinner()
        setupMemberPicker()
        emptyBox.setOnClickListener { toggleMemberPicker() }
        leaderBox.setOnClickListener { selectLeaderAsRecipient() }
        sendButton.setOnClickListener { sendInstruction() }
        instructionInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendInstruction()
                true
            } else {
                false
            }
        }
        settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        requestApprovalButton.setOnClickListener { requestApproval() }

        scope.launch { approvalManager.events.collect { onApprovalEvent(it) } }
        scope.launch { approvalManager.pending.collect { renderPendingApprovals(it) } }
        scope.launch { DeliveryBus.results.collect { onDeliveryResult(it) } }
        handleApprovalIntent(intent)
        ensureNotificationPermission()

        refreshTeam()
        renderHistory()
        statusText.setText(R.string.chat_hub_preparing)
        scope.launch { prepare() }
    }

    override fun onResume() {
        super.onResume()
        // 설정 창에서 돌아오면 팀장·팀원을 다시 읽는다.
        refreshTeam()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleApprovalIntent(intent)
    }

    override fun onDestroy() {
        scope.cancel()
        approvalScope.cancel()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("voice_request_handled", voiceRequestHandled)
        super.onSaveInstanceState(outState)
    }

    private fun bindViews() {
        emptyBox = findViewById(R.id.emptyBox)
        nameBox = findViewById(R.id.nameBox)
        leaderBox = findViewById(R.id.leaderBox)
        memberPickerList = findViewById(R.id.memberPickerList)
        instructionInput = findViewById(R.id.instructionInput)
        sendButton = findViewById(R.id.sendButton)
        titleBox = findViewById(R.id.titleBox)
        workingBox = findViewById(R.id.workingBox)
        logScroll = findViewById(R.id.logScroll)
        messageContainer = findViewById(R.id.messageContainer)
        reportContainer = findViewById(R.id.reportContainer)
        approvalContainer = findViewById(R.id.approvalContainer)
        approvalActionSpinner = findViewById(R.id.approvalActionSpinner)
        requestApprovalButton = findViewById(R.id.requestApprovalButton)
        statusText = findViewById(R.id.statusText)
        settingsButton = findViewById(R.id.settingsButton)
    }

    /** 설정(TeamStore)에서 팀장·팀원을 다시 읽어 화면에 반영한다. */
    private fun refreshTeam() {
        leader = teamStore.leader()
        members = teamStore.members()
        // 보낼 AI 유지: 지금 고른 대상 → 저장된 대상 → 첫 팀원 순으로 복원한다.
        val stillValid = selectedRecipient?.takeIf { teamStore.isAssignable(it.packageName) }
        selectedRecipient = stillValid
            ?: teamStore.selectedRecipientId()?.let { teamStore.findById(it) }
            ?: members.firstOrNull()
        selectedRecipient?.let { teamStore.setSelectedRecipientId(it.packageName) }
        leaderBox.text = leader?.label ?: getString(R.string.chat_hub_empty_value)
        refreshNameBox()
        refreshMemberPicker()
        when {
            leader == null && members.isEmpty() -> statusText.setText(R.string.chat_hub_no_recipient)
            leader == null -> statusText.setText(R.string.chat_hub_settings_guide)
        }
        updateSendAvailability()
    }

    private fun refreshNameBox() {
        val name = selectedRecipient?.label
        emptyBox.text = name ?: getString(R.string.chat_hub_pick_recipient)
        nameBox.text = name ?: getString(R.string.chat_hub_empty_value)
    }

    private fun updateSendAvailability() {
        sendButton.isEnabled = selectedRecipient != null && task != null
    }

    /** 보낼 AI를 고르고 저장한다(앱을 다시 켜도 유지된다). */
    private fun selectRecipient(member: TeamMember) {
        selectedRecipient = member
        teamStore.setSelectedRecipientId(member.packageName)
        refreshNameBox()
        refreshMemberPicker()
    }

    private fun setupMemberPicker() {
        memberPickerList.setOnItemClickListener { _, _, position, _ ->
            val member = members.getOrNull(position) ?: return@setOnItemClickListener
            selectRecipient(member)
            memberPickerList.visibility = View.GONE
        }
    }

    private fun refreshMemberPicker() {
        memberPickerList.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            members.map { member ->
                val mark = if (member.packageName == selectedRecipient?.packageName) "✓ " else "　"
                "$mark${member.label}"
            }
        )
    }

    /** empty창: 팀원 목록을 세로로 펼친다(위아래 스크롤). 다시 누르면 닫는다. */
    private fun toggleMemberPicker() {
        if (memberPickerList.visibility == View.VISIBLE) {
            memberPickerList.visibility = View.GONE
        } else {
            refreshMemberPicker()
            memberPickerList.visibility = View.VISIBLE
        }
    }

    /** ai팀장창을 누르면 팀장을 보낼 대상으로 고른다. */
    private fun selectLeaderAsRecipient() {
        val current = leader ?: run {
            statusText.setText(R.string.chat_hub_empty_value)
            return
        }
        selectRecipient(current)
    }

    private suspend fun prepare() {
        val created = hub.createTask(
            conversationId = "chat",
            requesterId = leader?.packageName ?: AgentProfile.HUB_ID,
            title = "채팅방"
        )
        task = created
        appendTo(messageContainer, getString(R.string.chat_hub_task_created, created.taskId))
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            hub.reports.collect { report -> appendReport(report) }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            VoiceExchange.replies.collect { reply -> handleVoiceReply(reply) }
        }
        updateSendAvailability()
        val voiceRequest = intent.getStringExtra(EXTRA_VOICE_REQUEST)?.trim().orEmpty()
        if (voiceRequest.isNotEmpty() && !voiceRequestHandled) {
            voiceRequestHandled = true
            val currentLeader = leader
            if (currentLeader == null) {
                statusText.text = "팀장을 먼저 설정하세요."
                instructionInput.setText(voiceRequest)
            } else {
                selectRecipient(currentLeader)
                val roster = teamStore.members().joinToString(", ") { it.label }
                instructionInput.setText(voiceRequest + "\n사용 가능한 팀원: " + roster)
                sendInstruction()
            }
        }
        if (leader != null || members.isNotEmpty()) statusText.setText(R.string.chat_hub_ready)
    }

    private fun sendInstruction() {
        val instruction = instructionInput.text.toString().trim()
        if (instruction.isEmpty()) {
            statusText.setText(R.string.chat_hub_empty_instruction)
            return
        }
        val recipient = selectedRecipient ?: run {
            statusText.setText(R.string.chat_hub_need_recipient)
            return
        }
        val currentTask = task ?: run {
            statusText.setText(R.string.chat_hub_preparing)
            return
        }

        sendButton.isEnabled = false
        if (VoicePriority.isBusy()) statusText.text = "음성 대화가 끝날 때까지 대기합니다."
        scope.launch {
            VoicePriority.awaitIdle()
            val sent = hub.dispatch(currentTask.taskId, recipient.packageName, instruction)
            if (sent) {
                titleBox.text = "${getString(R.string.chat_hub_instruction_title)}: $instruction"
                workingIds.add(recipient.packageName)
                refreshWorking()
                val from = leader?.label ?: "팀장"
                appendMessage("${recipient.label}:$instruction")
                instructionInput.setText("")
                statusText.setText(R.string.chat_hub_sent)
            } else {
                statusText.setText(R.string.chat_hub_send_failed)
            }
            updateSendAvailability()
        }
    }

    private fun refreshWorking() {
        val names = workingIds.map { id -> displayName(id) }
        workingBox.text = "${getString(R.string.chat_hub_working_members)}: " +
            (if (names.isEmpty()) getString(R.string.chat_hub_none) else names.joinToString(", "))
    }

    private fun setupApprovalActionSpinner() {
        approvalActionSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            approvalActions.map { it.label }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        approvalActionSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                selectedApprovalAction = approvalActions.getOrNull(position) ?: approvalActions.first()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {
                selectedApprovalAction = approvalActions.first()
            }
        }
        approvalActionSpinner.setSelection(0)
    }

    private fun requestApproval() {
        val detail = instructionInput.text.toString().trim()
        if (detail.isEmpty()) {
            statusText.setText(R.string.chat_hub_approval_detail_required)
            return
        }
        scope.launch {
            approvalManager.request(
                ApprovalRequest(
                    taskId = task?.taskId,
                    actorId = leader?.packageName ?: AgentProfile.HUB_ID,
                    action = selectedApprovalAction,
                    detail = detail,
                    reason = "위험 작업 실행 전 승인"
                )
            )
            statusText.setText(R.string.chat_hub_approval_requested)
        }
    }

    private fun onDeliveryResult(result: DeliveryBus.Result) {
        val label = displayName(result.receiverId)
        val text = if (result.success) {
            "$label:${result.message}"
        } else {
            "$label:전달 실패 · ${result.message}"
        }
        appendTo(reportContainer, text)
        if (!voiceRequestHandled) historyStore.addReport(text)
        if (!result.success) statusText.text = text
    }

    private fun onApprovalEvent(event: ApprovalEvent) {
        when (event) {
            is ApprovalEvent.Requested -> postApprovalNotification(event.request)
            is ApprovalEvent.Decided -> {
                val text = "승인 결과 · ${approvalText(event.decision.request)} → " +
                    "${if (event.decision.approved) "승인" else "거절"} (${event.decision.reason})"
                appendTo(reportContainer, text)
                historyStore.addReport(text)
            }
        }
    }

    private fun renderPendingApprovals(pending: List<ApprovalRequest>) {
        approvalContainer.removeAllViews()
        val padding = (8 * resources.displayMetrics.density).toInt()
        pending.forEach { request ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, padding, 0, padding)
            }
            row.addView(
                TextView(this).apply { text = approvalText(request); textSize = 14f },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            row.addView(Button(this).apply {
                text = getString(R.string.chat_hub_approve)
                setOnClickListener { scope.launch { approvalManager.approve(request.requestId) } }
            })
            row.addView(Button(this).apply {
                text = getString(R.string.chat_hub_reject)
                setOnClickListener { scope.launch { approvalManager.reject(request.requestId, "사용자 거절") } }
            })
            approvalContainer.addView(row)
        }
    }

    private fun approvalText(request: ApprovalRequest): String =
        "${displayName(request.actorId)} · ${request.action.label}: ${request.detail} — ${request.reason}"

    private fun postApprovalNotification(request: ApprovalRequest) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (!manager.areNotificationsEnabled()) return
        ensureNotificationChannel(manager)

        val contentIntent = PendingIntent.getActivity(
            this,
            request.requestId.hashCode(),
            Intent(this, ChatHubActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, APPROVAL_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.chat_hub_notification_title))
            .setContentText(approvalText(request))
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_dialog_info,
                    getString(R.string.chat_hub_approve),
                    approvalPendingIntent(request.requestId, approve = true)
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_dialog_info,
                    getString(R.string.chat_hub_reject),
                    approvalPendingIntent(request.requestId, approve = false)
                ).build()
            )
            .build()
        manager.notify(request.requestId.hashCode(), notification)
    }

    private fun approvalPendingIntent(requestId: String, approve: Boolean): PendingIntent {
        val intent = Intent(this, ChatHubActivity::class.java)
            .putExtra(EXTRA_APPROVAL_ID, requestId)
            .putExtra(EXTRA_APPROVAL_DECISION, if (approve) "approve" else "reject")
        return PendingIntent.getActivity(
            this,
            (requestId + if (approve) "a" else "r").hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ensureNotificationChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(APPROVAL_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    APPROVAL_CHANNEL_ID,
                    getString(R.string.chat_hub_notification_channel),
                    NotificationManager.IMPORTANCE_HIGH
                )
            )
        }
    }

    private fun handleApprovalIntent(intent: Intent?) {
        val requestId = intent?.getStringExtra(EXTRA_APPROVAL_ID) ?: return
        when (intent.getStringExtra(EXTRA_APPROVAL_DECISION)) {
            "approve" -> scope.launch { approvalManager.approve(requestId) }
            "reject" -> scope.launch { approvalManager.reject(requestId, "알림에서 거절") }
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATION_PERMISSION
            )
        }
    }

    private var voiceRequestHandled = false
    private var voiceDelegations = 0
    private var latestLeaderReply = ""

    private suspend fun handleVoiceReply(reply: VoiceExchange.Reply) {
        if (task?.taskId != reply.request.taskId) return
        if (reply.error != null) {
            statusText.text = reply.error + ". 전송 여부를 확인한 뒤 다시 시도하세요."
            return
        }
        val text = reply.text.trim()
        if (text.isEmpty()) return
        val report = ReportPacket(
            taskId = reply.request.taskId,
            senderId = reply.request.receiverId,
            status = ReportStatus.COMPLETED,
            summary = text.replace(Regex("\\s+"), " ").chunked(300).take(3),
            nextNeed = "없음"
        )
        if (hub.submitReport(report) !is com.achim.chathub.routing.ReportSubmitResult.Accepted) {
            statusText.text = "보고를 작업에 연결하지 못했습니다."
            return
        }
        if (!voiceRequestHandled) return
        val currentLeader = leader ?: return
        if (reply.request.isLeader) {
            latestLeaderReply = text.removePrefix("[최종]").trim()
            if (text.startsWith("[최종]")) {
                statusText.text = "팀장 최종 보고를 읽습니다."
                return
            }
            val match = Regex("""^\[위임:([^\]]+)]\s*(.+)$""", setOf(RegexOption.DOT_MATCHES_ALL)).find(text)
            if (match == null || voiceDelegations >= 3) {
                statusText.text = "팀장 답변을 확인하고 최종 보고를 전달하세요."
                return
            }
            val name = match.groupValues[1].trim()
            val member = teamStore.members().firstOrNull {
                it.label.equals(name, true) || it.packageName.equals(name, true)
            }
            if (member == null) {
                statusText.text = "위임한 팀원을 찾지 못했습니다."
                return
            }
            voiceDelegations++
            VoicePriority.awaitIdle()
            val sent = hub.dispatch(reply.request.taskId, member.packageName, match.groupValues[2].trim())
            statusText.text = if (sent) "팀원 답변 대기 중" else "팀원 전달 실패"
        } else {
            VoicePriority.awaitIdle()
            val name = teamStore.findById(reply.request.receiverId)?.label ?: reply.request.receiverId
            val sent = hub.dispatch(reply.request.taskId, currentLeader.packageName,
                "$name 팀원 결과\n${text.take(900)}\n검토 후 [최종] 또는 [위임:팀원 이름] 형식으로 답하세요.")
            statusText.text = if (sent) "팀장 검토 대기 중" else "팀장 전달 실패"
        }
    }

    /** Explicitly return a user-confirmed leader report to VoicePost. */
    private fun showFinalReportDialog() {
        val input = android.widget.EditText(this).apply {
            setText(latestLeaderReply)
            hint = "Muse의 최종 보고를 붙여넣으세요"
            minLines = 3
            maxLines = 8
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("팀장 보고를 음성우체부로 전달")
            .setView(input)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("전달") { _, _ ->
                val report = input.text.toString().trim()
                if (report.isNotEmpty()) {
                    appendTo(reportContainer, "팀장 최종 보고\n$report")
                    setResult(RESULT_OK, Intent().putExtra(EXTRA_FINAL_REPORT, report))
                    finish()
                }
            }
            .show()
    }

    private fun appendReport(report: ReportPacket) {
        workingIds.remove(report.senderId)
        refreshWorking()
        val summary = report.summary.joinToString(" ").trim()
        val name = displayName(report.senderId)
        // AI 답변은 "이름:내용" 한 줄 형식으로 표시
        val text = if (summary.isEmpty()) {
            "$name:(${report.status.label})"
        } else {
            "$name:$summary"
        }
        appendTo(reportContainer, text)
        if (!voiceRequestHandled) historyStore.addReport(text)
    }

    private fun appendMessage(text: String) {
        appendTo(messageContainer, text)
        if (!voiceRequestHandled) historyStore.addMessage(text)
    }

    /** 저장된 보낸 기록·보고 목록을 화면에 다시 채운다(한 달 지난 기록은 먼저 지운다). */
    private fun renderHistory() {
        historyStore.prune()
        historyStore.messages().forEach { appendTo(messageContainer, it.text) }
        historyStore.reports().forEach { appendTo(reportContainer, it.text) }
    }

    /** 설정 버튼을 하단에서 화면 높이의 30% 위, 우측 끝에 둔다. */
    private fun applySettingsButtonPosition() {
        val params = settingsButton.layoutParams
        if (params is FrameLayout.LayoutParams) {
            params.bottomMargin =
                (resources.displayMetrics.heightPixels * SETTINGS_BOTTOM_RATIO).toInt()
            settingsButton.layoutParams = params
        }
    }

    private fun appendTo(container: LinearLayout, text: String) {
        val padding = (8 * resources.displayMetrics.density).toInt()
        container.addView(
            TextView(this).apply {
                this.text = text
                textSize = 15f
                setPadding(0, padding, 0, padding)
            }
        )
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun displayName(id: String): String =
        teamStore.findById(id)?.label ?: AgentProfile.findById(id)?.displayName ?: id

    /**
     * 수신자에게 실제로 전달할 앱 패키지를 정한다.
     *
     * 저장된 패키지가 설치돼 있으면 그대로 쓰고, 아니면 설치된 앱 중 이름이 같은 앱을
     * 쓴다(기본 팀원 이름이 실제 앱과 연결되도록). 이름이 같은 앱도 없으면 저장된
     * 패키지를 그대로 돌려줘 "설치되어 있지 않습니다" 실패로 보고된다.
     */
    private fun resolveDeliverablePackage(id: String): String? {
        val member = teamStore.findById(id) ?: return null
        if (isLaunchable(member.packageName)) return member.packageName
        return installedPackagesByLabel()[member.label.trim().lowercase()] ?: member.packageName
    }

    private fun isLaunchable(pkg: String): Boolean =
        try {
            packageManager.getLaunchIntentForPackage(pkg) != null
        } catch (_: Exception) {
            false
        }

    /** 설치된 실행 가능 앱의 "이름(소문자) → 패키지" 표. */
    private fun installedPackagesByLabel(): Map<String, String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            packageManager.queryIntentActivities(intent, 0)
        } catch (_: Exception) {
            emptyList()
        }
        val map = HashMap<String, String>()
        resolved.forEach { info ->
            val pkg = info.activityInfo?.packageName ?: return@forEach
            if (pkg == packageName) return@forEach
            val label = try {
                info.loadLabel(packageManager)?.toString().orEmpty().trim().lowercase()
            } catch (_: Exception) {
                ""
            }
            if (label.isNotEmpty()) map.putIfAbsent(label, pkg)
        }
        return map
    }

    companion object {
        const val EXTRA_VOICE_REQUEST = "voice_request"
        const val EXTRA_FINAL_REPORT = "final_report"
        private const val EXTRA_APPROVAL_ID = "approval_id"
        private const val EXTRA_APPROVAL_DECISION = "approval_decision"
        private const val REQUEST_NOTIFICATION_PERMISSION = 1001
        private const val APPROVAL_CHANNEL_ID = "approvals"

        /** 설정 버튼을 하단에서 띄울 비율(화면 높이의 30%). */
        private const val SETTINGS_BOTTOM_RATIO = 0.3f
    }
}













