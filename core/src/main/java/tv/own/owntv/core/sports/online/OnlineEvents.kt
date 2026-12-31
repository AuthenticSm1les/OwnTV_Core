package tv.own.owntv.core.sports.online

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.sports.model.Match
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale

/** One external event provider endpoint (companion events app or any compatible JSON provider). */
data class OnlineProviderConfig(
    val id: String,
    val name: String,
    val baseUrl: String,
    val enabled: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("baseUrl", baseUrl).put("enabled", enabled)
}

/** Provider config persistence/import/export: {"providers":[...]}, an array, or one object. */
object OnlineEventProviders {
    const val MAX_PROVIDERS = 20

    val defaults: List<OnlineProviderConfig> = listOf(
        OnlineProviderConfig("local-events-provider", "OwnTV Events Provider", "http://127.0.0.1:8765"),
    )

    fun sanitize(list: List<OnlineProviderConfig>): List<OnlineProviderConfig> {
        val out = LinkedHashMap<String, OnlineProviderConfig>()
        for (p in list) {
            if (out.size >= MAX_PROVIDERS) break
            val id = p.id.trim().lowercase(Locale.ROOT).replace(Regex("[^a-z0-9._-]+"), "-").trim('-', '.', '_')
            val base = p.baseUrl.trim().trimEnd('/')
            if (id.isEmpty() || id in out || !(base.startsWith("http://", true) || base.startsWith("https://", true))) continue
            out[id] = OnlineProviderConfig(id, p.name.trim().take(64).ifEmpty { id }, base.take(400), p.enabled)
        }
        return out.values.toList()
    }

    fun parseStored(arr: JSONArray?): List<OnlineProviderConfig> =
        sanitize((0 until (arr?.length() ?: 0)).mapNotNull { arr?.optJSONObject(it)?.let(::fromJsonObject) })

    private fun fromJsonObject(o: JSONObject): OnlineProviderConfig? {
        val base = o.optString("baseUrl").ifBlank { o.optString("url") }
        if (base.isBlank()) return null
        val id = o.optString("id").ifBlank { return null }
        return OnlineProviderConfig(id, o.optString("name").ifBlank { id }, base, o.optBoolean("enabled", true))
    }

    fun fromJson(text: String): Result<List<OnlineProviderConfig>> = runCatching {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "empty" }
        val list = if (trimmed.startsWith("[")) {
            val a = JSONArray(trimmed)
            (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::fromJsonObject) }
        } else {
            val o = JSONObject(trimmed)
            o.optJSONArray("providers")?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(::fromJsonObject) } }
                ?: listOfNotNull(fromJsonObject(o))
        }
        sanitize(list).also { require(it.isNotEmpty()) { "empty" } }
    }

    fun exportJson(providers: List<OnlineProviderConfig>): String =
        JSONObject().put("providers", JSONArray().apply { providers.forEach { put(it.toJson()) } }).toString(2)
}

enum class OnlineEventStatus(val wire: String) {
    LIVE("live"), UPCOMING("upcoming"), ENDED("ended"), UNKNOWN("unknown");

    companion object {
        fun parse(raw: String?): OnlineEventStatus = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "live", "in", "2" -> LIVE
            "upcoming", "pre", "1" -> UPCOMING
            "ended", "finished", "post", "3" -> ENDED
            else -> UNKNOWN
        }
    }
}

data class OnlineStreamSource(
    val id: String,
    val providerId: String,
    val providerName: String,
    val kind: String = "hls",
    val url: String? = null,
    val resolve: Boolean = false,
    val quality: String? = null,
    val language: String? = null,
    val label: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val requiresProxy: Boolean = false,
    val expiryNote: String? = null,
    val priority: Int = 0,
) {
    fun playbackHeaders(): Map<String, String> = headers.filter { it.key.isNotBlank() && it.value.isNotBlank() }
}

data class OnlineEvent(
    val id: String,
    val providerId: String,
    val providerName: String,
    val homeTeam: String,
    val awayTeam: String,
    val leagueName: String? = null,
    val kickoffMs: Long? = null,
    val status: OnlineEventStatus = OnlineEventStatus.UNKNOWN,
    val scoreHome: Int? = null,
    val scoreAway: Int? = null,
    val onlineOnly: Boolean = true,
    val sources: List<OnlineStreamSource> = emptyList(),
) {
    val title: String get() = "$homeTeam vs $awayTeam"
    val isLive: Boolean get() = status == OnlineEventStatus.LIVE
}

data class ResolvedOnlineStream(
    val eventId: String,
    val eventTitle: String,
    val sourceId: String?,
    val providerName: String,
    val sourceLabel: String? = null,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val expiryNote: String? = null,
    val requiresProxy: Boolean = false,
    val quality: String? = null,
    val language: String? = null,
)

sealed interface OnlineResolveResult {
    data class Success(val stream: ResolvedOnlineStream) : OnlineResolveResult
    data class Failure(val eventId: String) : OnlineResolveResult
}

