/**************************************************************************
 * 음성우체부 (VoicePost) — 말버릇·중복어 정리 + 자주 틀리는 단어 교정 사전
 *
 * 전부 기기 안에서만(오프라인) 동작합니다. 네트워크·새 권한 없음.
 *
 *  1) clean(raw, cleanFillers, applyDict, context):
 *     - cleanFillers = true:
 *       · 낱말 "전체"가 추임새일 때만 지웁니다.
 *         (아/아아/아아아, 어/어어/어어어, 음/음음/으음, 그니까, 뭐냐, 뭐지, 뭐더라,
 *          있잖아, 저기, 약간, 그리고 "그..."처럼 말줄임표가 붙은 그)
 *         그래서 "음악", "어머니", "그것", "그 사람" 같은 실제 낱말은 건드리지 않습니다.
 *       · 바로 앞뒤에 같은 낱말이 연달아 나오면 하나만 남깁니다.
 *         ("토끼가 토끼가" -> "토끼가", "이거 이거" -> "이거")
 *     - applyDict = true:
 *       SharedPreferences("voicepost_dict")에 저장된 "인식된 말 -> 바꿀 말" 규칙을
 *       낱말 경계를 지켜 바꿉니다. 다른 낱말 안에 들어 있는 글자는 바꾸지 않습니다.
 *         ("몇일" -> "며칠" 규칙은 "몇일에"가 아니라 "몇일"이 통째로 있을 때만 적용)
 *     - 줄바꿈은 유지하고, 줄 안의 여러 공백/탭은 하나의 공백으로 정리합니다.
 *
 *  2) 정리 스위치와 교정 규칙은 SharedPreferences("voicepost_dict")에 저장합니다.
 *     - clean_fillers (Boolean, 기본 true)
 *     - rules (JSON 배열: [{"from":"몇일","to":"며칠"}, ...])
 **************************************************************************/

package org.teslasoft.assistant.util

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

object VoiceTextCleaner {
    private const val PREFS_NAME = "voicepost_dict"
    private const val KEY_CLEAN_FILLERS = "clean_fillers"
    private const val KEY_RULES = "rules"

    /** 저장할 수 있는 교정 규칙의 최대 개수 (저장값이 끝없이 커지지 않도록) */
    const val MAX_RULES = 100

    /** "인식된 말 -> 바꿀 말" 한 쌍 */
    data class Rule(val from: String, val to: String)

    /** 낱말 전체가 이 목록과 똑같을 때만 추임새로 지웁니다. */
    private val FILLER_WORDS: Set<String> = setOf(
        "그니까", "뭐냐", "뭐지", "뭐더라", "있잖아", "저기", "약간"
    )

    /** 아 / 아아 / 아아아 ... */
    private val AH_FILLER = Regex("^아+$")

    /** 어 / 어어 / 어어어 ... */
    private val UH_FILLER = Regex("^어+$")

    /** 음 / 음음 / 으음 / 으음음 ... */
    private val UM_FILLER = Regex("^으*음+으*$")

    /** 낱말 양끝에서 떼어 내고 추임새인지 볼 문장부호 */
    private const val PUNCT_CHARS = ".,!?~…·'\"“”‘’()[]{}<>《》「」『』、。：:;/-*+=_^`|\\"

    /** 줄 안의 여러 공백(탭·전각 공백 포함)을 하나로 줄일 때 쓰는 패턴 */
    private val SPACE_RUN = Regex("[\\s\\u00A0\\u3000]+")

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------------
    // 설정: 정리 스위치 + 교정 규칙
    // ------------------------------------------------------------------

