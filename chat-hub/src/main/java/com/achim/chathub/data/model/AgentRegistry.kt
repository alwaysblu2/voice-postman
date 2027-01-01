package com.achim.chathub.data.model

import java.util.UUID

interface AgentStore {
    fun load(): AgentSnapshot
    fun save(snapshot: AgentSnapshot)
}

data class AgentSnapshot(
    val disabledAgentIds: Set<String> = emptySet(),
    val customAgents: List<AgentProfile> = emptyList(),
    val appPackages: Map<String, String> = emptyMap()
)

class InMemoryAgentStore : AgentStore {
    private var snapshot = AgentSnapshot()

    override fun load(): AgentSnapshot = snapshot

    override fun save(snapshot: AgentSnapshot) {
        this.snapshot = snapshot
    }
}

sealed class AgentAddResult {
    data class Success(val agent: AgentProfile) : AgentAddResult()
    data class Failure(val reason: String) : AgentAddResult()
}

class AgentRegistry(
    private val store: AgentStore = InMemoryAgentStore(),
    private val idGenerator: () -> String = { "custom-${UUID.randomUUID()}" }
) {
    private var loaded = false
    private val disabledIds = mutableSetOf<String>()
    private val customAgents = mutableListOf<AgentProfile>()
    private val appPackages = mutableMapOf<String, String>()

    fun assignableAgents(): List<AgentProfile> =
        manageableAgents().filter { it.canReceiveTask() }

    fun manageableAgents(): List<AgentProfile> {
        ensureLoaded()
        return (AgentProfile.DEFAULT_PROFILES + customAgents)
            .map { effective(it) }
            .filterNot { isProtected(it) }
    }

    fun isAssignable(agentId: String): Boolean =
        assignableAgents().any { it.agentId == agentId }

    fun isEnabled(agentId: String): Boolean {
        ensureLoaded()
        return findById(agentId)?.enabled == true
    }

    fun findById(agentId: String): AgentProfile? {
        ensureLoaded()
        return (AgentProfile.DEFAULT_PROFILES + customAgents)
            .map { effective(it) }
            .firstOrNull { it.agentId == agentId }
    }

    fun addAgent(displayName: String, roleNote: String = ""): AgentAddResult {
        ensureLoaded()
        val name = displayName.trim()
        if (name.isEmpty()) return AgentAddResult.Failure("이름을 입력하세요.")
        if (name.length > MAX_NAME_CHARS) return AgentAddResult.Failure("이름이 너무 깁니다.")
        val note = roleNote.trim()
        if (note.length > MAX_NOTE_CHARS) return AgentAddResult.Failure("역할이 너무 깁니다.")
        if (name.any { it == FIELD_SEPARATOR || it == '\n' } ||
            note.any { it == FIELD_SEPARATOR || it == '\n' }
        ) {
            return AgentAddResult.Failure("이름/역할에 사용할 수 없는 문자가 있습니다.")
        }

        val id = idGenerator().trim()
        if (id.isBlank()) return AgentAddResult.Failure("ID 생성에 실패했습니다.")
        if (existingIds().contains(id)) {
            return AgentAddResult.Failure("중복된 ID입니다: $id")
        }

        val agent = AgentProfile(
            agentId = id,
            displayName = name,
            role = AgentRole.CUSTOM,
            enabled = true,
            note = note
        )
        customAgents.add(agent)
        save()
        return AgentAddResult.Success(agent)
    }

    fun setEnabled(agentId: String, enabled: Boolean): Boolean {
        ensureLoaded()
        val target = findById(agentId) ?: return false
        if (isProtected(target)) return false
        if (enabled) disabledIds.remove(agentId) else disabledIds.add(agentId)
        save()
        return true
    }

    /** 담당 AI에 연결할 실제 앱 패키지를 지정한다. null이면 연결을 해제한다. */
    fun setAppPackage(agentId: String, packageName: String?): Boolean {
        ensureLoaded()
        if (findById(agentId) == null) return false
        if (packageName.isNullOrBlank()) {
            appPackages.remove(agentId)
        } else {
            appPackages[agentId] = packageName.trim()
        }
        save()
        return true
    }

    fun appPackageFor(agentId: String): String? {
        ensureLoaded()
        return appPackages[agentId]
            ?: findById(agentId)?.appPackage?.takeIf { it.isNotBlank() }
    }

    private fun ensureLoaded() {
        if (loaded) return
        val snapshot = store.load()
        disabledIds.addAll(snapshot.disabledAgentIds)
        appPackages.putAll(snapshot.appPackages)
        val defaultIds = AgentProfile.DEFAULT_PROFILES.mapTo(HashSet()) { it.agentId }
        customAgents.addAll(
            snapshot.customAgents.filter { agent ->
                agent.agentId !in defaultIds &&
                    agent.agentId != AgentProfile.HUB_ID &&
                    agent.agentId != AgentProfile.USER_ID &&
                    !agent.role.isHub &&
                    agent.role != AgentRole.USER
            }
        )
        loaded = true
    }

    private fun save() {
        store.save(
            AgentSnapshot(
                disabledAgentIds = disabledIds.toSet(),
                customAgents = customAgents.toList(),
                appPackages = appPackages.toMap()
            )
        )
    }

    private fun effective(profile: AgentProfile): AgentProfile =
        profile.copy(
            enabled = profile.enabled && profile.agentId !in disabledIds,
            appPackage = appPackages[profile.agentId] ?: profile.appPackage
        )

    private fun isProtected(profile: AgentProfile): Boolean =
        profile.agentId == AgentProfile.HUB_ID ||
            profile.agentId == AgentProfile.USER_ID ||
            profile.role.isHub ||
            profile.role == AgentRole.USER

    private fun existingIds(): Set<String> =
        (AgentProfile.DEFAULT_PROFILES.map { it.agentId } + customAgents.map { it.agentId }).toSet()

    companion object {
        const val MAX_NAME_CHARS = 30
        const val MAX_NOTE_CHARS = 60
        val FIELD_SEPARATOR: Char = 31.toChar()
    }
}
