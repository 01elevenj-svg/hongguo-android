package com.hongguo.desktop

import com.hongguo.account.protocol.RankBoard
import com.hongguo.account.protocol.RelatedWorksClient
import com.hongguo.account.protocol.WebsiteCatalogClient
import com.hongguo.account.protocol.seriesRating
import com.hongguo.android.comments.EpisodeCommentClient
import com.hongguo.android.comments.SeriesReviewApi
import com.hongguo.android.danmaku.DanmakuRepository
import com.hongguo.api.service.AppSource
import com.hongguo.api.service.Client
import com.hongguo.api.service.PlaybackDevice
import com.hongguo.api.service.PublicEpisodeSource
import com.hongguo.api.util.Json
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** Thin adapter exposing existing pure-JVM Hongguo services as clean JSON payloads for the desktop UI. */
class DesktopApiService {
    private val publicHttp = OkHttpClient.Builder()
        .callTimeout(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val websiteClient = WebsiteCatalogClient(publicHttp)
    private val relatedClient = RelatedWorksClient(publicHttp)
    private val commentClient = EpisodeCommentClient(publicHttp)
    private val danmakuRepository = DanmakuRepository(publicHttp)

    fun discover(feed: String, offset: Int, seenIds: List<String>): JSONObject {
        val start = offset.coerceAtLeast(0)
        val seen = seenTail(seenIds)
        return when (feed) {
            "comic" -> {
                val page = Client.rankPage("recommend", PAGE_SIZE, start, emptyList())
                JSONObject()
                    .put("items", cardsToJson(page.items))
                    .put("hasMore", page.hasMore)
                    .put("nextOffset", page.nextOffset)
            }
            "ai" -> {
                val page = Client.browsePage("ai_series", mapOf("sort" to "hot_score", "limit" to PAGE_SIZE.toString()), seen, start, emptyList())
                pagedCardsJson(page.items, page.hasMore, page.nextSkip, start, seen)
            }
            else -> {
                val page = Client.browsePage("short_play", mapOf("sort" to "hot_score", "limit" to PAGE_SIZE.toString()), seen, start, emptyList())
                pagedCardsJson(page.items, page.hasMore, page.nextSkip, start, seen)
            }
        }
    }

    fun filters(genre: String): JSONArray {
        val rows = Client.filters(genre.ifBlank { "short_play" })
        val keys = linkedMapOf(
            "category_dim_theme" to "theme",
            "category_dim_role" to "setting",
            "category_dim_epoch" to "background",
            "sort" to "sort",
            "gender" to "gender",
            "creation_status" to "status",
            "online_time" to "days",
        )
        val labels = mapOf(
            "theme" to "主题", "setting" to "设定", "background" to "背景", "sort" to "排序",
            "gender" to "受众", "status" to "状态", "days" to "上架时间",
        )
        val groups = linkedMapOf<String, Pair<String, LinkedHashMap<String, String>>>()
        for (raw in rows) {
            val row = Json.optObj(raw) ?: continue
            val type = Json.optStr(row["type"], "").trim()
            val key = keys[type] ?: type.takeIf { it in labels } ?: continue
            val label = Json.optStr(row["row_name"], "").trim().ifEmpty { labels.getValue(key) }
            val opts = groups.getOrPut(key) { label to linkedMapOf("" to "全部") }.second
            for (value in Json.optArr(row["items"])) {
                val item = Json.optObj(value) ?: continue
                val name = Json.optStr(item["name"] ?: item["show_name"], "").trim()
                var id = Json.optStr(item["id"] ?: item["selector_item_id"], "").trim()
                if (name.isEmpty()) continue
                if (name == "不限" || name.startsWith("全部") || id.equals("all", ignoreCase = true)) id = ""
                else if (id.isEmpty()) continue
                opts.putIfAbsent(id, name)
            }
        }
        val sortOpts = groups.getOrPut("sort") { "排序" to linkedMapOf("" to "全部") }.second
        sortOpts.putIfAbsent("hot_score", "最高热度")
        sortOpts.putIfAbsent("online_time", "最新上架")
        sortOpts.putIfAbsent("hot_collect", "最高收藏")

        val out = JSONArray()
        for ((key, pair) in groups) {
            if (pair.second.size <= 1) continue
            val optArr = JSONArray()
            for ((id, label) in pair.second) {
                optArr.put(JSONObject().put("id", id).put("label", label))
            }
            out.put(JSONObject().put("key", key).put("label", pair.first).put("options", optArr))
        }
        return out
    }

    fun browse(genre: String, options: Map<String, String>, offset: Int, seenIds: List<String>): JSONObject {
        val allowed = setOf("theme", "setting", "background", "sort", "gender", "status", "days")
        val clean = options.filterKeys { it in allowed }
            .mapValues { it.value.trim() }
            .filterValues { it.isNotEmpty() && !it.equals("all", ignoreCase = true) }
            .toMutableMap()
        clean["limit"] = PAGE_SIZE.toString()
        val start = offset.coerceAtLeast(0)
        val seen = seenTail(seenIds)
        val page = Client.browsePage(genre.ifBlank { "short_play" }, clean, seen, start)
        return pagedCardsJson(page.items, page.hasMore, page.nextSkip, start, seen)
    }

    fun rank(boardKey: String, page: Int): JSONObject {
        val board = when (boardKey.lowercase()) {
            "real" -> RankBoard.REAL
            "comic" -> RankBoard.COMIC
            "ai" -> RankBoard.AI
            else -> RankBoard.ALL
        }
        val res = websiteClient.rank(board, page.coerceIn(1, 100))
        val items = JSONArray()
        for (entry in res.entries) {
            items.put(
                JSONObject()
                    .put("id", entry.series.id)
                    .put("title", entry.series.title)
                    .put("cover", entry.series.cover)
                    .put("summary", entry.series.description)
                    .put("episodeCount", entry.episodeCount)
                    .put("rank", entry.rank)
                    .put("heat", entry.heat)
                    .put("score", entry.score ?: JSONObject.NULL),
            )
        }
        return JSONObject()
            .put("board", boardKey)
            .put("page", res.page)
            .put("totalPages", res.totalPages)
            .put("items", items)
    }

    fun calendar(genre: String, recent14: Boolean, offset: Int, seenIds: List<String>): JSONObject {
        val page = Client.calendarPage(genre.ifBlank { "short_play" }, recent14, PAGE_SIZE, seenIds, offset.coerceAtLeast(0))
        return JSONObject()
            .put("items", cardsToJson(page.items))
            .put("hasMore", page.hasMore)
            .put("nextOffset", page.nextSkip)
    }

    fun search(query: String, offset: Int): JSONObject {
        val clean = query.trim()
        if (clean.isEmpty()) return JSONObject().put("items", JSONArray()).put("hasMore", false).put("nextOffset", 0)
        val page = Client.searchPage(clean, 20, offset.coerceAtLeast(0))
        val items = JSONArray()
        for (raw in page.items) {
            val item = Json.optObj(raw) ?: continue
            val id = Json.optStr(item["series_id"], "")
            if (id.isBlank()) continue
            items.put(
                JSONObject()
                    .put("id", id)
                    .put("title", Json.optStr(item["title"], "未命名短剧"))
                    .put("cover", cleanUrl(Json.optStr(item["cover"], "")))
                    .put("episodeCount", Json.optInt(item["episode_cnt"], 0))
                    .put("summary", Json.optStr(item["abstract"], ""))
                    .put("studio", Json.optStr(item["copyright"], "").trim()),
            )
        }
        return JSONObject()
            .put("items", items)
            .put("hasMore", page.hasMore)
            .put("nextOffset", page.nextSkip)
    }

    fun suggestions(query: String): JSONArray {
        val list = runCatching { websiteClient.suggestions(query) }.getOrDefault(emptyList())
        return JSONArray(list)
    }

    fun detail(seriesId: String): JSONObject {
        require(seriesId.matches(Regex("[0-9]{1,30}"))) { "剧集编号无效" }
        val result = Client.getEpisodes(seriesId)
        val meta = Json.optObj(result["meta"]) ?: emptyMap<String, Any>()
        val isAlbum = Json.optInt(meta["content_type"], 0) == 1003
        val episodes = Json.optArr(result["episodes"]).mapNotNull { raw ->
            val item = Json.optObj(raw) ?: return@mapNotNull null
            val vid = Json.optStr(item["vid"], "")
            if (vid.isBlank()) return@mapNotNull null
            JSONObject()
                .put("id", vid)
                .put("index", Json.optInt(item["index"], 0))
                .put("title", Json.optStr(item["title"], ""))
                .put("commentCount", Json.optLong(item["comment_count"], 0L))
                .put("albumId", if (isAlbum) seriesId else "")
        }.sortedBy { it.optInt("index", 0) }
        if (episodes.isEmpty()) throw IllegalStateException("EMPTY_EPISODES")

        val cast = JSONArray()
        for (raw in Json.optArr(meta["celebrities"])) {
            val item = Json.optObj(raw) ?: continue
            val name = Json.optStr(item["nickname"], "").ifBlank { Json.optStr(item["演员"], "") }.trim()
            if (name.isBlank()) continue
            cast.put(
                JSONObject()
                    .put("name", name)
                    .put("role", Json.optStr(item["role_name"], "").ifBlank { Json.optStr(item["角色"], "") }.trim())
                    .put("avatar", cleanUrl(Json.optStr(item["avatar"], "").ifBlank { Json.optStr(item["头像"], "") })),
            )
        }
        val tags = (Json.optArr(meta["category"]) + Json.optArr(meta["tags"]))
            .filterIsInstance<String>()
            .map(String::trim)
            .filter { it.isNotBlank() && it.length <= 30 }
            .distinct()
            .take(12)

        return JSONObject()
            .put("id", seriesId)
            .put("title", Json.optStr(meta["title"], "未命名短剧"))
            .put("cover", cleanUrl(Json.optStr(meta["cover"], "")))
            .put("summary", Json.optStr(meta["abstract"], ""))
            .put("studio", Json.optStr(meta["copyright"], "").trim())
            .put("heatText", Json.optStr(meta["heat_text"], "").trim())
            .put("favorites", Json.optLong(meta["followed_cnt"], 0L))
            .put("score", seriesRating(meta["score_text"]) ?: JSONObject.NULL)
            .put("status", Json.optStr(meta["status"], ""))
            .put("tags", JSONArray(tags))
            .put("cast", cast)
            .put("episodes", JSONArray(episodes))
    }

    fun related(seriesId: String): JSONArray {
        val list = runCatching { relatedClient.related(seriesId) }.getOrDefault(emptyList())
        val arr = JSONArray()
        for (w in list) {
            arr.put(
                JSONObject()
                    .put("id", w.series.id)
                    .put("title", w.series.title)
                    .put("cover", w.series.cover)
                    .put("episodeCount", w.episodeCount)
                    .put("tag", w.season)
                    .put("releaseText", w.releaseText)
                    .put("upcoming", w.upcoming),
            )
        }
        return arr
    }

    fun danmaku(seriesId: String, episodeId: String, durationMs: Long, startMs: Long): JSONObject {
        val window = danmakuRepository.window(seriesId, episodeId, durationMs.coerceAtLeast(30_000L), startMs.coerceAtLeast(0L))
        val items = JSONArray()
        for (d in window.comments) {
            items.put(
                JSONObject()
                    .put("id", d.id)
                    .put("offsetMs", d.offsetMs)
                    .put("text", d.text)
                    .put("diggCount", d.diggCount),
            )
        }
        return JSONObject()
            .put("items", items)
            .put("nextStartMs", window.nextStartMs)
    }

    fun comments(seriesId: String, episodeId: String, cursor: String?): JSONObject {
        val page = commentClient.page(seriesId, episodeId, cursor?.takeIf { it.isNotBlank() }, null) {}
        val items = JSONArray()
        for (c in page.comments) {
            items.put(
                JSONObject()
                    .put("id", c.id)
                    .put("author", c.author)
                    .put("avatarUrl", c.avatarUrl ?: "")
                    .put("text", c.text)
                    .put("createdAtMillis", c.createdAtMillis ?: JSONObject.NULL)
                    .put("likes", c.likes),
            )
        }
        return JSONObject()
            .put("items", items)
            .put("nextCursor", page.nextCursor ?: "")
    }

    fun reviews(seriesId: String, offset: Int): JSONObject {
        val page = runBlocking { SeriesReviewApi.repository.page(seriesId, offset.coerceAtLeast(0)) }
        val items = JSONArray()
        for (r in page.items) {
            items.put(
                JSONObject()
                    .put("id", r.id)
                    .put("author", r.author)
                    .put("text", r.text)
                    .put("score", if (r.score > 0.0) r.score else JSONObject.NULL)
                    .put("likes", r.likes),
            )
        }
        return JSONObject()
            .put("items", items)
            .put("total", page.total ?: page.items.size)
            .put("hasMore", page.hasMore)
            .put("nextOffset", page.nextOffset)
    }

    private fun seenTail(ids: List<String>): List<String> = ids.asReversed().asSequence()
        .filter { it.matches(Regex("[0-9]{1,30}")) }
        .distinct()
        .take(180)
        .toList()
        .asReversed()

    private fun cardsToJson(rows: List<*>): JSONArray {
        val seen = HashSet<String>()
        val arr = JSONArray()
        for (raw in rows) {
            val row = Json.optObj(raw) ?: continue
            val id = Json.optStr(row["series_id"], "")
            if (!id.matches(Regex("[0-9]{1,30}")) || !seen.add(id)) continue
            arr.put(
                JSONObject()
                    .put("id", id)
                    .put("title", Json.optStr(row["title"], "").ifBlank { "未命名短剧" })
                    .put("cover", cleanUrl(Json.optStr(row["cover"], "")))
                    .put("episodeCount", Json.optInt(row["episode_cnt"], 0))
                    .put("summary", Json.optStr(row["abstract"], ""))
                    .put("firstEpisodeVid", Json.optStr(row["vid"], "").trim())
                    .put("studio", Json.optStr(row["copyright"], "").trim()),
            )
        }
        return arr
    }

    private fun pagedCardsJson(rows: List<*>, hasMore: Boolean, next: Int, offset: Int, seenIds: List<String>): JSONObject {
        val seenSet = seenIds.toHashSet()
        val rawArr = cardsToJson(rows)
        val filtered = JSONArray()
        for (i in 0 until rawArr.length()) {
            val item = rawArr.getJSONObject(i)
            if (item.getString("id") !in seenSet) filtered.put(item)
        }
        val cursor = next.coerceAtLeast(offset.coerceAtLeast(0))
        return JSONObject()
            .put("items", filtered)
            .put("hasMore", hasMore && filtered.length() > 0 && cursor > offset)
            .put("nextOffset", cursor)
    }

    private fun cleanUrl(value: String): String =
        value.replace("\\/", "/").replace("\\u002F", "/").replace("&amp;", "&")

    companion object {
        private const val PAGE_SIZE = 18

        fun readableError(error: Throwable, action: String): String {
            val chain = generateSequence(error) { it.cause }.take(8).toList()
            val hint = chain.joinToString(" ") { it.message.orEmpty() }.lowercase()
            if (chain.any { it is PublicEpisodeSource.GuestUnavailableException }) {
                return "播放服务暂未返回本集片源，请稍后重试。"
            }
            chain.filterIsInstance<PublicEpisodeSource.GuestPlaybackException>().firstOrNull()?.message?.let { return it }
            chain.firstNotNullOfOrNull { it as? AppSource.PlaybackRejectedException }?.let {
                return it.message ?: "播放服务拒绝请求，请稍后重试。"
            }
            if (chain.any { it is AppSource.EmptyPlaybackResponseException }) {
                return "播放服务连续返回空响应，请稍后重试或选择其他集。"
            }
            chain.filterIsInstance<PlaybackDevice.RegistrationException>().firstOrNull()?.message?.let { return it }
            return when {
                chain.any { it is UnknownHostException } -> "网络连接不可用，请检查网络后重试。"
                chain.any { it is SocketTimeoutException } -> "连接超时，请稍后重试。"
                chain.any { it is SSLException } -> "安全连接失败，请检查网络和系统时间。"
                hint.contains("empty_episodes") -> "暂时没有获取到可播放剧集，请稍后重试。"
                hint.contains("bytevc2") -> "该集目前只有无法解码的 ByteVC2 片源，请选择其他集。"
                hint.contains("无直链") || hint.contains("video_model") || hint.contains("片源") -> "该集片源暂时不可用，可重试或选择其他集。"
                hint.contains("不受支持的媒体地址") || hint.contains("媒体重定向") -> "媒体节点跳转受限，请重试或切换清晰度。"
                hint.contains("媒体请求失败（http") -> "${chain.firstOrNull { it.message?.contains("媒体请求失败（HTTP") == true }?.message ?: "媒体请求失败"}，请重试或切换清晰度。"
                hint.contains("媒体节点暂时不可用") || hint.contains("媒体分段") || hint.contains("媒体连接暂时失败") -> "媒体节点响应异常，请重试或切换清晰度。"
                hint.contains("app 接口 http") -> "播放接口响应异常，请稍后重试。"
                hint.contains("未返回播放信息") || hint.contains("未返回播放模型") || hint.contains("未提供本集播放信息") -> "该集播放信息暂未返回，请重试或选择其他集。"
                else -> "${action}失败，请重试。"
            }
        }
    }
}
