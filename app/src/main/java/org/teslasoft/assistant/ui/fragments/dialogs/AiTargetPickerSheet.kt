/**************************************************************************
 * 음성우체부 (VoicePost) — 보낼 AI 앱 고르기 바텀시트
 *
 * 지정된 앱이 2개 이상일 때 전송 버튼을 누르면 이 바텀시트로 어느 앱으로 보낼지 고릅니다.
 * 마지막으로 사용한 슬롯을 ★ 표시로 기본 강조합니다.
 **************************************************************************/

package org.teslasoft.assistant.ui.fragments.dialogs

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.bottomsheet.BottomSheetDialog
import org.teslasoft.assistant.R
import org.teslasoft.assistant.util.AiPostOffice

object AiTargetPickerSheet {
    fun show(
        context: Context,
        targets: List<AiPostOffice.Designated>,
        lastSlot: String?,
        onSelected: (AiPostOffice.Designated) -> Unit
    ) {
        if (targets.isEmpty()) return
        val fallback = targets.firstOrNull { it.slot == lastSlot } ?: targets.first()
        val activity = findActivity(context)
        if (activity == null) {
            onSelected(fallback)
            return
        }
        try {
            val dialog = BottomSheetDialog(activity, R.style.ThemeOverlay_App_BottomSheetDialog)
            val content = LayoutInflater.from(activity).inflate(R.layout.sheet_ai_target_picker, null)
            val options = content.findViewById<LinearLayout>(R.id.sheet_options)
            val inflater = LayoutInflater.from(activity)
            for (target in targets) {
                val row = inflater.inflate(R.layout.view_ai_app_item, options, false)
                row.setBackgroundResource(R.drawable.btn_accent_tonal_selector_v6)
                row.isClickable = true
                row.isFocusable = true
                val isRecent = target.slot == fallback.slot
                val labelView = row.findViewById<TextView>(R.id.ai_app_label)
                val pkgView = row.findViewById<TextView>(R.id.ai_app_package)
                labelView.text = if (isRecent) {
                    activity.getString(R.string.ai_post_target_recent_label_fmt, target.label)
                } else {
                    target.label
                }
                pkgView.text = target.packageName
                row.setOnClickListener {
                    try {
                        dialog.dismiss()
                    } catch (_: Exception) {
                        // ignore
                    }
                    onSelected(target)
                }
                options.addView(row)
            }
            dialog.setContentView(content)
            dialog.show()
        } catch (_: Exception) {
            onSelected(fallback)
        }
    }

    private fun findActivity(context: Context?): Activity? {
        var current = context
        while (current != null) {
            if (current is Activity) return current
            current = if (current is ContextWrapper) current.baseContext else null
        }
        return null
    }
}