/** Matched online events per ESPN match key. */
data class OnlineEventBoard(val byMatchKey: Map<String, List<OnlineEvent>> = emptyMap()) {
    fun forMatch(key: String): List<OnlineEvent> = byMatchKey[key].orEmpty()
}

/** Merge provider events with ESPN fixtures by teams + kickoff; hide ended/sourceless events. */
object OnlineEventMerger {
    private const val KICKOFF_TOLERANCE_MS = 3 * 60 * 60_000L
    private val NOISE = setOf("fc", "cf", "sc", "ac", "afc", "club", "football", "sport", "sports")

    private fun tokens(name: String): Set<String> =
        Normalizer.normalize(name, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
            .lowercase(Locale.ROOT).split(Regex("[^a-z0-9]+"))
            .filter { it.isNotEmpty() && it !in NOISE }.toSet()

    private fun sameTeam(a: String, b: String): Boolean {
        val ta = tokens(a)
        val tb = tokens(b)
        if (ta.isEmpty() || tb.isEmpty()) return false
        val small = if (ta.size <= tb.size) ta else tb
        val large = if (ta.size <= tb.size) tb else ta
        return large.containsAll(small)
    }

    private fun sameFixture(event: OnlineEvent, match: Match): Boolean {
        val home = match.home?.team?.name ?: return false
        val away = match.away?.team?.name ?: return false
        val teams = (sameTeam(event.homeTeam, home) && sameTeam(event.awayTeam, away)) ||
            (sameTeam(event.homeTeam, away) && sameTeam(event.awayTeam, home))
        if (!teams) return false
        val kickoff = event.kickoffMs ?: return true
        return kotlin.math.abs(kickoff - match.startMs) <= KICKOFF_TOLERANCE_MS
    }

    fun merge(online: List<OnlineEvent>, espn: List<Match>): OnlineEventBoard {
        val events = online.filter { it.status != OnlineEventStatus.ENDED && it.sources.isNotEmpty() }
            .distinctBy { it.id }
        val out = LinkedHashMap<String, MutableList<OnlineEvent>>()
        for (e in events) {
            val match = espn.firstOrNull { sameFixture(e, it) } ?: continue
            out.getOrPut(match.key) { ArrayList() } += e
        }
        return OnlineEventBoard(out)
    }
}

internal object OnlineEventJson {
    fun parseEvents(body: String, provider: OnlineProviderConfig): List<OnlineEvent> {
        val root = JSONObject(body)
        val arr = root.optJSONArray("events") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            runCatching { parseEvent(o, provider) }.getOrNull()
        }
    }

    private fun parseEvent(o: JSONObject, provider: OnlineProviderConfig): OnlineEvent? {
        val home = o.optString("home").trim().takeIf { it.isNotEmpty() } ?: return null
        val away = o.optString("away").trim().takeIf { it.isNotEmpty() } ?: return null
        val id = o.optString("id").trim().ifEmpty { "${provider.id}:$home-$away" }
        val srcArr = o.optJSONArray("sources")
        val sources = (0 until (srcArr?.length() ?: 0)).mapNotNull { j ->
            val s = srcArr?.optJSONObject(j) ?: return@mapNotNull null
            val headers = LinkedHashMap<String, String>()
            s.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> h.optString(k).takeIf { it.isNotBlank() }?.let { headers[k] = it } } }
            s.optString("referer").takeIf { it.isNotBlank() }?.let { r -> if (headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = r }
            OnlineStreamSource(
                id = s.optString("id").trim().ifEmpty { "${provider.id}:$id:$j" },
                providerId = s.optString("providerId").trim().ifEmpty { provider.id },
                providerName = s.optString("providerName").trim().ifEmpty { provider.name },
                kind = s.optString("kind").ifBlank { "hls" },
                url = s.optString("url").takeIf { it.isNotBlank() },
                resolve = s.optBoolean("resolve", false),
                quality = s.optString("quality").takeIf { it.isNotBlank() },
                language = s.optString("language").takeIf { it.isNotBlank() },
                label = s.optString("label").takeIf { it.isNotBlank() },
                headers = headers,
                requiresProxy = s.optBoolean("requiresProxy", false),
                expiryNote = s.optString("expiry").takeIf { it.isNotBlank() },
                priority = s.optInt("priority", 0),
            )
        }
        return OnlineEvent(
            id = id,
            providerId = o.optString("providerId").trim().ifEmpty { provider.id },
            providerName = o.optString("providerName").trim().ifEmpty { provider.name },
            homeTeam = home, awayTeam = away,
            leagueName = o.optString("league").takeIf { it.isNotBlank() },
            kickoffMs = (o.opt("kickoff") as? Number)?.toLong()?.takeIf { it > 0 },
            status = OnlineEventStatus.parse(o.optString("status")),
            scoreHome = (o.opt("scoreHome") as? Number)?.toInt(),
            scoreAway = (o.opt("scoreAway") as? Number)?.toInt(),
            onlineOnly = o.optBoolean("onlineOnly", true),
            sources = sources,
        )
    }

    data class Resolved(val url: String, val headers: Map<String, String>, val expiryNote: String?, val requiresProxy: Boolean)

    fun parseResolve(body: String): Resolved? {
        val o = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (!o.optBoolean("ok", false)) return null
        val url = o.optString("url").trim().takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return null
        val headers = LinkedHashMap<String, String>()
        o.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> h.optString(k).takeIf { it.isNotBlank() }?.let { headers[k] = it } } }
        return Resolved(url, headers, o.optString("expiryNote").takeIf { it.isNotBlank() }, o.optBoolean("requiresProxy", false))
    }
}

