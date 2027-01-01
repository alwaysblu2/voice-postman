package com.achim.chathub.routing

import com.achim.chathub.data.model.ReportPacket
import com.achim.chathub.data.model.ReportStatus
import com.achim.chathub.data.model.Slot
import com.achim.chathub.data.model.Task

/** 표준 보고 문자열 파싱 결과. */
sealed class ReportParseResult {
    data class Success(
        val taskId: String,
        val status: ReportStatus,
        val summary: List<String>,
        val nextNeed: String
    ) : ReportParseResult() {
        fun toPacket(senderId: String): ReportPacket = ReportPacket(
            taskId = taskId,
            senderId = senderId,
            status = status,
            summary = summary,
            nextNeed = nextNeed
        )
    }

    data class Failure(val reason: String) : ReportParseResult()
}

/**
 * AI에게 넘기는 문맥을 최소화하고, 표준 3줄 보고 형식을 렌더/파싱한다.
 *
 * 무료·로컬·토큰 절약 원칙:
 * - 전체 대화나 긴 작업 로그를 복붙하지 않는다.
 * - 지시 본문은 최대 길이로 자르고, 상세 자료는 파일 경로만 적는다.
 * - 보고는 핵심 1~3줄을 강제한다(ReportPacket.validationErrors 참고).
 */
class ContextBuilder(
    private val maxInstructionChars: Int = DEFAULT_MAX_INSTRUCTION_CHARS
) {
    /** 허브가 담당 AI에게 보내는 최소 문맥 문자열. */
    fun buildDispatchPayload(task: Task, slot: Slot, detailFilePath: String? = null): String = buildString {
        appendLine("$TASK_ID_LABEL ${task.taskId}")
        appendLine("담당: ${slot.assignee} (시도 ${slot.attemptId}, 홉 ${slot.hopCount})")
        if (task.title.isNotBlank()) {
            appendLine("제목: ${truncate(task.title.trim(), MAX_TITLE_CHARS)}")
        }
        appendLine("지시:")
        appendLine(truncate(slot.instruction.trim(), maxInstructionChars))
        if (!detailFilePath.isNullOrBlank()) {
            appendLine("상세 파일: ${detailFilePath.trim()}")
        }
        appendLine("보고 형식(핵심 1~3줄만):")
        append(REPORT_TEMPLATE)
    }

    /** ReportPacket을 지시서의 표준 보고 문자열로 렌더한다. */
    fun renderReport(packet: ReportPacket): String = buildString {
        appendLine("$TASK_ID_LABEL ${packet.taskId}")
        appendLine("$STATUS_LABEL ${packet.status.label}")
        appendLine(SUMMARY_LABEL)
        packet.summary.forEachIndexed { index, line ->
            appendLine("${index + 1}. $line")
        }
        append("$NEXT_NEED_LABEL ${packet.nextNeed.ifBlank { "없음" }}")
    }

    /** 표준 보고 문자열을 파싱해 ReportPacket 재료로 바꾼다. */
    fun parseReport(text: String): ReportParseResult {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return ReportParseResult.Failure("보고 본문이 비어 있습니다.")

        val taskId = lines.firstOrNull { it.startsWith(TASK_ID_LABEL) }
            ?.removePrefix(TASK_ID_LABEL)
            ?.trim()
            .orEmpty()
        if (taskId.isBlank()) return ReportParseResult.Failure("'$TASK_ID_LABEL' 줄이 없습니다.")

        val statusLine = lines.firstOrNull { it.startsWith(STATUS_LABEL) }
            ?: return ReportParseResult.Failure("'$STATUS_LABEL' 줄이 없습니다.")
        val statusLabel = statusLine.removePrefix(STATUS_LABEL).trim()
        val status = ReportStatus.fromLabel(statusLabel)
            ?: return ReportParseResult.Failure("알 수 없는 상태 값입니다: $statusLabel")

        val summary = mutableListOf<String>()
        var inSummary = false
        var nextNeed = ""
        for (line in lines) {
            when {
                line.startsWith(SUMMARY_LABEL) -> inSummary = true
                line.startsWith(NEXT_NEED_LABEL) -> {
                    inSummary = false
                    nextNeed = line.removePrefix(NEXT_NEED_LABEL).trim()
                }
                inSummary -> {
                    val cleaned = line.replace(NUMBER_PREFIX, "").trim()
                    if (cleaned.isNotEmpty()) summary.add(cleaned)
                }
            }
        }

        if (summary.isEmpty()) {
            return ReportParseResult.Failure("'$SUMMARY_LABEL' 아래에 핵심 줄이 없습니다.")
        }
        if (summary.size > ReportPacket.MAX_SUMMARY_LINES) {
            return ReportParseResult.Failure("핵심은 1~3줄이어야 합니다(현재 ${summary.size}줄).")
        }
        if (nextNeed.isBlank()) {
            return ReportParseResult.Failure("'$NEXT_NEED_LABEL' 값이 비어 있습니다.")
        }

        return ReportParseResult.Success(
            taskId = taskId,
            status = status,
            summary = summary,
            nextNeed = nextNeed
        )
    }

    private fun truncate(text: String, maxChars: Int): String {
        if (maxChars <= 0 || text.length <= maxChars) return text
        val head = text.take(maxChars).trimEnd()
        return "$head… (이하 생략: 전체 ${text.length}자)"
    }

    companion object {
        const val TASK_ID_LABEL = "[작업ID]"
        const val STATUS_LABEL = "상태:"
        const val SUMMARY_LABEL = "핵심:"
        const val NEXT_NEED_LABEL = "다음 필요:"
        const val DEFAULT_MAX_INSTRUCTION_CHARS = 1200
        const val MAX_TITLE_CHARS = 80

        private val NUMBER_PREFIX = Regex("^\\d+[.)](?!\\d)\\s*")

        private val REPORT_TEMPLATE = listOf(
            "$TASK_ID_LABEL TASK-###",
            "상태: 진행 / 완료 / 보류 / 실패",
            "핵심:",
            "1. 핵심 결과",
            "2. 문제 또는 검토 사항",
            "3. 결정이 필요한 사항",
            "다음 필요: 다음 담당자 또는 필요한 입력"
        ).joinToString(separator = "\n")
    }
}
