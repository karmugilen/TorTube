package kar.tortube.search

import kar.tortube.DownloadEntry
import kar.tortube.mesh.MeshVideoCard
import kar.tortube.search.domain.model.Category
import kar.tortube.search.domain.model.MagnetUri
import kar.tortube.search.domain.model.Torrent
import java.time.Duration
import java.time.Instant
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow

data class RankedTorrent(
    val torrent: Torrent,
    val sourceCount: Int = 1,
    val score: Double = 0.0,
    val isCamRip: Boolean = false,
)

data class UserTasteProfile(
    val preferredCategories: Set<Category> = emptySet(),
    val preferredCodecs: Set<VideoCodec> = emptySet(),
    val preferredResolutions: Set<VideoResolution> = emptySet(),
    val keywords: Set<String> = emptySet(),
) {
    companion object {
        private val stopWords = setOf(
            "the", "and", "for", "with", "from", "this", "that", "season", "episode",
            "complete", "web", "webrip", "webdl", "bluray", "bdrip", "dvdrip", "hdrip",
            "1080p", "720p", "2160p", "x264", "x265", "h264", "h265", "hevc", "av1",
            "aac", "ac3", "dts", "ddp", "hdr", "hdr10", "10bit", "mp4", "mkv", "avi",
            "eng", "english", "multi", "dual", "audio", "subs", "sub", "repack", "proper",
        )

        fun build(
            library: List<DownloadEntry>,
            favorites: List<FavoriteTorrent>,
            history: List<String>,
        ): UserTasteProfile {
            val cats = mutableSetOf<Category>()
            val codecs = mutableSetOf<VideoCodec>()
            val resolutions = mutableSetOf<VideoResolution>()
            val kwCounts = mutableMapOf<String, Int>()

            fun absorbTitle(title: String, weight: Int) {
                val meta = MediaMetadataParser.parse(title)
                meta.codec?.let { codecs.add(it) }
                meta.resolution?.let { resolutions.add(it) }
                title.lowercase(Locale.US)
                    .split(Regex("[^a-z0-9]+"))
                    .filter { it.length >= 3 && it !in stopWords && !it.all(Char::isDigit) }
                    .forEach { token -> kwCounts[token] = (kwCounts[token] ?: 0) + weight }
            }

            library.take(30).forEach { absorbTitle(it.title, weight = 2) }
            favorites.take(40).forEach { fav ->
                Category.entries.firstOrNull { it.name == fav.categoryName }?.let { cats.add(it) }
                absorbTitle(fav.name, weight = 3)
            }
            history.take(12).forEach { absorbTitle(it, weight = 2) }

            val topKeywords = kwCounts.entries
                .sortedByDescending { it.value }
                .take(40)
                .mapTo(hashSetOf()) { it.key }

            return UserTasteProfile(
                preferredCategories = cats,
                preferredCodecs = codecs,
                preferredResolutions = resolutions,
                keywords = topKeywords,
            )
        }
    }
}

object FeedRanker {
    private val camRipRegex = Regex("""(?i)(?:^|[\s._\-\[\(])(cam|hdcam|camrip|ts|hdts|telesync|telecine|\btc\b|workprint|r5)(?:$|[\s._\-\]\)])""")
    private val nonAlnumRegex = Regex("""[^a-z0-9]+""")

    fun isCamRip(title: String): Boolean = camRipRegex.containsMatchIn(title)

