package tv.own.owntv.core.live.identity

import java.util.Locale
import tv.own.owntv.core.epg.EpgMatcher
import tv.own.owntv.core.live.ProviderTags

/**
 * Pure channel identity (full split, v60).
 *
 * One canonical rule used by both [tv.own.owntv.core.sync.ChannelAssigner] and the temporary
 * `ChannelVersionRules` (until the app consumes logical channels and `ChannelVersions` is deleted):
 *
 *  1. **Normalize** the provider-facing name (`providerName ?: name`) with [ProviderTags.parse]
 *     (country prefix + superscript quality tags) and [EpgMatcher.normalizeForEpg] (Unicode NFKC +
 *     lowercase, bracketed tags/separators stripped, quality/fps/language noise words dropped,
 *     country names at either end dropped, number words folded to digits). Unlike a
 *     presentation-time grouping key, numeric tokens are **kept** so "MTV 2" and "MTV 3" stay
 *     separate; words stay in order. This replaces the mismatch between the old grouping key and
 *     `ChannelVersionRules.sharesWord` with ONE token stream.
 *  2. **Guide id** (`epgChannelId`) is lowercased/trimmed when non-blank. An explicit guide id is
 *     authoritative: two identities with **different** explicit guide ids never match (even with
 *     the same name). Two with the **same** explicit guide id match only when their normalized
 *     tokens share all words on one side (`sharesWord`, the old `ChannelVersionRules` rule that
 *     keeps sister channels filed under one guide id apart), and countries are compatible.
 *  3. **No/fewer guide ids:** normalized name keys must be exactly equal, at least
 *     [MIN_KEY_LENGTH] characters long (short keys like "TV" match only by guide id), and
 *     countries compatible (null is compatible with anything; two different countries are not).
 *  4. **Keys:** `identityBase` is `g:<guide>` when a guide id exists, else `n:<tokens>`;
 *     `identityKey` is the unique stored key, adding `#n:<tokens>` under a guide base and an
 *     `@<COUNTRY>` suffix when a provider country is present (`nameKey` is the alias key
 *     `n:<tokens>`).
 *
 * The rules are pure; nothing here touches the database.
 */
