package com.hongguo.desktop

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom

/** Persistent local store for desktop device ID, favorites, watch history, and user settings. */
class DesktopStore(val baseDir: File) {
    private val lock = Any()
    private val stateFile = File(baseDir, "library.json")
    private val deviceFile = File(baseDir, "device-id.txt")

    private var state: JSONObject

    init {
        baseDir.mkdirs()
        state = loadState()
    }

    fun getOrCreateDeviceId(): String = synchronized(lock) {
        if (deviceFile.isFile) {
            val saved = runCatching { deviceFile.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
            if (saved != null && saved.matches(Regex("[0-9]{10,20}"))) return saved
        }
        val random = SecureRandom()
        val number = (random.nextLong().ushr(1) % 9_000_000_000_000_000L) + 1_000_000_000_000_000L
        val created = number.toString()
        writeAtomically(deviceFile, created)
        created
    }

    fun defaultDownloadDir(): File {
        val home = System.getProperty("user.home") ?: baseDir.absolutePath
        val downloads = File(home, "Downloads")
        val target = if (downloads.isDirectory) File(downloads, "HongguoDrama") else File(baseDir, "downloads")
        target.mkdirs()
        return target
    }

    fun effectiveDownloadDir(): File = synchronized(lock) {
        val configured = state.optJSONObject("settings")?.optString("downloadDir", "").orEmpty().trim()
        val dir = if (configured.isNotEmpty()) File(configured) else defaultDownloadDir()
        dir.mkdirs()
        dir
    }

    fun snapshot(): JSONObject = synchronized(lock) {
        JSONObject(state.toString()).apply {
            val settings = optJSONObject("settings") ?: JSONObject().also { put("settings", it) }
            if (settings.optString("downloadDir", "").isBlank()) {
                settings.put("downloadDir", defaultDownloadDir().absolutePath)
            }
        }
    }

    fun toggleFavorite(card: JSONObject): JSONObject = synchronized(lock) {
        val id = card.optString("id", "").trim()
        require(id.isNotEmpty()) { "剧集编号无效" }
        val favorites = state.optJSONArray("favorites") ?: JSONArray().also { state.put("favorites", it) }
        var removed = false
        val next = JSONArray()
        for (i in 0 until favorites.length()) {
            val item = favorites.optJSONObject(i) ?: continue
            if (item.optString("id") == id) {
                removed = true
            } else {
                next.put(item)
            }
        }
        if (!removed) {
            val entry = JSONObject()
                .put("id", id)
                .put("title", card.optString("title", "未命名短剧"))
                .put("cover", card.optString("cover", ""))
                .put("episodeCount", card.optInt("episodeCount", 0))
                .put("summary", card.optString("summary", ""))
                .put("studio", card.optString("studio", ""))
                .put("addedAt", System.currentTimeMillis())
            val prepended = JSONArray().put(entry)
            for (i in 0 until next.length()) prepended.put(next.get(i))
            state.put("favorites", prepended)
        } else {
            state.put("favorites", next)
        }
        saveState()
        JSONObject().put("favorited", !removed).put("favorites", state.getJSONArray("favorites"))
    }

    fun saveProgress(payload: JSONObject): JSONObject = synchronized(lock) {
        val seriesId = payload.optString("seriesId", "").trim()
        val episodeId = payload.optString("episodeId", "").trim()
        if (seriesId.isEmpty() || episodeId.isEmpty()) return JSONObject().put("ok", false)
        val history = state.optJSONArray("history") ?: JSONArray().also { state.put("history", it) }
        val existing = (0 until history.length())
            .mapNotNull { history.optJSONObject(it) }
            .firstOrNull { it.optString("seriesId") == seriesId }
        val entry = JSONObject()
            .put("seriesId", seriesId)
            .put("title", payload.optString("title", existing?.optString("title", "未命名短剧") ?: "未命名短剧"))
            .put("cover", payload.optString("cover", existing?.optString("cover", "") ?: ""))
            .put("episodeCount", payload.optInt("episodeCount", existing?.optInt("episodeCount", 0) ?: 0))
            .put("episodeId", episodeId)
            .put("episodeIndex", payload.optInt("episodeIndex", existing?.optInt("episodeIndex", 1) ?: 1))
            .put("positionMs", payload.optLong("positionMs", 0L).coerceAtLeast(0L))
            .put("durationMs", payload.optLong("durationMs", 0L).coerceAtLeast(0L))
            .put("updatedAt", System.currentTimeMillis())

        val next = JSONArray().put(entry)
        for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            if (item.optString("seriesId") != seriesId && next.length() < 200) {
                next.put(item)
            }
        }
        state.put("history", next)
        saveState()
        JSONObject().put("ok", true).put("entry", entry)
    }

    fun removeHistory(seriesId: String): JSONObject = synchronized(lock) {
        val history = state.optJSONArray("history") ?: JSONArray()
        val next = JSONArray()
        for (i in 0 until history.length()) {
            val item = history.optJSONObject(i) ?: continue
            if (item.optString("seriesId") != seriesId) next.put(item)
        }
        state.put("history", next)
        saveState()
        JSONObject().put("ok", true)
    }

    fun clearHistory(): JSONObject = synchronized(lock) {
        state.put("history", JSONArray())
        saveState()
        JSONObject().put("ok", true)
    }

    fun updateSettings(patch: JSONObject): JSONObject = synchronized(lock) {
        val settings = state.optJSONObject("settings") ?: defaultSettings().also { state.put("settings", it) }
        for (key in patch.keys()) {
            settings.put(key, patch.get(key))
        }
        state.put("settings", settings)
        saveState()
        JSONObject(settings.toString())
    }

    private fun loadState(): JSONObject {
        if (stateFile.isFile) {
            runCatching {
                val parsed = JSONObject(stateFile.readText(StandardCharsets.UTF_8))
                if (!parsed.has("favorites")) parsed.put("favorites", JSONArray())
                if (!parsed.has("history")) parsed.put("history", JSONArray())
                if (!parsed.has("settings")) parsed.put("settings", defaultSettings())
                return parsed
            }
        }
        return JSONObject()
            .put("favorites", JSONArray())
            .put("history", JSONArray())
            .put("settings", defaultSettings())
    }

    private fun defaultSettings(): JSONObject = JSONObject()
        .put("theme", "dark")
        .put("quality", "auto")
        .put("speed", 1.0)
        .put("autoPlayNext", true)
        .put("preloadNext", true)
        .put("danmakuEnabled", true)
        .put("danmakuOpacity", 0.85)
        .put("downloadDir", defaultDownloadDir().absolutePath)

    private fun saveState() {
        writeAtomically(stateFile, state.toString(2))
    }

    private fun writeAtomically(target: File, content: String) {
        target.parentFile?.mkdirs()
        val temp = Files.createTempFile(target.parentFile.toPath(), "hg-", ".tmp")
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8)
            Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
