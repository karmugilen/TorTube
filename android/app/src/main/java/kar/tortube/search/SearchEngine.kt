package kar.tortube.search

import android.content.Context
import android.net.Uri
import kar.tortube.BuildConfig
import kar.tortube.search.domain.model.Category
import kar.tortube.search.domain.model.DohProvider
import kar.tortube.search.domain.model.MagnetUri
import kar.tortube.search.domain.model.SearchProviderError
import kar.tortube.search.domain.model.SearchProviderResult
import kar.tortube.search.domain.model.SearchProviderSafety
import kar.tortube.search.domain.model.SearchResults
import kar.tortube.search.domain.model.Torrent
import kar.tortube.search.domain.model.TorznabConfig
import kar.tortube.search.domain.model.isUnsafe
import kar.tortube.search.network.CloudflareChallengeException
import kar.tortube.search.network.NetworkClient
import kar.tortube.search.provider.LatestTorrentsProvider
import kar.tortube.search.provider.MagnetUriProvider
import kar.tortube.search.provider.SearchProvider
import kar.tortube.search.provider.TopTorrentsProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.net.ConnectException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class FeedMode { TRENDING, LATEST }

data class SearchProgress(
    val results: SearchResults = SearchResults(),
    val completedProviders: Int = 0,
    val totalProviders: Int = 0,
) {
    val isDone: Boolean get() = totalProviders == 0 || completedProviders >= totalProviders
}

data class ProviderToggleItem(
    val id: String,
    val name: String,
    val url: String,
    val categories: Set<Category>,
    val isUnsafe: Boolean,
    val unsafeReason: String?,
    val isNsfwOnly: Boolean,
    val isCloudflareProtected: Boolean,
    val enabled: Boolean,
    val isTorznab: Boolean = false,
)

data class FavoriteTorrent(
    val id: String,
    val name: String,
    val magnet: String,
    val size: String,
    val providerName: String,
    val categoryName: String,
    val seeders: UInt,
    val peers: UInt,
    val uploadDateEpochSec: Long,
    val detailsPageUrl: String,
    val addedAtMs: Long,
) {
    fun toTorrent(): Torrent = Torrent(
        id = id,
        name = name,
        size = size.ifBlank { null },
        seeders = seeders,
        peers = peers,
        providerName = providerName,
        uploadDate = uploadDateEpochSec.takeIf { it > 0L }?.let { java.time.Instant.ofEpochSecond(it) },
        category = Category.entries.firstOrNull { it.name == categoryName },
        detailsPageUrl = detailsPageUrl.ifBlank { null },
        magnetUri = if (magnet.startsWith("magnet:")) {
            MagnetUri.Available(magnet)
        } else {
            MagnetUri.RequiresFetch(magnet)
        },
    )
}