data class ChannelIdentity(
    /** Unique key stored on `channels.identityKey` (see class KDoc). */
    val identityKey: String,
    /** `g:<guide>` when an explicit guide id exists, else `n:<tokens>`. */
    val identityBase: String,
    /** Uppercased provider country prefix (`DE`, `UK`, …), or null. */
    val identityCountry: String?,
    /** Normalized name alias key `n:<tokens>`. */
    val nameKey: String,
    /** Normalized tokens (already lowercased, noise/country stripped). */
    val tokens: List<String>,
    /** Normalized explicit guide id, or null. */
    val guideId: String?,
) {
    /** Alias keys that should resolve to this identity in `channel_aliases`. */
    val aliasKeys: List<String>
        get() = buildList {
            if (tokens.isNotEmpty()) add(nameKey)
        }

    companion object {
        /** Shorter keys match too much ("TV", "24"): such a channel is matched by its guide id alone. */
        const val MIN_KEY_LENGTH = 3

        private const val NAME_PREFIX = "n:"
        private const val GUIDE_PREFIX = "g:"
        private val SPACES = Regex("\\s+")

        /** Identity of a source/channel from its name (and provider's raw name) + guide id + hint country. */
        fun of(
            name: String,
            epgChannelId: String? = null,
            providerName: String? = null,
            country: String? = null,
        ): ChannelIdentity {
            val raw = providerName?.takeIf { it.isNotBlank() } ?: name
            val parsed = ProviderTags.parse(raw)
            val resolvedCountry = (parsed.country ?: country)?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
            val normalized = EpgMatcher.normalizeForEpg(parsed.name).ifBlank { EpgMatcher.normalizeForEpg(raw) }
            val tokens = normalized.split(SPACES).filter { it.isNotBlank() }.ifEmpty { fallbackTokens(raw) }
            val nameKey = NAME_PREFIX + tokens.joinToString(" ")
            val guide = epgChannelId?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?.replace(SPACES, " ")
            val guideBase = guide?.let { GUIDE_PREFIX + it }
            val base = guideBase ?: nameKey
            val key = buildString {
                if (guideBase != null) {
                    append(guideBase)
                    if (tokens.isNotEmpty()) append('#').append(nameKey)
                } else {
                    append(nameKey)
                }
                if (resolvedCountry != null) append('@').append(resolvedCountry)
            }
            return ChannelIdentity(
                identityKey = key,
                identityBase = base,
                identityCountry = resolvedCountry,
                nameKey = nameKey,
                tokens = tokens,
                guideId = guide,
            )
        }

        private fun fallbackTokens(raw: String): List<String> {
            val folded = raw.lowercase(Locale.ROOT).trim().split(SPACES).filter { it.isNotEmpty() }
            return folded.ifEmpty { listOf("unknown") }
        }

        /** Reconstruct the comparable identity stored on a logical channel (for compatibility checks). */
        fun fromStored(
            identityBase: String,
            identityKey: String,
            identityCountry: String?,
        ): ChannelIdentity {
            val guide = identityBase.takeIf { it.startsWith(GUIDE_PREFIX) }?.removePrefix(GUIDE_PREFIX)
            val namePart = when {
                guide != null -> identityKey.substringAfter('#', "").substringBefore('@')
                else -> identityBase.removePrefix(NAME_PREFIX)
            }
            val tokens = namePart.removePrefix(NAME_PREFIX).split(SPACES).filter { it.isNotBlank() }
            val nameKey = NAME_PREFIX + tokens.joinToString(" ")
            return ChannelIdentity(
                identityKey = identityKey,
                identityBase = identityBase,
                identityCountry = identityCountry,
                nameKey = nameKey,
                tokens = tokens,
                guideId = guide,
            )
        }

        /**
         * Canonical compatibility rule: see class KDoc. Different explicit guide ids never match; the
         * same guide id matches when one normalized token set contains the other's non-short words;
         * otherwise the normalized names must be identical. Countries must always be compatible.
         */
        fun compatible(a: ChannelIdentity, b: ChannelIdentity): Boolean =
            compatibleParts(
                a.guideId, a.tokens, a.identityCountry,
                b.guideId, b.tokens, b.identityCountry,
            )

        fun compatibleParts(
            guideA: String?,
            tokensA: List<String>,
            countryA: String?,
            guideB: String?,
            tokensB: List<String>,
            countryB: String?,
        ): Boolean {
            if (!countriesCompatible(countryA, countryB)) return false
            if (guideA != null && guideB != null) {
                if (guideA != guideB) return false
                return sharesWord(tokensA, tokensB)
            }
            val keyA = tokensA.joinToString(" ")
            val keyB = tokensB.joinToString(" ")
            if (keyA.length < MIN_KEY_LENGTH || keyA != keyB) return false
            return true
        }

        /** Null is compatible with anything; two different countries are two different feeds. */
        fun countriesCompatible(a: String?, b: String?): Boolean =
            a == null || b == null || a.equals(b, ignoreCase = true)

        /**
         * One key's words all in the other: "Sky Sports News" vs "Sky Sports News HQ" passes, vs
         * "Sky Sports Main Events" fails. Words shorter than two characters are ignored so articles
         * and numbers do not make unrelated channels related.
         */
        fun sharesWord(tokensA: List<String>, tokensB: List<String>): Boolean {
            val x = tokensA.filter { it.length >= 2 }.toSet()
            val y = tokensB.filter { it.length >= 2 }.toSet()
            return x.isNotEmpty() && y.isNotEmpty() && (x.containsAll(y) || y.containsAll(x))
        }

        /** Alias key for a provider/display name (`n:<normalized tokens>`); blank/unusable names return null. */
        fun aliasKey(name: String): String? {
            val parsed = ProviderTags.parse(name)
            val normalized = EpgMatcher.normalizeForEpg(parsed.name).ifBlank { EpgMatcher.normalizeForEpg(name) }
            val tokens = normalized.split(SPACES).filter { it.isNotBlank() }
            if (tokens.isEmpty()) return null
            return NAME_PREFIX + tokens.joinToString(" ")
        }

        /** All alias keys a name/provider-name pair should be remembered under. */
        fun aliasKeys(name: String, providerName: String? = null): List<String> = buildList {
            providerName?.takeIf { it.isNotBlank() }?.let(::aliasKey)?.let { if (it !in this) add(it) }
            aliasKey(name)?.let { if (it !in this) add(it) }
        }

        /** Lowest-level raw alias used only for search recall (trimmed provider spelling, lowercased). */
        fun rawAlias(name: String): String = name.trim().lowercase(Locale.ROOT)

        /** Unique identity key for a user-forced SPLIT copy of [identity] (never collides with auto keys). */
        fun splitKey(identity: ChannelIdentity, sourceRowId: Long): String =
            "${identity.identityKey}#split:$sourceRowId"
    }
}