    /**
     * Merges duplicate torrents across providers (by infoHash when known, else normalized title),
     * keeping the best copy and tracking how many distinct sources agree on it.
     */
    fun deduplicateWithConsensus(torrents: List<Torrent>): List<RankedTorrent> {
        if (torrents.isEmpty()) return emptyList()
        val groups = LinkedHashMap<String, MutableList<Torrent>>(torrents.size)
        for (t in torrents) {
            val key = dedupKey(t)
            groups.getOrPut(key) { ArrayList(2) }.add(t)
        }
        return groups.values.map { group ->
            val distinctSources = group.map { it.providerName }.distinct().size
            val best = group.maxWith(
                compareBy<Torrent> { it.providerName == MeshVideoCard.PROVIDER_NAME }
                    .thenBy { it.magnetUri is MagnetUri.Available }
                    .thenBy { it.seeders?.toInt() ?: -1 }
                    .thenBy { it.uploadDate?.epochSecond ?: 0L },
            )
            // Aggregate best known seeder/peer signal across duplicates
            val maxSeeders = group.mapNotNull { it.seeders }.maxOrNull() ?: best.seeders
            val maxPeers = group.mapNotNull { it.peers }.maxOrNull() ?: best.peers
            val merged = best.copy(seeders = maxSeeders, peers = maxPeers)
            RankedTorrent(
                torrent = merged,
                sourceCount = distinctSources,
                isCamRip = isCamRip(merged.name),
            )
        }
    }

    /**
     * Search Best-Match ranking: title relevance + swarm health + multi-source consensus
     * + codec/resolution quality + P2P verification - CAM/dead penalties.
     */
    fun rankForSearch(
        torrents: List<Torrent>,
        query: String,
        taste: UserTasteProfile = UserTasteProfile(),
    ): List<RankedTorrent> {
        val deduped = deduplicateWithConsensus(torrents)
        val qNorm = query.trim().lowercase(Locale.US)
        val qTokens = qNorm.split(nonAlnumRegex).filter { it.isNotBlank() }
        val now = Instant.now()

        return deduped.map { item ->
            val t = item.torrent
            val titleLower = t.name.lowercase(Locale.US)
            val titleNorm = nonAlnumRegex.replace(titleLower, " ").trim()
            val titleTokens = titleNorm.split(" ").filter { it.isNotBlank() }.toSet()
            val meta = MediaMetadataParser.parse(t.name)

            var score = 0.0

            // 1. Relevance
            if (qNorm.isNotEmpty()) {
                val qSpaced = nonAlnumRegex.replace(qNorm, " ").trim()
                if (titleNorm.contains(qSpaced)) score += 70.0
                if (titleNorm.startsWith(qSpaced)) score += 18.0
                if (qTokens.isNotEmpty()) {
                    val matched = qTokens.count { qt ->
                        qt in titleTokens || titleLower.contains(qt)
                    }
                    val coverage = matched.toDouble() / qTokens.size.toDouble()
                    score += coverage * 40.0
                    if (matched == qTokens.size) score += 35.0
                }
            }

            // 2. Swarm health
            val seeds = (t.seeders?.toInt() ?: 0).coerceAtLeast(0)
            val peers = (t.peers?.toInt() ?: 0).coerceAtLeast(0)
            if (seeds == 0 && peers == 0) {
                score -= 45.0
            } else {
                score += log2(seeds + 1.0) * 9.0 + log2(peers + 1.0) * 2.0
            }

            // 3. Multi-provider consensus
            if (item.sourceCount > 1) {
                score += ((item.sourceCount - 1) * 14.0).coerceAtMost(42.0)
            }

            // 4. Quality & user codec affinity
            if (meta.resolution == VideoResolution.UHD_4K || meta.resolution == VideoResolution.FHD_1080) score += 8.0
            if (meta.codec == VideoCodec.AV1 || meta.codec == VideoCodec.H265) score += 6.0
            if (meta.isHdr) score += 4.0
            if (meta.codec != null && meta.codec in taste.preferredCodecs) score += 5.0
            if (item.isCamRip) score -= 30.0

            // 5. P2P Mesh verification boost
            if (t.providerName == MeshVideoCard.PROVIDER_NAME) {
                score += 22.0 + log2(seeds + 1.0) * 10.0
            }

            // 6. Mild freshness tie-breaker
            val ageHours = ageInHours(t.uploadDate, now)
            score += 8.0 / (1.0 + ageHours / 168.0)

            item.copy(score = score)
        }.sortedByDescending { it.score }
    }

