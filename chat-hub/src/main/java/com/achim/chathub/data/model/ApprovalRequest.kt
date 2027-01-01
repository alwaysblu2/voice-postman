package com.achim.chathub.data.model

import java.time.Instant

enum class ApprovalAction(val label: String) {
    DELETE("삭제"),
    OVERWRITE("덮어쓰기"),
    PAYMENT("결제"),
    EXTERNAL_SEND("외부 전송"),
    OUTSIDE_ACCESS("보관함 밖 접근")
}

enum class ApprovalStatus {
    PENDING,
    APPROVED,
    REJECTED
}

data class ApprovalRequest(
    val requestId: String = "",
    val taskId: String? = null,
    val actorId: String,
    val action: ApprovalAction,
    val detail: String,
    val reason: String = "",
    val status: ApprovalStatus = ApprovalStatus.PENDING,
    val createdAt: Instant = Instant.now(),
    val decidedAt: Instant? = null,
    val decidedBy: String? = null
) {
    fun oneLine(): String = "$actorId · ${action.label}: $detail — $reason"
}
