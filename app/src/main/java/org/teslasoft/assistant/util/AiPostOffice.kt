/**************************************************************************
 * 음성우체부 (VoicePost) — AI 앱 우체국 (Designated AI app opener)
 *
 * 음성 인식·입력으로 만든 문장을 사용자가 지정한 AI 앱(자원/자투/자쓰리/코파일럿 등)으로
 * 넘겨주는 도우미입니다.
 *  1) 지정한 앱을 PackageManager.getLaunchIntentForPackage() 로 열기
 *     (이때 내용은 시스템 클립보드에 민감 정보로 표시해 복사)
 *  2) 선택한 경우 ACTION_SEND 공유 인텐트로 직접 보내기 (클립보드에 남기지 않음)
 *
 * 슬롯별 지정은 SharedPreferences("ai_post_office")에
 * slot_pkg_<slotId> / slot_label_<slotId> 로 저장됩니다. 프리셋 4개(자원·자투·자쓰리·코파일럿)와
 * 사용자가 "+ 추가"로 만든 슬롯(extra_...)을 동시에 여러 개 지정해 둘 수 있습니다.
 * 이전 버전의 단일 슬롯 키(slot/package/label)는 한 번만 마이그레이션합니다.
 **************************************************************************/

package org.teslasoft.assistant.util

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.content.edit
import org.teslasoft.assistant.R
import org.teslasoft.assistant.service.AiReplyReaderService
import java.util.Locale

object AiPostOffice {
    private const val PREFS_NAME = "ai_post_office"
    private const val KEY_SLOT = "slot" // legacy single-slot key
    private const val KEY_PACKAGE = "package" // legacy single-slot key
    private const val KEY_LABEL = "label" // legacy single-slot key
    private const val KEY_MIGRATED = "migrated_v2"
    private const val KEY_LAST_SLOT = "last_slot"
    private const val KEY_EXTRA_SLOTS = "extra_slots"
    private const val KEY_MODE = "mode"
    private const val KEY_REPLY_READER = "reply_reader_enabled"
    private const val KEY_RETURN_AFTER_READ = "return_after_read"
    private const val KEY_CONTINUOUS_MODE = "continuous_mode"
    private const val SLOT_KEY_PREFIX = "slot_pkg_"
    private const val LABEL_KEY_PREFIX = "slot_label_"
    private const val NICK_KEY_PREFIX = "slot_nick_"
    private const val EXTRA_SLOT_PREFIX = "extra_"

    const val MODE_LAUNCH = "launch"
    const val MODE_SHARE = "share"

    const val SLOT_JAYWON = "jaywon"
    const val SLOT_JATU = "jatu"
    const val SLOT_JASRI = "jasri"
    const val SLOT_COPILOT = "copilot"
    const val SLOT_CUSTOM = "custom"

    /**
     * A quick preset shown in the AI App Post Office screen.
     * [candidates] are known package names tried first; when none is installed the
     * screen falls back to the installed-app picker so the user can choose the app.
     */
    data class Preset(val id: String, val labelRes: Int, val candidates: List<String>)

    data class AppEntry(val label: String, val packageName: String)

    data class Designated(
        val slot: String,
        val packageName: String,
        val label: String,
        val nickname: String = ""
    ) {
        /** Name the user calls this AI by voice (nickname first, app label fallback). */
        val callName: String get() = nickname.ifEmpty { label }
    }

    data class SendResult(
        val launched: Boolean,
        val needsSetup: Boolean,
        val message: String,
        val needsChoice: Boolean = false
    )

    private val presetList: List<Preset> = listOf(
        // 자원 (뮤즈/메타 AI): Meta AI — Google Play id=com.facebook.stella (확인 2026-12-19)
        Preset(SLOT_JAYWON, R.string.ai_post_preset_1, listOf("com.facebook.stella")),
        // 자투 (피클): 패키지명 미확인 — 설치된 앱에서 사용자가 직접 선택
        Preset(SLOT_JATU, R.string.ai_post_preset_2, emptyList()),
        // 자쓰리 (네이버/버드): 네이버 앱 (CLOVA X 단독 앱은 2026-04 종료, AI 브리핑은 네이버 앱 안에 있음)
        Preset(SLOT_JASRI, R.string.ai_post_preset_3, listOf("com.nhn.android.search")),
        // 코파일럿 (마이크로소프트): Microsoft Copilot / Microsoft 365 Copilot
        Preset(SLOT_COPILOT, R.string.ai_post_preset_4, listOf("com.microsoft.copilot", "com.microsoft.office.officehubrow"))
    )

