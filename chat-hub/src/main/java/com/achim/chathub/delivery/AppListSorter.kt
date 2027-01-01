package com.achim.chathub.delivery

/**
 * 앱 연결 목록 정렬·검색.
 * AI 앱으로 보이는 이름/패키지를 앞에 두고, 검색어로 이름·패키지를 거른다.
 */
object AppListSorter {

    private val aiKeywords = listOf(
        "gpt", "chatgpt", "claude", "gemini", "copilot", "perplexity",
        "deepseek", "kimi", "qwen", "grok", "pickle", "피클",
        "notebooklm", "sesame",
        "devin", "데빈", "cursor", "커서", "trae", "트레", "windsurf",
        "codeium", "hermes", "허머스", "antigravity", "안티그래비티",
        "openai", "anthropic", "ai", "봇", "chat", "챗", "llm"
    )

    fun isAiLike(label: String, packageName: String): Boolean {
        val haystack = "${label.lowercase()} ${packageName.lowercase()}"
        return aiKeywords.any { haystack.contains(it) }
    }

    /** AI 앱을 앞에, 나머지는 이름순으로 정렬한다. */
    fun sortApps(apps: List<Pair<String, String>>): List<Pair<String, String>> =
        apps.sortedWith(
            compareByDescending<Pair<String, String>> { isAiLike(it.first, it.second) }
                .thenBy { it.first.lowercase() }
        )

    /** 검색어가 이름이나 패키지에 들어간 앱만 남긴다. 빈 검색어면 전체. */
    fun filterApps(apps: List<Pair<String, String>>, query: String): List<Pair<String, String>> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return apps
        return apps.filter { (label, pkg) ->
            label.lowercase().contains(q) || pkg.lowercase().contains(q)
        }
    }
}
