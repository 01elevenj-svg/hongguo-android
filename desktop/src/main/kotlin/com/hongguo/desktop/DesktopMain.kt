package com.hongguo.desktop

import com.hongguo.api.playback.AndroidPlaybackProfile
import com.hongguo.api.service.AppSource
import com.hongguo.api.service.PlaybackDevice
import com.hongguo.api.util.Config
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import java.awt.Desktop
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Entry point for Hongguo Desktop: initializes the shared JVM core, serves local UI + streaming, and opens an app window. */
fun main(args: Array<String>) {
    var requestedPort = 0
    var openWindow = true
    var autoExitOnClose = true
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--port" -> if (i + 1 < args.size) requestedPort = args[++i].toIntOrNull() ?: 0
            "--no-window", "--headless" -> {
                openWindow = false
                autoExitOnClose = false
            }
            "--keep-alive" -> autoExitOnClose = false
        }
        i++
    }

    val dataRoot = resolveAppDataDir()
    val mediaCacheDir = File(dataRoot, "media-cache").apply { mkdirs() }
    val identityDir = File(dataRoot, "identity").apply { mkdirs() }
    val store = DesktopStore(dataRoot)
    val deviceId = store.getOrCreateDeviceId()

    val upstreamJson = DesktopServer::class.java.getResourceAsStream("/upstream.json")
        ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }
        ?: error("Missing bundled upstream.json resource")

    val hardware = AndroidPlaybackProfile.DEFAULT_HARDWARE
    AndroidPlaybackProfile.setCurrentHardware(hardware)
    Config.initialize(upstreamJson, mediaCacheDir.absolutePath, deviceId, hardware)
    AppSource.initializePlaybackIdentityStorage(identityDir, hardware)
    PlaybackDevice.initializeRecommendationIdentityStorage(identityDir, hardware)
    PlaybackDevice.setRecommendationForeground(true)

    val desktopServer = DesktopServer(store, dataRoot, requestedPort, autoExitOnClose)
    Runtime.getRuntime().addShutdownHook(Thread { desktopServer.stop() })
    val port = desktopServer.start()
    val url = "http://127.0.0.1:$port/"
    println("Hongguo Desktop running at $url")

    if (openWindow) {
        launchDesktopWindow(url, File(dataRoot, "webview-profile"))
    }
}

internal fun resolveAppDataDir(): File {
    val appData = System.getenv("APPDATA")
    val base = if (!appData.isNullOrBlank()) File(appData, "HongguoDesktop")
    else File(System.getProperty("user.home", "."), ".hongguo-desktop")
    base.mkdirs()
    return base
}

internal fun launchDesktopWindow(url: String, profileDir: File) {
    profileDir.mkdirs()
    val isWindows = System.getProperty("os.name", "").lowercase().contains("win")
    if (isWindows) {
        val candidates = listOfNotNull(
            File("C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe"),
            File("C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe"),
            System.getenv("LOCALAPPDATA")?.let { File(it, "Microsoft\\Edge\\Application\\msedge.exe") },
            File("C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe"),
            File("C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe"),
            System.getenv("LOCALAPPDATA")?.let { File(it, "Google\\Chrome\\Application\\chrome.exe") },
        )
        val browser = candidates.firstOrNull { it.isFile }
        if (browser != null) {
            runCatching {
                ProcessBuilder(
                    browser.absolutePath,
                    "--app=$url",
                    "--user-data-dir=${profileDir.absolutePath}",
                    "--window-size=1320,860",
                    "--no-first-run",
                    "--no-default-browser-check",
                ).start()
                return
            }
        }
    }
    runCatching {
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(URI(url))
        }
    }
}