    fun presets(): List<Preset> = presetList

    fun isPresetSlot(slot: String): Boolean = presetList.any { it.id == slot }

    private fun prefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private fun pkgKey(slot: String): String = SLOT_KEY_PREFIX + slot

    private fun labelKey(slot: String): String = LABEL_KEY_PREFIX + slot

    private fun nickKey(slot: String): String = NICK_KEY_PREFIX + slot

    /** Normalizes a nickname/label for voice matching: no spaces or punctuation. */
    fun normalizeCallName(name: String): String {
        return name.lowercase(Locale.KOREAN)
            .replace(Regex("[\\s.!?~…。,，'\"“”‘’]"), "")
    }

    /**
     * Moves the legacy single-slot keys (slot/package/label) into the per-slot keys once,
     * then removes the legacy keys. Existing per-slot values are never overwritten.
     */
    @Synchronized
    private fun migrateIfNeeded(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_MIGRATED, false)) return
        p.edit {
            val legacyPkg = p.getString(KEY_PACKAGE, "").orEmpty()
            if (legacyPkg.isNotEmpty()) {
                val legacySlot = p.getString(KEY_SLOT, SLOT_CUSTOM).orEmpty().ifEmpty { SLOT_CUSTOM }
                val legacyLabel = p.getString(KEY_LABEL, "").orEmpty()
                if (p.getString(pkgKey(legacySlot), "").orEmpty().isEmpty()) {
                    putString(pkgKey(legacySlot), legacyPkg)
                    putString(labelKey(legacySlot), legacyLabel)
                    if (isPresetSlot(legacySlot) || legacySlot == SLOT_CUSTOM) {
                        putString(KEY_LAST_SLOT, legacySlot)
                    } else {
                        val extras = ArrayList<String>(extraSlotIdsUnlocked(p))
                        if (!extras.contains(legacySlot)) {
                            extras.add(legacySlot)
                            putString(KEY_EXTRA_SLOTS, extras.joinToString("\n"))
                        }
                        putString(KEY_LAST_SLOT, legacySlot)
                    }
                }
            }
            remove(KEY_SLOT)
            remove(KEY_PACKAGE)
            remove(KEY_LABEL)
            putBoolean(KEY_MIGRATED, true)
        }
    }

    private fun extraSlotIdsUnlocked(p: SharedPreferences): List<String> {
        val raw = p.getString(KEY_EXTRA_SLOTS, "").orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.split('\n').filter { it.isNotEmpty() && it != SLOT_CUSTOM && !isPresetSlot(it) }
    }

    fun getExtraSlotIds(context: Context): List<String> {
        migrateIfNeeded(context)
        val p = prefs(context)
        val result = ArrayList<String>()
        for (slot in extraSlotIdsUnlocked(p)) {
            if (!p.getString(pkgKey(slot), "").orEmpty().isEmpty()) result.add(slot)
        }
        return result
    }

    /** All slot ids in display order: presets, then custom (if any), then user-added extras. */
    private fun allSlotIdsUnlocked(p: SharedPreferences): List<String> {
        val order = ArrayList<String>()
        for (preset in presetList) order.add(preset.id)
        order.add(SLOT_CUSTOM)
        for (slot in extraSlotIdsUnlocked(p)) {
            if (!order.contains(slot)) order.add(slot)
        }
        return order
    }

    fun getAllDesignated(context: Context): List<Designated> {
        migrateIfNeeded(context)
        val p = prefs(context)
        val result = ArrayList<Designated>()
        for (slot in allSlotIdsUnlocked(p)) {
            val pkg = p.getString(pkgKey(slot), "").orEmpty()
            if (pkg.isEmpty()) continue
            val label = p.getString(labelKey(slot), "").orEmpty().ifEmpty { appLabel(context, pkg) ?: pkg }
            val nickname = p.getString(nickKey(slot), "").orEmpty()
            result.add(Designated(slot, pkg, label, nickname))
        }
        return result
    }

    fun getDesignatedPackages(context: Context): List<String> {
        val list = ArrayList<String>()
        for (d in getAllDesignated(context)) {
            if (!list.contains(d.packageName)) list.add(d.packageName)
        }
        return list
    }

    fun getDesignatedForSlot(context: Context, slot: String): Designated? {
        migrateIfNeeded(context)
        val p = prefs(context)
        val pkg = p.getString(pkgKey(slot), "").orEmpty()
        if (pkg.isEmpty()) return null
        val label = p.getString(labelKey(slot), "").orEmpty().ifEmpty { appLabel(context, pkg) ?: pkg }
        val nickname = p.getString(nickKey(slot), "").orEmpty()
        return Designated(slot, pkg, label, nickname)
    }

    /** The most recently used designation (or the first one), kept for existing callers. */
    fun getDesignated(context: Context): Designated? {
        val all = getAllDesignated(context)
        if (all.isEmpty()) return null
        val last = getLastSlot(context)
        return all.firstOrNull { it.slot == last } ?: all.first()
    }

    fun getLastSlot(context: Context): String? {
        migrateIfNeeded(context)
        val value = prefs(context).getString(KEY_LAST_SLOT, "").orEmpty()
        return if (value.isEmpty()) null else value
    }

    fun markUsed(context: Context, slot: String) {
        migrateIfNeeded(context)
        prefs(context).edit { putString(KEY_LAST_SLOT, slot) }
    }

    fun setDesignated(context: Context, slot: String, packageName: String, label: String) {
        migrateIfNeeded(context)
        val p = prefs(context)
        val isExtra = !isPresetSlot(slot) && slot != SLOT_CUSTOM
        val existingExtras = if (isExtra) extraSlotIdsUnlocked(p) else emptyList()
        p.edit {
            putString(pkgKey(slot), packageName)
            putString(labelKey(slot), label)
            putString(KEY_LAST_SLOT, slot)
            if (isExtra && !existingExtras.contains(slot)) {
                val newList = ArrayList(existingExtras)
                newList.add(slot)
                putString(KEY_EXTRA_SLOTS, newList.joinToString("\n"))
            }
        }
    }

    /** Creates a new user-added slot ("extra_...") for [packageName] and returns its slot id. */
    fun addExtraSlot(context: Context, packageName: String, label: String): String {
        migrateIfNeeded(context)
        val p = prefs(context)
        var id = EXTRA_SLOT_PREFIX + System.currentTimeMillis().toString()
        var guard = 0
        while (p.getString(pkgKey(id), "").orEmpty().isNotEmpty() && guard < 100) {
            guard++
            id = EXTRA_SLOT_PREFIX + (System.currentTimeMillis() + guard).toString()
        }
        setDesignated(context, id, packageName, label)
        return id
    }

    fun renameSlot(context: Context, slot: String, label: String) {
        migrateIfNeeded(context)
        val p = prefs(context)
        if (p.getString(pkgKey(slot), "").orEmpty().isEmpty()) return
        p.edit { putString(labelKey(slot), label) }
    }

    /**
     * Saves the user-entered voice nickname for a slot. Returns false when another
     * slot already uses the same nickname (normalized), so voice routing never
     * has two AIs answering to one name. Blank clears the nickname.
     */
    fun setNickname(context: Context, slot: String, nickname: String): Boolean {
        migrateIfNeeded(context)
        val clean = nickname.trim()
        if (clean.isNotEmpty()) {
            val norm = normalizeCallName(clean)
            val duplicate = getAllDesignated(context).any {
                it.slot != slot && it.nickname.isNotEmpty() &&
                    normalizeCallName(it.nickname) == norm
            }
            if (duplicate) return false
        }
        prefs(context).edit {
            if (clean.isEmpty()) remove(nickKey(slot)) else putString(nickKey(slot), clean)
        }
        return true
    }

    /** Finds a designated AI by spoken nickname (or app label) in [spoken].
     *  STT 변형(자기야/자기 야/자기가/자기)과 부분·유사 발음도 후보로 본다. */
    fun findByCallName(context: Context, spoken: String): Designated? {
        val norm = normalizeCallName(spoken)
        if (norm.isEmpty()) return null
        val all = getAllDesignated(context)
        if (all.isEmpty()) return null

        // 1) 정확 일치 (애칭 → 라벨)
        all.firstOrNull { it.nickname.isNotEmpty() && normalizeCallName(it.nickname) == norm }
            ?.let { return it }
        all.firstOrNull { normalizeCallName(it.label) == norm }?.let { return it }

        // 2) 발화에 애칭/라벨이 포함
        all.filter {
            it.nickname.isNotEmpty() && norm.contains(normalizeCallName(it.nickname))
        }.maxByOrNull { normalizeCallName(it.nickname).length }
            ?.let { return it }
        all.filter {
            val labelNorm = normalizeCallName(it.label)
            labelNorm.length >= 2 && norm.contains(labelNorm)
        }.maxByOrNull { normalizeCallName(it.label).length }
            ?.let { return it }

        // 3) 애칭/라벨이 발화의 앞부분(부분 인식)과 일치
        all.filter {
            val n = normalizeCallName(it.nickname)
            n.isNotEmpty() && (norm.startsWith(n) || n.startsWith(norm))
        }.maxByOrNull { normalizeCallName(it.nickname).length }
            ?.let { return it }

        // 4) STT 흔한 꼬리 제거 후 재비교 (야/아/이/가/는/을/를/한테/에게)
        val stripped = stripSpokenParticles(norm)
        if (stripped.isNotEmpty() && stripped != norm) {
            all.firstOrNull { it.nickname.isNotEmpty() && normalizeCallName(it.nickname) == stripped }
                ?.let { return it }
            all.firstOrNull { normalizeCallName(it.label) == stripped }?.let { return it }
            all.filter {
                val n = normalizeCallName(it.nickname)
                n.isNotEmpty() && (stripped.contains(n) || n.contains(stripped) ||
                    stripped.startsWith(n) || n.startsWith(stripped))
            }.maxByOrNull { normalizeCallName(it.nickname).length }
                ?.let { return it }
        }

        // 5) 유사 발음: 편집 거리(짧은 애칭 기준 1~2)
        return all.mapNotNull { d ->
            val candidates = listOf(d.nickname, d.label).filter { it.isNotBlank() }
            val best = candidates.minOfOrNull { editDistance(normalizeCallName(it), stripped.ifEmpty { norm }) }
                ?: return@mapNotNull null
            val nameLen = candidates.maxOf { normalizeCallName(it).length }.coerceAtLeast(1)
            val maxDist = if (nameLen <= 2) 1 else 2
            if (best <= maxDist) d to best else null
        }.minByOrNull { it.second }?.first
    }

    /** 조사·호칭 꼬리를 걷어 STT 변형을 맞춘다. */
    private fun stripSpokenParticles(norm: String): String {
        var s = norm
        val tails = listOf(
            "한테요", "한테", "에게요", "에게", "으로요", "으로", "로요", "로",
            "이요", "예요", "에요", "야요", "아요", "어요",
            "이요", "야", "아", "이", "가", "는", "은", "을", "를", "요"
        )
        var changed = true
        while (changed && s.length >= 2) {
            changed = false
            for (t in tails) {
                if (s.endsWith(t) && s.length > t.length) {
                    s = s.removeSuffix(t)
                    changed = true
                    break
                }
            }
        }
        return s
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        if (kotlin.math.abs(a.length - b.length) > 2) return 99
        val m = a.length
        val n = b.length
        var prev = IntArray(n + 1) { it }
        var curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(prev[j] + 1, curr[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[n]
    }

    fun clearDesignated(context: Context, slot: String) {
        migrateIfNeeded(context)
        val p = prefs(context)
        val wasLast = p.getString(KEY_LAST_SLOT, "").orEmpty() == slot
        val extraIds = ArrayList(extraSlotIdsUnlocked(p))
        p.edit {
            remove(pkgKey(slot))
            remove(labelKey(slot))
            remove(nickKey(slot))
            if (extraIds.contains(slot)) {
                extraIds.remove(slot)
                putString(KEY_EXTRA_SLOTS, extraIds.joinToString("\n"))
            }
            if (wasLast) remove(KEY_LAST_SLOT)
        }
        if (wasLast) {
            val remaining = getAllDesignated(context).firstOrNull()
            if (remaining != null) markUsed(context, remaining.slot)
        }
    }

    /** Clears every slot (all designations). */
    fun clearDesignated(context: Context) {
        migrateIfNeeded(context)
        val p = prefs(context)
        val slots = allSlotIdsUnlocked(p)
        p.edit {
            remove(KEY_SLOT)
            remove(KEY_PACKAGE)
            remove(KEY_LABEL)
            remove(KEY_LAST_SLOT)
            remove(KEY_EXTRA_SLOTS)
            for (slot in slots) {
                remove(pkgKey(slot))
                remove(labelKey(slot))
                remove(nickKey(slot))
            }
        }
    }

    fun getMode(context: Context): String {
        return prefs(context).getString(KEY_MODE, MODE_LAUNCH) ?: MODE_LAUNCH
    }

    fun setMode(context: Context, mode: String) {
        prefs(context).edit { putString(KEY_MODE, mode) }
    }

    fun isReplyReaderEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_REPLY_READER, true)
    }

    fun setReplyReaderEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_REPLY_READER, enabled) }
        if (!enabled) AiReplyReader.clear()
    }

    fun isReturnAfterReadEnabled(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_RETURN_AFTER_READ, true)
    }

    fun setReturnAfterReadEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_RETURN_AFTER_READ, enabled) }
    }

    fun setContinuousMode(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_CONTINUOUS_MODE, enabled) }
        AiReplyReader.setContinuousMode(enabled)
    }

    fun isContinuousMode(context: Context): Boolean {
        return AiReplyReader.isContinuousMode() ||
            prefs(context).getBoolean(KEY_CONTINUOUS_MODE, false)
    }

    /** Returns true when the user turned on the reply reader service in system Accessibility settings. */
    fun isReplyReaderServiceEnabled(context: Context): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
                val enabled = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                var found = false
                for (info in enabled) {
                    val serviceInfo = info.resolveInfo?.serviceInfo ?: continue
                    if (serviceInfo.packageName == context.packageName &&
                        serviceInfo.name == AiReplyReaderService::class.java.name
                    ) {
                        found = true
                        break
                    }
                }
                found
            } else {
                val setting = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
                val component = ComponentName(context, AiReplyReaderService::class.java)
                val flat = component.flattenToString()
                val shortFlat = component.flattenToShortString()
                var found = false
                for (item in setting.split(':')) {
                    if (item.equals(flat, ignoreCase = true) || item.equals(shortFlat, ignoreCase = true)) {
                        found = true
                        break
                    }
                }
                found
            }
        } catch (_: Exception) {
            false
        }
    }

    fun isLaunchable(context: Context, packageName: String): Boolean {
        if (packageName.isEmpty()) return false
        return try {
            context.packageManager.getLaunchIntentForPackage(packageName) != null
        } catch (_: Exception) {
            false
        }
    }

    fun appLabel(context: Context, packageName: String): String? {
        return try {
            val pm = context.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (_: Exception) {
            null
        }
    }

    fun findPresetPackage(context: Context, preset: Preset): String? {
        return preset.candidates.firstOrNull { isLaunchable(context, it) }
    }

    fun listLaunchableApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved: List<ResolveInfo> = try {
            pm.queryIntentActivities(intent, 0)
        } catch (_: Exception) {
            emptyList()
        }

        val ownPackage = context.packageName
        val seen = HashSet<String>()
        val list = ArrayList<AppEntry>()

        for (info in resolved) {
            val activityInfo = info.activityInfo ?: continue
            val pkg = activityInfo.packageName ?: continue
            if (pkg == ownPackage || seen.contains(pkg)) continue
            seen.add(pkg)

            val label = try {
                info.loadLabel(pm)?.toString() ?: pkg
            } catch (_: Exception) {
                pkg
            }

            list.add(AppEntry(label, pkg))
        }

        return list.sortedBy { it.label.lowercase(Locale.KOREAN) }
    }

    fun copyToClipboard(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        val clip = ClipData.newPlainText("음성우체부", text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Mark the clip as sensitive so Android 13+ does not preview it in the clipboard overlay.
            clip.description.extras = PersistableBundle().apply {
                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
            }
        }
        clipboard.setPrimaryClip(clip)
    }

    /** Opens the designated app directly with getLaunchIntentForPackage(). */
    fun launchApp(context: Context, packageName: String): Boolean {
        val launchIntent = try {
            context.packageManager.getLaunchIntentForPackage(packageName)
        } catch (_: Exception) {
            null
        } ?: return false

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        return try {
            context.startActivity(launchIntent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Sends [text] with ACTION_SEND. When [packageName] is given the intent is addressed
     * to that app first; if the app does not accept text shares, the system share sheet
     * is shown instead.
     */
    fun shareText(context: Context, packageName: String?, text: String): Boolean {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }

        if (!packageName.isNullOrEmpty()) {
            try {
                val targeted = Intent(send).setPackage(packageName)
                if (context !is Activity) targeted.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(targeted)
                return true
            } catch (_: ActivityNotFoundException) {
                // fall through to the share sheet
            } catch (_: SecurityException) {
                // fall through to the share sheet
            } catch (_: Exception) {
                // fall through to the share sheet
            }
        }

        return try {
            val chooser = Intent.createChooser(send, context.getString(R.string.ai_post_share_chooser_title))
            if (context !is Activity) chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(chooser)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Opens one specific designated app without sending any text. */
    fun openApp(context: Context, designated: Designated): SendResult {
        if (!launchApp(context, designated.packageName)) {
            return SendResult(false, true, context.getString(R.string.ai_post_launch_failed, designated.label))
        }
        markUsed(context, designated.slot)
        return SendResult(true, false, context.getString(R.string.ai_post_opening, designated.label))
    }

    /** Opens the most recently used designated app without sending any text. */
    fun openDesignated(context: Context): SendResult {
        val designated = getDesignated(context)
            ?: return SendResult(false, true, context.getString(R.string.ai_post_no_designated))
        return openApp(context, designated)
    }

    /**
     * Entry point kept for existing callers. With one designation it sends straight away;
     * with two or more it returns [SendResult.needsChoice] so the caller can show the
     * app picker bottom sheet and then call [sendTo].
     */
    fun send(context: Context, text: String): SendResult {
        val all = getAllDesignated(context)
        if (all.isEmpty()) {
            return SendResult(false, true, context.getString(R.string.ai_post_no_designated))
        }
        if (all.size >= 2) {
            return SendResult(false, false, "", needsChoice = true)
        }
        return sendTo(context, all[0], text)
    }

    /**
     * Launch mode: copies [text] to the clipboard (marked sensitive) and opens [designated]
     * app. Share mode: sends it directly with ACTION_SEND without putting it on the clipboard.
     * With blank text it simply opens the app. On success the reply reader starts waiting
     * for that app's answer.
     */
    fun sendTo(context: Context, designated: Designated, text: String): SendResult {
        if (!isLaunchable(context, designated.packageName)) {
            return SendResult(false, true, context.getString(R.string.ai_post_launch_failed, designated.label))
        }

        val clean = text.trim()
        if (clean.isEmpty()) {
            return openApp(context, designated)
        }

        if (getMode(context) == MODE_SHARE) {
            // Share mode: send directly via ACTION_SEND; do not leave a copy on the clipboard.
            if (!shareText(context, designated.packageName, clean)) {
                return SendResult(false, false, context.getString(R.string.ai_post_share_no_app))
            }
            markUsed(context, designated.slot)
            queueDeliveryAndReply(context, designated.packageName, clean, deliverText = false)
            return SendResult(true, false, context.getString(R.string.ai_post_sharing, designated.label))
        }

        copyToClipboard(context, clean)
        // Queue before launching so the accessibility service is already watching
        // the target package when its input field first appears.
        queueDeliveryAndReply(context, designated.packageName, clean, deliverText = true)

        if (!launchApp(context, designated.packageName)) {
            AiReplyReader.clear()
            return SendResult(false, true, context.getString(R.string.ai_post_launch_failed, designated.label))
        }

        markUsed(context, designated.slot)
        return SendResult(true, false, context.getString(R.string.ai_post_copied_launching, designated.label))
    }

    /**
     * Continuous mode: the designated app is already on screen, so queue the
     * text for accessibility insertion/auto-send without launching anything.
     */
    fun queueForCurrentTarget(context: Context, text: String): Designated? {
        val foreground = AiReplyReader.foregroundPackage()
        val designated = getAllDesignated(context)
            .firstOrNull { it.packageName == foreground }
            ?: getDesignated(context)
            ?: return null
        val clean = text.trim()
        if (clean.isEmpty()) return null
        copyToClipboard(context, clean)
        if (!queueDeliveryAndReply(context, designated.packageName, clean, deliverText = true)) {
            return null
        }
        markUsed(context, designated.slot)
        return designated
    }

    /** Queues [text] for one specific designated app already on screen. */
    fun queueForTarget(context: Context, designated: Designated, text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        copyToClipboard(context, clean)
        if (!queueDeliveryAndReply(context, designated.packageName, clean, deliverText = true)) {
            return false
        }
        markUsed(context, designated.slot)
        return true
    }

    /**
     * Opens [designated] app and queues [text] for accessibility insertion and
     * auto-send. Used when the user switches recipient by voice mid-conversation.
     * Always launch mode: share mode cannot auto-insert or auto-send.
     */
    fun launchAndQueue(context: Context, designated: Designated, text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || !isLaunchable(context, designated.packageName)) return false
        copyToClipboard(context, clean)
        if (!queueDeliveryAndReply(context, designated.packageName, clean, deliverText = true)) {
            return false
        }
        if (!launchApp(context, designated.packageName)) {
            AiReplyReader.clear()
            return false
        }
        markUsed(context, designated.slot)
        return true
    }

    private fun queueDeliveryAndReply(
        context: Context,
        packageName: String,
        sentText: String,
        deliverText: Boolean
    ): Boolean {
        // Direct insertion must be queued even when reply reading is turned off.
        return AiReplyReader.awaitReply(
            packageName,
            sentText,
            waitForReply = isReplyReaderEnabled(context),
            deliverText = deliverText
        )
    }

    /** One-line (or multi-line) summary of all designations for the tools tab and header. */
    fun summaryText(context: Context): String {
        val all = getAllDesignated(context)
        if (all.isEmpty()) return context.getString(R.string.ai_post_summary_none)
        if (all.size == 1) {
            val d = all[0]
            val shown = if (d.nickname.isEmpty()) d.label else d.label + " · " + d.nickname
            return if (!isLaunchable(context, d.packageName)) {
                context.getString(R.string.ai_post_summary_uninstalled_fmt, shown, d.packageName)
            } else {
                context.getString(R.string.ai_post_summary_fmt, shown, d.packageName)
            }
        }
        var installed = 0
        val parts = ArrayList<String>()
        for (d in all) {
            if (isLaunchable(context, d.packageName)) installed++
            val shown = if (d.nickname.isEmpty()) d.label else d.label + " · " + d.nickname
            parts.add(shown + " (" + d.packageName + ")")
        }
        val joined = parts.joinToString("\n")
        return if (installed == all.size) {
            context.getString(R.string.ai_post_summary_multi_fmt, all.size, joined)
        } else {
            context.getString(R.string.ai_post_summary_multi_uninstalled_fmt, all.size, joined)
        }
    }
}
