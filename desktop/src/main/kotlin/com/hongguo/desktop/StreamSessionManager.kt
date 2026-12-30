package com.hongguo.desktop

import com.hongguo.api.service.AppSource
import com.hongguo.api.service.ProgressiveMedia
import com.hongguo.api.service.Stream
import com.sun.net.httpserver.HttpExchange
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Manages on-demand decrypted MP4 streaming sessions, preloading, and local MP4 downloads. */
class StreamSessionManager(private val store: DesktopStore) : Closeable {
    data class PreparedSession(
        val sessionId: String,
        val cacheKey: String,
        val episodeId: String,
        val seriesId: String,
        val qualityLabel: String,
        val progressive: ProgressiveMedia.Session?,
        val filePath: String?,
        val totalLength: Long,
        val createdAt: Long = System.currentTimeMillis(),
    )

    data class DownloadRecord(
        val taskId: String,
        val seriesId: String,
        val seriesTitle: String,
        val episodeId: String,
        val episodeIndex: Int,
        val quality: String,
        @Volatile var state: String = "queued",
        @Volatile var stage: String = "排队中",
        @Volatile var done: Long = 0L,
        @Volatile var total: Long = -1L,
        @Volatile var filePath: String = "",
        @Volatile var error: String = "",
        val createdAt: Long = System.currentTimeMillis(),
    )

