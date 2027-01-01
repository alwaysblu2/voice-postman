package com.achim.chathub.data.model

/** 허브-스포크 구조에서 에이전트의 역할. MUSE가 팀장(허브)이다. */
enum class AgentRole(val displayName: String, val isHub: Boolean = false) {
    MUSE("자기야(Muse)", isHub = true),
    PICKLE("피클"),
    BUD("버드"),
    CLAUDE("클로드"),
    ANTIGRAVITY("안티그래비티"),
    TRAE("Trae"),
    WINDSURF("데빈"),
    CURSOR("그록"),
    LOCAL_LLM("로컬 LLM"),
    CODEX("코덱스"),
    PERPLEXITY("퍼플렉시티"),
    GEMINI("제미나이"),
    GPT("GPT"),
    SESAME("세서미"),
    COPILOT("코파일럿"),
    NOTEBOOKLM("노트북LM"),
    KIMI("Kimi"),
    DEEPSEEK("DeepSeek"),
    QWEN("Qwen"),
    HERMES("허머스"),
    CUSTOM("사용자 추가"),
    USER("사용자")
}

/**
 * 채팅방에 참여하는 AI/실행기/사용자 프로필.
 *
 * [transportId]는 후속 PC 로컬 연결 단계에서 라우팅 주소로 쓴다(지금은 null 허용).
 * 저장(Room/AgentRegistry)은 후속 단계이며, 여기서는 기본 팀 구성 예시만 제공한다.
 */
data class AgentProfile(
    val agentId: String,
    val displayName: String,
    val role: AgentRole,
    val transportId: String? = null,
    val enabled: Boolean = true,
    val capabilities: List<String> = emptyList(),
    val note: String = "",
    val requiresPc: Boolean = false,
    val appPackage: String? = null
) {
    /** 사용자와 팀장(허브)은 작업 수신 대상이 아니다. */
    fun canReceiveTask(): Boolean = enabled && role != AgentRole.USER && !role.isHub

    companion object {
        const val USER_ID = "user"
        const val HUB_ID = "muse"

        /** 초기 기본 팀 구성(예시). 실제 등록·저장은 2단계에서 한다. */
        val DEFAULT_PROFILES: List<AgentProfile> = listOf(
            AgentProfile(
                agentId = HUB_ID,
                displayName = "자기야(Muse)",
                role = AgentRole.MUSE,
                capabilities = listOf("작업 정리", "라우팅", "결과 취합")
            ),
            AgentProfile(
                agentId = "pickle",
                displayName = "피클",
                role = AgentRole.PICKLE,
                capabilities = listOf("초기 모델·인터페이스 설계", "정적 검증")
            ),
            AgentProfile(agentId = "bud", displayName = "버드", role = AgentRole.BUD),
            AgentProfile(
                agentId = "claude",
                displayName = "클로드",
                role = AgentRole.CLAUDE,
                capabilities = listOf("설계·루프·보안 검토")
            ),
            AgentProfile(
                agentId = "antigravity",
                displayName = "안티그래비티",
                role = AgentRole.ANTIGRAVITY,
                capabilities = listOf("기존 3.0 엔진 통합"),
                requiresPc = true
            ),
            AgentProfile(
                agentId = "trae",
                displayName = "Trae",
                role = AgentRole.TRAE,
                capabilities = listOf("UI 구현"),
                requiresPc = true
            ),
            AgentProfile(
                agentId = "windsurf",
                displayName = "데빈",
                role = AgentRole.WINDSURF,
                capabilities = listOf("버그 분석·릴레이"),
                requiresPc = true
            ),
            AgentProfile(
                agentId = "cursor",
                displayName = "그록",
                role = AgentRole.CURSOR,
                capabilities = listOf("빌드·테스트·GitHub Actions"),
                requiresPc = true
            ),
            AgentProfile(
                agentId = "local-llm",
                displayName = "로컬 LLM",
                role = AgentRole.LOCAL_LLM,
                capabilities = listOf("Ollama 로컬 실행"),
                requiresPc = true
            ),
            AgentProfile(
                agentId = "codex",
                displayName = "코덱스",
                role = AgentRole.CODEX,
                capabilities = listOf("기획·검증"),
                requiresPc = true
            ),
            AgentProfile(
                agentId = "perplexity",
                displayName = "퍼플렉시티",
                role = AgentRole.PERPLEXITY,
                capabilities = listOf("고증·법적 확인")
            ),
            AgentProfile(
                agentId = "gemini",
                displayName = "제미나이",
                role = AgentRole.GEMINI,
                capabilities = listOf("그래픽")
            ),
            AgentProfile(
                agentId = "gpt",
                displayName = "GPT",
                role = AgentRole.GPT,
                capabilities = listOf("의견·기획")
            ),
            AgentProfile(
                agentId = "sesame",
                displayName = "세서미",
                role = AgentRole.SESAME,
                capabilities = listOf("음성 확인")
            ),
            AgentProfile(
                agentId = "copilot",
                displayName = "코파일럿",
                role = AgentRole.COPILOT,
                capabilities = listOf("가벼운 정보·화면 안내")
            ),
            AgentProfile(
                agentId = "notebooklm",
                displayName = "노트북LM",
                role = AgentRole.NOTEBOOKLM,
                capabilities = listOf("문서 정리")
            ),
            AgentProfile(
                agentId = "kimi",
                displayName = "Kimi",
                role = AgentRole.KIMI,
                capabilities = listOf("문서·제안서")
            ),
            AgentProfile(
                agentId = "deepseek",
                displayName = "DeepSeek",
                role = AgentRole.DEEPSEEK,
                capabilities = listOf("코드·추론 예비")
            ),
            AgentProfile(
                agentId = "qwen",
                displayName = "Qwen",
                role = AgentRole.QWEN,
                capabilities = listOf("한국어·문서 예비")
            ),
            AgentProfile(
                agentId = "hermes",
                displayName = "허머스",
                role = AgentRole.HERMES,
                capabilities = listOf("PC 로컬 비서"),
                requiresPc = true
            ),
            AgentProfile(agentId = USER_ID, displayName = "사용자", role = AgentRole.USER)
        )

        fun findById(agentId: String): AgentProfile? =
            DEFAULT_PROFILES.firstOrNull { it.agentId == agentId }
    }
}