class DesktopServer(
    private val store: DesktopStore,
    private val dataRoot: File,
    private val requestedPort: Int = 0,
    private val autoExitOnClose: Boolean = false,
) {
    private val api = DesktopApiService()
    private val streams = StreamSessionManager(store)
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "hg-http").apply { isDaemon = false }
    }
    private val watchdog: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "hg-watchdog").apply { isDaemon = true }
    }
    private val lastHeartbeatMs = AtomicLong(0L)
    private val everConnected = AtomicBoolean(false)
    private val stopped = AtomicBoolean(false)
    private var server: HttpServer? = null

    fun start(): Int {
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", requestedPort), 64)
        http.executor = executor
        http.createContext("/") { ex -> handleStatic(ex) }
        http.createContext("/api/") { ex -> handleApi(ex) }
        http.start()
        server = http

        if (autoExitOnClose) {
            val startedAt = System.currentTimeMillis()
            watchdog.scheduleAtFixedRate({
                val now = System.currentTimeMillis()
                val seen = everConnected.get()
                val last = lastHeartbeatMs.get()
                // Give initial launch 45s to connect; after connected, exit 5s after last window closes.
                if ((!seen && now - startedAt > 45_000L) || (seen && now - last > 5_000L)) {
                    stop()
                    System.exit(0)
                }
            }, 3, 2, TimeUnit.SECONDS)
        }
        return http.address.port
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        runCatching { watchdog.shutdownNow() }
        runCatching { server?.stop(0) }
        runCatching { streams.close() }
        runCatching { executor.shutdownNow() }
    }

    private fun handleStatic(ex: HttpExchange) {
        val path = ex.requestURI.path.orEmpty()
        val resource = when (path) {
            "/", "/index.html" -> "/web/index.html" to "text/html; charset=utf-8"
            "/app.css" -> "/web/app.css" to "text/css; charset=utf-8"
            "/app.js" -> "/web/app.js" to "application/javascript; charset=utf-8"
            "/logo.png", "/favicon.ico" -> "/logo.png" to "image/png"
            else -> null
        }
        if (resource == null) {
            sendText(ex, 404, "Not Found")
            return
        }
        val bytes = DesktopServer::class.java.getResourceAsStream(resource.first)?.use { it.readBytes() }
        if (bytes == null) {
            sendText(ex, 404, "Resource missing")
            return
        }
        ex.responseHeaders.set("Content-Type", resource.second)
        ex.responseHeaders.set("Cache-Control", "no-cache")
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun handleApi(ex: HttpExchange) {
        val path = ex.requestURI.path.orEmpty()
        val query = parseQuery(ex.requestURI.rawQuery)
        try {
            if (path.startsWith("/api/stream/")) {
                val sid = path.removePrefix("/api/stream/").trim()
                streams.serveStream(sid, ex)
                return
            }
            when (path) {
                "/api/heartbeat" -> {
                    everConnected.set(true)
                    lastHeartbeatMs.set(System.currentTimeMillis())
                    sendJson(ex, 200, JSONObject().put("ok", true))
                }
                "/api/discover" -> {
                    val feed = query["feed"] ?: "recommend"
                    val offset = query["offset"]?.toIntOrNull() ?: 0
                    val seen = splitCsv(query["seen"])
                    sendJson(ex, 200, api.discover(feed, offset, seen))
                }
                "/api/filters" -> {
                    val genre = query["genre"] ?: "short_play"
                    sendJson(ex, 200, JSONObject().put("groups", api.filters(genre)))
                }
                "/api/browse" -> {
                    val genre = query["genre"] ?: "short_play"
                    val offset = query["offset"]?.toIntOrNull() ?: 0
                    val seen = splitCsv(query["seen"])
                    val opts = query.filterKeys { it !in setOf("genre", "offset", "seen") }
                    sendJson(ex, 200, api.browse(genre, opts, offset, seen))
                }
                "/api/rank" -> {
                    val board = query["board"] ?: "all"
                    val page = query["page"]?.toIntOrNull() ?: 1
                    sendJson(ex, 200, api.rank(board, page))
                }
                "/api/calendar" -> {
                    val genre = query["genre"] ?: "short_play"
                    val recent14 = query["recent14"] == "true" || query["recent14"] == "1"
                    val offset = query["offset"]?.toIntOrNull() ?: 0
                    val seen = splitCsv(query["seen"])
                    sendJson(ex, 200, api.calendar(genre, recent14, offset, seen))
                }
                "/api/search" -> {
                    val q = query["q"].orEmpty()
                    val offset = query["offset"]?.toIntOrNull() ?: 0
                    sendJson(ex, 200, api.search(q, offset))
                }
                "/api/suggestions" -> {
                    val q = query["q"].orEmpty()
                    sendJson(ex, 200, JSONObject().put("items", api.suggestions(q)))
                }
                "/api/detail" -> {
                    val id = query["id"].orEmpty()
                    sendJson(ex, 200, api.detail(id))
                }
                "/api/related" -> {
                    val id = query["id"].orEmpty()
                    sendJson(ex, 200, JSONObject().put("items", api.related(id)))
                }
                "/api/prepare" -> {
                    val body = readJsonBody(ex)
                    val epId = body.optString("episodeId", query["episodeId"].orEmpty())
                    val seriesId = body.optString("seriesId", query["seriesId"].orEmpty())
                    val quality = body.optString("quality", query["quality"] ?: "auto")
                    val albumId = body.optString("albumId", query["albumId"].orEmpty())
                    val force = body.optBoolean("force", false)
                    val session = streams.prepare(epId, seriesId, quality, albumId, force)
                    val nextEpId = body.optString("nextEpisodeId", "")
                    if (nextEpId.isNotBlank() && store.snapshot().optJSONObject("settings")?.optBoolean("preloadNext", true) != false) {
                        streams.preloadAsync(nextEpId, seriesId, quality, albumId)
                    }
                    sendJson(
                        ex, 200,
                        JSONObject()
                            .put("sessionId", session.sessionId)
                            .put("streamUrl", "/api/stream/${session.sessionId}")
                            .put("qualityLabel", session.qualityLabel)
                            .put("length", session.totalLength),
                    )
                }
                "/api/danmaku" -> {
                    val seriesId = query["seriesId"].orEmpty()
                    val episodeId = query["episodeId"].orEmpty()
                    val durationMs = query["durationMs"]?.toLongOrNull() ?: 60_000L
                    val startMs = query["startMs"]?.toLongOrNull() ?: 0L
                    sendJson(ex, 200, api.danmaku(seriesId, episodeId, durationMs, startMs))
                }
                "/api/comments" -> {
                    val seriesId = query["seriesId"].orEmpty()
                    val episodeId = query["episodeId"].orEmpty()
                    val cursor = query["cursor"]
                    sendJson(ex, 200, api.comments(seriesId, episodeId, cursor))
                }
                "/api/reviews" -> {
                    val seriesId = query["seriesId"].orEmpty()
                    val offset = query["offset"]?.toIntOrNull() ?: 0
                    sendJson(ex, 200, api.reviews(seriesId, offset))
                }
                "/api/library" -> {
                    sendJson(ex, 200, store.snapshot())
                }
                "/api/library/favorite" -> {
                    val body = readJsonBody(ex)
                    sendJson(ex, 200, store.toggleFavorite(body))
                }
                "/api/library/progress" -> {
                    val body = readJsonBody(ex)
                    sendJson(ex, 200, store.saveProgress(body))
                }
                "/api/library/history/remove" -> {
                    val body = readJsonBody(ex)
                    sendJson(ex, 200, store.removeHistory(body.optString("seriesId", "")))
                }
                "/api/library/history/clear" -> {
                    sendJson(ex, 200, store.clearHistory())
                }
                "/api/settings" -> {
                    val body = readJsonBody(ex)
                    sendJson(ex, 200, store.updateSettings(body))
                }
                "/api/download" -> {
                    if ("POST".equals(ex.requestMethod, ignoreCase = true)) {
                        val body = readJsonBody(ex)
                        val task = streams.startDownload(
                            seriesId = body.optString("seriesId", ""),
                            seriesTitle = body.optString("seriesTitle", ""),
                            episodeId = body.optString("episodeId", ""),
                            episodeIndex = body.optInt("episodeIndex", 1),
                            quality = body.optString("quality", "auto"),
                            albumId = body.optString("albumId", ""),
                        )
                        sendJson(ex, 200, task)
                    } else {
                        sendJson(
                            ex, 200,
                            JSONObject()
                                .put("downloadDir", store.effectiveDownloadDir().absolutePath)
                                .put("items", streams.listDownloads()),
                        )
                    }
                }
                "/api/download/open-folder" -> {
                    val body = readJsonBody(ex)
                    val targetPath = body.optString("path", "").trim()
                    val target = if (targetPath.isNotEmpty() && File(targetPath).exists()) File(targetPath) else store.effectiveDownloadDir()
                    openInFileManager(target)
                    sendJson(ex, 200, JSONObject().put("ok", true))
                }
                else -> sendJson(ex, 404, JSONObject().put("error", "未知接口"))
            }
        } catch (error: Throwable) {
            val action = when {
                path.startsWith("/api/prepare") -> "准备播放"
                path.startsWith("/api/search") -> "搜索"
                path.startsWith("/api/detail") -> "加载详情"
                path.startsWith("/api/comments") -> "加载评论"
                path.startsWith("/api/danmaku") -> "加载弹幕"
                else -> "请求"
            }
            sendJson(ex, 500, JSONObject().put("error", DesktopApiService.readableError(error, action)))
        }
    }

    private fun openInFileManager(target: File) {
        val isWindows = System.getProperty("os.name", "").lowercase().contains("win")
        runCatching {
            if (isWindows) {
                if (target.isFile) ProcessBuilder("explorer.exe", "/select,", target.absolutePath).start()
                else ProcessBuilder("explorer.exe", target.absolutePath).start()
            } else if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().open(if (target.isFile) target.parentFile else target)
            }
        }
    }

    private fun readJsonBody(ex: HttpExchange): JSONObject {
        val text = ex.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }.trim()
        return if (text.isEmpty()) JSONObject() else JSONObject(text)
    }

    private fun sendJson(ex: HttpExchange, code: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun sendText(ex: HttpExchange, code: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val idx = pair.indexOf('=')
            if (idx < 0) out[decode(pair)] = ""
            else out[decode(pair.substring(0, idx))] = decode(pair.substring(idx + 1))
        }
        return out
    }

    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s, StandardCharsets.UTF_8.name()) }.getOrDefault(s)

    private fun splitCsv(raw: String?): List<String> =
        raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
}
