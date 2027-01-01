package com.achim.chathub.data.model

/** 표준 보고의 상태. 지시서의 한글 라벨과 1:1로 대응한다. */
enum class ReportStatus(val label: String) {
    IN_PROGRESS("진행"),
    COMPLETED("완료"),
    HOLD("보류"),
    FAILED("실패");

    companion object {
        fun fromLabel(label: String): ReportStatus? {
            val trimmed = label.trim()
            return ReportStatus.values().firstOrNull {
                it.label == trimmed || it.name.equals(trimmed, ignoreCase = true)
            }
        }
    }
}

/**
 * AI가 팀장에게 보내는 표준 보고 패킷.
 *
 * - [summary]는 핵심 1~3줄을 강제한다. 전체 대화·긴 로그를 붙여넣지 않는다.
 * - [nextNeed]는 다음 담당자 또는 필요한 입력이다(없으면 "없음").
 * - 검증은 [validationErrors]가 담당하며, [normalize]는 공백만 정리한다.
 */
data class ReportPacket(
    val taskId: String,
    val senderId: String,
    val status: ReportStatus,
    val summary: List<String>,
    val nextNeed: String = ""
) {
    fun validationErrors(): List<String> {
        val errors = mutableListOf<String>()
        if (taskId.isBlank()) errors += "taskId가 비어 있습니다."
        if (senderId.isBlank()) errors += "senderId가 비어 있습니다."
        if (summary.isEmpty()) {
            errors += "핵심 요약은 1~3줄이어야 합니다(현재 0줄)."
        } else {
            if (summary.size > MAX_SUMMARY_LINES) {
                errors += "핵심 요약은 1~3줄이어야 합니다(현재 ${summary.size}줄)."
            }
            if (summary.any { it.isBlank() }) {
                errors += "핵심 요약에 빈 줄이 있습니다."
            }
            if (summary.any { it.contains('\n') }) {
                errors += "핵심 요약 한 줄에는 줄바꿈을 넣을 수 없습니다."
            }
            if (summary.any { it.length > MAX_LINE_CHARS }) {
                errors +=
                    "핵심 요약 한 줄이 너무 깁니다(최대 ${MAX_LINE_CHARS}자). 전체 대화 붙여넣기는 금지입니다."
            }
        }
        if (nextNeed.isBlank()) {
            errors += "nextNeed가 비어 있습니다(없으면 '없음'으로 적습니다)."
        } else if (nextNeed.length > MAX_NEXT_NEED_CHARS) {
            errors += "nextNeed가 너무 깁니다(최대 ${MAX_NEXT_NEED_CHARS}자)."
        }
        return errors
    }

    fun isValid(): Boolean = validationErrors().isEmpty()

    /** 공백만 정리한다. 줄 수 제한은 자르지 않고 [validationErrors]가 검사한다. */
    fun normalize(): ReportPacket = copy(
        taskId = taskId.trim(),
        senderId = senderId.trim(),
        summary = summary.map { it.trim() }.filter { it.isNotEmpty() },
        nextNeed = nextNeed.trim()
    )

    companion object {
        const val MAX_SUMMARY_LINES = 3
        const val MAX_LINE_CHARS = 300
        const val MAX_NEXT_NEED_CHARS = 120
    }
}
