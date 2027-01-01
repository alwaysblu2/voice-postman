package com.achim.chathub.ui

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.achim.chathub.R
import com.achim.chathub.data.local.TeamMember
import com.achim.chathub.data.local.TeamStore
import com.achim.chathub.delivery.AppListSorter

/**
 * 설정 창(별도 화면). 팀장·팀원 구분만 담당한다.
 *
 * 앱을 고르는 것 자체가 등록이고, 고른 앱 이름이 곧 팀장·팀원 이름이 된다.
 * 팀장은 팀원과 겹치지 않는다(팀장이 바뀌면 이전 팀장은 팀원으로 자동 이동).
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var teamStore: TeamStore
    private var apps: List<AppEntry> = emptyList()

    private lateinit var leaderPickBox: TextView
    private lateinit var currentLeaderBox: TextView
    private lateinit var leaderPickerList: ListView
    private lateinit var memberPickBox: TextView
    private lateinit var currentMemberBox: TextView
    private lateinit var memberSearchInput: EditText
    private lateinit var memberPickerList: ListView
    private lateinit var guideText: TextView
    private lateinit var closeButton: Button

    private data class AppEntry(val label: String, val packageName: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        teamStore = TeamStore(this)
        teamStore.ensureDefaults()
        bindViews()
        apps = loadApps()

        leaderPickBox.setOnClickListener { toggleLeaderPicker() }
        memberPickBox.setOnClickListener { toggleMemberPicker() }
        leaderPickerList.setOnItemClickListener { _, _, position, _ -> onPickLeader(position) }
        memberPickerList.setOnItemClickListener { _, _, position, _ -> onPickMember(position) }
        memberSearchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refreshMemberPicker()
        })
        closeButton.setOnClickListener { finish() }

        refresh()
    }

    private fun bindViews() {
        leaderPickBox = findViewById(R.id.leaderPickBox)
        currentLeaderBox = findViewById(R.id.currentLeaderBox)
        leaderPickerList = findViewById(R.id.leaderPickerList)
        memberPickBox = findViewById(R.id.memberPickBox)
        currentMemberBox = findViewById(R.id.currentMemberBox)
        memberSearchInput = findViewById(R.id.memberSearchInput)
        memberPickerList = findViewById(R.id.memberPickerList)
        guideText = findViewById(R.id.guideText)
        closeButton = findViewById(R.id.closeButton)
    }

    /** 설치된 실행 가능 앱 목록(AI 앱을 앞에 정렬). */
    private fun loadApps(): List<AppEntry> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = try {
            packageManager.queryIntentActivities(intent, 0)
        } catch (_: Exception) {
            emptyList()
        }
        val seen = HashSet<String>()
        val list = resolved.mapNotNull { info ->
            val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
            if (pkg == packageName || !seen.add(pkg)) return@mapNotNull null
            val label = try {
                info.loadLabel(packageManager)?.toString() ?: pkg
            } catch (_: Exception) {
                pkg
            }
            label to pkg
        }
        return AppListSorter.sortApps(list).map { AppEntry(it.first, it.second) }
    }

    private fun toggleLeaderPicker() {
        val show = leaderPickerList.visibility != View.VISIBLE
        leaderPickerList.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            memberPickerList.visibility = View.GONE
            refreshLeaderPicker()
        }
    }

    private fun toggleMemberPicker() {
        val show = memberPickerList.visibility != View.VISIBLE
        memberPickerList.visibility = if (show) View.VISIBLE else View.GONE
        if (show) {
            leaderPickerList.visibility = View.GONE
            refreshMemberPicker()
        }
    }

    private fun onPickLeader(position: Int) {
        val entry = leaderResults().getOrNull(position) ?: return
        chooseLeader(entry)
        leaderPickerList.visibility = View.GONE
        refresh()
    }

    private fun onPickMember(position: Int) {
        val entry = memberResults().getOrNull(position) ?: return
        toggleMember(entry)
        refresh()
    }

    /** 팀장 선택: 이전 팀장은 팀원으로, 새 팀장은 팀원에서 빠진다. */
    private fun chooseLeader(entry: AppEntry) {
        val oldLeader = teamStore.leader()
        val members = teamStore.members().toMutableList()
        if (oldLeader != null &&
            oldLeader.packageName != entry.packageName &&
            members.none { it.packageName == oldLeader.packageName }
        ) {
            members.add(oldLeader)
        }
        members.removeAll { it.packageName == entry.packageName }
        teamStore.setLeader(TeamMember(entry.packageName, entry.label))
        teamStore.setMembers(members)
    }

    /** 팀원 켜기/끄기. 팀장은 팀원이 될 수 없다. */
    private fun toggleMember(entry: AppEntry) {
        if (teamStore.leader()?.packageName == entry.packageName) return
        val members = teamStore.members().toMutableList()
        if (members.any { it.packageName == entry.packageName }) {
            members.removeAll { it.packageName == entry.packageName }
        } else {
            members.add(TeamMember(entry.packageName, entry.label))
        }
        teamStore.setMembers(members)
    }

    private fun refresh() {
        val leader = teamStore.leader()
        val members = teamStore.members()
        currentLeaderBox.text = getString(
            R.string.chat_hub_current_leader
        ) + ": " + (leader?.label ?: getString(R.string.chat_hub_empty_value))
        currentMemberBox.text = getString(
            R.string.chat_hub_current_member
        ) + ": " + (if (members.isEmpty()) {
            getString(R.string.chat_hub_empty_value)
        } else {
            members.joinToString(", ") { it.label }
        })
        guideText.visibility =
            if (leader == null && members.isEmpty()) View.VISIBLE else View.GONE
        refreshLeaderPicker()
        refreshMemberPicker()
    }

    private fun refreshLeaderPicker() {
        val leaderId = teamStore.leader()?.packageName
        leaderPickerList.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            leaderResults().map { entry ->
                val mark = if (entry.packageName == leaderId) "✓ " else "　"
                "$mark${entry.label}"
            }
        )
    }

    /** 팀장 후보: 팀원 목록에서만 고른다. */
    private fun leaderResults(): List<AppEntry> =
        teamStore.members().map { AppEntry(it.label, it.packageName) }

    /** 팀원 후보: 설치된 앱 + 기본 팀원 15명. 같은 패키지·같은 이름은 한 번만 담는다. */
    private fun memberCandidates(): List<AppEntry> {
        val seenPackage = HashSet<String>()
        val seenLabel = HashSet<String>()
        return (apps + TeamStore.DEFAULT_TEAM.map { AppEntry(it.label, it.packageName) })
            .filter { entry ->
                val uniquePackage = seenPackage.add(entry.packageName)
                val uniqueLabel = seenLabel.add(entry.label.lowercase())
                uniquePackage && uniqueLabel
            }
    }

    /** 팀원 후보: 팀장은 제외하고, 검색어로 이름을 거른다. */
    private fun memberResults(): List<AppEntry> {
        val leaderId = teamStore.leader()?.packageName
        val candidates = memberCandidates().filter { it.packageName != leaderId }
        val query = memberSearchInput.text?.toString().orEmpty().trim()
        if (query.isEmpty()) return candidates
        return candidates.filter {
            it.label.contains(query, ignoreCase = true) ||
                it.packageName.contains(query, ignoreCase = true)
        }
    }

    private fun refreshMemberPicker() {
        if (!::memberPickerList.isInitialized) return
        val memberIds = teamStore.members().map { it.packageName }.toSet()
        memberPickerList.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_list_item_1,
            memberResults().map { entry ->
                val mark = if (entry.packageName in memberIds) "✓ " else "　"
                "$mark${entry.label}"
            }
        )
    }
}
