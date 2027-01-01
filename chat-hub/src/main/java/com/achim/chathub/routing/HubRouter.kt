package com.achim.chathub.routing

import com.achim.chathub.core.ContentHash
import com.achim.chathub.core.DedupManager
import com.achim.chathub.core.LoopGuard
import com.achim.chathub.core.LoopGuardDecision
import com.achim.chathub.data.model.AgentProfile
import com.achim.chathub.data.model.Message
import com.achim.chathub.data.model.MessageDirection
import com.achim.chathub.data.model.ReportPacket
import com.achim.chathub.data.model.ReportStatus
import com.achim.chathub.data.model.Slot
import com.achim.chathub.data.model.SlotStatus
import com.achim.chathub.data.model.Task
import com.achim.chathub.data.model.TaskStatus
import com.achim.chathub.transport.TransportInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.util.UUID

/**
 * 허브-스포크 라우팅 계약(지시서 8장 초안 시그니처 유지).
 *
 * 팀장(허브)이 작업을 담당 AI에게 보내고, 표준 보고를 회수해 취합·완료한다.
 */
interface HubRouter {
    suspend fun dispatch(taskId: String, receiverId: String, instruction: String): Boolean

    suspend fun collectReport(report: ReportPacket): ReportSubmitResult

    suspend fun finalizeTask(taskId: String)
}

/**
 * 기본 허브 라우팅 구현 뼈대.
 *
 * 현재 저장소는 메모리(LinkedHashMap)다. 프로세스가 끝나면 사라지므로
 * Room 저장소(data/database, data/repository)는 후속 단계에서 이 클래스 뒤에 붙인다.
 *
 * dispatch 흐름: 준비(락: 상태·수신자·LoopGuard·중복 키 예약) -> 전송(락 밖) -> 확정(락).
 * 전송 실패·예외·취소·transport 없음이면 예약을 되돌린다.
 */