/** Thin generic consumer of the companion provider API (fetch + lazy resolve; no source logic). */
class OnlineEventRepository(
    private val client: okhttp3.OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 90_000L,
) {
    private val cache = HashMap<String, Pair<Long, List<OnlineEvent>>>()
    private val http = client.newBuilder().callTimeout(12, java.util.concurrent.TimeUnit.SECONDS).build()

    suspend fun board(providers: List<OnlineProviderConfig>, espnMatches: List<Match>): OnlineEventBoard =
        OnlineEventMerger.merge(events(providers), espnMatches)

    suspend fun events(providers: List<OnlineProviderConfig>): List<OnlineEvent> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val now = clock()
        val out = ArrayList<OnlineEvent>()
        for (cfg in OnlineEventProviders.sanitize(providers).filter { it.enabled }) {
            val key = "${cfg.id}|${cfg.baseUrl}"
            val cached = cache[key]
            if (cached != null && now - cached.first < ttlMs) { out += cached.second; continue }
            val parsed = runCatching {
                val req = okhttp3.Request.Builder().url(eventsUrl(cfg.baseUrl)).header("User-Agent", UA).build()
                http.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    OnlineEventJson.parseEvents(resp.body.string(), cfg)
                }
            }.onFailure { Log.w(TAG, "online events ${cfg.id} failed: ${it.javaClass.simpleName}") }.getOrNull()
            if (parsed != null) {
                cache[key] = now to parsed
                out += parsed
            } else if (cached != null) {
                out += cached.second
            }
        }
        out
    }

    suspend fun resolve(event: OnlineEvent, sourceId: String?, providers: List<OnlineProviderConfig>): OnlineResolveResult =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val configs = OnlineEventProviders.sanitize(providers).associateBy { it.id }
            val ordered = ArrayList<OnlineStreamSource>()
            sourceId?.let { wanted -> event.sources.firstOrNull { it.id == wanted }?.let { ordered += it } }
            ordered += event.sources.filter { it !in ordered }.sortedBy { it.priority }
            for (source in ordered) {
                val cfg = configs[source.providerId] ?: configs[event.providerId]
                if (!source.url.isNullOrBlank() && !source.resolve) {
                    return@withContext OnlineResolveResult.Success(streamOf(event, source, source.url, source.playbackHeaders(), null))
                }
                if (cfg == null) continue
                val resolved = runCatching {
                    val req = okhttp3.Request.Builder().url(resolveUrl(cfg.baseUrl, event.id, source.id))
                        .header("User-Agent", UA).header("Referer", cfg.baseUrl).build()
                    http.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code}")
                        OnlineEventJson.parseResolve(resp.body.string())
                    }
                }.onFailure { Log.w(TAG, "online resolve ${event.id}/${source.id} failed: ${it.javaClass.simpleName}") }.getOrNull()
                if (resolved != null) {
                    val headers = source.playbackHeaders() + resolved.headers
                    return@withContext OnlineResolveResult.Success(
                        streamOf(event, source, resolved.url, headers, resolved.expiryNote ?: source.expiryNote)
                            .copy(requiresProxy = resolved.requiresProxy || source.requiresProxy),
                    )
                }
            }
            OnlineResolveResult.Failure(event.id)
        }

    private fun streamOf(
        event: OnlineEvent, source: OnlineStreamSource, url: String?, headers: Map<String, String>, expiry: String?,
    ) = ResolvedOnlineStream(
        eventId = event.id, eventTitle = event.title, sourceId = source.id,
        providerName = source.providerName, sourceLabel = source.label, url = url.orEmpty(),
        headers = headers, expiryNote = expiry, quality = source.quality, language = source.language,
    )

    companion object {
        private const val TAG = "OwnTV-OnlineEvents"
        private const val UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36"

        internal fun eventsUrl(baseUrl: String): String {
            val base = baseUrl.trim().trimEnd('/')
            return when {
                base.endsWith("/events") -> base
                base.endsWith("/api/v1") -> "$base/events"
                else -> "$base/api/v1/events"
            }
        }

        internal fun resolveUrl(baseUrl: String, eventId: String, sourceId: String?): String {
            val base = baseUrl.trim().trimEnd('/')
            val endpoint = when {
                base.endsWith("/events") -> base.removeSuffix("/events") + "/resolve"
                base.endsWith("/api/v1") -> "$base/resolve"
                else -> "$base/api/v1/resolve"
            }
            val enc = "UTF-8"
            return "$endpoint?eventId=${URLEncoder.encode(eventId, enc)}&sourceId=${URLEncoder.encode(sourceId.orEmpty(), enc)}"
        }
    }
}
