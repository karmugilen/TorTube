package kar.tortube.search

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.FilterList
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import kar.tortube.CompactDensity
import kar.tortube.DownloadEntry
import kar.tortube.mesh.MeshVideoCard
import kar.tortube.mesh.TorTubeMesh
import kar.tortube.tvFocusRing
import kar.tortube.search.domain.model.Category
import kar.tortube.search.domain.model.DohProvider
import kar.tortube.search.domain.model.MagnetUri
import kar.tortube.search.domain.model.SortCriteria
import kar.tortube.search.domain.model.SortOrder
import kar.tortube.search.domain.model.Torrent
import kar.tortube.search.util.createSortComparator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

val VIDEO_SEARCH_CATEGORIES = listOf(
    Category.All,
    Category.Movies,
    Category.Series,
    Category.Anime,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(
    engine: SearchEngine,
    mesh: TorTubeMesh? = null,
    library: List<DownloadEntry> = emptyList(),
    onBack: (() -> Unit)? = null,
    onStreamMagnet: (String) -> Unit,
    onAddMagnet: (String) -> Unit,
    onOpenSettings: (() -> Unit)? = null,
    onOpenAddSheet: (() -> Unit)? = null,
) {
    if (onBack != null) {
        BackHandler(onBack = onBack)
    }

    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val colors = MaterialTheme.colorScheme
    val appLogoBitmap = remember(context) {
        runCatching {
            context.packageManager
                .getApplicationIcon(context.applicationInfo)
                .toBitmap(96, 96)
                .asImageBitmap()
        }.getOrNull()
    }

    val safeMode by engine.safeMode.collectAsState()
    val enabledIds by engine.enabledIds.collectAsState()
    val dohProvider by engine.dohProvider.collectAsState()
    val history by engine.history.collectAsState()
    val torznabConfigs by engine.torznabConfigs.collectAsState()
    val favorites by engine.favorites.collectAsState()
    val hiddenIds by engine.hiddenIds.collectAsState()
    val favoriteIds = remember(favorites) { favorites.mapTo(hashSetOf()) { it.id } }
    val allMeshCards by (mesh?.cards ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList()) }).collectAsState()
    val meshSharingEnabled by (mesh?.sharingEnabled ?: remember { kotlinx.coroutines.flow.MutableStateFlow(true) }).collectAsState()

    var queryInput by rememberSaveable { mutableStateOf("") }
    var activeQuery by rememberSaveable { mutableStateOf("") }
    var selectedCategoryName by rememberSaveable { mutableStateOf(Category.All.name) }
    var sortCriteriaName by rememberSaveable { mutableStateOf("BEST_MATCH") }
    var sortOrderName by rememberSaveable { mutableStateOf(SortOrder.Descending.name) }
    var hideDead by rememberSaveable { mutableStateOf(true) }
    var providerFilter by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedCodecName by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedResolutionName by rememberSaveable { mutableStateOf<String?>(null) }
    var hdrOnly by rememberSaveable { mutableStateOf(false) }
    var favoritesOnly by rememberSaveable { mutableStateOf(false) }
    var p2pOnly by rememberSaveable { mutableStateOf(false) }

    val selectedCodec = remember(selectedCodecName) {
        selectedCodecName?.let { runCatching { VideoCodec.valueOf(it) }.getOrNull() }
    }
    val selectedResolution = remember(selectedResolutionName) {
        selectedResolutionName?.let { runCatching { VideoResolution.valueOf(it) }.getOrNull() }
    }

    val selectedCategory = remember(selectedCategoryName) {
        val cat = runCatching { Category.valueOf(selectedCategoryName) }.getOrDefault(Category.All)
        if (cat in VIDEO_SEARCH_CATEGORIES) cat else Category.All
    }
    val isBestMatchSort = sortCriteriaName == "BEST_MATCH"
    val sortCriteria = remember(sortCriteriaName) {
        runCatching { SortCriteria.valueOf(sortCriteriaName) }.getOrDefault(SortCriteria.Seeders)
    }
    val sortOrder = remember(sortOrderName) {
        runCatching { SortOrder.valueOf(sortOrderName) }.getOrDefault(SortOrder.Descending)
    }

    var progress by remember { mutableStateOf(SearchProgress()) }
    var meshTorrents by remember { mutableStateOf<List<Torrent>>(emptyList()) }
    var cachedSeedTorrents by remember { mutableStateOf<List<Torrent>>(emptyList()) }
    var isLoading by remember { mutableStateOf(false) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    var selectedTorrent by remember { mutableStateOf<Torrent?>(null) }
    var inAppBrowserUrl by remember { mutableStateOf<String?>(null) }
    var showProvidersSheet by remember { mutableStateOf(false) }
    var showFilterSheet by remember { mutableStateOf(false) }
    var sortMenuOpen by remember { mutableStateOf(false) }
    var providerFilterMenuOpen by remember { mutableStateOf(false) }

    val activeFilterCount = remember(selectedCodec, selectedResolution, hdrOnly, favoritesOnly, p2pOnly) {
        var count = 0
        if (selectedCodec != null) count++
        if (selectedResolution != null) count++
        if (hdrOnly) count++
        if (favoritesOnly) count++
        if (p2pOnly) count++
        count
    }

    fun clearToHistory() {
        activeJob?.cancel()
        activeJob = null
        queryInput = ""
        activeQuery = ""
        providerFilter = null
        meshTorrents = emptyList()
        cachedSeedTorrents = emptyList()
        progress = SearchProgress()
        isLoading = false
        runCatching {
            focusRequester.requestFocus()
            keyboard?.show()
        }
    }

    fun runSearch(q: String, category: Category) {
        val trimmed = q.trim()
        activeJob?.cancel()
        providerFilter = null
        if (trimmed.isEmpty() || (!kar.tortube.BuildConfig.PERSONAL && !meshSharingEnabled)) {
            activeQuery = ""
            meshTorrents = emptyList()
            cachedSeedTorrents = emptyList()
            progress = SearchProgress()
            isLoading = false
            return
        }
        activeQuery = trimmed
        engine.recordHistory(trimmed)
        // 0 ms instant results from cached prior searches while live providers race (personal build)
        cachedSeedTorrents = if (kar.tortube.BuildConfig.PERSONAL) {
            engine.instantCachedMatches(trimmed, category)
        } else {
            emptyList()
        }
        val localMesh = mesh?.searchMesh(trimmed, safeMode) { remoteCard ->
            val t = remoteCard.toTorrent()
            if (MediaMetadataParser.isLikelyVideo(t.name, t.category)) {
                scope.launch {
                    if (meshTorrents.none { it.id == t.id }) {
                        meshTorrents = listOf(t) + meshTorrents
                    }
                }
            }
        }?.map { it.toTorrent() }
            ?.filter { MediaMetadataParser.isLikelyVideo(it.name, it.category) }
            .orEmpty()
        meshTorrents = localMesh
        if (!kar.tortube.BuildConfig.PERSONAL) {
            isLoading = false
            progress = SearchProgress()
            return
        }
        isLoading = true
        progress = SearchProgress()
        activeJob = scope.launch {
            try {
                engine.search(trimmed, category).collect { p ->
                    progress = p
                    if (p.isDone) isLoading = false
                }
            } finally {
                isLoading = false
            }
        }
    }

    // Re-run only when category changes during an active search (never auto-fetch when idle)
    LaunchedEffect(selectedCategory) {
        if (activeQuery.isNotBlank()) {
            runSearch(activeQuery, selectedCategory)
        }
    }

    val rawTorrents = remember(progress.results.torrents, meshTorrents, cachedSeedTorrents, favorites, favoritesOnly) {
        if (favoritesOnly) {
            favorites.map { it.toTorrent() }
        } else {
            meshTorrents + progress.results.torrents + cachedSeedTorrents
        }
    }
    val availableProviders = remember(rawTorrents) {
        rawTorrents.map { it.providerName }.distinct().sorted()
    }

    val taste = remember(library, favorites, history) {
        UserTasteProfile.build(library, favorites, history)
    }

    val visibleTorrents by produceState<List<RankedTorrent>>(
        initialValue = emptyList(),
        rawTorrents,
        activeQuery,
        isBestMatchSort,
        sortCriteria,
        sortOrder,
        hideDead,
        providerFilter,
        safeMode,
        selectedCodec,
        selectedResolution,
        hdrOnly,
        p2pOnly,
        favoritesOnly,
        favoriteIds,
        hiddenIds,
        taste,
    ) {
        value = withContext(Dispatchers.Default) {
            val filtered = rawTorrents.asSequence()
                .filter { MediaMetadataParser.stableTorrentId(it) !in hiddenIds }
                .filter { !safeMode || (!it.isNSFW && !MediaMetadataParser.isNsfw(it.name, it.category)) }
                .filter { MediaMetadataParser.isLikelyVideo(it.name, it.category) }
                .filter { !hideDead || favoritesOnly || !it.isDead }
                .filter { providerFilter == null || it.providerName == providerFilter }
                .filter { !p2pOnly || it.providerName == MeshVideoCard.PROVIDER_NAME }
                .filter { !favoritesOnly || MediaMetadataParser.stableTorrentId(it) in favoriteIds }
                .filter { t ->
                    if (selectedCodec == null && selectedResolution == null && !hdrOnly) return@filter true
                    val meta = MediaMetadataParser.parse(t.name)
                    (selectedCodec == null || meta.codec == selectedCodec) &&
                        (selectedResolution == null || meta.resolution == selectedResolution) &&
                        (!hdrOnly || meta.isHdr)
                }
                .toList()

            val ranked = if (isBestMatchSort) {
                if (activeQuery.isNotBlank()) {
                    FeedRanker.rankForSearch(filtered, activeQuery, taste)
                } else {
                    FeedRanker.rankForTrending(filtered)
                }
            } else {
                val comparator = createSortComparator(sortCriteria, sortOrder)
                FeedRanker.deduplicateWithConsensus(filtered)
                    .sortedWith { a, b -> comparator.compare(a.torrent, b.torrent) }
            }
            // Keep our TorTube P2P matches (with thumbnails) on top, followed by seeded results, then 0-seed
            ranked.sortedByDescending { r ->
                val s = r.torrent.seeders?.toInt() ?: 0
                when {
                    r.torrent.providerName == MeshVideoCard.PROVIDER_NAME -> 2
                    s > 0 -> 1
                    else -> 0
                }
            }
        }
    }

    val totalProviderCount = engine.builtinProviders.size + torznabConfigs.size
    val enabledProviderCount = remember(enabledIds, torznabConfigs) {
        val validIds = engine.builtinProviders.map { it.id }.toSet() + torznabConfigs.map { it.id }
        enabledIds.count { it in validIds }
    }

    val resultsListState = rememberLazyListState()
    LaunchedEffect(
        activeQuery,
        selectedCategory,
        sortCriteriaName,
        sortOrderName,
        providerFilter,
        hideDead,
        selectedCodec,
        selectedResolution,
        hdrOnly,
        favoritesOnly,
        p2pOnly,
    ) {
        resultsListState.scrollToItem(0)
    }

    if (!kar.tortube.BuildConfig.PERSONAL && !meshSharingEnabled) {
        Scaffold(
            containerColor = colors.background,
            contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
            topBar = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) {
                    if (appLogoBitmap != null) {
                        Image(
                            bitmap = appLogoBitmap,
                            contentDescription = "TorTube",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(28.dp)
                                .clip(RoundedCornerShape(8.dp)),
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(
                        text = "TorTube",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = colors.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    if (onOpenSettings != null) {
                        IconButton(onClick = onOpenSettings) {
                            Icon(
                                Icons.Default.Settings,
                                contentDescription = "Settings",
                                tint = colors.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
        ) { innerPadding ->
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 28.dp),
            ) {
                Surface(
                    shape = CircleShape,
                    color = colors.primaryContainer.copy(alpha = 0.65f),
                    modifier = Modifier.size(64.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = null,
                            tint = colors.primary,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = "Add a torrent",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = colors.onBackground,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Community search is off. Paste a magnet link or open a .torrent file to start watching.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                Spacer(Modifier.height(24.dp))
                if (onOpenAddSheet != null) {
                    Button(
                        onClick = onOpenAddSheet,
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Add torrent manually")
                    }
                }
                if (mesh != null) {
                    Spacer(Modifier.height(12.dp))
                    TextButton(onClick = { mesh.respondToMeshOptIn(true) }) {
                        Text("Turn on community search")
                    }
                }
            }
        }
        return
    }

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Surface(
                color = colors.background,
                tonalElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    // YouTube-style filled pill search bar + circular Sources button
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (onBack != null) {
                            IconButton(
                                onClick = onBack,
                                modifier = Modifier
                                    .size(40.dp)
                                    .tvFocusRing(shape = CircleShape),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Back",
                                    modifier = Modifier.size(22.dp),
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                        }

                        if (appLogoBitmap != null) {
                            Image(
                                bitmap = appLogoBitmap,
                                contentDescription = "TorTube",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(8.dp)),
                            )
                            Spacer(Modifier.width(8.dp))
                        }

                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = colors.surfaceVariant.copy(alpha = 0.65f),
                            modifier = Modifier
                                .weight(1f)
                                .height(42.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(start = 16.dp, end = 6.dp),
                            ) {
                                Box(
                                    contentAlignment = Alignment.CenterStart,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    if (queryInput.isEmpty()) {
                                        Text(
                                            text = "Search TorTube",
                                            fontSize = 16.sp,
                                            color = colors.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    BasicTextField(
                                        value = queryInput,
                                        onValueChange = { queryInput = it },
                                        singleLine = true,
                                        textStyle = TextStyle(
                                            color = colors.onBackground,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Normal,
                                        ),
                                        cursorBrush = SolidColor(colors.primary),
                                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                        keyboardActions = KeyboardActions(
                                            onSearch = {
                                                if (queryInput.isNotBlank()) {
                                                    keyboard?.hide()
                                                    runSearch(queryInput, selectedCategory)
                                                }
                                            },
                                        ),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(focusRequester),
                                    )
                                }
                                if (queryInput.isNotEmpty() || activeQuery.isNotEmpty()) {
                                    IconButton(
                                        onClick = { clearToHistory() },
                                        modifier = Modifier.size(34.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Clear,
                                            contentDescription = "Clear",
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp),
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.width(8.dp))

                        if (kar.tortube.BuildConfig.PERSONAL) {
                            // Circular Sources button (YouTube mic-button slot)
                            Surface(
                                onClick = { showProvidersSheet = true },
                                shape = CircleShape,
                                color = colors.surfaceVariant.copy(alpha = 0.65f),
                                modifier = Modifier
                                    .size(42.dp)
                                    .tvFocusRing(shape = CircleShape),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(
                                            Icons.Default.Tune,
                                            contentDescription = "Sources ($enabledProviderCount)",
                                            tint = colors.onBackground,
                                            modifier = Modifier.size(18.dp),
                                        )
                                        Text(
                                            text = "$enabledProviderCount",
                                            fontSize = 9.sp,
                                            lineHeight = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else if (onOpenSettings != null) {
                            Surface(
                                onClick = onOpenSettings,
                                shape = CircleShape,
                                color = colors.surfaceVariant.copy(alpha = 0.65f),
                                modifier = Modifier
                                    .size(42.dp)
                                    .tvFocusRing(shape = CircleShape),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.Settings,
                                        contentDescription = "Settings",
                                        tint = colors.onBackground,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (!kar.tortube.BuildConfig.PERSONAL && !meshSharingEnabled && mesh != null) {
                        Spacer(Modifier.height(8.dp))
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = colors.secondaryContainer.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                Icon(
                                    Icons.Default.Hub,
                                    contentDescription = null,
                                    tint = colors.onSecondaryContainer,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = "Community search is off. Turn it on to search and share with other users.",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = colors.onSecondaryContainer,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { mesh.respondToMeshOptIn(true) }) {
                                    Text("Turn on")
                                }
                            }
                        }
                    }

                        // Compact video-category + Filters pill row (personal build only; public has no category indexers)
                        if (activeQuery.isNotEmpty()) {
                            if (kar.tortube.BuildConfig.PERSONAL) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(top = 6.dp, start = 4.dp, end = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                VIDEO_SEARCH_CATEGORIES.forEach { category ->
                                    val selected = category == selectedCategory
                                    FilterChip(
                                        selected = selected,
                                        onClick = { selectedCategoryName = category.name },
                                        label = {
                                            Text(
                                                category.name,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                            )
                                        },
                                        modifier = Modifier
                                            .height(32.dp)
                                            .tvFocusRing(shape = RoundedCornerShape(8.dp)),
                                    )
                                }

                                FilterChip(
                                    selected = activeFilterCount > 0,
                                    onClick = { showFilterSheet = true },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.FilterList,
                                            contentDescription = "Filters",
                                            modifier = Modifier.size(15.dp),
                                        )
                                    },
                                    label = {
                                        Text(
                                            if (activeFilterCount > 0) "Filters ($activeFilterCount)" else "Filters",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (activeFilterCount > 0) FontWeight.Bold else FontWeight.Normal,
                                        )
                                    },
                                    modifier = Modifier
                                        .height(32.dp)
                                        .tvFocusRing(shape = RoundedCornerShape(8.dp)),
                                )
                            }
                            }

                            // Active media filter pills (1-tap clear)
                            if (activeFilterCount > 0) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(top = 4.dp, start = 4.dp, end = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    selectedCodec?.let { codec ->
                                        InputChip(
                                            selected = true,
                                            onClick = { selectedCodecName = null },
                                            label = { Text(codec.shortLabel, style = MaterialTheme.typography.labelSmall) },
                                            trailingIcon = { Icon(Icons.Default.Close, null, Modifier.size(13.dp)) },
                                            modifier = Modifier.height(28.dp),
                                        )
                                    }
                                    selectedResolution?.let { res ->
                                        InputChip(
                                            selected = true,
                                            onClick = { selectedResolutionName = null },
                                            label = { Text(res.label, style = MaterialTheme.typography.labelSmall) },
                                            trailingIcon = { Icon(Icons.Default.Close, null, Modifier.size(13.dp)) },
                                            modifier = Modifier.height(28.dp),
                                        )
                                    }
                                    if (hdrOnly) {
                                        InputChip(
                                            selected = true,
                                            onClick = { hdrOnly = false },
                                            label = { Text("HDR", style = MaterialTheme.typography.labelSmall) },
                                            trailingIcon = { Icon(Icons.Default.Close, null, Modifier.size(13.dp)) },
                                            modifier = Modifier.height(28.dp),
                                        )
                                    }
                                    if (p2pOnly) {
                                        InputChip(
                                            selected = true,
                                            onClick = { p2pOnly = false },
                                            label = { Text("P2P", style = MaterialTheme.typography.labelSmall) },
                                            trailingIcon = { Icon(Icons.Default.Close, null, Modifier.size(13.dp)) },
                                            modifier = Modifier.height(28.dp),
                                        )
                                    }
                                    if (favoritesOnly) {
                                        InputChip(
                                            selected = true,
                                            onClick = { favoritesOnly = false },
                                            label = { Text("Favorites", style = MaterialTheme.typography.labelSmall) },
                                            trailingIcon = { Icon(Icons.Default.Close, null, Modifier.size(13.dp)) },
                                            modifier = Modifier.height(28.dp),
                                        )
                                    }
                                }
                            }
                        }

                        // Progress bar while searching
                        if (isLoading) {
                            LinearProgressIndicator(
                                progress = {
                                    if (progress.totalProviders > 0) {
                                        (progress.completedProviders.toFloat() / progress.totalProviders.toFloat())
                                            .coerceIn(0.08f, 1f)
                                    } else {
                                        0.2f
                                    }
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp)
                                    .height(2.dp),
                            )
                        }
                    }
                }
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                if (activeQuery.isEmpty()) {
                    // Clean search prompt + Recent searches
                    if (queryInput.isBlank() && history.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(32.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant.copy(alpha = 0.45f),
                                    modifier = Modifier.size(44.dp),
                                )
                                Spacer(Modifier.height(10.dp))
                                Text(
                                    "Search videos",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Type a movie, series, or anime name and press Search.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                )
                            }
                        }
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = kar.tortube.NavPillClearance),
                        ) {
                            // 1. Quick action to run search when user has typed a query
                            if (queryInput.isNotBlank()) {
                                item(key = "web_search_action") {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                keyboard?.hide()
                                                runSearch(queryInput, selectedCategory)
                                            }
                                            .padding(horizontal = 16.dp, vertical = 13.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.Search,
                                            contentDescription = null,
                                            tint = colors.primary,
                                            modifier = Modifier.size(22.dp),
                                        )
                                        Spacer(Modifier.width(16.dp))
                                        Text(
                                            "Search for \"${queryInput.trim()}\"",
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Medium,
                                            color = colors.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                            }

                            // 3. Recent search history (YouTube-matching 16sp typography)
                            if (history.isNotEmpty()) {
                                item(key = "hist_header") {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            "Recent searches",
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = colors.onSurfaceVariant,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(onClick = { engine.clearHistory() }) {
                                            Text("Clear all", fontSize = 13.sp)
                                        }
                                    }
                                }
                                items(history, key = { "hist:$it" }) { past ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                queryInput = past
                                                keyboard?.hide()
                                                runSearch(past, selectedCategory)
                                            }
                                            .padding(horizontal = 16.dp, vertical = 13.dp),
                                    ) {
                                        Icon(
                                            Icons.Default.History,
                                            contentDescription = null,
                                            tint = colors.onSurfaceVariant,
                                            modifier = Modifier.size(22.dp),
                                        )
                                        Spacer(Modifier.width(16.dp))
                                        Text(
                                            text = past,
                                            fontSize = 16.sp,
                                            fontWeight = FontWeight.Normal,
                                            color = colors.onBackground,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        IconButton(
                                            onClick = { engine.removeHistory(past) },
                                            modifier = Modifier.size(32.dp),
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = "Remove",
                                                tint = colors.onSurfaceVariant,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // Sort & status bar (only when showing search results)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val statusText = when {
                            isLoading && progress.totalProviders > 0 ->
                                "${visibleTorrents.size} ${if (visibleTorrents.size == 1) "result" else "results"} · ${progress.completedProviders}/${progress.totalProviders} sources"
                            isLoading -> "Searching…"
                            else -> "${visibleTorrents.size} ${if (visibleTorrents.size == 1) "result" else "results"}"
                        }
                        Text(
                            statusText,
                            style = MaterialTheme.typography.labelMedium,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )

                        if (!kar.tortube.BuildConfig.PERSONAL) {
                            FilterChip(
                                selected = activeFilterCount > 0,
                                onClick = { showFilterSheet = true },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.FilterList,
                                        contentDescription = "Filters",
                                        modifier = Modifier.size(14.dp),
                                    )
                                },
                                label = {
                                    Text(
                                        if (activeFilterCount > 0) "Filters ($activeFilterCount)" else "Filters",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = if (activeFilterCount > 0) FontWeight.Bold else FontWeight.Normal,
                                    )
                                },
                                modifier = Modifier.height(30.dp),
                            )
                        }

                        // Provider filter dropdown
                        if (availableProviders.size > 1) {
                            Box {
                                FilterChip(
                                    selected = providerFilter != null,
                                    onClick = { providerFilterMenuOpen = true },
                                    label = {
                                        Text(
                                            providerFilter ?: "Source",
                                            style = MaterialTheme.typography.labelSmall,
                                            maxLines = 1,
                                        )
                                    },
                                    leadingIcon = {
                                        Icon(Icons.Default.FilterList, contentDescription = null, modifier = Modifier.size(14.dp))
                                    },
                                    modifier = Modifier.height(30.dp),
                                )
                                DropdownMenu(
                                    expanded = providerFilterMenuOpen,
                                    onDismissRequest = { providerFilterMenuOpen = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("All sources (${rawTorrents.size})") },
                                        onClick = {
                                            providerFilter = null
                                            providerFilterMenuOpen = false
                                        },
                                        trailingIcon = {
                                            if (providerFilter == null) Icon(Icons.Default.Check, null, Modifier.size(16.dp))
                                        },
                                    )
                                    availableProviders.forEach { name ->
                                        DropdownMenuItem(
                                            text = { Text(name) },
                                            onClick = {
                                                providerFilter = name
                                                providerFilterMenuOpen = false
                                            },
                                            trailingIcon = {
                                                if (providerFilter == name) Icon(Icons.Default.Check, null, Modifier.size(16.dp))
                                            },
                                        )
                                    }
                                }
                            }
                        }

                        // Sort dropdown
                        Box {
                            AssistChip(
                                onClick = { sortMenuOpen = true },
                                label = {
                                    Text(
                                        if (isBestMatchSort) "Best" else sortCriteria.name,
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        if (isBestMatchSort) Icons.Default.Sort
                                        else if (sortOrder == SortOrder.Descending) Icons.Default.ArrowDownward
                                        else Icons.Default.ArrowUpward,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                    )
                                },
                                modifier = Modifier.height(30.dp),
                            )
                            DropdownMenu(
                                expanded = sortMenuOpen,
                                onDismissRequest = { sortMenuOpen = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Best Match") },
                                    onClick = {
                                        sortCriteriaName = "BEST_MATCH"
                                        sortMenuOpen = false
                                    },
                                    trailingIcon = {
                                        if (isBestMatchSort) Icon(Icons.Default.Check, null, Modifier.size(16.dp))
                                    },
                                )
                                SortCriteria.entries.forEach { criteria ->
                                    DropdownMenuItem(
                                        text = { Text(criteria.name) },
                                        onClick = {
                                            if (!isBestMatchSort && sortCriteria == criteria) {
                                                sortOrderName = if (sortOrder == SortOrder.Descending) {
                                                    SortOrder.Ascending.name
                                                } else {
                                                    SortOrder.Descending.name
                                                }
                                            } else {
                                                sortCriteriaName = criteria.name
                                                sortOrderName = SortOrder.Descending.name
                                            }
                                            sortMenuOpen = false
                                        },
                                        trailingIcon = {
                                            if (!isBestMatchSort && sortCriteria == criteria) {
                                                Icon(
                                                    if (sortOrder == SortOrder.Descending) Icons.Default.ArrowDownward else Icons.Default.ArrowUpward,
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp),
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    // Results list or empty state
                    if (visibleTorrents.isEmpty() && !isLoading) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(32.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(
                                    Icons.Default.Search,
                                    contentDescription = null,
                                    tint = colors.onSurfaceVariant.copy(alpha = 0.5f),
                                    modifier = Modifier.size(48.dp),
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    if (!kar.tortube.BuildConfig.PERSONAL || totalProviderCount == 0) {
                                        "No results for \"$activeQuery\" yet"
                                    } else {
                                        "No video results for \"$activeQuery\""
                                    },
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                Spacer(Modifier.height(6.dp))
                                if (!kar.tortube.BuildConfig.PERSONAL || totalProviderCount == 0) {
                                    Text(
                                        "Add a magnet link or .torrent file and it will be added to the TorTube mesh so the next person searching can find it.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    if (onOpenAddSheet != null) {
                                        Spacer(Modifier.height(14.dp))
                                        FilledTonalButton(onClick = onOpenAddSheet) {
                                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Add magnet / .torrent")
                                        }
                                    }
                                } else {
                                    Text(
                                        "Try another query, clear filters, or check providers ($enabledProviderCount/$totalProviderCount active).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                    )
                                    Spacer(Modifier.height(14.dp))
                                    FilledTonalButton(onClick = { showProvidersSheet = true }) {
                                        Icon(Icons.Default.Tune, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Manage providers & DNS")
                                    }
                                }
                            }
                        }
                    } else {
                        LazyColumn(
                            state = resultsListState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            // Keep a stable index-0 anchor so higher-seeded results streaming in at
                            // the top don't push the viewport down into the middle of the list.
                            item(key = "results_top_anchor") {
                                Spacer(Modifier.height(0.dp))
                            }
                            items(
                                items = visibleTorrents,
                                key = { "res:${MediaMetadataParser.stableTorrentId(it.torrent)}:${it.torrent.id}" },
                            ) { ranked ->
                                val torrent = ranked.torrent
                                val isFav = MediaMetadataParser.stableTorrentId(torrent) in favoriteIds
                                SearchResultCard(
                                    torrent = torrent,
                                    mesh = mesh,
                                    isFavorite = isFav,
                                    sourceCount = ranked.sourceCount,
                                    onToggleFavorite = { engine.toggleFavorite(torrent) },
                                    onClick = {
                                        val seeds = torrent.seeders?.toInt() ?: 0
                                        val direct = (torrent.magnetUri as? MagnetUri.Available)?.value
                                        if (direct != null) {
                                            mesh?.pulseWatching(direct, torrent.name, safeMode, seeds)
                                            onStreamMagnet(direct)
                                        } else {
                                            scope.launch {
                                                snackbar.showSnackbar("Opening video…")
                                                engine.resolveMagnet(torrent)
                                                    .onSuccess { magnet ->
                                                        if (kar.tortube.BuildConfig.PERSONAL) {
                                                            mesh?.pulseWatching(magnet, torrent.name, safeMode, seeds)
                                                        }
                                                        onStreamMagnet(magnet)
                                                    }
                                                    .onFailure { err ->
                                                        snackbar.showSnackbar(err.message ?: "Could not fetch magnet link")
                                                    }
                                            }
                                        }
                                    },
                                )
                            }
                            item { Spacer(Modifier.height(24.dp)) }
                        }
                    }
                }
            }
        }

    // Quick Action Sheet on tapping a result
    selectedTorrent?.let { torrent ->
        ResultActionSheet(
            torrent = torrent,
            engine = engine,
            onDismiss = { selectedTorrent = null },
            onStream = { magnet ->
                selectedTorrent = null
                onStreamMagnet(magnet)
            },
            onAdd = { magnet ->
                selectedTorrent = null
                onAddMagnet(magnet)
            },
            onCopy = { magnet ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Magnet link", magnet))
                selectedTorrent = null
                scope.launch { snackbar.showSnackbar("Magnet link copied") }
            },
            onOpenPage = { url ->
                selectedTorrent = null
                inAppBrowserUrl = url
            },
            onHideReport = { t ->
                val stableId = engine.hideResult(t)
                mesh?.hideAndBlockCard(stableId)
                meshTorrents = meshTorrents.filterNot { MediaMetadataParser.stableTorrentId(it) == stableId }
                selectedTorrent = null
                scope.launch { snackbar.showSnackbar("Hidden and blocked from search") }
            },
        )
    }

    inAppBrowserUrl?.let { url ->
        InAppBrowserDialog(url = url, onDismiss = { inAppBrowserUrl = null })
    }

    // Providers + DNS + Safe Mode + Torznab sheet (personal build only)
    if (kar.tortube.BuildConfig.PERSONAL && showProvidersSheet) {
        ProvidersSheet(
            engine = engine,
            safeMode = safeMode,
            dohProvider = dohProvider,
            enabledIds = enabledIds,
            torznabConfigs = torznabConfigs,
            onDismiss = { showProvidersSheet = false },
        )
    }

    // Clean Video Codec / Quality / Options Filter Sheet
    if (showFilterSheet) {
        SearchFilterSheet(
            selectedCodec = selectedCodec,
            onSelectCodec = { selectedCodecName = it?.name },
            selectedResolution = selectedResolution,
            onSelectResolution = { selectedResolutionName = it?.name },
            hdrOnly = hdrOnly,
            onToggleHdr = { hdrOnly = !hdrOnly },
            hideDead = hideDead,
            onToggleHideDead = { hideDead = !hideDead },
            p2pOnly = p2pOnly,
            onToggleP2p = { p2pOnly = !p2pOnly },
            favoritesOnly = favoritesOnly,
            onToggleFavorites = { favoritesOnly = !favoritesOnly },
            onReset = {
                selectedCodecName = null
                selectedResolutionName = null
                hdrOnly = false
                hideDead = true
                p2pOnly = false
                favoritesOnly = false
            },
            onDismiss = { showFilterSheet = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchFilterSheet(
    selectedCodec: VideoCodec?,
    onSelectCodec: (VideoCodec?) -> Unit,
    selectedResolution: VideoResolution?,
    onSelectResolution: (VideoResolution?) -> Unit,
    hdrOnly: Boolean,
    onToggleHdr: () -> Unit,
    hideDead: Boolean,
    onToggleHideDead: () -> Unit,
    p2pOnly: Boolean,
    onToggleP2p: () -> Unit,
    favoritesOnly: Boolean,
    onToggleFavorites: () -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "Video Filters",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onReset) {
                    Text("Reset")
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Codec",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    VideoCodec.entries.forEach { codec ->
                        val selected = selectedCodec == codec
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectCodec(if (selected) null else codec) },
                            label = {
                                Text(
                                    codec.shortLabel,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                )
                            },
                        )
                    }
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Resolution & HDR",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    VideoResolution.entries.forEach { res ->
                        val selected = selectedResolution == res
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectResolution(if (selected) null else res) },
                            label = {
                                Text(
                                    res.label,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                )
                            },
                        )
                    }
                    FilterChip(
                        selected = hdrOnly,
                        onClick = onToggleHdr,
                        label = {
                            Text(
                                "HDR",
                                fontWeight = if (hdrOnly) FontWeight.Bold else FontWeight.Normal,
                            )
                        },
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Availability",
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = hideDead,
                        onClick = onToggleHideDead,
                        label = { Text("Active only") },
                    )
                    FilterChip(
                        selected = p2pOnly,
                        onClick = onToggleP2p,
                        leadingIcon = {
                            Icon(Icons.Default.Hub, contentDescription = null, modifier = Modifier.size(15.dp))
                        },
                        label = { Text("P2P Mesh") },
                    )
                    FilterChip(
                        selected = favoritesOnly,
                        onClick = onToggleFavorites,
                        leadingIcon = {
                            Icon(
                                if (favoritesOnly) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                            )
                        },
                        label = { Text("Favorites") },
                    )
                }
            }

            Button(
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Text("Done")
            }
        }
    }
}

@Composable
fun CodecQualityFilterRow(
    selectedCodec: VideoCodec?,
    onSelectCodec: (VideoCodec?) -> Unit,
    selectedResolution: VideoResolution?,
    onSelectResolution: (VideoResolution?) -> Unit,
    hdrOnly: Boolean,
    onToggleHdr: () -> Unit,
    favoritesOnly: Boolean,
    onToggleFavorites: () -> Unit,
    p2pOnly: Boolean = false,
    onToggleP2p: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        VideoCodec.entries.forEach { codec ->
            val selected = selectedCodec == codec
            FilterChip(
                selected = selected,
                onClick = { onSelectCodec(if (selected) null else codec) },
                label = {
                    Text(
                        codec.shortLabel,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    )
                },
                modifier = Modifier
                    .height(30.dp)
                    .tvFocusRing(shape = RoundedCornerShape(8.dp)),
            )
        }
        VideoResolution.entries.forEach { res ->
            val selected = selectedResolution == res
            FilterChip(
                selected = selected,
                onClick = { onSelectResolution(if (selected) null else res) },
                label = {
                    Text(
                        res.label,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    )
                },
                modifier = Modifier
                    .height(30.dp)
                    .tvFocusRing(shape = RoundedCornerShape(8.dp)),
            )
        }
        FilterChip(
            selected = hdrOnly,
            onClick = onToggleHdr,
            label = { Text("HDR", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier
                .height(30.dp)
                .tvFocusRing(shape = RoundedCornerShape(8.dp)),
        )
        FilterChip(
            selected = favoritesOnly,
            onClick = onToggleFavorites,
            leadingIcon = {
                Icon(
                    if (favoritesOnly) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            },
            label = { Text("Favorites", style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier
                .height(30.dp)
                .tvFocusRing(shape = RoundedCornerShape(8.dp)),
        )
        if (onToggleP2p != null) {
            FilterChip(
                selected = p2pOnly,
                onClick = onToggleP2p,
                leadingIcon = {
                    Icon(
                        Icons.Default.Hub,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                    )
                },
                label = { Text("P2P Mesh", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier
                    .height(30.dp)
                    .tvFocusRing(shape = RoundedCornerShape(8.dp)),
            )
        }
    }
}

@Composable
fun SearchResultCard(
    torrent: Torrent,
    mesh: TorTubeMesh? = null,
    isFavorite: Boolean = false,
    sourceCount: Int = 1,
    onToggleFavorite: (() -> Unit)? = null,
    rank: Int? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val seeders = torrent.seeders?.toInt()
    val peers = torrent.peers?.toInt()
    val isDead = seeders == 0 && torrent.providerName != MeshVideoCard.PROVIDER_NAME
    val seedColor = if (seeders == null) colors.onSurfaceVariant else kar.tortube.seedHealthColor(seeders)
    val meta = remember(torrent.name) { MediaMetadataParser.parse(torrent.name) }
    val isP2p = torrent.providerName == MeshVideoCard.PROVIDER_NAME
    val magnetHash = remember(torrent.magnetUri) {
        (torrent.magnetUri as? MagnetUri.Available)?.value?.let { MediaMetadataParser.extractInfoHash(it) }
    }
    val meshCard = remember(isP2p, magnetHash, mesh) {
        if (isP2p && magnetHash != null) {
            mesh?.cards?.value?.firstOrNull { it.infoHash.equals(magnetHash, ignoreCase = true) }
        } else null
    }
    val qualityBadges = remember(meta, meshCard) {
        buildList {
            addAll(meta.badges())
            meshCard?.resolution?.takeIf { it.isNotBlank() && it !in this }?.let { add(it) }
            meshCard?.codec?.takeIf { it.isNotBlank() && it !in this }?.let { add(it) }
            if (meshCard?.isHdr == true && "HDR" !in this) add("HDR")
        }
    }
    val audioSubBadges = remember(meta, meshCard) {
        buildList {
            addAll(meta.audioSubBadges())
            meshCard?.audioLanguages?.forEach { lang ->
                if (lang.isNotBlank() && lang !in this) add(lang)
            }
            if (meshCard?.hasSubtitles == true && "SUB" !in this) add("SUB")
        }
    }
    // Strictly P2P network thumbnails ONLY (real app-generated JXL frames from downloaded/streamed videos).
    // Web indexer cards do NOT show thumbnails.
    val p2pThumbBitmap by produceState(
        initialValue = if (isP2p && magnetHash != null) {
            mesh?.cachedHighResThumb(magnetHash) ?: mesh?.cachedPreviewThumb(magnetHash)
        } else null,
        isP2p,
        magnetHash,
    ) {
        if (kar.tortube.BuildConfig.PERSONAL && isP2p && value == null && magnetHash != null && mesh != null) {
            value = mesh.loadHighResThumb(magnetHash)
                ?: mesh.cards.value.firstOrNull { it.infoHash.equals(magnetHash, ignoreCase = true) }
                    ?.let { mesh.loadPreviewThumb(it) }
        }
    }

    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = colors.surfaceVariant.copy(alpha = if (isDead) 0.22f else 0.42f),
        border = BorderStroke(
            width = if (isP2p) 1.dp else 0.5.dp,
            color = if (isP2p) colors.primary.copy(alpha = 0.65f) else colors.outlineVariant.copy(alpha = 0.4f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusRing(shape = RoundedCornerShape(12.dp)),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                // Thumbnail ONLY in personal build for cards from our TorTube P2P network
                if (kar.tortube.BuildConfig.PERSONAL && isP2p) {
                    val bmp = p2pThumbBitmap
                    if (bmp != null) {
                        Box(
                            modifier = Modifier
                                .width(104.dp)
                                .height(58.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(colors.surfaceVariant),
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            meta.seasonEpisodeLabel?.let { ep ->
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = Color(0xFF1565C0).copy(alpha = 0.92f),
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(3.dp),
                                ) {
                                    Text(
                                        text = ep,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                            }
                            meta.resolution?.let { res ->
                                Surface(
                                    shape = RoundedCornerShape(4.dp),
                                    color = Color.Black.copy(alpha = 0.82f),
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .padding(3.dp),
                                ) {
                                    Text(
                                        text = res.label,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White,
                                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                Text(
                    text = torrent.name,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    color = if (isDead) colors.onSurface.copy(alpha = 0.6f) else colors.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (onToggleFavorite != null) {
                    IconButton(
                        onClick = onToggleFavorite,
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(
                            imageVector = if (isFavorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            contentDescription = if (isFavorite) "Remove favorite" else "Favorite",
                            tint = if (isFavorite) Color(0xFFE91E63) else colors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            // Highlighted metadata pills: Season/Episode, DUB/SUB/Dual Audio, Language, Resolution/Codec/HDR
            if (meta.seasonEpisodeLabel != null || audioSubBadges.isNotEmpty() || qualityBadges.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    meta.seasonEpisodeLabel?.let { epLabel ->
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = Color(0xFF1976D2).copy(alpha = 0.28f),
                            border = BorderStroke(0.5.dp, Color(0xFF64B5F6).copy(alpha = 0.65f)),
                        ) {
                            Text(
                                text = epLabel,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF90CAF9),
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    audioSubBadges.forEach { tag ->
                        val (bg, fg) = when (tag) {
                            "DUAL AUDIO", "DUB" -> Color(0xFF2E7D32).copy(alpha = 0.28f) to Color(0xFF81C784)
                            "SUB" -> Color(0xFF00838F).copy(alpha = 0.28f) to Color(0xFF4DD0E1)
                            else -> Color(0xFFEF6C00).copy(alpha = 0.25f) to Color(0xFFFFB74D)
                        }
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = bg,
                        ) {
                            Text(
                                text = tag,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                fontWeight = FontWeight.Bold,
                                color = fg,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                    qualityBadges.forEach { badge ->
                        Surface(
                            shape = RoundedCornerShape(5.dp),
                            color = when (badge) {
                                "AV1" -> Color(0xFF00897B).copy(alpha = 0.24f)
                                "4K" -> Color(0xFF7B1FA2).copy(alpha = 0.26f)
                                "HDR" -> Color(0xFFF57C00).copy(alpha = 0.24f)
                                else -> colors.secondaryContainer.copy(alpha = 0.75f)
                            },
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                fontWeight = FontWeight.Bold,
                                color = colors.onSurface,
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                // Provider badge
                Surface(
                    shape = RoundedCornerShape(6.dp),
                    color = if (isP2p) colors.primary.copy(alpha = 0.2f) else colors.primaryContainer.copy(alpha = 0.7f),
                ) {
                    Text(
                        text = if (sourceCount > 1) "${torrent.providerName} +${sourceCount - 1}" else torrent.providerName,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = if (isP2p) colors.primary else colors.onPrimaryContainer,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }

                // Size
                torrent.size?.takeIf { it.isNotBlank() }?.let { size ->
                    Text(
                        text = size,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }

                // Date
                torrent.uploadDate?.let { instant ->
                    Text(
                        text = formatRelativeInstant(instant),
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }

                Spacer(Modifier.weight(1f))

                // Seeders / Peers
                if (seeders != null && (!isP2p || !kar.tortube.BuildConfig.PERSONAL || kar.tortube.BuildConfig.SHOW_PEER_COUNT)) {
                    if (!isP2p || seeders > 0) {
                        Text(
                            text = if (isP2p && kar.tortube.BuildConfig.PERSONAL) "● $seeders watching" else "▲ $seeders",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (isP2p && kar.tortube.BuildConfig.PERSONAL) Color.White else seedColor,
                            maxLines = 1,
                        )
                    }
                }
                if (peers != null && !isP2p) {
                    Text(
                        text = "▼ $peers",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
fun InAppBrowserDialog(
    url: String,
    onDismiss: () -> Unit,
) {
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                ) {
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close browser")
                    }
                    Text(
                        text = url,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                HorizontalDivider()
                androidx.compose.ui.viewinterop.AndroidView(
                    factory = { ctx ->
                        android.webkit.WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            webViewClient = android.webkit.WebViewClient()
                            loadUrl(url)
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResultActionSheet(
    torrent: Torrent,
    engine: SearchEngine,
    onDismiss: () -> Unit,
    onStream: (String) -> Unit,
    onAdd: (String) -> Unit,
    onCopy: (String) -> Unit,
    onOpenPage: (String) -> Unit,
    onHideReport: ((Torrent) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    var resolvedMagnet by remember(torrent.id) {
        mutableStateOf((torrent.magnetUri as? MagnetUri.Available)?.value)
    }
    var resolving by remember(torrent.id) { mutableStateOf(resolvedMagnet == null) }
    var resolveError by remember(torrent.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(torrent.id) {
        if (resolvedMagnet == null) {
            resolving = true
            resolveError = null
            engine.resolveMagnet(torrent)
                .onSuccess { resolvedMagnet = it }
                .onFailure { resolveError = it.message ?: "Failed to fetch magnet link" }
            resolving = false
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
        ) {
            Text(
                text = torrent.name,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Spacer(Modifier.height(8.dp))

            // Meta pills
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.horizontalScroll(rememberScrollState()),
            ) {
                AssistChip(
                    onClick = {},
                    label = { Text(torrent.providerName, style = MaterialTheme.typography.labelSmall) },
                )
                torrent.category?.let {
                    Text(it.name, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                torrent.size?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                }
                val isP2pDetail = torrent.providerName == MeshVideoCard.PROVIDER_NAME
                if (!isP2pDetail || !kar.tortube.BuildConfig.PERSONAL || kar.tortube.BuildConfig.SHOW_PEER_COUNT) {
                    torrent.seeders?.takeIf { !isP2pDetail || it > 0u }?.let {
                        Text("▲ $it seeds", style = MaterialTheme.typography.labelMedium, color = kar.tortube.seedHealthColor(it.toInt()), fontWeight = FontWeight.Bold)
                    }
                    if (!isP2pDetail) {
                        torrent.peers?.let {
                            Text("▼ $it peers", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                        }
                    }
                }
                torrent.uploadDate?.let {
                    Text(formatRelativeInstant(it), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
            }

            Spacer(Modifier.height(16.dp))

            if (resolving) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(vertical = 8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Text("Fetching magnet link from ${torrent.providerName}…", style = MaterialTheme.typography.bodySmall)
                }
            } else if (resolveError != null) {
                Text(
                    text = resolveError!!,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }

            val magnet = resolvedMagnet
            // Primary CTA: Stream Now
            Button(
                onClick = { magnet?.let(onStream) },
                enabled = magnet != null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Stream Now", fontWeight = FontWeight.Bold)
            }

            Spacer(Modifier.height(8.dp))

            // Secondary CTA: Add to Library
            FilledTonalButton(
                onClick = { magnet?.let(onAdd) },
                enabled = magnet != null,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            ) {
                Icon(Icons.Default.Download, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Add to Library", fontWeight = FontWeight.SemiBold)
            }

            Spacer(Modifier.height(8.dp))

            // Tertiary row: Favorite, Copy Magnet & Open Page
            val favorites by engine.favorites.collectAsState()
            val isFav = remember(favorites, torrent) {
                val id = MediaMetadataParser.stableTorrentId(torrent)
                favorites.any { it.id == id }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = { engine.toggleFavorite(torrent, magnet) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(
                        if (isFav) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        contentDescription = null,
                        tint = if (isFav) Color(0xFFE91E63) else colors.onSurface,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (isFav) "Saved" else "Favorite", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { magnet?.let(onCopy) },
                    enabled = magnet != null,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy", maxLines = 1)
                }
                torrent.detailsPageUrl?.takeIf { it.startsWith("http") }?.let { pageUrl ->
                    OutlinedButton(
                        onClick = { onOpenPage(pageUrl) },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Source", maxLines = 1)
                    }
                }
            }
            if (onHideReport != null) {
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { onHideReport(torrent) },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Icon(Icons.Default.VisibilityOff, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Hide / Report")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProvidersSheet(
    engine: SearchEngine,
    safeMode: Boolean,
    dohProvider: DohProvider,
    enabledIds: Set<String>,
    torznabConfigs: List<kar.tortube.search.domain.model.TorznabConfig>,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var filterText by remember { mutableStateOf("") }
    var showAddTorznab by remember { mutableStateOf(false) }
    var tzName by remember { mutableStateOf("") }
    var tzUrl by remember { mutableStateOf("") }
    var tzKey by remember { mutableStateOf("") }

    val items = remember(enabledIds, torznabConfigs, safeMode, filterText) {
        engine.providerItems().filter { item ->
            if (safeMode && item.isNsfwOnly) return@filter false
            filterText.isBlank() || item.name.contains(filterText, ignoreCase = true) ||
                item.categories.any { it.name.contains(filterText, ignoreCase = true) }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(horizontal = 16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "Search Providers & DNS",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { engine.resetDefaultProviders() }) {
                    Text("Defaults")
                }
                TextButton(onClick = { engine.enableAllSafe() }) {
                    Text("All Safe")
                }
            }

            // Safe Mode row (personal build only; public build always enforces safe filtering)
            if (kar.tortube.BuildConfig.PERSONAL) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Safe Mode", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                        Text(
                            "Hide NSFW providers and adult results",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Switch(checked = safeMode, onCheckedChange = engine::setSafeMode)
                }
            }

            // DNS-over-HTTPS picker
            Text(
                "DNS-over-HTTPS (bypasses ISP blocks)",
                style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp, bottom = 4.dp),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                DohProvider.entries.forEach { provider ->
                    FilterChip(
                        selected = provider == dohProvider,
                        onClick = { engine.setDohProvider(provider) },
                        label = {
                            Text(
                                if (provider == DohProvider.Default) "System" else provider.name,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                    )
                }
            }

            Spacer(Modifier.height(6.dp))

            // Provider search + Add Torznab toggle
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = filterText,
                    onValueChange = { filterText = it },
                    placeholder = { Text("Filter ${items.size} providers…") },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f),
                )
                FilledTonalIconButton(onClick = { showAddTorznab = !showAddTorznab }) {
                    Icon(Icons.Default.Add, contentDescription = "Add Torznab")
                }
            }

            if (showAddTorznab) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = colors.surfaceVariant.copy(alpha = 0.5f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                ) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Add Torznab (Jackett / Prowlarr)", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                        OutlinedTextField(
                            value = tzName,
                            onValueChange = { tzName = it },
                            label = { Text("Name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = tzUrl,
                            onValueChange = { tzUrl = it },
                            label = { Text("Torznab URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = tzKey,
                            onValueChange = { tzKey = it },
                            label = { Text("API Key") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = { showAddTorznab = false }) { Text("Cancel") }
                            Button(
                                onClick = {
                                    if (tzUrl.isNotBlank()) {
                                        engine.addTorznabConfig(tzName, tzUrl, tzKey)
                                        tzName = ""
                                        tzUrl = ""
                                        tzKey = ""
                                        showAddTorznab = false
                                    }
                                },
                                enabled = tzUrl.isNotBlank(),
                            ) { Text("Save") }
                        }
                    }
                }
            }

            Spacer(Modifier.height(6.dp))

            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(bottom = 24.dp),
            ) {
                items(items, key = { it.id }) { item ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { engine.setProviderEnabled(item.id, !item.enabled) }
                            .padding(vertical = 6.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    item.name,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                )
                                if (item.isTorznab) {
                                    Text(
                                        "Torznab",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.primary,
                                    )
                                }
                                if (item.isCloudflareProtected) {
                                    Text(
                                        "CF",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.tertiary,
                                    )
                                }
                                if (item.isUnsafe) {
                                    Icon(
                                        Icons.Default.Warning,
                                        contentDescription = "Unverified",
                                        tint = Color(0xFFFFB300),
                                        modifier = Modifier.size(14.dp),
                                    )
                                }
                            }
                            Text(
                                item.categories.joinToString(" · ") { it.name }.ifEmpty { "All" },
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (item.isTorznab) {
                            IconButton(onClick = { engine.removeTorznabConfig(item.id) }) {
                                Icon(Icons.Default.Delete, contentDescription = "Remove", modifier = Modifier.size(18.dp))
                            }
                        }
                        Switch(
                            checked = item.enabled,
                            onCheckedChange = { engine.setProviderEnabled(item.id, it) },
                        )
                    }
                    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.25f))
                }
            }
        }
    }
}

private val DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())

private fun formatRelativeInstant(instant: Instant): String {
    val now = Instant.now()
    val diff = Duration.between(instant, now)
    if (diff.isNegative) return DATE_FMT.format(instant)
    val mins = diff.toMinutes()
    val hours = diff.toHours()
    val days = diff.toDays()
    return when {
        mins < 60 -> "${mins.coerceAtLeast(1)}m ago"
        hours < 24 -> "${hours}h ago"
        days < 30 -> "${days}d ago"
        days < 365 -> "${days / 30}mo ago"
        else -> DATE_FMT.format(instant)
    }
}