class DefaultHubRouter(
    private val dedupManager: DedupManager,
    private val loopGuard: LoopGuard,
    private val reportCollector: ReportCollector,
    private val contextBuilder: ContextBuilder = ContextBuilder(),
    private val transport: TransportInterface? = null,
    private val hubId: String = DEFAULT_HUB_ID,
    private val idGenerator: () -> String = { UUID.randomUUID().toString() },
    private val clock: () -> Instant = { Instant.now() },
    private val isValidReceiver: (String) -> Boolean = { AgentProfile.findById(it)?.canReceiveTask() == true }
) : HubRouter {

    private val mutex = Mutex()
    private val tasks = LinkedHashMap<String, Task>()
    private val messagesByConversation = LinkedHashMap<String, MutableList<Message>>()
    private val slots = LinkedHashMap<String, Slot>()
    private val delivered = HashMap<Pair<String, String>, Int>()
    private val held = HashSet<Pair<String, String>>()
    private val acceptedReports = MutableSharedFlow<ReportPacket>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )

    /** 수락된 보고 알림. 구독 이후 건만 전달한다(replay 0: 지난 보고를 다시 읽지 않음). */
    val reports: SharedFlow<ReportPacket> = acceptedReports.asSharedFlow()

    /** 작업을 취소한다. 이미 보낸 지시는 회수하지 못하며, 이후 보고는 거절한다. */
    suspend fun cancelTask(taskId: String): Boolean = mutex.withLock {
        val task = tasks[taskId] ?: return@withLock false
        if (task.status.isTerminal) return@withLock false
        tasks[taskId] = task.copy(status = TaskStatus.CANCELLED, updatedAt = clock())
        held.removeAll { it.first == taskId }
        loopGuard.clearTask(taskId)
        true
    }

    /** 보류(PAUSED) 작업을 재개한다. 지시를 다시 보내지는 않는다. */
    suspend fun resumeTask(taskId: String): Boolean = mutex.withLock {
        val now = clock()
        val task = tasks[taskId] ?: return@withLock false
        if (task.status != TaskStatus.PAUSED || loopGuard.isPaused) return@withLock false
        if (task.isExpired(now)) {
            expireLocked(task, now)
            return@withLock false
        }
        val next = if (allSlotsCompleted(taskId)) TaskStatus.REPORTED else TaskStatus.RUNNING
        tasks[taskId] = task.transition(next, now) ?: return@withLock false
        held.removeAll { it.first == taskId }
        true
    }

    /** 사용자 요청에서 작업 ID를 만들어 CREATED 상태로 등록한다(만료 기본 +30분). */
    suspend fun createTask(
        conversationId: String,
        requesterId: String,
        title: String = "",
        ttlMinutes: Long = Task.DEFAULT_TTL_MINUTES
    ): Task = mutex.withLock {
        val now = clock()
        val task = Task.create(
            taskId = "TASK-${idGenerator()}",
            conversationId = conversationId,
            requesterId = requesterId,
            title = title,
            ttlMinutes = ttlMinutes,
            now = now
        )
        tasks[task.taskId] = task
        loopGuard.registerTask(task.taskId, task.expiresAt)
        task
    }

    /** 전송 준비가 끝난 한 건. 전송은 락 밖에서 하므로 되돌리기에 필요한 값을 담는다. */
    private data class Pending(
        val slot: Slot,
        val previousSlot: Slot?,
        val message: Message,
        val dedupKey: String,
        val payload: String
    )

    /**
     * 준비(락) -> 전송(락 해제) -> 확정(락).
     * 전송 중에도 보고 수신이 가능하고, 예외·취소 때도 예약(중복 키·해시)을 되돌린다.
     */
    override suspend fun dispatch(taskId: String, receiverId: String, instruction: String): Boolean {
        val pending = mutex.withLock { prepareLocked(taskId, receiverId, instruction) } ?: return false
        var sent = false
        try {
            // transport가 없거나 연결이 없으면 실패다. 일시정지는 전송 직전에 다시 확인한다.
            val link = transport
            sent = link != null && link.isConnected && !loopGuard.isPaused &&
                link.sendTask(taskId, receiverId, pending.payload)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sent = false
        } finally {
            withContext(NonCancellable) {
                sent = mutex.withLock { commitLocked(pending, sent) }
            }
        }
        return sent
    }

    private suspend fun prepareLocked(taskId: String, receiverId: String, instruction: String): Pending? {
        val now = clock()
        val task = tasks[taskId] ?: return null
        if (task.status.isTerminal) return null
        if (task.isExpired(now)) {
            expireLocked(task, now)
            return null
        }
        if (!isValidReceiver(receiverId)) return null

        // 홉 = 같은 담당자에게 성공한 전달 횟수 + 1. 실패와 다른 담당자는 세지 않는다.
        val hopCount = (delivered[taskId to receiverId] ?: 0) + 1
        val routedTask = stageRoutedTask(task, maxOf(task.hopCount, hopCount), receiverId, now) ?: return null
        val runningTask = routedTask.transition(TaskStatus.RUNNING, now) ?: return null

        val contentHash = ContentHash.contentHashOf(instruction)
        val decision = loopGuard.evaluate(taskId, hubId, receiverId, contentHash, hopCount)
        if (decision is LoopGuardDecision.Blocked) return null

        val previous = slots.values.lastOrNull { it.taskId == taskId && it.assignee == receiverId }
        val slot = previous?.nextAttempt(instruction = instruction, hopCount = hopCount, now = now)?.start(now)
            ?: Slot(
                slotId = "SLOT-${idGenerator()}",
                taskId = taskId,
                assignee = receiverId,
                instruction = instruction,
                status = SlotStatus.RUNNING,
                attemptId = 1,
                hopCount = hopCount,
                createdAt = now,
                updatedAt = now
            )

        val message = Message(
            messageId = "MSG-${idGenerator()}",
            conversationId = task.conversationId,
            taskId = taskId,
            senderId = hubId,
            receiverId = receiverId,
            content = instruction,
            contentHash = contentHash,
            createdAt = now,
            direction = MessageDirection.OUT,
            hopCount = hopCount,
            attemptId = slot.attemptId
        )

        val dedupKey = dedupManager.createKey(message)
        if (!dedupManager.checkAndRegister(dedupKey)) return null

        val payload = contextBuilder.buildDispatchPayload(task = runningTask, slot = slot)
        // 전송 전에 슬롯/작업을 반영한다(전송 중 도착한 보고도 받도록).
        slots[slot.slotId] = slot
        tasks[taskId] = runningTask
        return Pending(slot, previous, message, dedupKey, payload)
    }

    private suspend fun commitLocked(pending: Pending, sent: Boolean): Boolean {
        val slot = pending.slot
        val current = slots[slot.slotId]
        val sameAttempt = current?.attemptId == slot.attemptId
        // 전송이 실패로 돌아와도 이미 보고가 왔다면 전달된 것이다.
        val replied = sameAttempt && current !== slot
        if (sent || replied) {
            val key = slot.taskId to slot.assignee
            delivered[key] = (delivered[key] ?: 0) + 1
            // 같은 지시를 다른 담당자에게 넘기는 데 성공하면 전송 실패 슬롯은 정리한다.
            slots.values.removeAll {
                it.taskId == slot.taskId && it.status == SlotStatus.FAILED && it.instruction == slot.instruction
            }
            messagesByConversation.getOrPut(pending.message.conversationId) { mutableListOf() }.add(pending.message)
            return true
        }
        dedupManager.release(pending.dedupKey)
        if (sameAttempt) {
            val previous = pending.previousSlot
            slots[slot.slotId] =
                if (previous != null && previous.status != SlotStatus.FAILED) previous else slot.fail(clock())
        }
        return false
    }

    private fun expireLocked(task: Task, now: Instant) {
        tasks[task.taskId] = task.copy(status = TaskStatus.FAILED, updatedAt = now)
        loopGuard.clearTask(task.taskId)
    }

    /** 배정된 담당자의 보고만 받는다. senderId의 진위 확인은 transport 어댑터 책임이다. */
    override suspend fun collectReport(report: ReportPacket): ReportSubmitResult {
        val normalized = report.normalize()
        val errors = normalized.validationErrors()
        if (errors.isNotEmpty()) return ReportSubmitResult.Rejected(errors)

        return mutex.withLock {
            val now = clock()
            val task = tasks[normalized.taskId]
                ?: return@withLock rejected("존재하지 않는 작업입니다.")
            if (task.status.isTerminal) return@withLock rejected("이미 종료된 작업입니다.")
            if (task.isExpired(now)) {
                expireLocked(task, now)
                return@withLock rejected("만료된 작업입니다.")
            }
            val slot = slots.values.lastOrNull {
                it.taskId == normalized.taskId && it.assignee == normalized.senderId
            }
            if (slot == null || slot.status == SlotStatus.FAILED) {
                return@withLock rejected("배정되지 않은 담당자의 보고입니다.")
            }

            val result = reportCollector.submit(normalized)
            if (result !is ReportSubmitResult.Accepted) return@withLock result

            val slotStatus = when (normalized.status) {
                ReportStatus.IN_PROGRESS, ReportStatus.HOLD -> SlotStatus.RUNNING
                ReportStatus.COMPLETED -> SlotStatus.COMPLETED
                ReportStatus.FAILED -> SlotStatus.FAILED
            }
            slots[slot.slotId] = slot.copy(status = slotStatus, updatedAt = now)

            val holdKey = task.taskId to normalized.senderId
            if (normalized.status == ReportStatus.HOLD) held.add(holdKey) else held.remove(holdKey)

            var nextStatus = when (normalized.status) {
                ReportStatus.IN_PROGRESS -> TaskStatus.RUNNING
                ReportStatus.COMPLETED ->
                    if (allSlotsCompleted(task.taskId)) TaskStatus.REPORTED else TaskStatus.RUNNING
                ReportStatus.HOLD -> TaskStatus.PAUSED
                ReportStatus.FAILED -> TaskStatus.FAILED
            }
            // 한 담당자라도 보류 중이면 다른 담당자의 보고로 풀리지 않는다.
            if (nextStatus != TaskStatus.FAILED && held.any { it.first == task.taskId }) {
                nextStatus = TaskStatus.PAUSED
            }
            val transitioned = task.transition(nextStatus, now) ?: task
            tasks[task.taskId] = transitioned.copy(updatedAt = now, reportCount = transitioned.reportCount + 1)
            if (nextStatus == TaskStatus.FAILED) loopGuard.clearTask(task.taskId)
            acceptedReports.tryEmit(result.report)
            result
        }
    }

    /** 모든 담당 슬롯이 완료되고 상태가 REPORTED일 때만 완료한다. */
    override suspend fun finalizeTask(taskId: String) {
        mutex.withLock {
            val now = clock()
            val task = tasks[taskId] ?: return@withLock
            if (task.status.isTerminal) return@withLock
            if (task.isExpired(now)) {
                expireLocked(task, now)
                return@withLock
            }
            if (task.status != TaskStatus.REPORTED || !allSlotsCompleted(taskId)) return@withLock
            val reviewed = task.transition(TaskStatus.REVIEWED, now) ?: return@withLock
            val completed = reviewed.transition(TaskStatus.COMPLETED, now) ?: return@withLock
            tasks[taskId] = completed.copy(updatedAt = now)
            loopGuard.clearTask(taskId)
        }
    }

    private fun allSlotsCompleted(taskId: String): Boolean {
        val own = slots.values.filter { it.taskId == taskId }
        return own.isNotEmpty() && own.all { it.status == SlotStatus.COMPLETED }
    }

    private fun rejected(reason: String) = ReportSubmitResult.Rejected(listOf(reason))

    suspend fun task(taskId: String): Task? = mutex.withLock { tasks[taskId] }

    suspend fun listTasks(): List<Task> = mutex.withLock { tasks.values.toList() }

    suspend fun listMessages(conversationId: String): List<Message> = mutex.withLock {
        messagesByConversation[conversationId]?.toList().orEmpty()
    }

    suspend fun listSlots(taskId: String): List<Slot> = mutex.withLock {
        slots.values.filter { it.taskId == taskId }
    }

    /** CREATED는 ROUTED로 올리고, 나머지는 담당자·홉만 갱신해 돌려준다. */
    private fun stageRoutedTask(task: Task, hopCount: Int, receiverId: String, now: Instant): Task? {
        val updated = task.copy(hopCount = hopCount, assigneeId = receiverId, updatedAt = now)
        return when (task.status) {
            TaskStatus.CREATED -> updated.transition(TaskStatus.ROUTED, now)
            TaskStatus.ROUTED, TaskStatus.RUNNING, TaskStatus.REPORTED, TaskStatus.REVIEWED -> updated
            else -> null
        }
    }

    companion object {
        /** 팀장(자기야/Muse)의 에이전트 ID와 같은 기본 발신자 ID. */
        const val DEFAULT_HUB_ID = "muse"
    }
}
