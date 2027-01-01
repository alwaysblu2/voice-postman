package com.achim.chathub.data.local

import android.content.Context

/** 격자에 표시할(사용자가 골라 남긴) 앱 패키지 집합 저장소. */
interface KeptAppsStore {
    fun isInitialized(): Boolean
    fun load(): Set<String>
    fun save(apps: Set<String>)
}

class SharedPrefsKeptAppsStore(context: Context) : KeptAppsStore {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun isInitialized(): Boolean = prefs.contains(KEY_APPS)

    override fun load(): Set<String> =
        prefs.getStringSet(KEY_APPS, emptySet()).orEmpty().toSet()

    override fun save(apps: Set<String>) {
        prefs.edit().putStringSet(KEY_APPS, apps).apply()
    }

    companion object {
        private const val PREFS_NAME = "chat_hub_kept_apps"
        private const val KEY_APPS = "kept_apps"
    }
}

class InMemoryKeptAppsStore : KeptAppsStore {
    private var initialized = false
    private var apps = emptySet<String>()

    override fun isInitialized(): Boolean = initialized

    override fun load(): Set<String> = apps

    override fun save(apps: Set<String>) {
        initialized = true
        this.apps = apps.toSet()
    }
}
