/**************************************************************************
 * 음성우체부 (VoicePost) — AI 앱 우체국 화면
 *
 * 사용자가 지정한 AI 앱을 고르고, 말하거나 입력한 내용을 클립보드 복사 + 앱 열기
 * (또는 ACTION_SEND 공유)로 넘기는 화면입니다.
 * 슬롯별 지정(프리셋 4개 + "+ 추가"로 만든 슬롯)과 답변 읽어주기 설정을 다룹니다.
 **************************************************************************/

package org.teslasoft.assistant.ui.activities

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.FragmentActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.switchmaterial.SwitchMaterial
import org.teslasoft.assistant.R
import org.teslasoft.assistant.ui.fragments.dialogs.AiTargetPickerSheet
import org.teslasoft.assistant.util.AiPostOffice
import org.teslasoft.assistant.util.VoiceTextCleaner

class AiPostOfficeActivity : FragmentActivity() {

    private val slotStatus = HashMap<String, TextView>()
    private val slotClear = HashMap<String, TextView>()
    private val slotNick = HashMap<String, TextView>()
    private var messageInput: EditText? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            enableEdgeToEdge()
        }
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ai_post_office)
        applyWindowInsets(findViewById(R.id.root))

        findViewById<ImageButton>(R.id.btn_back)?.setOnClickListener { finish() }
        messageInput = findViewById(R.id.et_ai_message)

        val tileIds = intArrayOf(R.id.tile_preset_1, R.id.tile_preset_2, R.id.tile_preset_3, R.id.tile_preset_4)
        val titleIds = intArrayOf(R.id.preset_title_1, R.id.preset_title_2, R.id.preset_title_3, R.id.preset_title_4)
        val statusIds = intArrayOf(R.id.preset_status_1, R.id.preset_status_2, R.id.preset_status_3, R.id.preset_status_4)
        val clearIds = intArrayOf(R.id.preset_clear_1, R.id.preset_clear_2, R.id.preset_clear_3, R.id.preset_clear_4)
        val nickIds = intArrayOf(R.id.preset_nick_1, R.id.preset_nick_2, R.id.preset_nick_3, R.id.preset_nick_4)

        val presets = AiPostOffice.presets()
        for (index in presets.indices) {
            if (index >= tileIds.size) break
            val preset = presets[index]
            val tile = findViewById<LinearLayout>(tileIds[index])
            val title = findViewById<TextView>(titleIds[index])
            val status = findViewById<TextView>(statusIds[index])
            val clear = findViewById<TextView>(clearIds[index])
            val nick = findViewById<TextView>(nickIds[index])

            title?.text = getString(preset.labelRes)
            if (tile != null) {
                tile.setOnClickListener { onPresetClicked(preset) }
            }
            if (status != null) slotStatus[preset.id] = status
            if (nick != null) {
                slotNick[preset.id] = nick
                nick.setOnClickListener { showNicknameDialog(preset.id) }
            }
            if (clear != null) {
                slotClear[preset.id] = clear
                clear.setOnClickListener {
                    AiPostOffice.clearDesignated(this, preset.id)
                    Toast.makeText(this, getString(R.string.ai_post_cleared), Toast.LENGTH_SHORT).show()
                    refreshState()
                }
            }
        }

        // "+ AI 앱 추가" — 설치된 앱 목록에서 골라 새 슬롯으로 추가
        findViewById<MaterialButton>(R.id.btn_pick_installed)?.setOnClickListener {
            showInstalledAppsPicker(null)
        }

        findViewById<MaterialButton>(R.id.btn_manual_package)?.setOnClickListener {
            showManualPackageDialog(null)
        }

        findViewById<MaterialButton>(R.id.btn_clear_designation)?.setOnClickListener {
            AiPostOffice.clearDesignated(this)
            Toast.makeText(this, getString(R.string.ai_post_cleared), Toast.LENGTH_SHORT).show()
            refreshState()
        }

        val modeGroup = findViewById<RadioGroup>(R.id.rg_ai_mode)
        modeGroup?.check(
            if (AiPostOffice.getMode(this) == AiPostOffice.MODE_SHARE) R.id.rb_mode_share else R.id.rb_mode_launch
        )
        modeGroup?.setOnCheckedChangeListener { _, checkedId ->
            AiPostOffice.setMode(
                this,
                if (checkedId == R.id.rb_mode_share) AiPostOffice.MODE_SHARE else AiPostOffice.MODE_LAUNCH
            )
        }

        findViewById<MaterialButton>(R.id.btn_send_ai)?.setOnClickListener {
            handleSendClicked()
        }

        findViewById<MaterialButton>(R.id.btn_open_only)?.setOnClickListener {
            handleOpenOnlyClicked()
        }

        setupReplyReaderSection()
    }

    private fun setupReplyReaderSection() {
        val swReader = findViewById<SwitchMaterial>(R.id.sw_reply_reader)
        val swReturn = findViewById<SwitchMaterial>(R.id.sw_return_after_read)

        swReader?.setOnCheckedChangeListener { _, isChecked ->
            AiPostOffice.setReplyReaderEnabled(this, isChecked)
            refreshReplyReaderState()
        }
        swReturn?.setOnCheckedChangeListener { _, isChecked ->
            AiPostOffice.setReturnAfterReadEnabled(this, isChecked)
        }
        findViewById<MaterialButton>(R.id.btn_accessibility_settings)?.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, getString(R.string.ai_post_accessibility_settings_failed), Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshState()
        refreshReplyReaderState()
    }

    private fun handleSendClicked() {
        // 메인 화면과 같은 규칙으로 보내기 직전에 말버릇·중복어 정리와 교정 사전을 적용합니다.
        val input = messageInput
        val raw = input?.text?.toString().orEmpty()
        val text = VoiceTextCleaner.clean(
            raw = raw,
            cleanFillers = VoiceTextCleaner.isFillerCleanEnabled(this),
            applyDict = true,
            context = this
        )
        if (input != null && text != raw) {
            input.setText(text)
            input.setSelection(text.length)
        }
        val result = AiPostOffice.send(this, text)
        if (result.needsChoice) {
            AiTargetPickerSheet.show(this, AiPostOffice.getAllDesignated(this), AiPostOffice.getLastSlot(this)) { chosen ->
                handleResult(AiPostOffice.sendTo(this, chosen, text))
            }
        } else {
            handleResult(result)
        }
    }

    private fun handleOpenOnlyClicked() {
        val all = AiPostOffice.getAllDesignated(this)
        if (all.size >= 2) {
            AiTargetPickerSheet.show(this, all, AiPostOffice.getLastSlot(this)) { chosen ->
                handleResult(AiPostOffice.openApp(this, chosen))
            }
        } else {
            handleResult(AiPostOffice.openDesignated(this))
        }
    }

    private fun handleResult(result: AiPostOffice.SendResult) {
        if (result.message.isNotEmpty()) {
            Toast.makeText(
                this,
                result.message,
                if (result.launched) Toast.LENGTH_SHORT else Toast.LENGTH_LONG
            ).show()
        }
        refreshState()
    }

    private fun onPresetClicked(preset: AiPostOffice.Preset) {
        val current = AiPostOffice.getDesignatedForSlot(this, preset.id)
        val candidate = AiPostOffice.findPresetPackage(this, preset)
        if (current == null && candidate != null) {
            val label = AiPostOffice.appLabel(this, candidate) ?: getString(preset.labelRes)
            AiPostOffice.setDesignated(this, preset.id, candidate, label)
            Toast.makeText(this, getString(R.string.ai_post_package_saved, label), Toast.LENGTH_SHORT).show()
            refreshState()
        } else {
            showInstalledAppsPicker(preset.id)
        }
    }

    private fun refreshState() {
        val summaryView = findViewById<TextView>(R.id.tv_designated)
        summaryView?.text = AiPostOffice.summaryText(this)

        for (preset in AiPostOffice.presets()) {
            val status = slotStatus[preset.id] ?: continue
            val current = AiPostOffice.getDesignatedForSlot(this, preset.id)
            val candidate = AiPostOffice.findPresetPackage(this, preset)
            status.text = when {
                current != null && !AiPostOffice.isLaunchable(this, current.packageName) ->
                    getString(R.string.ai_post_status_uninstalled_fmt, current.label, current.packageName)
                current != null ->
                    getString(R.string.ai_post_status_designated_fmt, current.label, current.packageName)
                candidate != null -> getString(
                    R.string.ai_post_status_candidate_fmt,
                    AiPostOffice.appLabel(this, candidate) ?: candidate,
                    candidate
                )
                else -> getString(R.string.ai_post_status_none)
            }
            slotClear[preset.id]?.visibility = if (current != null) View.VISIBLE else View.GONE
            val nickView = slotNick[preset.id]
            if (nickView != null) {
                nickView.visibility = if (current != null) View.VISIBLE else View.GONE
                nickView.text = if (current != null && current.nickname.isNotEmpty()) {
                    getString(R.string.ai_post_nickname_fmt, current.nickname)
                } else {
                    getString(R.string.ai_post_nickname)
                }
            }
        }

        refreshExtraSlots()
    }

    /** Shows user-added slots (and the legacy custom slot, if any) below the presets. */
    private fun refreshExtraSlots() {
        val container = findViewById<LinearLayout>(R.id.extra_slot_container) ?: return
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (designated in AiPostOffice.getAllDesignated(this)) {
            if (AiPostOffice.isPresetSlot(designated.slot)) continue
            val row = inflater.inflate(R.layout.view_ai_slot_item, container, false)
            val labelView = row.findViewById<TextView>(R.id.ai_slot_label)
            val pkgView = row.findViewById<TextView>(R.id.ai_slot_package)
            val rename = row.findViewById<TextView>(R.id.ai_slot_rename)
            val nickname = row.findViewById<TextView>(R.id.ai_slot_nickname)
            val clear = row.findViewById<TextView>(R.id.ai_slot_clear)

            labelView.text = if (AiPostOffice.isLaunchable(this, designated.packageName)) {
                designated.label
            } else {
                getString(R.string.ai_post_slot_uninstalled_fmt, designated.label)
            }
            pkgView.text = designated.packageName
            row.setOnClickListener { showInstalledAppsPicker(designated.slot) }
            rename.setOnClickListener { showRenameDialog(designated.slot, designated.label) }
            nickname.text = if (designated.nickname.isNotEmpty()) {
                getString(R.string.ai_post_nickname_fmt, designated.nickname)
            } else {
                getString(R.string.ai_post_nickname)
            }
            nickname.setOnClickListener { showNicknameDialog(designated.slot) }
            clear.setOnClickListener {
                AiPostOffice.clearDesignated(this, designated.slot)
                Toast.makeText(this, getString(R.string.ai_post_slot_removed, designated.label), Toast.LENGTH_SHORT).show()
                refreshState()
            }
            container.addView(row)
        }
    }

    private fun showRenameDialog(slotId: String, currentLabel: String) {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.setText(currentLabel)
        input.setSingleLine(true)

        val container = FrameLayout(this)
        val density = resources.displayMetrics.density
        val margin = (24 * density).toInt()
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.setMargins(margin, (8 * density).toInt(), margin, 0)
        container.addView(input, params)

        MaterialAlertDialogBuilder(this, R.style.App_MaterialAlertDialog)
            .setTitle(R.string.ai_post_rename_slot_title)
            .setView(container)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val newLabel = input.text.toString().trim()
                if (newLabel.isNotEmpty()) {
                    AiPostOffice.renameSlot(this, slotId, newLabel)
                    refreshState()
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    /** Lets the user type the voice nickname for a slot (duplicate names rejected). */
    private fun showNicknameDialog(slotId: String) {
        val current = AiPostOffice.getDesignatedForSlot(this, slotId) ?: return
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT
        input.hint = getString(R.string.ai_post_nickname_hint)
        input.setText(current.nickname)
        input.setSingleLine(true)
        input.setSelection(input.text.length)

        val container = FrameLayout(this)
        val density = resources.displayMetrics.density
        val margin = (24 * density).toInt()
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.setMargins(margin, (8 * density).toInt(), margin, 0)
        container.addView(input, params)

        MaterialAlertDialogBuilder(this, R.style.App_MaterialAlertDialog)
            .setTitle(R.string.ai_post_nickname_title)
            .setView(container)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val nickname = input.text.toString().trim()
                if (AiPostOffice.setNickname(this, slotId, nickname)) {
                    if (nickname.isNotEmpty()) {
                        Toast.makeText(
                            this,
                            getString(R.string.ai_post_nickname_saved, nickname),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    refreshState()
                } else {
                    Toast.makeText(
                        this,
                        getString(R.string.ai_post_nickname_duplicate),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    /**
     * Shows the installed-app picker. When [slotId] is null the chosen app is saved as a new
     * user-added slot; otherwise it replaces the app of that slot.
     */
    private fun showInstalledAppsPicker(slotId: String?) {
        val apps = AiPostOffice.listLaunchableApps(this)
        if (apps.isEmpty()) {
            Toast.makeText(this, getString(R.string.ai_post_no_apps), Toast.LENGTH_SHORT).show()
            return
        }

        val adapter = AppListAdapter(this, apps)
        val title = if (slotId == null) {
            getString(R.string.ai_post_add_app_title)
        } else {
            getString(R.string.ai_post_package_pick_title)
        }

        MaterialAlertDialogBuilder(this, R.style.App_MaterialAlertDialog)
            .setTitle(title)
            .setAdapter(adapter) { dialog, which ->
                if (which >= 0 && which < apps.size) {
                    val app = apps[which]
                    if (slotId == null) {
                        AiPostOffice.addExtraSlot(this, app.packageName, app.label)
                    } else {
                        AiPostOffice.setDesignated(this, slotId, app.packageName, app.label)
                    }
                    Toast.makeText(this, getString(R.string.ai_post_package_saved, app.label), Toast.LENGTH_SHORT).show()
                    refreshState()
                }
                dialog.dismiss()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun showManualPackageDialog(slotId: String?) {
        val input = EditText(this)
        input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        input.hint = getString(R.string.ai_post_package_manual_hint)
        input.setSingleLine(true)

        val container = FrameLayout(this)
        val density = resources.displayMetrics.density
        val margin = (24 * density).toInt()
        val params = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        params.setMargins(margin, (8 * density).toInt(), margin, 0)
        container.addView(input, params)

        MaterialAlertDialogBuilder(this, R.style.App_MaterialAlertDialog)
            .setTitle(R.string.ai_post_package_manual_title)
            .setView(container)
            .setPositiveButton(R.string.btn_save) { _, _ ->
                val pkg = input.text.toString().trim()
                if (pkg.isEmpty() || !AiPostOffice.isLaunchable(this, pkg)) {
                    Toast.makeText(this, getString(R.string.ai_post_package_invalid), Toast.LENGTH_LONG).show()
                } else {
                    val label = AiPostOffice.appLabel(this, pkg) ?: pkg
                    if (slotId == null) {
                        AiPostOffice.addExtraSlot(this, pkg, label)
                    } else {
                        AiPostOffice.setDesignated(this, slotId, pkg, label)
                    }
                    Toast.makeText(this, getString(R.string.ai_post_package_saved, label), Toast.LENGTH_SHORT).show()
                    refreshState()
                }
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    private fun refreshReplyReaderState() {
        val swReader = findViewById<SwitchMaterial>(R.id.sw_reply_reader) ?: return
        val swReturn = findViewById<SwitchMaterial>(R.id.sw_return_after_read)
        val tvPermission = findViewById<TextView>(R.id.tv_reply_permission)
        val btnSettings = findViewById<MaterialButton>(R.id.btn_accessibility_settings)

        val readerOn = AiPostOffice.isReplyReaderEnabled(this)
        val returnOn = AiPostOffice.isReturnAfterReadEnabled(this)
        if (swReader.isChecked != readerOn) swReader.isChecked = readerOn
        if (swReturn != null && swReturn.isChecked != returnOn) swReturn.isChecked = returnOn
        if (swReturn != null) swReturn.isEnabled = readerOn

        if (!readerOn) {
            tvPermission?.visibility = View.GONE
            btnSettings?.visibility = View.GONE
            return
        }
        val granted = AiPostOffice.isReplyReaderServiceEnabled(this)
        tvPermission?.text = getString(
            if (granted) R.string.ai_post_reply_permission_granted else R.string.ai_post_reply_permission_missing
        )
        tvPermission?.visibility = View.VISIBLE
        btnSettings?.visibility = if (granted) View.GONE else View.VISIBLE
    }

    private fun applyWindowInsets(root: View) {
        // Below Android 11 the system already fits content inside the bars (adjustResize handles the keyboard).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    private class AppListAdapter(
        private val context: Context,
        private val apps: List<AiPostOffice.AppEntry>
    ) : BaseAdapter() {
        override fun getCount(): Int = apps.size

        override fun getItem(position: Int): Any = apps[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView
                ?: LayoutInflater.from(context).inflate(R.layout.view_ai_app_item, parent, false)
            val app = apps[position]
            view.findViewById<TextView>(R.id.ai_app_label)?.text = app.label
            view.findViewById<TextView>(R.id.ai_app_package)?.text = app.packageName
            return view
        }
    }
}
