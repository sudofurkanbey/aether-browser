package com.aether.browser.core.storage

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import java.net.URI

/**
 * Native ACID SQLite persistence (aether_browser.db with WAL mode) for
 * open tabs, inactivity retention rules, frequent domains, and browser settings.
 * Replaces RAM-cached SharedPreferences for long-lived durability.
 */
class AetherLocalStore(context: Context) {

    companion object {
        private const val DB_NAME = "aether_browser.db"
        private const val DB_VERSION = 2

        private const val LEGACY_PREFS_NAME = "aether_local_store"
        private const val KEY_SEARCH_ENGINE = "search_engine"
        private const val KEY_CLEAR_TABS_ON_EXIT = "clear_tabs_on_exit"
        private const val KEY_AUTO_CLOSE_DAYS = "auto_close_inactive_days"
        private const val KEY_CLEAR_HISTORY_ON_EXIT = "clear_history_on_exit"
        private const val KEY_STRICT_SHIELD = "strict_shield"
        private const val KEY_BLOCK_APK = "block_apk"
        private const val KEY_DOWNLOAD_TO_VAULT = "download_to_vault_default"
        private const val KEY_ACTIVE_TAB_INDEX = "saved_active_tab_index"
        private const val KEY_LANGUAGE = "app_language"
        private const val KEY_BOOKMARKS_SEEDED = "bookmarks_seeded"
        private const val MAX_FREQUENT_DOMAINS = 24

        val DEFAULT_BOOKMARKS: List<Pair<String, String>> = listOf(
            "https://www.temu.com" to "Temu",
            "https://discord.com" to "Discord",
            "https://www.youtube.com" to "YouTube",
            "https://x.com" to "X",
            "https://www.google.com" to "Google",
            "https://github.com" to "GitHub",
            "https://www.reddit.com" to "Reddit",
            "https://www.twitch.tv" to "Twitch"
        )
    }

    private class DbHelper(ctx: Context) : SQLiteOpenHelper(ctx, DB_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.enableWriteAheadLogging()
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS settings (" +
                    "k TEXT PRIMARY KEY, " +
                    "v TEXT NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS tabs (" +
                    "id TEXT PRIMARY KEY, " +
                    "pos INTEGER NOT NULL, " +
                    "url TEXT NOT NULL, " +
                    "title TEXT NOT NULL, " +
                    "is_home INTEGER NOT NULL, " +
                    "last_accessed_ms INTEGER NOT NULL)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS frequent_domains (" +
                    "host TEXT PRIMARY KEY, " +
                    "url TEXT NOT NULL, " +
                    "title TEXT NOT NULL, " +
                    "visit_count INTEGER NOT NULL, " +
                    "last_visited_ms INTEGER NOT NULL)"
            )
            db.execSQL("CREATE TABLE IF NOT EXISTS bookmarks (url TEXT PRIMARY KEY, title TEXT NOT NULL, pos INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS reading_list (url TEXT PRIMARY KEY, title TEXT NOT NULL, saved_at_ms INTEGER NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(db)
        }
    }

    private val appCtx = context.applicationContext
    private val dbHelper = DbHelper(appCtx)
    private val lock = Any()

    @Volatile
    private var coldStartPoliciesApplied = false

    init {
        migrateFromLegacyPrefsIfNeeded()
        seedDefaultBookmarksIfNeeded()
    }

