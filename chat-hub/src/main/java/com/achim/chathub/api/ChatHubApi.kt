package com.achim.chathub.api

import com.achim.chathub.core.AllowAllDedupManager
import com.achim.chathub.core.DefaultLoopGuard
import com.achim.chathub.core.DefaultPauseController
import com.achim.chathub.core.PauseController
import com.achim.chathub.data.model.AgentProfile
import com.achim.chathub.data.model.Message
import com.achim.chathub.data.model.ReportPacket
import com.achim.chathub.data.model.Task
import com.achim.chathub.routing.DefaultHubRouter
import com.achim.chathub.routing.ReportCollector
import com.achim.chathub.routing.ReportSubmitResult
import com.achim.chathub.transport.InMemoryTransport
import com.achim.chathub.transport.TransportInterface
import kotlinx.coroutines.flow.SharedFlow

/**
 * 음성우체부 앱이 붙일 단일 진입점(Facade).
 *
 * 3.0 앱은 이 인터페이스만 의존하고, 내부(라우팅·중복 방지·루프 차단)는
 * com.achim.chathub 모듈이 담당한다. 접근성·음성 코드와의 결합은 0건이다.
 * 후속 통합 시 앱 쪽 어댑터가 TransportInterface를 구현해 넘겨준다.
 */
interface ChatHubApi {
    val isPaused: Boolean

    suspend fun createTask(
        conversationId: String,
        requesterId: String,
        title: String = "",
        ttlMinutes: Long = Task.DEFAULT_TTL_MINUTES
    ): Task

    suspend fun dispatch(taskId: String, receiverId: String, instruction: String): Boolean

    suspend fun submitReport(report: ReportPacket): ReportSubmitResult

    suspend fun finalizeTask(taskId: String)

    /** 수락된 보고 알림. dispatch 전에 구독한다. */
    val reports: SharedFlow<ReportPacket>

    suspend fun cancelTask(taskId: String): Boolean

    suspend fun resumeTask(taskId: String): Boolean

    suspend fun task(taskId: String): Task?

    suspend fun listTasks(): List<Task>

    suspend fun listMessages(conversationId: String): List<Message>

    suspend fun listReports(taskId: String): List<ReportPacket>

    fun pauseAll()

    fun resumeAll()
}

/** [ChatHubApi] 기본 구현. 부품 조립 결과를 그대로 위임한다. */
class DefaultChatHubApi(
    private val router: DefaultHubRouter,
    private val pauseController: PauseController,
    private val reportCollector: ReportCollector
) : ChatHubApi {
    override val isPaused: Boolean
        get() = pauseController.isPaused

    override suspend fun createTask(
        conversationId: String,
        requesterId: String,
        title: String,
        ttlMinutes: Long
    ): Task = router.createTask(
        conversationId = conversationId,
        requesterId = requesterId,
        title = title,
        ttlMinutes = ttlMinutes
    )

    override suspend fun dispatch(taskId: String, receiverId: String, instruction: String): Boolean =
        router.dispatch(taskId = taskId, receiverId = receiverId, instruction = instruction)

    override suspend fun submitReport(report: ReportPacket): ReportSubmitResult =
        router.collectReport(report)

    override suspend fun finalizeTask(taskId: String) = router.finalizeTask(taskId)

    override val reports: SharedFlow<ReportPacket>
        get() = router.reports

    override suspend fun cancelTask(taskId: String): Boolean = router.cancelTask(taskId)

    override suspend fun resumeTask(taskId: String): Boolean = router.resumeTask(taskId)

    override suspend fun task(taskId: String): Task? = router.task(taskId)

    override suspend fun listTasks(): List<Task> = router.listTasks()

    override suspend fun listMessages(conversationId: String): List<Message> =
        router.listMessages(conversationId)

    override suspend fun listReports(taskId: String): List<ReportPacket> =
        reportCollector.reportsFor(taskId)

    override fun pauseAll() {
        pauseController.pause()
    }

    override fun resumeAll() {
        pauseController.resume()
    }
}

/** 기본 부품을 묶어 [ChatHubApi]를 만드는 팩토리. */
object ChatHub {
    fun create(
        transport: TransportInterface? = InMemoryTransport(),
        hubId: String = DefaultHubRouter.DEFAULT_HUB_ID,
        maxHops: Int = DefaultLoopGuard.DEFAULT_MAX_HOPS,
        isValidReceiver: (String) -> Boolean = {
            AgentProfile.findById(it)?.canReceiveTask() == true
        }
    ): ChatHubApi {
        val pauseController = DefaultPauseController()
        // 같은 글 재전송을 허용한다(중복 차단 없음).
        val dedupManager = AllowAllDedupManager()
        val loopGuard = DefaultLoopGuard(
            pauseController = pauseController,
            maxHops = maxHops
        )
        val reportCollector = ReportCollector()
        val router = DefaultHubRouter(
            dedupManager = dedupManager,
            loopGuard = loopGuard,
            reportCollector = reportCollector,
            transport = transport,
            hubId = hubId,
            isValidReceiver = isValidReceiver
        )
        return DefaultChatHubApi(
            router = router,
            pauseController = pauseController,
            reportCollector = reportCollector
        )
    }
}
