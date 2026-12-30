package tv.own.owntv.core.sports

import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.sports.model.League
import tv.own.owntv.core.sports.model.LeagueFeed
import tv.own.owntv.core.sports.model.Sport

/**
 * Custom league definitions as JSON: one object per league, plus a small catalogue wrapper for
 * export/import (`{"version":1,"leagues":[...]}`). Every read validates its fields, so a backup or a
 * shared catalogue cannot create a league with an unusable key or feed URL. Pure, unit-tested.
 */
object CustomLeagueCodec {
    const val MAX_LEAGUES = 100
    const val MAX_NAME = 80
    const val MAX_ALIASES = 20
    const val MAX_SLUG = 48
    const val MAX_FEED_REF = 500

    private val SLUG = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
    private val COUNTRY = Regex("[A-Za-z]{2}")
    private val TSDB_ID = Regex("[0-9]+")

    fun toJson(l: League): JSONObject = JSONObject().apply {
        put("sport", l.sport.name)
        put("slug", l.slug)
        put("name", l.name)
        put("abbreviation", l.abbreviation)
        l.country?.let { put("country", it) }
        put("table", l.hasTable)
        put("nameMatches", l.nameMatches)
        l.group?.let { put("group", it) }
        if (l.aliases.isNotEmpty()) put("aliases", JSONArray(l.aliases))
        put("feed", l.feed.name)
        l.feedRef?.let { put("feedRef", it) }
    }

    /** Parses one league, or null when any field is out of range or incomplete. */
    fun fromJson(o: JSONObject?): League? {
        if (o == null) return null
        val sport = Sport.entries.firstOrNull { it.name.equals(o.optString("sport").trim(), ignoreCase = true) } ?: return null
        val slug = o.optString("slug").trim()
        if (!validSlug(slug)) return null
        val name = clean(o.optString("name"), MAX_NAME) ?: return null
        val abbreviation = clean(o.optString("abbreviation"), MAX_NAME) ?: name
        val rawCountry = if (o.isNull("country")) "" else o.optString("country").trim()
        val country = rawCountry.takeIf { it.isNotEmpty() }?.takeIf { COUNTRY.matches(it) }?.uppercase()
        if (rawCountry.isNotEmpty() && country == null) return null
        val aliases = parseAliases(o.optJSONArray("aliases"))
        if (aliases == null) return null
        val feed = runCatching { LeagueFeed.valueOf(o.optString("feed").trim().uppercase()) }.getOrDefault(LeagueFeed.ESPN)
        val rawRef = o.optString("feedRef").trim().takeIf { it.isNotEmpty() }
        val ref = when (feed) {
            LeagueFeed.ESPN, LeagueFeed.NONE -> null
            LeagueFeed.THESPORTSDB -> rawRef?.takeIf { TSDB_ID.matches(it) } ?: return null
            LeagueFeed.JSON -> rawRef?.takeIf { validFeedUrl(it) } ?: return null
        }
        val group = if (o.has("group") && !o.isNull("group")) o.optInt("group").takeIf { it >= 0 } else null
        return League(
            sport = sport,
            slug = slug,
            name = name,
            abbreviation = abbreviation,
            country = country,
            hasTable = o.optBoolean("table", true),
            aliases = aliases,
            nameMatches = o.optBoolean("nameMatches", true),
            group = group,
            feed = feed,
            feedRef = ref,
        )
    }

    /** A JSON array of leagues, invalid entries skipped, duplicate keys collapsed and the list bounded. */
    fun fromJsonArray(arr: JSONArray?): List<League> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { fromJson(arr.optJSONObject(it)) }
            .fold(LinkedHashMap<String, League>()) { map, l -> map[l.key] = l; map }
            .values.take(MAX_LEAGUES).toList()
    }

    /** The export form: `{"version":1,"leagues":[...]}`. */
    fun exportJson(leagues: List<League>): String = JSONObject()
        .put("version", 1)
        .put("leagues", JSONArray().apply { leagues.forEach { put(toJson(it)) } })
        .toString(2)

    /**
     * Reads an exported catalogue or a bare JSON array of leagues. Throws [IllegalArgumentException]
     * when the text is not a catalogue or holds no valid league.
     */
    fun importJson(raw: String): List<League> {
        val text = raw.trim()
        require(text.isNotEmpty()) { "empty catalogue" }
        val parsed = runCatching {
            if (text.startsWith("[")) fromJsonArray(JSONArray(text))
            else fromJsonArray(JSONObject(text).optJSONArray("leagues") ?: JSONArray())
        }.getOrElse { throw IllegalArgumentException("invalid catalogue JSON", it) }
        require(parsed.isNotEmpty()) { "no valid leagues" }
        return parsed
    }

    /** A stable custom key for a new league that does not collide with any existing key. */
    fun uniqueKey(sport: Sport, slug: String, existing: Set<String>): String {
        val base = League.keyOf(sport, slug)
        if (base !in existing) return base
        var n = 2
        while ("$base-$n" in existing) n++
        return "$base-$n"
    }

    private fun validSlug(slug: String): Boolean = slug.isNotEmpty() && slug.length <= MAX_SLUG && SLUG.matches(slug)
    private fun validFeedUrl(url: String): Boolean =
        url.length <= MAX_FEED_REF && (url.startsWith("https://") || url.startsWith("http://")) && !url.any { it.isWhitespace() }

    private fun clean(raw: String, max: Int): String? = raw.trim().takeIf { it.isNotEmpty() && it.length <= max }

    private fun parseAliases(arr: JSONArray?): List<String>? {
        if (arr == null) return emptyList()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val s = (arr.opt(i) as? String)?.trim() ?: return null
            if (s.isEmpty()) continue
            if (s.length > MAX_NAME) return null
            out += s
        }
        return if (out.size > MAX_ALIASES) null else out.toList()
    }
}
