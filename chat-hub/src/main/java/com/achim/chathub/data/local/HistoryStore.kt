package com.achim.chathub.data.local

import android.content.Context

/**
 * 보낸 기록·보고 목록을 앱을 닫아도 남도록 저장한다.
 *
 * 한 달(30일)이 지난 기록은 읽기/쓰기 시점에 지운다.
 */
class HistoryStore(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    data class Entry(val timestamp: Long, val text: String)

    fun messages(): List<Entry> = read(KEY_MESSAGES)

    fun reports(): List<Entry> = read(KEY_REPORTS)

    fun addMessage(text: String, now: Long = System.currentTimeMillis()) {
        write(KEY_MESSAGES, prune(messages(), now) + Entry(now, text))
    }

    fun addReport(text: String, now: Long = System.currentTimeMillis()) {
        write(KEY_REPORTS, prune(reports(), now) + Entry(now, text))
    }

    /** 한 달이 지난 기록을 지운다(저장본도 정리). */
    fun prune(now: Long = System.currentTimeMillis()) {
        write(KEY_MESSAGES, prune(messages(), now))
        write(KEY_REPORTS, prune(reports(), now))
    }

    private fun prune(entries: List<Entry>, now: Long): List<Entry> =
        entries.filter { now - it.timestamp <= RETENTION_MILLIS }

    private fun read(key: String): List<Entry> =
        prefs.getString(key, "").orEmpty()
            .lines()
            .filter { it.isNotBlank() }
            .mapNotNull(::decode)

    private fun write(key: String, entries: List<Entry>) {
        prefs.edit().putString(key, entries.joinToString("\n", transform = ::encode)).apply()
    }

    /** 한 줄 = "시각\u001F내용". 내용 안의 줄바꿈은 공백으로 바꿔 한 줄로 만든다. */
    private fun encode(entry: Entry): String =
        entry.timestamp.toString() + FIELD_SEPARATOR + entry.text.replace('\n', ' ')

    private fun decode(line: String): Entry? {
        val index = line.indexOf(FIELD_SEPARATOR)
        if (index <= 0) return null
        val timestamp = line.substring(0, index).toLongOrNull() ?: return null
        return Entry(timestamp, line.substring(index + 1))
    }

    companion object {
        private const val PREFS_NAME = "chat_hub_history"
        private const val KEY_MESSAGES = "messages"
        private const val KEY_REPORTS = "reports"
        private const val FIELD_SEPARATOR = '\u001F'

        /** 한 달(30일) 보관. */
        const val RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
    }
}
