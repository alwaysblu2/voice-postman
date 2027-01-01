package com.achim.chathub.data.local

import android.content.Context

/**
 * 팀장·팀원 한 명.
 *
 * 설정에서 앱을 고르는 것 자체가 연결이며, 고른 앱 이름([label])이 곧 팀장·팀원 이름이 된다.
 * [packageName]이 전달 대상 ID가 된다.
 */
data class TeamMember(
    val packageName: String,
    val label: String
)

/**
 * 팀장 1명 + 팀원 여러 명을 저장한다.
 *
 * 팀장은 팀원과 겹치지 않는다. 팀장이 바뀌면 이전 팀장은 팀원으로 자동 이동하고,
 * 팀원에서 팀장이 된 AI는 팀원 목록에서 빠진다.
 */
class TeamStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun leader(): TeamMember? = decode(prefs.getString(KEY_LEADER, null))

    fun members(): List<TeamMember> =
        prefs.getString(KEY_MEMBERS, "").orEmpty()
            .lines()
            .filter { it.isNotBlank() }
            .mapNotNull(::decode)

    fun setLeader(member: TeamMember?) {
        prefs.edit().putString(KEY_LEADER, member?.let(::encode)).apply()
    }

    /** 같은 패키지는 한 번만 저장한다(중복 팀원 방지). */
    fun setMembers(list: List<TeamMember>) {
        val unique = list.distinctBy { it.packageName }
        prefs.edit().putString(KEY_MEMBERS, unique.joinToString("\n", transform = ::encode)).apply()
    }

    /** 마지막으로 고른 보낼 AI(수신자)의 패키지. 앱을 다시 켜도 유지된다. */
    fun selectedRecipientId(): String? = prefs.getString(KEY_SELECTED, null)

    fun setSelectedRecipientId(id: String?) {
        prefs.edit().putString(KEY_SELECTED, id).apply()
    }

    /** 보낼 대상(팀장 또는 팀원)으로 쓸 수 있는지. */
    fun isAssignable(id: String): Boolean =
        leader()?.packageName == id || members().any { it.packageName == id }

    /** id에 해당하는 팀장/팀원. 없으면 null. */
    fun findById(id: String): TeamMember? =
        leader()?.takeIf { it.packageName == id }
            ?: members().firstOrNull { it.packageName == id }

    /**
     * 처음 실행이면 기본 팀원 15명으로 채운다(팀장=Muse, 나머지 14명은 팀원).
     * 이미 저장된 팀이 있으면 건드리지 않는다.
     */
    fun ensureDefaults() {
        if (prefs.contains(KEY_LEADER) || prefs.contains(KEY_MEMBERS)) return
        setLeader(DEFAULT_TEAM.first())
        setMembers(DEFAULT_TEAM.drop(1))
    }

    private fun encode(member: TeamMember): String =
        member.packageName + FIELD_SEPARATOR + member.label

    private fun decode(line: String?): TeamMember? {
        if (line.isNullOrBlank()) return null
        val index = line.indexOf(FIELD_SEPARATOR)
        if (index <= 0) return null
        val packageName = line.substring(0, index).trim()
        val label = line.substring(index + 1).trim()
        if (packageName.isEmpty()) return null
        return TeamMember(packageName = packageName, label = label.ifEmpty { packageName })
    }

    companion object {
        private const val PREFS_NAME = "chat_hub_team"
        private const val KEY_LEADER = "leader"
        private const val KEY_MEMBERS = "members"
        private const val KEY_SELECTED = "selected_recipient"
        private const val FIELD_SEPARATOR = '\u001F'

        /** 기본 팀원 15명. 첫 항목(Muse)이 기본 팀장이다. 팀장은 이 목록에서만 고른다. */
        val DEFAULT_TEAM: List<TeamMember> = listOf(
            TeamMember("muse", "Muse"),
            TeamMember("pickle", "피클"),
            TeamMember("claude", "Claude"),
            TeamMember("perplexity", "Perplexity"),
            TeamMember("antigravity", "Antigravity"),
            TeamMember("gemini", "Gemini"),
            TeamMember("sesame", "Sesame"),
            TeamMember("chatgpt", "ChatGPT"),
            TeamMember("bud", "버드"),
            TeamMember("google", "Google"),
            TeamMember("claude-duet", "Claude Duet"),
            TeamMember("trae", "TRAE"),
            TeamMember("grok-build", "Grok Build"),
            TeamMember("devin", "Devin"),
            TeamMember("adot", "에이닷올")
        )
    }
}