    private fun seedDefaultBookmarksIfNeeded() {
        synchronized(lock) {
            if (getSetting(KEY_BOOKMARKS_SEEDED, "false") == "true") return
            val db = dbHelper.writableDatabase
            val count = db.rawQuery("SELECT COUNT(*) FROM bookmarks", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            if (count == 0) {
                db.beginTransaction()
                try {
                    DEFAULT_BOOKMARKS.forEachIndexed { index, (url, title) ->
                        val cv = ContentValues().apply {
                            put("url", url)
                            put("title", title)
                            put("pos", index)
                        }
                        db.insertWithOnConflict("bookmarks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                }
            }
            setSetting(KEY_BOOKMARKS_SEEDED, "true")
        }
    }

    private fun migrateFromLegacyPrefsIfNeeded() {
        synchronized(lock) {
            val prefs = appCtx.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
            if (prefs.all.isEmpty()) return

            val db = dbHelper.writableDatabase
            val hasSettings = db.rawQuery("SELECT COUNT(*) FROM settings", null).use { c ->
                c.moveToFirst() && c.getInt(0) > 0
            }
            if (hasSettings) {
                prefs.edit().clear().apply()
                return
            }

            db.beginTransaction()
            try {
                fun putSetting(k: String, v: String) {
                    val cv = ContentValues().apply {
                        put("k", k)
                        put("v", v)
                    }
                    db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }

                prefs.getString(KEY_SEARCH_ENGINE, null)?.let { putSetting(KEY_SEARCH_ENGINE, it) }
                if (prefs.contains(KEY_CLEAR_TABS_ON_EXIT)) {
                    putSetting(KEY_CLEAR_TABS_ON_EXIT, prefs.getBoolean(KEY_CLEAR_TABS_ON_EXIT, false).toString())
                }
                if (prefs.contains(KEY_AUTO_CLOSE_DAYS)) {
                    putSetting(KEY_AUTO_CLOSE_DAYS, prefs.getInt(KEY_AUTO_CLOSE_DAYS, 0).toString())
                }
                if (prefs.contains(KEY_CLEAR_HISTORY_ON_EXIT)) {
                    putSetting(KEY_CLEAR_HISTORY_ON_EXIT, prefs.getBoolean(KEY_CLEAR_HISTORY_ON_EXIT, false).toString())
                }
                if (prefs.contains(KEY_STRICT_SHIELD)) {
                    putSetting(KEY_STRICT_SHIELD, prefs.getBoolean(KEY_STRICT_SHIELD, true).toString())
                }
                if (prefs.contains(KEY_BLOCK_APK)) {
                    putSetting(KEY_BLOCK_APK, prefs.getBoolean(KEY_BLOCK_APK, true).toString())
                }
                if (prefs.contains(KEY_DOWNLOAD_TO_VAULT)) {
                    putSetting(KEY_DOWNLOAD_TO_VAULT, prefs.getBoolean(KEY_DOWNLOAD_TO_VAULT, false).toString())
                }
                if (prefs.contains(KEY_ACTIVE_TAB_INDEX)) {
                    putSetting(KEY_ACTIVE_TAB_INDEX, prefs.getInt(KEY_ACTIVE_TAB_INDEX, 0).toString())
                }

                val defaultHomeTitle = if (getSetting(KEY_LANGUAGE, "en") == "tr") "Yeni Sekme" else "New Tab"
                val rawTabs = prefs.getString("saved_tabs_json", null)
                if (!rawTabs.isNullOrBlank()) {
                    try {
                        val arr = JSONArray(rawTabs)
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val cv = ContentValues().apply {
                                put("id", obj.optString("id", "tab_$i"))
                                put("pos", i)
                                put("url", obj.optString("url", ""))
                                put("title", obj.optString("title", defaultHomeTitle))
                                put("is_home", if (obj.optBoolean("isHomePage", true)) 1 else 0)
                                put("last_accessed_ms", obj.optLong("lastAccessedMs", System.currentTimeMillis()))
                            }
                            db.insertWithOnConflict("tabs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        }
                    } catch (_: Exception) {
                    }
                }

                val rawDomains = prefs.getString("frequent_domains_json", null)
                if (!rawDomains.isNullOrBlank()) {
                    try {
                        val arr = JSONArray(rawDomains)
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            val host = obj.optString("host", "")
                            val url = obj.optString("url", "")
                            if (host.isBlank() || url.isBlank()) continue
                            val cv = ContentValues().apply {
                                put("host", host)
                                put("url", url)
                                put("title", obj.optString("title", host))
                                put("visit_count", obj.optInt("visitCount", 1))
                                put("last_visited_ms", obj.optLong("lastVisitedMs", 0L))
                            }
                            db.insertWithOnConflict("frequent_domains", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                        }
                    } catch (_: Exception) {
                    }
                }

                db.setTransactionSuccessful()
                prefs.edit().clear().apply()
            } finally {
                db.endTransaction()
            }
        }
    }

    private fun getSetting(key: String, default: String): String {
        synchronized(lock) {
            val db = dbHelper.readableDatabase
            db.rawQuery("SELECT v FROM settings WHERE k = ? LIMIT 1", arrayOf(key)).use { c ->
                if (c.moveToFirst()) return c.getString(0)
            }
            return default
        }
    }

    private fun setSetting(key: String, value: String) {
        synchronized(lock) {
            val db = dbHelper.writableDatabase
            val cv = ContentValues().apply {
                put("k", key)
                put("v", value)
            }
            db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun applyColdStartPolicies() {
        synchronized(lock) {
            if (coldStartPoliciesApplied) return
            coldStartPoliciesApplied = true
            val db = dbHelper.writableDatabase
            if (isClearTabsOnExit()) {
                db.delete("tabs", null, null)
                setSetting(KEY_ACTIVE_TAB_INDEX, "0")
            }
            if (isClearHistoryOnExit()) {
                db.delete("frequent_domains", null, null)
            }
        }
    }

    fun getSearchEngine(): String = getSetting(KEY_SEARCH_ENGINE, "google")

    fun setSearchEngine(engine: String) {
        setSetting(KEY_SEARCH_ENGINE, engine)
    }

    fun isClearTabsOnExit(): Boolean = getSetting(KEY_CLEAR_TABS_ON_EXIT, "false").toBooleanStrictOrNull() ?: false

    fun setClearTabsOnExit(enabled: Boolean) {
        setSetting(KEY_CLEAR_TABS_ON_EXIT, enabled.toString())
    }

    fun getAutoCloseInactiveDays(): Int = (getSetting(KEY_AUTO_CLOSE_DAYS, "0").toIntOrNull() ?: 0).coerceAtLeast(0)

    fun setAutoCloseInactiveDays(days: Int) {
        setSetting(KEY_AUTO_CLOSE_DAYS, days.coerceAtLeast(0).toString())
    }

    fun isClearHistoryOnExit(): Boolean = getSetting(KEY_CLEAR_HISTORY_ON_EXIT, "false").toBooleanStrictOrNull() ?: false

    fun setClearHistoryOnExit(enabled: Boolean) {
        setSetting(KEY_CLEAR_HISTORY_ON_EXIT, enabled.toString())
    }

    fun isStrictShield(): Boolean = getSetting(KEY_STRICT_SHIELD, "true").toBooleanStrictOrNull() ?: true

    fun setStrictShield(enabled: Boolean) {
        setSetting(KEY_STRICT_SHIELD, enabled.toString())
    }

    fun isBlockApk(): Boolean = getSetting(KEY_BLOCK_APK, "true").toBooleanStrictOrNull() ?: true

    fun setBlockApk(enabled: Boolean) {
        setSetting(KEY_BLOCK_APK, enabled.toString())
    }

    fun getLanguage(): String =
        if (getSetting(KEY_LANGUAGE, "en") == "tr") "tr" else "en"

    fun isTurkish(): Boolean = getLanguage() == "tr"

    fun setLanguage(language: String) {
        setSetting(KEY_LANGUAGE, if (language == "tr") "tr" else "en")
    }

    fun isDownloadToVaultByDefault(): Boolean = getSetting(KEY_DOWNLOAD_TO_VAULT, "false").toBooleanStrictOrNull() ?: false

    fun setDownloadToVaultByDefault(enabled: Boolean) {
        setSetting(KEY_DOWNLOAD_TO_VAULT, enabled.toString())
    }

    fun getSettingsMap(): Map<String, Any> = mapOf(
        "searchEngine" to getSearchEngine(),
        "clearTabsOnExit" to isClearTabsOnExit(),
        "autoCloseInactiveDays" to getAutoCloseInactiveDays(),
        "clearHistoryOnExit" to isClearHistoryOnExit(),
        "strictShield" to isStrictShield(),
        "blockApk" to isBlockApk(),
        "downloadToVaultByDefault" to isDownloadToVaultByDefault(),
        "language" to getLanguage()
    )

    fun updateSettings(updates: Map<String, Any?>) {
        synchronized(lock) {
            val db = dbHelper.writableDatabase
            db.beginTransaction()
            try {
                fun put(k: String, v: String) {
                    val cv = ContentValues().apply {
                        put("k", k)
                        put("v", v)
                    }
                    db.insertWithOnConflict("settings", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                (updates["searchEngine"] as? String)?.let { put(KEY_SEARCH_ENGINE, it) }
                (updates["clearTabsOnExit"] as? Boolean)?.let { put(KEY_CLEAR_TABS_ON_EXIT, it.toString()) }
                (updates["autoCloseInactiveDays"] as? Number)?.let { put(KEY_AUTO_CLOSE_DAYS, it.toInt().coerceAtLeast(0).toString()) }
                (updates["clearHistoryOnExit"] as? Boolean)?.let { put(KEY_CLEAR_HISTORY_ON_EXIT, it.toString()) }
                (updates["strictShield"] as? Boolean)?.let { put(KEY_STRICT_SHIELD, it.toString()) }
                (updates["blockApk"] as? Boolean)?.let { put(KEY_BLOCK_APK, it.toString()) }
                (updates["downloadToVaultByDefault"] as? Boolean)?.let { put(KEY_DOWNLOAD_TO_VAULT, it.toString()) }
                (updates["language"] as? String)?.let { put(KEY_LANGUAGE, if (it == "tr") "tr" else "en") }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun saveTabs(tabs: List<Map<String, Any?>>, activeTabIndex: Int) {
        synchronized(lock) {
            val defaultTitle = if (isTurkish()) "Yeni Sekme" else "New Tab"
            val db = dbHelper.writableDatabase
            db.beginTransaction()
            try {
                db.delete("tabs", null, null)
                tabs.forEachIndexed { idx, tab ->
                    val cv = ContentValues().apply {
                        put("id", (tab["id"] as? String) ?: "tab_$idx")
                        put("pos", idx)
                        put("url", (tab["url"] as? String) ?: "")
                        put("title", (tab["title"] as? String) ?: defaultTitle)
                        put("is_home", if ((tab["isHomePage"] as? Boolean) != false) 1 else 0)
                        put(
                            "last_accessed_ms",
                            (tab["lastAccessedMs"] as? Number)?.toLong() ?: System.currentTimeMillis()
                        )
                    }
                    db.insertWithOnConflict("tabs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
                }
                val idxCv = ContentValues().apply {
                    put("k", KEY_ACTIVE_TAB_INDEX)
                    put("v", activeTabIndex.coerceAtLeast(0).toString())
                }
                db.insertWithOnConflict("settings", null, idxCv, SQLiteDatabase.CONFLICT_REPLACE)
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun loadTabsWithRetention(): Pair<List<Map<String, Any>>, Int> {
        synchronized(lock) {
            if (isClearTabsOnExit()) {
                return Pair(emptyList(), 0)
            }
            val savedIndex = (getSetting(KEY_ACTIVE_TAB_INDEX, "0").toIntOrNull() ?: 0).coerceAtLeast(0)
            val inactiveDays = getAutoCloseInactiveDays()
            val maxAgeMs = if (inactiveDays > 0) inactiveDays.toLong() * 86_400_000L else Long.MAX_VALUE
            val now = System.currentTimeMillis()

            val loaded = mutableListOf<Map<String, Any>>()
            var totalRowCount = 0
            var removedBeforeActive = 0

            val db = dbHelper.readableDatabase
            db.rawQuery(
                "SELECT id, pos, url, title, is_home, last_accessed_ms FROM tabs ORDER BY pos ASC",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    val idx = totalRowCount++
                    val id = c.getString(0)
                    val url = c.getString(2)
                    val title = c.getString(3)
                    val isHome = c.getInt(4) != 0 || url.isBlank()
                    val lastAccessed = c.getLong(5)

                    val expired = inactiveDays > 0 && !isHome && (now - lastAccessed > maxAgeMs)
                    if (expired) {
                        if (idx < savedIndex) removedBeforeActive++
                        continue
                    }

                    loaded.add(
                        mapOf(
                            "id" to id,
                            "url" to url,
                            "title" to title,
                            "isHomePage" to isHome,
                            "lastAccessedMs" to lastAccessed
                        )
                    )
                }
            }

            var adjustedIndex = (savedIndex - removedBeforeActive).coerceIn(0, (loaded.size - 1).coerceAtLeast(0))
            var appendedHome = false
            val homeTitle = if (isTurkish()) "Yeni Sekme" else "New Tab"
            if (loaded.isNotEmpty()) {
                val activeTab = loaded.getOrNull(adjustedIndex)
                val activeIsHome = (activeTab?.get("isHomePage") as? Boolean) ?: false
                val activeUrl = (activeTab?.get("url") as? String) ?: ""
                if (!activeIsHome && activeUrl.isNotBlank()) {
                    loaded.add(
                        mapOf(
                            "id" to java.util.UUID.randomUUID().toString(),
                            "url" to "",
                            "title" to homeTitle,
                            "isHomePage" to true,
                            "lastAccessedMs" to now
                        )
                    )
                    adjustedIndex = loaded.size - 1
                    appendedHome = true
                }
            }
            if (loaded.size != totalRowCount || appendedHome) {
                saveTabs(loaded, adjustedIndex)
            }
            return Pair(loaded, adjustedIndex)
        }
    }

    fun recordDomainVisit(rawUrl: String, rawTitle: String?) {
        val trimmed = rawUrl.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return
        val uri = try {
            URI(trimmed)
        } catch (_: Exception) {
            return
        }
        val rawHost = uri.host?.lowercase() ?: return
        val host = rawHost.removePrefix("www.")
        if (host.isBlank() || host == "localhost" || host == "127.0.0.1" || host.endsWith(".local")) return
        val isSearchResultsPage = (host == "google.com" || host == "bing.com" || host == "duckduckgo.com" || host == "yandex.com" || host == "search.brave.com") &&
            (uri.path?.startsWith("/search") == true || uri.query?.contains("q=") == true)
        if (isSearchResultsPage) return

        val cleanTitle = rawTitle?.trim()
            ?.takeIf {
                it.isNotBlank() &&
                    it != "Yükleniyor..." &&
                    it != "Loading..." &&
                    !it.startsWith("http")
            }
            ?.take(64)
            ?: host

        synchronized(lock) {
            val now = System.currentTimeMillis()
            val db = dbHelper.writableDatabase
            var existingCount = 0
            db.rawQuery("SELECT visit_count FROM frequent_domains WHERE host = ? LIMIT 1", arrayOf(host)).use { c ->
                if (c.moveToFirst()) existingCount = c.getInt(0)
            }

            val cv = ContentValues().apply {
                put("host", host)
                put("url", trimmed)
                put("title", cleanTitle)
                put("visit_count", existingCount + 1)
                put("last_visited_ms", now)
            }
            db.insertWithOnConflict("frequent_domains", null, cv, SQLiteDatabase.CONFLICT_REPLACE)

            // Keep top MAX_FREQUENT_DOMAINS entries
            db.execSQL(
                "DELETE FROM frequent_domains WHERE host NOT IN (" +
                    "SELECT host FROM frequent_domains ORDER BY visit_count DESC, last_visited_ms DESC LIMIT $MAX_FREQUENT_DOMAINS)"
            )
        }
    }

    fun getFrequentDomains(): List<Map<String, Any>> {
        synchronized(lock) {
            val out = mutableListOf<Map<String, Any>>()
            val db = dbHelper.readableDatabase
            db.rawQuery(
                "SELECT host, url, title, visit_count, last_visited_ms FROM frequent_domains " +
                    "ORDER BY visit_count DESC, last_visited_ms DESC LIMIT $MAX_FREQUENT_DOMAINS",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        mapOf(
                            "host" to c.getString(0),
                            "url" to c.getString(1),
                            "title" to c.getString(2),
                            "visitCount" to c.getInt(3),
                            "lastVisitedMs" to c.getLong(4)
                        )
                    )
                }
            }
            return out
        }
    }

    fun removeFrequentDomain(host: String) {
        synchronized(lock) {
            dbHelper.writableDatabase.delete("frequent_domains", "host = ?", arrayOf(host))
        }
    }

    fun clearFrequentDomains() {
        synchronized(lock) {
            dbHelper.writableDatabase.delete("frequent_domains", null, null)
        }
    }

    fun getBookmarks(): List<Map<String, Any>> = synchronized(lock) {
        val out = mutableListOf<Map<String, Any>>()
        dbHelper.readableDatabase.rawQuery("SELECT url, title FROM bookmarks ORDER BY pos ASC", null).use { c ->
            while (c.moveToNext()) out.add(mapOf("url" to c.getString(0), "title" to c.getString(1)))
        }
        out
    }

    fun saveBookmark(url: String, title: String): Boolean = synchronized(lock) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return@synchronized false
        val uri = try {
            URI(trimmed).takeIf { !it.host.isNullOrBlank() } ?: return@synchronized false
        } catch (_: Exception) {
            return@synchronized false
        }
        val db = dbHelper.writableDatabase
        val exists = db.rawQuery("SELECT pos FROM bookmarks WHERE url = ?", arrayOf(trimmed)).use { c ->
            if (c.moveToFirst()) c.getInt(0) else -1
        }
        val cleanTitle = title.trim().ifBlank { uri.host?.removePrefix("www.") ?: trimmed }
        val cv = ContentValues().apply {
            put("url", trimmed)
            put("title", cleanTitle)
            put("pos", if (exists >= 0) exists else getBookmarks().size)
        }
        db.insertWithOnConflict("bookmarks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        true
    }

    fun removeBookmark(url: String) = synchronized(lock) { dbHelper.writableDatabase.delete("bookmarks", "url = ?", arrayOf(url)) }

    fun reorderBookmarks(urls: List<String>) = synchronized(lock) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            urls.forEachIndexed { i, url ->
                val cv = ContentValues().apply { put("pos", i) }
                db.update("bookmarks", cv, "url = ?", arrayOf(url))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun resetDefaultBookmarks() = synchronized(lock) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete("bookmarks", null, null)
            DEFAULT_BOOKMARKS.forEachIndexed { index, (url, title) ->
                val cv = ContentValues().apply {
                    put("url", url)
                    put("title", title)
                    put("pos", index)
                }
                db.insertWithOnConflict("bookmarks", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            setSetting(KEY_BOOKMARKS_SEEDED, "true")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun getReadingList(): List<Map<String, Any>> = synchronized(lock) {
        val out = mutableListOf<Map<String, Any>>()
        dbHelper.readableDatabase.rawQuery("SELECT url, title, saved_at_ms FROM reading_list ORDER BY saved_at_ms DESC", null).use { c ->
            while (c.moveToNext()) out.add(mapOf("url" to c.getString(0), "title" to c.getString(1), "savedAtMs" to c.getLong(2)))
        }
        out
    }

    fun saveToReadingList(url: String, title: String): Boolean = synchronized(lock) {
        val trimmed = url.trim()
        if (!trimmed.startsWith("https://") && !trimmed.startsWith("http://")) return@synchronized false
        val uri = try {
            URI(trimmed).takeIf { !it.host.isNullOrBlank() } ?: return@synchronized false
        } catch (_: Exception) {
            return@synchronized false
        }
        val cleanTitle = title.trim().ifBlank { uri.host?.removePrefix("www.") ?: trimmed }
        val cv = ContentValues().apply {
            put("url", trimmed)
            put("title", cleanTitle)
            put("saved_at_ms", System.currentTimeMillis())
        }
        dbHelper.writableDatabase.insertWithOnConflict("reading_list", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        true
    }

    fun removeFromReadingList(url: String) = synchronized(lock) { dbHelper.writableDatabase.delete("reading_list", "url = ?", arrayOf(url)) }
}
