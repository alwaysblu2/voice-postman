package com.achim.chathub.routing

import com.achim.chathub.data.model.ReportPacket
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant

/** [ReportCollector.submit] 결과. */
sealed class ReportSubmitResult {
    data class Accepted(val report: ReportPacket) : ReportSubmitResult()
    data class Rejected(val errors: List<String>) : ReportSubmitResult()
}

/**
 * 표준 보고를 검증하고 작업별로 요약만 보관한다.
 *
 * 마지막 [maxStoredReportsPerTask]건만 유지해 메모리 사용을 제한하고,
 * 팀장이 훑어볼 수 있는 1~3줄 요약 목록([summarize])을 제공한다.
 */
class ReportCollector(
    private val maxStoredReportsPerTask: Int = MAX_STORED_REPORTS_PER_TASK,
    private val clock: () -> Instant = { Instant.now() }
) {
    private data class StoredReport(val report: ReportPacket, val receivedAt: Instant)

    private val mutex = Mutex()
    private val reportsByTask = LinkedHashMap<String, MutableList<StoredReport>>()

    /** 검증에 실패하면 저장하지 않고 사유를 돌려준다. */
    suspend fun submit(report: ReportPacket): ReportSubmitResult {
        val normalized = report.normalize()
        val errors = normalized.validationErrors()
        if (errors.isNotEmpty()) return ReportSubmitResult.Rejected(errors)
        mutex.withLock {
            val list = reportsByTask.getOrPut(normalized.taskId) { mutableListOf() }
            if (list.size >= maxStoredReportsPerTask && list.isNotEmpty()) {
                list.removeAt(0)
            }
            list.add(StoredReport(normalized, clock()))
        }
        return ReportSubmitResult.Accepted(normalized)
    }

    suspend fun reportsFor(taskId: String): List<ReportPacket> = mutex.withLock {
        reportsByTask[taskId]?.map { it.report }.orEmpty()
    }

    suspend fun latestFor(taskId: String): ReportPacket? = mutex.withLock {
        reportsByTask[taskId]?.lastOrNull()?.report
    }

    /** 팀장이 한눈에 보는 작업별 짧은 요약(최근 3건). */
    suspend fun summarize(taskId: String): List<String> = mutex.withLock {
        reportsByTask[taskId].orEmpty().takeLast(3).map { stored ->
            val report = stored.report
            "${report.senderId} · ${report.status.label} · ${report.summary.firstOrNull().orEmpty()}"
        }
    }

    suspend fun clear(taskId: String) {
        mutex.withLock { reportsByTask.remove(taskId) }
    }

    companion object {
        const val MAX_STORED_REPORTS_PER_TASK = 20
    }
}