    private val sessionLock = Any()
    private val sessionsById = LinkedHashMap<String, PreparedSession>(12, 0.75f, true)
    private val sessionIdByKey = HashMap<String, String>()
    private val inFlightPrepares = ConcurrentHashMap<String, Any>()
    private val preloadExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "hg-preload").apply { isDaemon = true }
    }
    private val downloadExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "hg-download").apply { isDaemon = true }
    }
    private val downloads = ConcurrentHashMap<String, DownloadRecord>()
    private val downloadOrder = mutableListOf<String>()
    private val closed = AtomicBoolean(false)

    fun prepare(
        episodeId: String,
        seriesId: String,
        quality: String = "auto",
        albumId: String = "",
        forceRefresh: Boolean = false,
    ): PreparedSession {
        require(episodeId.matches(Regex("[0-9]{1,30}"))) { "分集编号无效" }
        val normQuality = quality.trim().ifEmpty { "auto" }
        val cacheKey = "$seriesId|$episodeId|$normQuality|$albumId"

        if (!forceRefresh) {
            synchronized(sessionLock) {
                val existingId = sessionIdByKey[cacheKey]
                val existing = existingId?.let { sessionsById[it] }
                if (existing != null && isUsable(existing)) return existing
            }
        }

        val keyLock = inFlightPrepares.computeIfAbsent(cacheKey) { Any() }
        synchronized(keyLock) {
            if (!forceRefresh) {
                synchronized(sessionLock) {
                    val existingId = sessionIdByKey[cacheKey]
                    val existing = existingId?.let { sessionsById[it] }
                    if (existing != null && isUsable(existing)) return existing
                }
            }
            val prepared = openFreshSession(cacheKey, episodeId, seriesId, normQuality, albumId)
            synchronized(sessionLock) {
                val oldId = sessionIdByKey.put(cacheKey, prepared.sessionId)
                if (oldId != null && oldId != prepared.sessionId) {
                    sessionsById.remove(oldId)?.let(::releaseEntry)
                }
                sessionsById[prepared.sessionId] = prepared
                while (sessionsById.size > MAX_LIVE_SESSIONS) {
                    val oldestKey = sessionsById.keys.first()
                    if (oldestKey == prepared.sessionId) break
                    val evicted = sessionsById.remove(oldestKey)
                    if (evicted != null) {
                        if (sessionIdByKey[evicted.cacheKey] == evicted.sessionId) {
                            sessionIdByKey.remove(evicted.cacheKey)
                        }
                        releaseEntry(evicted)
                    }
                }
            }
            return prepared
        }
    }

    fun preloadAsync(episodeId: String, seriesId: String, quality: String = "auto", albumId: String = "") {
        if (closed.get() || !episodeId.matches(Regex("[0-9]{1,30}"))) return
        preloadExecutor.submit {
            runCatching {
                val session = prepare(episodeId, seriesId, quality, albumId, forceRefresh = false)
                val prog = session.progressive ?: return@runCatching
                if (prog.retain()) {
                    try {
                        prog.newReader().use { reader ->
                            val buf = ByteArray(64 * 1024)
                            var pos = 0L
                            val limit = minOf(prog.length(), 512L * 1024L)
                            while (pos < limit && !Thread.currentThread().isInterrupted && !closed.get()) {
                                val n = reader.read(pos, buf, 0, minOf(buf.size.toLong(), limit - pos).toInt())
                                if (n <= 0) break
                                pos += n
                            }
                        }
                    } finally {
                        prog.close()
                    }
                }
            }
        }
    }

    fun serveStream(sessionId: String, exchange: HttpExchange) {
        val entry = synchronized(sessionLock) { sessionsById[sessionId] }
        if (entry == null) {
            sendPlain(exchange, 404, "Session not found")
            return
        }
        val total = entry.totalLength
        if (total <= 0) {
            sendPlain(exchange, 500, "Empty media")
            return
        }
        val rangeHeader = exchange.requestHeaders.getFirst("Range")
        var start = 0L
        var end = total - 1
        var isRange = false
        if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val spec = rangeHeader.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val left = spec.substring(0, dash).trim()
                val right = spec.substring(dash + 1).trim()
                try {
                    if (left.isEmpty() && right.isNotEmpty()) {
                        val suffix = right.toLong()
                        start = (total - suffix).coerceAtLeast(0L)
                        end = total - 1
                    } else {
                        start = left.toLong()
                        end = if (right.isEmpty()) total - 1 else minOf(right.toLong(), total - 1)
                    }
                    isRange = true
                } catch (_: NumberFormatException) {
                    sendPlain(exchange, 416, "Invalid Range")
                    return
                }
            }
        }
        if (start < 0 || start >= total || end < start) {
            exchange.responseHeaders.set("Content-Range", "bytes */$total")
            exchange.sendResponseHeaders(416, -1)
            exchange.close()
            return
        }
        val contentLength = end - start + 1
        exchange.responseHeaders.set("Content-Type", "video/mp4")
        exchange.responseHeaders.set("Accept-Ranges", "bytes")
        exchange.responseHeaders.set("Cache-Control", "no-store")
        if (isRange) {
            exchange.responseHeaders.set("Content-Range", "bytes $start-$end/$total")
            exchange.sendResponseHeaders(206, contentLength)
        } else {
            exchange.sendResponseHeaders(200, contentLength)
        }
        if ("HEAD".equals(exchange.requestMethod, ignoreCase = true)) {
            exchange.close()
            return
        }

        val prog = entry.progressive
        if (prog != null) {
            if (!prog.retain()) {
                exchange.close()
                return
            }
            try {
                prog.newReader().use { reader ->
                    exchange.responseBody.use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var pos = start
                        var remaining = contentLength
                        while (remaining > 0 && !closed.get()) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val n = reader.read(pos, buffer, 0, toRead)
                            if (n <= 0) break
                            out.write(buffer, 0, n)
                            pos += n
                            remaining -= n
                        }
                    }
                }
            } catch (_: IOException) {
                // Client cancelled range request or seeked away; expected for video playback.
            } finally {
                prog.close()
                exchange.close()
            }
        } else if (entry.filePath != null) {
            try {
                RandomAccessFile(entry.filePath, "r").use { raf ->
                    raf.seek(start)
                    exchange.responseBody.use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var remaining = contentLength
                        while (remaining > 0 && !closed.get()) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val n = raf.read(buffer, 0, toRead)
                            if (n <= 0) break
                            out.write(buffer, 0, n)
                            remaining -= n
                        }
                    }
                }
            } catch (_: IOException) {
                // Client aborted stream.
            } finally {
                exchange.close()
            }
        }
    }

    fun startDownload(
        seriesId: String,
        seriesTitle: String,
        episodeId: String,
        episodeIndex: Int,
        quality: String = "auto",
        albumId: String = "",
    ): JSONObject {
        require(episodeId.matches(Regex("[0-9]{1,30}"))) { "分集编号无效" }
        val taskId = UUID.randomUUID().toString().substring(0, 8)
        val record = DownloadRecord(
            taskId = taskId,
            seriesId = seriesId,
            seriesTitle = seriesTitle.ifBlank { "未命名短剧" },
            episodeId = episodeId,
            episodeIndex = episodeIndex,
            quality = quality.ifBlank { "auto" },
        )
        downloads[taskId] = record
        synchronized(downloadOrder) {
            downloadOrder.add(0, taskId)
            if (downloadOrder.size > 100) {
                val drop = downloadOrder.removeAt(downloadOrder.lastIndex)
                downloads.remove(drop)
            }
        }
        downloadExecutor.submit {
            runDownload(record, albumId)
        }
        return record.toJson()
    }

    fun listDownloads(): JSONArray {
        val ids = synchronized(downloadOrder) { downloadOrder.toList() }
        val arr = JSONArray()
        for (id in ids) {
            downloads[id]?.let { arr.put(it.toJson()) }
        }
        return arr
    }

    private fun runDownload(record: DownloadRecord, albumId: String) {
        record.state = "running"
        record.stage = "正在获取片源"
        val dir = File(store.effectiveDownloadDir(), sanitizeFileName(record.seriesTitle))
        dir.mkdirs()
        val epLabel = "第%03d集".format(record.episodeIndex.coerceAtLeast(1))
        val target = File(dir, "${sanitizeFileName(record.seriesTitle)}_${epLabel}.mp4")
        val staging = File(dir, "${target.name}.downloading")
        val progress = object : Stream.Progress {
            override fun update(stage: String, done: Long, total: Long) {
                record.stage = when (stage) {
                    "waiting" -> "等待队列"
                    "resolving" -> "获取片源"
                    "downloading" -> "下载中"
                    "processing" -> "解密封装"
                    "ready", "cached" -> "完成"
                    else -> stage
                }
                record.done = done
                record.total = total
            }
            override fun isCancelled(): Boolean = closed.get() || Thread.currentThread().isInterrupted
        }
        try {
            val track = fetchTrackWithRetry(record.episodeId, record.seriesId, record.quality, albumId)
            Stream.prepareForDownload(track, staging.toPath(), progress)
            try {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            record.filePath = target.absolutePath
            record.done = target.length()
            record.total = target.length()
            record.stage = "已完成"
            record.state = "completed"
        } catch (error: Exception) {
            runCatching { Files.deleteIfExists(staging.toPath()) }
            record.state = "failed"
            record.stage = "下载失败"
            record.error = DesktopApiService.readableError(error, "下载")
        }
    }

    private fun openFreshSession(
        cacheKey: String,
        episodeId: String,
        seriesId: String,
        quality: String,
        albumId: String,
    ): PreparedSession {
        Stream.cachedPath(episodeId, quality)?.let { cachedPath ->
            val file = File(cachedPath)
            if (file.isFile && file.length() > 0) {
                Stream.pin(cachedPath)
                return PreparedSession(
                    sessionId = UUID.randomUUID().toString(),
                    cacheKey = cacheKey,
                    episodeId = episodeId,
                    seriesId = seriesId,
                    qualityLabel = quality.takeUnless { it == "auto" || it == "best" }.orEmpty(),
                    progressive = null,
                    filePath = cachedPath,
                    totalLength = file.length(),
                )
            }
        }
        val noopProgress = object : Stream.Progress {
            override fun update(stage: String, done: Long, total: Long) {}
            override fun isCancelled(): Boolean = closed.get() || Thread.currentThread().isInterrupted
        }
        var activeTrack = fetchTrackWithRetry(episodeId, seriesId, quality, albumId)
        var label = activeTrack.definition.orEmpty().takeUnless { it == "?" }.orEmpty()
        return try {
            val session = try {
                ProgressiveMedia.open(activeTrack, noopProgress)
            } catch (unsupported: ProgressiveMedia.UnsupportedException) {
                throw unsupported
            } catch (firstError: IOException) {
                if (closed.get() || Thread.currentThread().isInterrupted) throw firstError
                val refreshed = try {
                    fetchTrackWithRetry(episodeId, seriesId, quality, albumId)
                } catch (_: Exception) {
                    throw firstError
                }
                activeTrack = refreshed
                label = refreshed.definition.orEmpty().takeUnless { it == "?" }.orEmpty()
                ProgressiveMedia.open(activeTrack, noopProgress)
            }
            PreparedSession(
                sessionId = UUID.randomUUID().toString(),
                cacheKey = cacheKey,
                episodeId = episodeId,
                seriesId = seriesId,
                qualityLabel = label,
                progressive = session,
                filePath = null,
                totalLength = session.length(),
            )
        } catch (_: ProgressiveMedia.UnsupportedException) {
            val path = Stream.prepare(episodeId, quality, activeTrack, noopProgress)
            val file = File(path)
            Stream.pin(path)
            PreparedSession(
                sessionId = UUID.randomUUID().toString(),
                cacheKey = cacheKey,
                episodeId = episodeId,
                seriesId = seriesId,
                qualityLabel = label,
                progressive = null,
                filePath = path,
                totalLength = file.length(),
            )
        }
    }

    private fun fetchTrackWithRetry(episodeId: String, seriesId: String, quality: String, albumId: String): Stream.VideoTrack {
        fun callOnce(): Stream.VideoTrack =
            if (albumId.isNotBlank()) AppSource.fetchAlbumChild(episodeId, quality, albumId)
            else AppSource.fetch(episodeId, quality, seriesId.ifBlank { null })
        return try {
            callOnce()
        } catch (empty: AppSource.EmptyPlaybackResponseException) {
            if (closed.get() || Thread.currentThread().isInterrupted) throw empty
            callOnce()
        }
    }

    private fun isUsable(entry: PreparedSession): Boolean {
        if (System.currentTimeMillis() - entry.createdAt > SESSION_TTL_MS) return false
        val prog = entry.progressive
        if (prog != null) {
            if (!prog.retain()) return false
            prog.close()
            return true
        }
        val path = entry.filePath ?: return false
        return File(path).isFile
    }

    private fun releaseEntry(entry: PreparedSession) {
        runCatching { entry.progressive?.close() }
        entry.filePath?.let { runCatching { Stream.unpin(it) } }
    }

    private fun sendPlain(exchange: HttpExchange, code: Int, text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "text/plain; charset=utf-8")
        exchange.sendResponseHeaders(code, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun DownloadRecord.toJson(): JSONObject = JSONObject()
        .put("taskId", taskId)
        .put("seriesId", seriesId)
        .put("seriesTitle", seriesTitle)
        .put("episodeId", episodeId)
        .put("episodeIndex", episodeIndex)
        .put("quality", quality)
        .put("state", state)
        .put("stage", stage)
        .put("done", done)
        .put("total", total)
        .put("filePath", filePath)
        .put("error", error)
        .put("createdAt", createdAt)

    private fun sanitizeFileName(raw: String): String =
        raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().ifEmpty { "drama" }.take(60)

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        preloadExecutor.shutdownNow()
        downloadExecutor.shutdownNow()
        synchronized(sessionLock) {
            sessionsById.values.forEach(::releaseEntry)
            sessionsById.clear()
            sessionIdByKey.clear()
        }
    }

    companion object {
        private const val MAX_LIVE_SESSIONS = 6
        private const val SESSION_TTL_MS = 20 * 60 * 1000L
    }
}
