package com.dyary.inspector.data

import android.content.Context
import com.dyary.inspector.core.parseExtensions

class Prefs(context: Context) {
    private val store = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var theme: ThemeMode
        get() = ThemeMode.entries.firstOrNull { it.name == store.getString("theme", null) } ?: ThemeMode.AMOLED
        set(value) = store.edit().putString("theme", value.name).apply()

    var ignoredFolders: Set<String>
        get() = store.getStringSet("ignored", emptySet()).orEmpty().toSet()
        set(value) = store.edit().putStringSet("ignored", value).apply()

    var pinnedFolders: Set<String>
        get() = store.getStringSet("pinned", emptySet()).orEmpty().toSet()
        set(value) = store.edit().putStringSet("pinned", value).apply()

    var customGroups: List<CustomGroup>
        get() = store.getStringSet("groups", emptySet()).orEmpty()
            .map { CustomGroup(it.substringBefore('='), parseExtensions(it.substringAfter('='))) }
            .sortedBy { it.name.lowercase() }
        set(value) = store.edit()
            .putStringSet("groups", value.map { "${it.name}=${it.extensions.joinToString(",")}" }.toSet())
            .apply()
}
