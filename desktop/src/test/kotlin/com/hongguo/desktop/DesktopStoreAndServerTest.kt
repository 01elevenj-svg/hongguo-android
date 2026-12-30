package com.hongguo.desktop

import com.hongguo.api.playback.AndroidPlaybackProfile
import com.hongguo.api.util.Config
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

class DesktopStoreAndServerTest {
    @Rule
    @JvmField
    val temp = TemporaryFolder()

    @Test
    fun storePersistsDeviceIdFavoritesHistoryAndSettings() {
        val dir = temp.newFolder("store")
        val store = DesktopStore(dir)
        val firstId = store.getOrCreateDeviceId()
        assertTrue(firstId.matches(Regex("[0-9]{10,20}")))
        assertEquals(firstId, DesktopStore(dir).getOrCreateDeviceId())

        val favRes = store.toggleFavorite(JSONObject().put("id", "1001").put("title", "测试短剧").put("episodeCount", 80))
        assertTrue(favRes.getBoolean("favorited"))
        store.saveProgress(
            JSONObject()
                .put("seriesId", "1001")
                .put("title", "测试短剧")
                .put("episodeId", "9001")
                .put("episodeIndex", 12)
                .put("positionMs", 45000L)
                .put("durationMs", 120000L),
        )
        store.updateSettings(JSONObject().put("theme", "light").put("speed", 1.5))

        val reloaded = DesktopStore(dir).snapshot()
        assertEquals(1, reloaded.getJSONArray("favorites").length())
        assertEquals(12, reloaded.getJSONArray("history").getJSONObject(0).getInt("episodeIndex"))
        assertEquals("light", reloaded.getJSONObject("settings").getString("theme"))
        assertEquals(1.5, reloaded.getJSONObject("settings").getDouble("speed"), 0.001)

        val removed = store.toggleFavorite(JSONObject().put("id", "1001"))
        assertFalse(removed.getBoolean("favorited"))
    }

    @Test
    fun serverServesWebAssetsHeartbeatAndLibraryEndpoints() {
        val root = temp.newFolder("server")
        val cache = File(root, "cache").apply { mkdirs() }
        val store = DesktopStore(root)
        val upstream = DesktopServer::class.java.getResourceAsStream("/upstream.json")!!
            .bufferedReader().use { it.readText() }
        Config.initialize(upstream, cache.absolutePath, store.getOrCreateDeviceId(), AndroidPlaybackProfile.DEFAULT_HARDWARE)

        val server = DesktopServer(store, root, requestedPort = 0, autoExitOnClose = false)
        val port = server.start()
        try {
            val htmlConn = URI("http://127.0.0.1:$port/").toURL().openConnection() as HttpURLConnection
            assertEquals(200, htmlConn.responseCode)
            val html = htmlConn.inputStream.bufferedReader().use { it.readText() }
            assertTrue(html.contains("有个果"))

            val hbConn = URI("http://127.0.0.1:$port/api/heartbeat").toURL().openConnection() as HttpURLConnection
            assertEquals(200, hbConn.responseCode)
            assertTrue(hbConn.inputStream.bufferedReader().use { it.readText() }.contains("\"ok\":true"))

            val libConn = URI("http://127.0.0.1:$port/api/library").toURL().openConnection() as HttpURLConnection
            assertEquals(200, libConn.responseCode)
            val libJson = JSONObject(libConn.inputStream.bufferedReader().use { it.readText() })
            assertTrue(libJson.has("favorites"))
            assertTrue(libJson.has("history"))
            assertTrue(libJson.has("settings"))
        } finally {
            server.stop()
        }
    }
}