    /** 말버릇·중복어 자동 정리 스위치. 기본값은 켜짐(true)입니다. */
    fun isFillerCleanEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_CLEAN_FILLERS, true)

    fun setFillerCleanEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_CLEAN_FILLERS, enabled) }
    }

    /** 저장된 교정 규칙 목록 (등록한 순서). */
    fun getRules(context: Context): List<Rule> {
        val saved = prefs(context).getString(KEY_RULES, "").orEmpty()
        if (saved.isEmpty()) return emptyList()
        val result = ArrayList<Rule>()
        try {
            val array = JSONArray(saved)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val from = normalizeWhitespace(obj.optString("from", ""))
                val to = normalizeWhitespace(obj.optString("to", ""))
                if (from.isNotEmpty() && to.isNotEmpty() && from != to) {
                    result.add(Rule(from, to))
                }
            }
        } catch (_: Exception) {
            // 저장값이 손상되었으면 빈 사전으로 동작합니다.
        }
        return result
    }

    private fun saveRules(context: Context, rules: List<Rule>) {
        val array = JSONArray()
        for (rule in rules) {
            val obj = JSONObject()
            obj.put("from", rule.from)
            obj.put("to", rule.to)
            array.put(obj)
        }
        prefs(context).edit { putString(KEY_RULES, array.toString()) }
    }

    /**
     * 규칙을 추가합니다. 같은 "인식된 말"이 이미 있으면 "바꿀 말"만 바꿔 끼웁니다.
     * 빈 값이거나 두 말이 같거나 [MAX_RULES]를 넘으면 추가하지 않고 false를 돌려줍니다.
     */
    fun addRule(context: Context, from: String, to: String): Boolean {
        val cleanFrom = normalizeWhitespace(from)
        val cleanTo = normalizeWhitespace(to)
        if (cleanFrom.isEmpty() || cleanTo.isEmpty() || cleanFrom == cleanTo) return false
        val rules = ArrayList(getRules(context))
        val existing = rules.indexOfFirst { it.from == cleanFrom }
        if (existing >= 0) {
            rules[existing] = Rule(cleanFrom, cleanTo)
        } else {
            if (rules.size >= MAX_RULES) return false
            rules.add(Rule(cleanFrom, cleanTo))
        }
        saveRules(context, rules)
        return true
    }

    /** [index]번째 규칙을 삭제합니다. */
    fun removeRuleAt(context: Context, index: Int) {
        val rules = ArrayList(getRules(context))
        if (index < 0 || index >= rules.size) return
        rules.removeAt(index)
        saveRules(context, rules)
    }

    // ------------------------------------------------------------------
    // 문장 정리
    // ------------------------------------------------------------------

    /**
     * 인식된 문장 [raw]를 정리해서 돌려줍니다.
     * [cleanFillers] 말버릇·중복어 정리, [applyDict] 사용자 교정 사전 적용.
     */
    fun clean(raw: String, cleanFillers: Boolean, applyDict: Boolean, context: Context): String {
        val rules = if (applyDict) getRules(context) else emptyList()
        return cleanWithRules(raw, cleanFillers, rules)
    }

    /** Context 없이 규칙 목록만으로 정리합니다. ([clean]이 내부에서 사용) */
    fun cleanWithRules(raw: String, cleanFillers: Boolean, rules: List<Rule>): String {
        if (raw.isBlank()) return ""
        val lines = raw.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val cleanedLines = ArrayList<String>()
        for (line in lines) {
            var text = normalizeWhitespace(line)
            if (text.isEmpty()) continue
            if (cleanFillers) {
                text = removeFillerTokens(text)
                if (text.isEmpty()) continue
            }
            if (rules.isNotEmpty()) {
                for (rule in rules) {
                    text = replaceWordSafe(text, rule.from, rule.to)
                }
            }
            if (cleanFillers) {
                text = collapseRepeatedTokens(text)
            }
            text = normalizeWhitespace(text)
            if (text.isNotEmpty()) cleanedLines.add(text)
        }
        return cleanedLines.joinToString("\n")
    }

    private fun normalizeWhitespace(text: String): String =
        SPACE_RUN.replace(text, " ").trim()

    // ------------------------------------------------------------------
    // 말버릇·추임새 지우기
    // ------------------------------------------------------------------

    private fun removeFillerTokens(text: String): String {
        val tokens = text.split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return ""
        val kept = ArrayList<String>(tokens.size)
        for (i in tokens.indices) {
            val token = tokens[i]
            if (isFillerToken(token)) continue
            // "그 뭐지"처럼 '그' 바로 뒤에 추임새가 이어지면 '그'도 추임새로 보아 지웁니다.
            // "그 사람"처럼 뒤에 실제 낱말이 오면 '그'를 그대로 둡니다.
            if (isBareGe(token) && i + 1 < tokens.size && isFillerToken(tokens[i + 1])) continue
            kept.add(token)
        }
        return kept.joinToString(" ")
    }

    private fun isFillerToken(token: String): Boolean {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) return false
        val core = stripEndPunctuation(trimmed)
        if (core.isEmpty()) return false
        if (core in FILLER_WORDS) return true
        if (AH_FILLER.matches(core)) return true
        if (UH_FILLER.matches(core)) return true
        if (UM_FILLER.matches(core)) return true
        // "그..." / "그…"처럼 말줄임표가 붙은 '그'만 추임새로 봅니다.
        if (core == "그" && (trimmed.contains('.') || trimmed.contains('…'))) return true
        return false
    }

    private fun isBareGe(token: String): Boolean = stripEndPunctuation(token) == "그"

    // ------------------------------------------------------------------
    // 연달아 같은 낱말 하나로 합치기
    // ------------------------------------------------------------------

    private fun collapseRepeatedTokens(text: String): String {
        val tokens = text.split(' ').filter { it.isNotEmpty() }
        if (tokens.size < 2) return text
        val kept = ArrayList<String>(tokens.size)
        for (token in tokens) {
            val key = duplicateKey(token)
            if (key.isNotEmpty() && kept.isNotEmpty()) {
                val last = kept[kept.size - 1]
                if (duplicateKey(last) == key) {
                    // 바로 앞에 같은 낱말이 있으면 하나만 남깁니다.
                    // 뒤 토큰에 문장부호가 붙어 있고 앞 토큰에는 없으면 뒤 토큰을 남깁니다. ("정말 정말!" -> "정말!")
                    if (trailingPunctuation(last).isEmpty() && trailingPunctuation(token).isNotEmpty()) {
                        kept[kept.size - 1] = token
                    }
                    continue
                }
            }
            kept.add(token)
        }
        return kept.joinToString(" ")
    }

    private fun duplicateKey(token: String): String =
        stripEndPunctuation(token).lowercase(Locale.ROOT)

    // ------------------------------------------------------------------
    // 사용자 교정 사전 (낱말 경계를 지켜 바꾸기)
    // ------------------------------------------------------------------

    private fun replaceWordSafe(text: String, from: String, to: String): String {
        if (from.isEmpty() || from == to) return text
        if (!text.contains(from)) return text
        val out = StringBuilder()
        var cursor = 0
        var changed = false
        while (cursor < text.length) {
            val idx = text.indexOf(from, cursor)
            if (idx < 0) {
                out.append(text, cursor, text.length)
                break
            }
            if (isWordSafeBoundary(text, idx, from.length)) {
                out.append(text, cursor, idx)
                out.append(to)
                cursor = idx + from.length
                changed = true
            } else {
                out.append(text, cursor, idx + 1)
                cursor = idx + 1
            }
        }
        return if (changed) out.toString() else text
    }

    /**
     * [text]의 [start] 위치에서 [length] 글자를 바꿀 때 앞뒤를 살펴봅니다.
     * 바꾸려는 말이 낱말 글자(한글·영문·숫자)로 시작/끝나는데 바로 붙어 있는 글자도 낱말 글자면
     * "다른 낱말 안의 글자"로 보고 건너뜁니다. ("음악" 속 "음", "OpenAI" 속 "AI"를 건드리지 않음)
     */
    private fun isWordSafeBoundary(text: String, start: Int, length: Int): Boolean {
        val first = text[start]
        val last = text[start + length - 1]
        if (isWordChar(first) && start > 0 && isWordChar(text[start - 1])) return false
        val end = start + length
        if (isWordChar(last) && end < text.length && isWordChar(text[end])) return false
        return true
    }

    private fun isWordChar(c: Char): Boolean = Character.isLetterOrDigit(c)

    // ------------------------------------------------------------------
    // 공통: 문장부호 떼기
    // ------------------------------------------------------------------

    private fun stripEndPunctuation(token: String): String {
        var start = 0
        var end = token.length
        while (start < end && isPunctuation(token[start])) start++
        while (end > start && isPunctuation(token[end - 1])) end--
        return token.substring(start, end)
    }

    private fun trailingPunctuation(token: String): String {
        var end = token.length
        while (end > 0 && isPunctuation(token[end - 1])) end--
        return token.substring(end)
    }

    private fun isPunctuation(c: Char): Boolean =
        c.isWhitespace() || PUNCT_CHARS.indexOf(c) >= 0
}