    /**
     * YouTube-style Home ("For You") feed ranking:
     * local taste affinity + P2P community boost + freshness + swarm health + provider diversity cap.
     */
    fun rankForHome(
        torrents: List<Torrent>,
        taste: UserTasteProfile,
    ): List<RankedTorrent> {
        val deduped = deduplicateWithConsensus(torrents)
        val now = Instant.now()

        val scored = deduped.map { item ->
            val t = item.torrent
            val meta = MediaMetadataParser.parse(t.name)
            val titleLower = t.name.lowercase(Locale.US)
            val seeds = (t.seeders?.toInt() ?: 0).coerceAtLeast(0)
            val ageHours = ageInHours(t.uploadDate, now)

            var score = 0.0

            // 1. On-device personal taste affinity (library + favorites + search history)
            if (t.category != null && t.category in taste.preferredCategories) score += 16.0
            if (meta.codec != null && meta.codec in taste.preferredCodecs) score += 10.0
            if (meta.resolution != null && meta.resolution in taste.preferredResolutions) score += 8.0
            if (taste.keywords.isNotEmpty()) {
                val kwHits = taste.keywords.count { kw -> titleLower.contains(kw) }
                score += (kwHits * 12.0).coerceAtMost(30.0)
            }

            // 2. Freshness decay
            score += 28.0 / (1.0 + ageHours / 48.0)

            // 3. Swarm health & streamability
            score += log2(seeds + 1.0) * 6.5
            if (meta.resolution == VideoResolution.UHD_4K || meta.resolution == VideoResolution.FHD_1080) score += 8.0
            if (meta.codec == VideoCodec.AV1 || meta.codec == VideoCodec.H265) score += 6.0
            if (item.isCamRip) score -= 28.0

            // 4. Multi-source consensus
            if (item.sourceCount > 1) score += ((item.sourceCount - 1) * 12.0).coerceAtMost(36.0)

            // 5. TorTube P2P community boost
            if (t.providerName == MeshVideoCard.PROVIDER_NAME) {
                score += 30.0 + log2(seeds + 1.0) * 12.0
            }

            item.copy(score = score)
        }.sortedByDescending { it.score }

        // Diversity pass: keep top 20 varied so no single tracker floods the top of Home
        val topDiverse = ArrayList<RankedTorrent>(scored.size)
        val overflow = ArrayList<RankedTorrent>()
        val perProvider = HashMap<String, Int>()
        for (item in scored) {
            val prov = item.torrent.providerName
            val count = perProvider[prov] ?: 0
            if (topDiverse.size < 20 && prov != MeshVideoCard.PROVIDER_NAME && count >= 4) {
                overflow.add(item)
            } else {
                topDiverse.add(item)
                perProvider[prov] = count + 1
            }
        }
        topDiverse.addAll(overflow)
        return topDiverse
    }

    /**
     * Trending ("Hot Right Now") velocity ranking:
     * (seeders + 0.5 * peers) / (ageHours + 2)^0.72 + multi-source consensus + live P2P watchers.
     */
    fun rankForTrending(torrents: List<Torrent>): List<RankedTorrent> {
        val deduped = deduplicateWithConsensus(torrents)
        val now = Instant.now()

        return deduped.map { item ->
            val t = item.torrent
            val seeds = (t.seeders?.toInt() ?: 0).coerceAtLeast(0)
            val peers = (t.peers?.toInt() ?: 0).coerceAtLeast(0)
            val ageHours = ageInHours(t.uploadDate, now)

            val activity = seeds + 0.5 * peers
            val velocity = activity / (ageHours + 2.0).pow(0.72)
            var score = log2(velocity + 1.0) * 14.0 + log2(seeds + 1.0) * 5.0

            // Cross-provider consensus: viral releases show up on multiple indexers
            if (item.sourceCount > 1) {
                score += ((item.sourceCount - 1) * 20.0).coerceAtMost(60.0)
            }

            // Live TorTube P2P watchers surge into Trending
            if (t.providerName == MeshVideoCard.PROVIDER_NAME) {
                score += 25.0 + seeds * 18.0
            }

            if (item.isCamRip) score -= 22.0

            item.copy(score = score)
        }.sortedByDescending { it.score }
    }

