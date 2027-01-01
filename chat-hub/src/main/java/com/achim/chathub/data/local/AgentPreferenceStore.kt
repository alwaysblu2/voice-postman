package com.achim.chathub.data.local

import android.content.Context
import com.achim.chathub.data.model.AgentProfile
import com.achim.chathub.data.model.AgentRole
import com.achim.chathub.data.model.AgentSnapshot
import com.achim.chathub.data.model.AgentStore
import com.achim.chathub.data.model.AgentRegistry

class AgentPreferenceStore(context: Context) : AgentStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun load(): AgentSnapshot {
        val disabled = prefs.getString(KEY_DISABLED_IDS, "")
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()
        val custom = prefs.getString(KEY_CUSTOM_AGENTS, "")
            .orEmpty()
            .lines()
            .filter { it.isNotBlank() }
            .mapNotNull(::parseAgent)
        val appPackages = prefs.getString(KEY_APP_PACKAGES, "")
            .orEmpty()
            .lines()
            .mapNotNull(::parseAppPackage)
            .toMap()
        return AgentSnapshot(
            disabledAgentIds = disabled,
            customAgents = custom,
            appPackages = appPackages
        )
    }

    override fun save(snapshot: AgentSnapshot) {
        prefs.edit()
            .putString(KEY_DISABLED_IDS, snapshot.disabledAgentIds.joinToString(","))
            .putString(
                KEY_CUSTOM_AGENTS,
                snapshot.customAgents.joinToString("\n") { encodeAgent(it) }
            )
            .putString(
                KEY_APP_PACKAGES,
                snapshot.appPackages.entries.joinToString("\n") {
                    "${it.key}${AgentRegistry.FIELD_SEPARATOR}${it.value}"
                }
            )
            .apply()
    }

    private fun parseAppPackage(line: String): Pair<String, String>? {
        val parts = line.split(AgentRegistry.FIELD_SEPARATOR)
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
        return parts[0] to parts[1]
    }

    private fun encodeAgent(agent: AgentProfile): String = listOf(
        agent.agentId,
        agent.displayName,
        agent.role.name,
        agent.note
    ).joinToString(AgentRegistry.FIELD_SEPARATOR.toString())

    private fun parseAgent(line: String): AgentProfile? {
        val parts = line.split(AgentRegistry.FIELD_SEPARATOR)
        if (parts.size != 4) return null
        val role = runCatching { AgentRole.valueOf(parts[2]) }.getOrNull() ?: return null
        return AgentProfile(
            agentId = parts[0],
            displayName = parts[1],
            role = role,
            enabled = true,
            note = parts[3]
        )
    }

    companion object {
        private const val PREFS_NAME = "chat_hub_agents"
        private const val KEY_DISABLED_IDS = "disabled_agent_ids"
        private const val KEY_CUSTOM_AGENTS = "custom_agents"
        private const val KEY_APP_PACKAGES = "app_packages"
    }
}