class SearchEngine(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _dohProvider = MutableStateFlow(
        DohProvider.fromId(prefs.getString(KEY_DOH, DohProvider.Cloudflare.id) ?: DohProvider.Cloudflare.id),
    )
    val dohProvider: StateFlow<DohProvider> = _dohProvider.asStateFlow()

    val networkClient = NetworkClient(_dohProvider)

    val builtinProviders: List<SearchProvider> = emptyList()

    private val defaultSafeEnabledIds: Set<String> =
        builtinProviders
            .filter { p ->
                val nsfwOnly = p.supportedCategories.isNotEmpty() && p.supportedCategories.all { it.isNSFW }
                !nsfwOnly
            }
            .mapTo(linkedSetOf()) { it.id }

    private val defaultEnabledIds: Set<String> = defaultSafeEnabledIds

    init {
        if (prefs.getInt(KEY_DEFAULTS_VERSION, 1) < CURRENT_DEFAULTS_VERSION) {
            prefs.edit()
                .putBoolean(KEY_SAFE_MODE, true)
                .putStringSet(KEY_ENABLED_PROVIDERS, defaultSafeEnabledIds)
                .putInt(KEY_DEFAULTS_VERSION, CURRENT_DEFAULTS_VERSION)
                .apply()
        }
    }

    private val _safeMode = MutableStateFlow(if (!BuildConfig.PERSONAL) false else prefs.getBoolean(KEY_SAFE_MODE, true))
    val safeMode: StateFlow<Boolean> = _safeMode.asStateFlow()

    private val _hiddenIds = MutableStateFlow(prefs.getStringSet(KEY_HIDDEN_IDS, emptySet())?.toSet().orEmpty())
    val hiddenIds: StateFlow<Set<String>> = _hiddenIds.asStateFlow()

    private val _enabledIds = MutableStateFlow(loadEnabledIds())
    val enabledIds: StateFlow<Set<String>> = _enabledIds.asStateFlow()

    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<String>> = _history.asStateFlow()

    private val _torznabConfigs = MutableStateFlow(loadTorznabConfigs())
    val torznabConfigs: StateFlow<List<TorznabConfig>> = _torznabConfigs.asStateFlow()

    private val _favorites = MutableStateFlow(loadFavorites())
    val favorites: StateFlow<List<FavoriteTorrent>> = _favorites.asStateFlow()

    private val magnetCache = ConcurrentHashMap<String, String>()

    private data class CachedSearch(
        val results: SearchResults,
        val cachedAtMs: Long,
    )

    private data class ProviderHealth(
        val avgMs: Long = 1_500L,
        val consecutiveFailures: Int = 0,
        val cooldownUntilMs: Long = 0L,
    )

    // 5-minute TTL in-memory search cache for 0 ms repeat & prefix queries
    private val searchCache = ConcurrentHashMap<String, CachedSearch>()
    // Adaptive latency + circuit breaker per provider
    private val providerHealth = ConcurrentHashMap<String, ProviderHealth>()

    /**
     * Returns instant 0 ms matching results from previous cached searches (prefix/substring match)
     * so typing or refining a query shows results immediately before the network responds.
     */
    fun instantCachedMatches(query: String, category: Category): List<Torrent> {
        val norm = query.trim().lowercase(Locale.US)
        if (norm.length < 2) return emptyList()
        val tokens = norm.split(Regex("\\s+")).filter { it.isNotBlank() }
        val safe = _safeMode.value
        val now = System.currentTimeMillis()
        val seen = HashSet<String>()
        val out = ArrayList<Torrent>(24)
        for (entry in searchCache.values) {
            if (now - entry.cachedAtMs > SEARCH_CACHE_TTL_MS) continue
            for (t in entry.results.torrents) {
                if (safe && (t.isNSFW || MediaMetadataParser.isNsfw(t.name, t.category))) continue
                if (category != Category.All && t.category != null && t.category != category) continue
                val hay = t.name.lowercase(Locale.US)
                if (tokens.all { it in hay }) {
                    val key = MediaMetadataParser.stableTorrentId(t)
                    if (seen.add(key)) {
                        out.add(t)
                        if (out.size >= 30) return out
                    }
                }
            }
        }
        return out
    }

    private fun allProviders(): List<SearchProvider> = emptyList()

    fun providerItems(): List<ProviderToggleItem> {
        val enabled = _enabledIds.value
        val torznabIds = _torznabConfigs.value.map { it.id }.toSet()
        return allProviders().map { p ->
            val nsfwOnly = p.supportedCategories.isNotEmpty() && p.supportedCategories.all { it.isNSFW }
            ProviderToggleItem(
                id = p.id,
                name = p.name,
                url = p.url,
                categories = p.supportedCategories,
                isUnsafe = p.safety.isUnsafe(),
                unsafeReason = (p.safety as? SearchProviderSafety.Unsafe)?.reason,
                isNsfwOnly = nsfwOnly,
                isCloudflareProtected = p.isCloudflareProtected,
                enabled = p.id in enabled,
                isTorznab = p.id in torznabIds,
            )
        }.sortedBy { it.name.lowercase() }
    }

    fun setProviderEnabled(id: String, enabled: Boolean) {
        val next = _enabledIds.value.toMutableSet()
        if (enabled) next.add(id) else next.remove(id)
        _enabledIds.value = next
        prefs.edit().putStringSet(KEY_ENABLED_PROVIDERS, next).apply()
    }

    fun enableAllSafe() {
        val next = allProviders()
            .filter { p ->
                val nsfwOnly = p.supportedCategories.isNotEmpty() && p.supportedCategories.all { it.isNSFW }
                !nsfwOnly
            }
            .mapTo(linkedSetOf()) { it.id }
        _enabledIds.value = next
        prefs.edit().putStringSet(KEY_ENABLED_PROVIDERS, next).apply()
    }

    fun resetDefaultProviders() {
        val next = defaultEnabledIds + _torznabConfigs.value.map { it.id }
        _enabledIds.value = next
        prefs.edit().putStringSet(KEY_ENABLED_PROVIDERS, next).apply()
    }

    fun setSafeMode(enabled: Boolean) {
        if (!BuildConfig.PERSONAL) return
        _safeMode.value = enabled
        prefs.edit().putBoolean(KEY_SAFE_MODE, enabled).apply()
    }

    fun hideResult(torrent: Torrent): String {
        val id = MediaMetadataParser.stableTorrentId(torrent)
        val next = _hiddenIds.value + id
        _hiddenIds.value = next
        prefs.edit().putStringSet(KEY_HIDDEN_IDS, next).apply()
        return id
    }

    fun isHidden(torrent: Torrent): Boolean =
        MediaMetadataParser.stableTorrentId(torrent) in _hiddenIds.value

    fun setDohProvider(provider: DohProvider) {
        _dohProvider.value = provider
        prefs.edit().putString(KEY_DOH, provider.id).apply()
    }

    fun toggleFavorite(torrent: Torrent, resolvedMagnet: String? = null): Boolean {
        val id = MediaMetadataParser.stableTorrentId(torrent)
        val existing = _favorites.value
        if (existing.any { it.id == id }) {
            val next = existing.filterNot { it.id == id }
            _favorites.value = next
            saveFavorites(next)
            return false
        }
        val magnetOrFetch = resolvedMagnet
            ?: when (val m = torrent.magnetUri) {
                is MagnetUri.Available -> m.value
                is MagnetUri.RequiresFetch -> magnetCache[torrent.id] ?: m.url
            }
        val item = FavoriteTorrent(
            id = id,
            name = torrent.name,
            magnet = magnetOrFetch,
            size = torrent.size.orEmpty(),
            providerName = torrent.providerName,
            categoryName = torrent.category?.name ?: Category.Other.name,
            seeders = torrent.seeders ?: 0u,
            peers = torrent.peers ?: 0u,
            uploadDateEpochSec = torrent.uploadDate?.epochSecond ?: 0L,
            detailsPageUrl = torrent.detailsPageUrl.orEmpty(),
            addedAtMs = System.currentTimeMillis(),
        )
        val next = listOf(item) + existing.filterNot { it.id == id }
        _favorites.value = next
        saveFavorites(next)
        return true
    }

    fun isFavorite(torrent: Torrent): Boolean {
        val id = MediaMetadataParser.stableTorrentId(torrent)
        return _favorites.value.any { it.id == id }
    }

    fun removeFavorite(id: String) {
        val next = _favorites.value.filterNot { it.id == id }
        _favorites.value = next
        saveFavorites(next)
    }

    fun recordHistory(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        val next = (listOf(trimmed) + _history.value.filterNot { it.equals(trimmed, ignoreCase = true) })
            .take(MAX_HISTORY)
        _history.value = next
        prefs.edit().putString(KEY_HISTORY, next.joinToString("\n")).apply()
    }

    fun removeHistory(query: String) {
        val next = _history.value.filterNot { it == query }
        _history.value = next
        prefs.edit().putString(KEY_HISTORY, next.joinToString("\n")).apply()
    }

    fun clearHistory() {
        _history.value = emptyList()
        prefs.edit().remove(KEY_HISTORY).apply()
    }

    fun addTorznabConfig(name: String, url: String, apiKey: String) {
        val cleanUrl = url.trim().trimEnd('/')
        val cleanName = name.trim().ifEmpty { cleanUrl.substringAfter("://").substringBefore("/") }
        val config = TorznabConfig(
            id = "torznab_${System.currentTimeMillis()}",
            searchProviderName = cleanName,
            url = cleanUrl,
            apiKey = apiKey.trim(),
            supportedCategories = setOf(
                Category.Movies, Category.Series, Category.Anime,
                Category.Apps, Category.Games, Category.Music, Category.Books, Category.Other,
            ),
        )
        val next = _torznabConfigs.value + config
        _torznabConfigs.value = next
        saveTorznabConfigs(next)
        setProviderEnabled(config.id, true)
    }

    fun removeTorznabConfig(id: String) {
        val next = _torznabConfigs.value.filterNot { it.id == id }
        _torznabConfigs.value = next
        saveTorznabConfigs(next)
        setProviderEnabled(id, false)
    }

    private fun activeProvidersFor(category: Category): List<SearchProvider> {
        val enabled = _enabledIds.value
        val safe = _safeMode.value
        return allProviders().filter { p ->
            if (p.id !in enabled) return@filter false
            if (safe && p.supportedCategories.isNotEmpty() && p.supportedCategories.all { it.isNSFW }) {
                return@filter false
            }
            if (category == Category.All) {
                p.supportedCategories.isEmpty() ||
                    p.supportedCategories.any { it in MediaMetadataParser.VIDEO_CATEGORIES }
            } else {
                category in p.supportedCategories
            }
        }
    }

    fun search(query: String, category: Category): Flow<SearchProgress> = channelFlow {
        val normQuery = query.trim().lowercase(Locale.US)
        val safe = _safeMode.value
        val cacheKey = "$normQuery|${category.name}|$safe"
        val now = System.currentTimeMillis()

        // 0 ms cache hit for identical recent query
        searchCache[cacheKey]?.let { cached ->
            if (now - cached.cachedAtMs <= SEARCH_CACHE_TTL_MS && cached.results.torrents.isNotEmpty()) {
                send(SearchProgress(cached.results, completedProviders = 1, totalProviders = 1))
                return@channelFlow
            }
        }

        val allActive = activeProvidersFor(category)
        if (allActive.isEmpty()) {
            send(SearchProgress(SearchResults(), completedProviders = 0, totalProviders = 0))
            return@channelFlow
        }

        // Skip circuit-broken dead providers unless all providers are in cooldown
        val healthy = allActive.filter { p ->
            val h = providerHealth[p.id]
            h == null || now >= h.cooldownUntilMs
        }.ifEmpty { allActive }

        // Sort Tier-1 ultra-fast JSON/API providers & lowest-latency providers first!
        val providers = healthy.sortedWith(
            compareBy<SearchProvider>(
                { if (it.name in FAST_TIER_PROVIDERS) 0 else 1 },
                { providerHealth[it.id]?.avgMs ?: 2_000L },
            ),
        )

        val encodedQuery = Uri.encode(query.trim()) ?: query.trim()
        var current = SearchResults()
        var completed = 0
        val lock = Any()
        send(SearchProgress(current, completedProviders = 0, totalProviders = providers.size))

        providers.forEach { provider ->
            launch {
                val startMs = System.currentTimeMillis()
                val providerResult = runCatchingProvider(provider) {
                    withTimeout(PROVIDER_SEARCH_TIMEOUT_MS) {
                        val list = search(encodedQuery, category)
                        list.filter { item ->
                            val passSafe = !safe || (!item.isNSFW && !MediaMetadataParser.isNsfw(item.name, item.category))
                            val passVideo = MediaMetadataParser.isLikelyVideo(item.name, item.category)
                            passSafe && passVideo
                        }
                    }
                }
                val elapsedMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                recordProviderHealth(provider.id, providerResult is SearchProviderResult.Success, elapsedMs)

                val snapshot = synchronized(lock) {
                    current = current.addResult(providerResult)
                    completed += 1
                    SearchProgress(current, completedProviders = completed, totalProviders = providers.size)
                }
                send(snapshot)
                if (snapshot.isDone && snapshot.results.torrents.isNotEmpty()) {
                    if (searchCache.size >= MAX_SEARCH_CACHE) {
                        val oldest = searchCache.entries.minByOrNull { it.value.cachedAtMs }?.key
                        if (oldest != null) searchCache.remove(oldest)
                    }
                    searchCache[cacheKey] = CachedSearch(snapshot.results, System.currentTimeMillis())
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    private fun recordProviderHealth(providerId: String, success: Boolean, elapsedMs: Long) {
        val prev = providerHealth[providerId] ?: ProviderHealth()
        if (success) {
            val newAvg = ((prev.avgMs * 7L) + (elapsedMs * 3L)) / 10L
            providerHealth[providerId] = ProviderHealth(
                avgMs = newAvg,
                consecutiveFailures = 0,
                cooldownUntilMs = 0L,
            )
        } else {
            val fails = prev.consecutiveFailures + 1
            val cooldown = if (fails >= 2) System.currentTimeMillis() + PROVIDER_COOLDOWN_MS else 0L
            providerHealth[providerId] = prev.copy(
                avgMs = (prev.avgMs + 1_500L).coerceAtMost(12_000L),
                consecutiveFailures = fails,
                cooldownUntilMs = cooldown,
            )
        }
    }

    fun loadFeed(mode: FeedMode, category: Category): Flow<SearchProgress> = channelFlow {
        val base = activeProvidersFor(category)
        val providers = when (mode) {
            FeedMode.TRENDING -> base.filterIsInstance<TopTorrentsProvider>()
            FeedMode.LATEST -> base.filterIsInstance<LatestTorrentsProvider>()
        }
        if (providers.isEmpty()) {
            send(SearchProgress(SearchResults(), completedProviders = 0, totalProviders = 0))
            return@channelFlow
        }
        val safe = _safeMode.value
        var current = SearchResults()
        var completed = 0
        val lock = Any()
        send(SearchProgress(current, completedProviders = 0, totalProviders = providers.size))

        providers.forEach { provider ->
            launch {
                val sp = provider as SearchProvider
                val providerResult = runCatchingProvider(sp) {
                    val list = when (mode) {
                        FeedMode.TRENDING -> (provider as TopTorrentsProvider).getTopTorrents(category)
                        FeedMode.LATEST -> (provider as LatestTorrentsProvider).getLastestTorrents(category)
                    }
                    if (safe) {
                        list.filterNot { it.isNSFW || MediaMetadataParser.isNsfw(it.name, it.category) }
                    } else {
                        list
                    }
                }
                val snapshot = synchronized(lock) {
                    current = current.addResult(providerResult)
                    completed += 1
                    SearchProgress(current, completedProviders = completed, totalProviders = providers.size)
                }
                send(snapshot)
            }
        }
    }.flowOn(Dispatchers.IO)

    suspend fun resolveMagnet(torrent: Torrent): Result<String> = withContext(Dispatchers.IO) {
        when (val m = torrent.magnetUri) {
            is MagnetUri.Available -> Result.success(m.value)
            is MagnetUri.RequiresFetch -> {
                magnetCache[torrent.id]?.let { return@withContext Result.success(it) }
                val provider = allProviders()
                    .filterIsInstance<MagnetUriProvider>()
                    .firstOrNull { (it as SearchProvider).name == torrent.providerName }
                    ?: return@withContext Result.failure(
                        IllegalStateException("Provider ${torrent.providerName} cannot resolve magnet link"),
                    )
                runCatching { provider.getMagnetUri(m.url) }
                    .onSuccess { magnetCache[torrent.id] = it }
            }
        }
    }

    private suspend inline fun <T : SearchProvider> runCatchingProvider(
        provider: T,
        block: T.() -> List<Torrent>,
    ): SearchProviderResult<List<Torrent>> = try {
        SearchProviderResult.Success(provider.block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        val kind = when (e) {
            is CloudflareChallengeException -> SearchProviderError.Kind.CloudflareChallenge
            else -> SearchProviderError.Kind.Crash
        }
        SearchProviderResult.Error(
            SearchProviderError(
                providerId = provider.id,
                providerName = provider.name,
                providerUrl = provider.url,
                kind = kind,
                cause = e,
            ),
        )
    }

    private fun loadEnabledIds(): Set<String> {
        val stored = prefs.getStringSet(KEY_ENABLED_PROVIDERS, null)
        return stored?.toSet() ?: defaultEnabledIds
    }

    private fun loadHistory(): List<String> =
        prefs.getString(KEY_HISTORY, "")
            .orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()

    private fun loadTorznabConfigs(): List<TorznabConfig> {
        val raw = prefs.getString(KEY_TORZNAB, "")?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val parts = line.split("\t")
            if (parts.size < 4) return@mapNotNull null
            TorznabConfig(
                id = parts[0],
                searchProviderName = parts[1],
                url = parts[2],
                apiKey = parts[3],
                supportedCategories = setOf(
                    Category.Movies, Category.Series, Category.Anime,
                    Category.Apps, Category.Games, Category.Music, Category.Books, Category.Other,
                ),
            )
        }.toList()
    }

    private fun saveTorznabConfigs(configs: List<TorznabConfig>) {
        val serialized = configs.joinToString("\n") { c ->
            listOf(c.id, c.searchProviderName, c.url, c.apiKey).joinToString("\t") { it.replace("\t", " ").replace("\n", " ") }
        }
        prefs.edit().putString(KEY_TORZNAB, serialized).apply()
    }

    private fun loadFavorites(): List<FavoriteTorrent> {
        val raw = prefs.getString(KEY_FAVORITES, "")?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        return raw.lineSequence().mapNotNull { line ->
            val p = line.split("\t")
            if (p.size < 11) return@mapNotNull null
            FavoriteTorrent(
                id = p[0],
                name = p[1],
                magnet = p[2],
                size = p[3],
                providerName = p[4],
                categoryName = p[5],
                seeders = p[6].toUIntOrNull() ?: 0u,
                peers = p[7].toUIntOrNull() ?: 0u,
                uploadDateEpochSec = p[8].toLongOrNull() ?: 0L,
                detailsPageUrl = p[9],
                addedAtMs = p[10].toLongOrNull() ?: 0L,
            )
        }.toList()
    }

    private fun saveFavorites(items: List<FavoriteTorrent>) {
        fun clean(s: String) = s.replace("\t", " ").replace("\n", " ")
        val serialized = items.take(MAX_FAVORITES).joinToString("\n") { f ->
            listOf(
                f.id, f.name, f.magnet, f.size, f.providerName, f.categoryName,
                f.seeders.toString(), f.peers.toString(), f.uploadDateEpochSec.toString(),
                f.detailsPageUrl, f.addedAtMs.toString(),
            ).joinToString("\t", transform = ::clean)
        }
        prefs.edit().putString(KEY_FAVORITES, serialized).apply()
    }

    companion object {
        private const val PREFS_NAME = "tortube_search"
        private const val KEY_ENABLED_PROVIDERS = "enabled_providers"
        private const val KEY_SAFE_MODE = "safe_mode"
        private const val KEY_DOH = "doh_provider"
        private const val KEY_HISTORY = "search_history"
        private const val KEY_TORZNAB = "torznab_configs"
        private const val KEY_FAVORITES = "favorite_torrents"
        private const val KEY_HIDDEN_IDS = "hidden_torrent_ids"
        private const val KEY_DEFAULTS_VERSION = "defaults_version"
        private const val CURRENT_DEFAULTS_VERSION = 2
        private const val MAX_HISTORY = 12
        private const val MAX_FAVORITES = 200
        private const val SEARCH_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val MAX_SEARCH_CACHE = 40
        private const val PROVIDER_SEARCH_TIMEOUT_MS = 7_000L
        private const val PROVIDER_COOLDOWN_MS = 3 * 60 * 1000L

        // Ultra-fast JSON/API & low-latency providers raced first so results land in 200-600 ms
        private val FAST_TIER_PROVIDERS = setOf(
            "TorrentsCSV",
            "YTS",
            "ThePirateBay",
            "Knaben",
            "UIndex",
            "BitSearch",
            "Nyaa",
            "EZTV",
            "AnimeTosho",
            "SubsPlease",
            "InternetArchive",
            "AniLibria",
        )
    }
}