    /**
     * Pure P2P Home feed ranking:
     * - "Same flavor" affinity (matching series/franchise keywords, episodes, category, codec/resolution)
     * - Light session-based shuffle jitter so Home feels fresh & varied like YouTube
     * - Thumbnail & freshness bonus
     */
    fun rankMeshForHome(
        cards: List<MeshVideoCard>,
        taste: UserTasteProfile,
        sessionSeed: Long,
    ): List<MeshVideoCard> {
        val nowMs = System.currentTimeMillis()
        return cards.sortedByDescending { card ->
            val titleLower = card.title.lowercase(Locale.US)
            val meta = MediaMetadataParser.parse(card.title)
            var score = 0.0

            // Same-flavor affinity (same series/franchise words, episodes, category, codec)
            if (taste.preferredCategories.any { it.name.equals(card.category, ignoreCase = true) }) score += 14.0
            if (meta.codec != null && meta.codec in taste.preferredCodecs) score += 10.0
            if (meta.resolution != null && meta.resolution in taste.preferredResolutions) score += 8.0
            if (taste.keywords.isNotEmpty()) {
                val hits = taste.keywords.count { kw -> titleLower.contains(kw) }
                score += (hits * 16.0).coerceAtMost(48.0)
            }

            // Thumbnail & freshness
            if (card.thumbBase64 != null) score += 12.0
            val ageHours = ((nowMs - card.updatedAtMs).coerceAtLeast(0L)) / 3_600_000.0
            score += 20.0 / (1.0 + ageHours / 48.0)

            // Community momentum
            score += log2(card.watchersCount + 1.0) * 8.0 + log2(card.holdersCount + 1.0) * 5.0

            // Deterministic per-session shuffle jitter (+0..22) so Home stays varied without jumping on recompose
            val jitter = (((card.infoHash.hashCode().toLong() xor sessionSeed) and 0xFFFFL) / 65535.0) * 22.0
            score + jitter
        }
    }

    /**
     * Pure P2P Trending ranking:
     * Driven strictly by how many peers are playing right now (watchersCount)
     * and how many peers have it in their library (holdersCount), with recency tie-breaker.
     */
    fun rankMeshForTrending(cards: List<MeshVideoCard>): List<MeshVideoCard> {
        val nowMs = System.currentTimeMillis()
        return cards.sortedByDescending { card ->
            val ageHours = ((nowMs - card.updatedAtMs).coerceAtLeast(0L)) / 3_600_000.0
            val momentum = card.watchersCount * 3.0 + card.holdersCount * 1.5
            momentum * 10.0 + (12.0 / (1.0 + ageHours / 24.0))
        }
    }

    private fun dedupKey(t: Torrent): String {
        val magnet = (t.magnetUri as? MagnetUri.Available)?.value
        MediaMetadataParser.extractInfoHash(magnet)?.let { return "ih:$it" }
        val norm = nonAlnumRegex.replace(t.name.lowercase(Locale.US), " ").trim()
        return "nm:$norm"
    }

    private fun ageInHours(uploadDate: Instant?, now: Instant): Double {
        if (uploadDate == null) return 72.0
        val mins = Duration.between(uploadDate, now).toMinutes().coerceAtLeast(0L)
        return mins / 60.0
    }

    private fun log2(v: Double): Double = ln(v.coerceAtLeast(1.0)) / ln(2.0)
}
