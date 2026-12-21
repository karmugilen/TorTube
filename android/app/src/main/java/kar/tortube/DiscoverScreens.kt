package kar.tortube

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.grid.itemsIndexed as gridItemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Tv
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Whatshot
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kar.tortube.mesh.MeshRelayStore
import kar.tortube.mesh.MeshStatus
import kar.tortube.mesh.MeshVideoCard
import kar.tortube.mesh.TorTubeMesh
import kar.tortube.search.FeedRanker
import kar.tortube.search.InAppBrowserDialog
import kar.tortube.search.MediaMetadataParser
import kar.tortube.search.SearchEngine
import kar.tortube.search.UserTasteProfile
import kar.tortube.search.domain.model.Torrent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeFeedScreen(
    state: UiState,
    engine: SearchEngine,
    mesh: TorTubeMesh,
    onStreamMagnet: (String) -> Unit,
    onAddMagnet: (String) -> Unit,
    onOpenAddSheet: () -> Unit,
    onGoToSearch: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val colors = MaterialTheme.colorScheme

    val safeMode by engine.safeMode.collectAsState()
    val favorites by engine.favorites.collectAsState()
    val history by engine.history.collectAsState()
    val meshStatus by mesh.status.collectAsState()
    val meshCards by mesh.cards.collectAsState()

    var sessionSeed by rememberSaveable { mutableStateOf(System.currentTimeMillis()) }

    // Auto background sync when entering Home so cross-network peers & new videos appear right away
    LaunchedEffect(Unit) {
        mesh.refreshNow()
    }

    val taste = remember(state.library, favorites, history) {
        UserTasteProfile.build(state.library, favorites, history)
    }

    val homeCards = remember(meshCards, safeMode, taste, sessionSeed) {
        val filtered = meshCards.filter { card ->
            card.hasThumbnail() &&
                (!safeMode || !MediaMetadataParser.isNsfw(card.title)) &&
                MediaMetadataParser.isLikelyVideo(card.title)
        }
        FeedRanker.rankMeshForHome(filtered, taste, sessionSeed)
    }

    val isTv = LocalIsTv.current
    val useGrid = isTv || isTabletScreen()
    val homeListState = rememberLazyListState()
    val homeGridState = rememberLazyGridState()

    LaunchedEffect(homeCards) {
        mesh.prefetchFeedThumbs(homeCards, startIndex = 0, lookaheadCount = 12)
    }

    LaunchedEffect(homeListState, homeGridState, homeCards, useGrid) {
        if (homeCards.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            if (useGrid) {
                val first = homeGridState.firstVisibleItemIndex
                val last = homeGridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
                first to last
            } else {
                val first = homeListState.firstVisibleItemIndex
                val last = homeListState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
                first to last
            }
        }
            .distinctUntilChanged()
            .collect { (first, last) ->
                val visibleCount = (last - first + 1).coerceAtLeast(2)
                mesh.prefetchFeedThumbs(
                    cards = homeCards,
                    startIndex = first,
                    lookaheadCount = visibleCount + 10,
                )
                if (last >= (homeCards.lastIndex - 6).coerceAtLeast(0)) {
                    mesh.requestMoreFeedCards()
                }
            }
    }

    var selectedTorrent by remember { mutableStateOf<Torrent?>(null) }
    var inAppBrowserUrl by remember { mutableStateOf<String?>(null) }
    var showMeshDialog by remember { mutableStateOf(false) }
    var isRefreshing by remember { mutableStateOf(false) }
    val pullState = rememberPullToRefreshState()

    val watchProgressByHash = remember(state.library) {
        buildMap<String, Float> {
            for (entry in state.library) {
                val recent = entry.files
                    .filter { it.playbackDurationMs > 0L && it.playbackPositionMs > 0L }
                    .maxByOrNull { it.bookmarkUpdatedAt }
                if (recent != null) {
                    val ratio = (recent.playbackPositionMs.toFloat() / recent.playbackDurationMs.toFloat())
                        .coerceIn(0f, 1f)
                    if (ratio >= 0.02f) put(entry.key.lowercase(), ratio)
                }
            }
        }
    }

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            val appLogoBitmap = remember(context) {
                runCatching {
                    context.packageManager
                        .getApplicationIcon(context.applicationInfo)
                        .toBitmap(96, 96)
                        .asImageBitmap()
                }.getOrNull()
            }
            Surface(color = colors.background) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .height(56.dp)
                        .padding(start = 16.dp, end = 6.dp),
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
                        fontSize = 21.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.3).sp,
                        color = colors.onBackground,
                        maxLines = 1,
                    )
                    if (BuildConfig.SHOW_PEER_COUNT) {
                        Spacer(Modifier.width(8.dp))
                        MeshStatusChip(
                            status = meshStatus,
                            onClick = { showMeshDialog = true },
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = { sessionSeed = System.currentTimeMillis() },
                        modifier = Modifier.tvFocusRing(shape = CircleShape),
                    ) {
                        Icon(Icons.Default.Shuffle, contentDescription = "Refresh feed")
                    }
                    IconButton(
                        onClick = onOpenAddSheet,
                        modifier = Modifier.tvFocusRing(shape = CircleShape),
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Add magnet or .torrent")
                    }
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.tvFocusRing(shape = CircleShape),
                    ) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            state = pullState,
            onRefresh = {
                if (!isRefreshing) {
                    isRefreshing = true
                    sessionSeed = System.currentTimeMillis()
                    scope.launch {
                        // Run network/P2P refresh in the background so the spinner retracts snappily
                        launch { runCatching { withTimeoutOrNull(5_000L) { mesh.refreshNow() } } }
                        try {
                            delay(450L)
                        } finally {
                            isRefreshing = false
                            runCatching { pullState.animateToHidden() }
                        }
                    }
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
        if (useGrid) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = if (isTv) 290.dp else 300.dp),
                state = homeGridState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = if (isTv) PaddingValues(horizontal = 40.dp, vertical = 16.dp)
                else PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = NavPillClearance + 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (homeCards.isEmpty()) {
                    item(key = "empty_p2p_home", span = { GridItemSpan(maxLineSpan) }) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = colors.surfaceVariant.copy(alpha = 0.35f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(24.dp),
                            ) {
                                Icon(
                                    Icons.Default.Hub,
                                    contentDescription = null,
                                    tint = colors.primary,
                                    modifier = Modifier.size(44.dp),
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = "Your TorTube P2P feed is warming up",
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "Search and stream any video — or add a magnet / .torrent file — and it automatically joins the TorTube P2P network with its thumbnail.",
                                    fontSize = 14.sp,
                                    color = colors.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                Spacer(Modifier.height(18.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Button(onClick = onGoToSearch) {
                                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text("Search & Stream", maxLines = 1, softWrap = false)
                                    }
                                    FilledTonalButton(onClick = onOpenAddSheet) {
                                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Text("Add to Network", maxLines = 1, softWrap = false)
                                    }
                                }
                            }
                        }
                    }
                } else {
                    gridItems(homeCards, key = { "home_mesh:${it.infoHash}" }) { card ->
                        val torrent = remember(card) { card.toTorrent() }
                        val inLibrary = remember(state.library, card.infoHash) {
                            state.library.any { it.key.equals(card.infoHash, ignoreCase = true) }
                        }
                        MeshYouTubeCard(
                            card = card,
                            mesh = mesh,
                            rank = null,
                            inLibrary = inLibrary,
                            watchProgress = watchProgressByHash[card.infoHash.lowercase()],
                            isGrid = true,
                            onClick = {
                                mesh.pulseWatching(card.magnet, card.title, safeMode, card.seedersCount)
                                onStreamMagnet(card.magnet)
                            },
                        )
                    }
                }
            }
        } else {
        LazyColumn(
            state = homeListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 4.dp, bottom = NavPillClearance),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (homeCards.isEmpty()) {
                item(key = "empty_p2p_home") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surfaceVariant.copy(alpha = 0.35f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(24.dp),
                        ) {
                            Icon(
                                Icons.Default.Hub,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(44.dp),
                            )
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = "Your TorTube P2P feed is warming up",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "Search and stream any video — or add a magnet / .torrent file — and it automatically joins the TorTube P2P network with its thumbnail.",
                                fontSize = 14.sp,
                                color = colors.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                            Spacer(Modifier.height(18.dp))
                            Column(
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Button(
                                    onClick = onGoToSearch,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Search & Stream", maxLines = 1, softWrap = false)
                                }
                                FilledTonalButton(
                                    onClick = onOpenAddSheet,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Add to Network", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }
            } else {
                items(homeCards, key = { "home_mesh:${it.infoHash}" }) { card ->
                    val torrent = remember(card) { card.toTorrent() }
                    val inLibrary = remember(state.library, card.infoHash) {
                        state.library.any { it.key.equals(card.infoHash, ignoreCase = true) }
                    }
                    MeshYouTubeCard(
                        card = card,
                        mesh = mesh,
                        rank = null,
                        inLibrary = inLibrary,
                        watchProgress = watchProgressByHash[card.infoHash.lowercase()],
                        isGrid = false,
                        onClick = {
                            mesh.pulseWatching(card.magnet, card.title, safeMode, card.seedersCount)
                            onStreamMagnet(card.magnet)
                        },
                    )
                }
            }
        }
        }
        }
    }

    inAppBrowserUrl?.let { url ->
        InAppBrowserDialog(url = url, onDismiss = { inAppBrowserUrl = null })
    }

    if (showMeshDialog) {
        MeshStatusDialog(
            status = meshStatus,
            onToggleSharing = { mesh.setSharingEnabled(!meshStatus.sharingEnabled) },
            onToggleRelayNode = { mesh.setRelayNodeEnabled(!meshStatus.relayNodeEnabled) },
            onSelectBudgetMb = { mesh.setRelayBudgetMb(it) },
            onClearRelayCache = {
                mesh.clearRelayCache()
                scope.launch { snackbar.showSnackbar("P2P relay cache cleared") }
            },
            onDismiss = { showMeshDialog = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrendingFeedScreen(
    state: UiState,
    engine: SearchEngine,
    mesh: TorTubeMesh,
    onStreamMagnet: (String) -> Unit,
    onAddMagnet: (String) -> Unit,
    onGoToSearch: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val colors = MaterialTheme.colorScheme

    val safeMode by engine.safeMode.collectAsState()
    val meshStatus by mesh.status.collectAsState()
    val meshCards by mesh.cards.collectAsState()

    val trendingCards = remember(meshCards, safeMode) {
        val filtered = meshCards.filter { card ->
            card.hasThumbnail() &&
                (!safeMode || !MediaMetadataParser.isNsfw(card.title)) &&
                MediaMetadataParser.isLikelyVideo(card.title)
        }
        FeedRanker.rankMeshForTrending(filtered)
    }

    val isTv = LocalIsTv.current
    val useGrid = isTv || isTabletScreen()
    val trendingListState = rememberLazyListState()
    val trendingGridState = rememberLazyGridState()

    LaunchedEffect(trendingCards) {
        mesh.prefetchFeedThumbs(trendingCards, startIndex = 0, lookaheadCount = 12)
    }

    LaunchedEffect(trendingListState, trendingGridState, trendingCards, useGrid) {
        if (trendingCards.isEmpty()) return@LaunchedEffect
        snapshotFlow {
            if (useGrid) {
                val first = trendingGridState.firstVisibleItemIndex
                val last = trendingGridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
                first to last
            } else {
                val first = trendingListState.firstVisibleItemIndex
                val last = trendingListState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: first
                first to last
            }
        }
            .distinctUntilChanged()
            .collect { (first, last) ->
                val visibleCount = (last - first + 1).coerceAtLeast(2)
                mesh.prefetchFeedThumbs(
                    cards = trendingCards,
                    startIndex = first,
                    lookaheadCount = visibleCount + 10,
                )
                if (last >= (trendingCards.lastIndex - 6).coerceAtLeast(0)) {
                    mesh.requestMoreFeedCards()
                }
            }
    }

    var selectedTorrent by remember { mutableStateOf<Torrent?>(null) }
    var inAppBrowserUrl by remember { mutableStateOf<String?>(null) }
    var showMeshDialog by remember { mutableStateOf(false) }
    var isRefreshing by remember { mutableStateOf(false) }
    val pullState = rememberPullToRefreshState()

    val watchProgressByHash = remember(state.library) {
        buildMap<String, Float> {
            for (entry in state.library) {
                val recent = entry.files
                    .filter { it.playbackDurationMs > 0L && it.playbackPositionMs > 0L }
                    .maxByOrNull { it.bookmarkUpdatedAt }
                if (recent != null) {
                    val ratio = (recent.playbackPositionMs.toFloat() / recent.playbackDurationMs.toFloat())
                        .coerceIn(0f, 1f)
                    if (ratio >= 0.02f) put(entry.key.lowercase(), ratio)
                }
            }
        }
    }

    Scaffold(
        containerColor = colors.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            Surface(color = colors.background) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .height(56.dp)
                        .padding(horizontal = 16.dp),
                ) {
                    Icon(
                        Icons.Default.Whatshot,
                        contentDescription = null,
                        tint = Color(0xFFE2B84A),
                        modifier = Modifier.size(24.dp),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = "Trending",
                        fontSize = 21.sp,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.3).sp,
                        color = colors.onBackground,
                        maxLines = 1,
                    )
                    if (BuildConfig.SHOW_PEER_COUNT) {
                        Spacer(Modifier.width(8.dp))
                        MeshStatusChip(
                            status = meshStatus,
                            onClick = { showMeshDialog = true },
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    val liveNowCount = if (BuildConfig.SHOW_PEER_COUNT) {
                        trendingCards.count { it.watchersCount > 0 }
                    } else {
                        0
                    }
                    Text(
                        text = if (liveNowCount > 0) "$liveNowCount live" else "${trendingCards.size} videos",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = isRefreshing,
            state = pullState,
            onRefresh = {
                if (!isRefreshing) {
                    isRefreshing = true
                    scope.launch {
                        // Run network/P2P refresh in the background so the spinner retracts snappily
                        launch { runCatching { withTimeoutOrNull(5_000L) { mesh.refreshNow() } } }
                        try {
                            delay(450L)
                        } finally {
                            isRefreshing = false
                            runCatching { pullState.animateToHidden() }
                        }
                    }
                }
            },
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
        if (useGrid) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = if (isTv) 290.dp else 300.dp),
                state = trendingGridState,
                modifier = Modifier.fillMaxSize(),
                contentPadding = if (isTv) PaddingValues(horizontal = 40.dp, vertical = 16.dp)
                else PaddingValues(start = 20.dp, end = 20.dp, top = 12.dp, bottom = NavPillClearance + 16.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                if (trendingCards.isEmpty()) {
                    item(key = "empty_trending", span = { GridItemSpan(maxLineSpan) }) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = colors.surfaceVariant.copy(alpha = 0.35f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 12.dp),
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(24.dp),
                            ) {
                                Icon(
                                    Icons.Default.Whatshot,
                                    contentDescription = null,
                                    tint = Color(0xFFE2B84A),
                                    modifier = Modifier.size(44.dp),
                                )
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = "Nothing trending on P2P yet",
                                    fontSize = 17.sp,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "Trending ranks videos purely by how many TorTube peers are actively playing and sharing them right now.",
                                    fontSize = 14.sp,
                                    color = colors.onSurfaceVariant,
                                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                )
                                Spacer(Modifier.height(18.dp))
                                Button(onClick = onGoToSearch) {
                                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Search to start watching", maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                } else {
                    gridItemsIndexed(
                        items = trendingCards,
                        key = { _, card -> "tr_mesh:${card.infoHash}" },
                    ) { idx, card ->
                        val torrent = remember(card) { card.toTorrent() }
                        MeshYouTubeCard(
                            card = card,
                            mesh = mesh,
                            rank = idx + 1,
                            inLibrary = state.library.any { it.key.equals(card.infoHash, ignoreCase = true) },
                            watchProgress = watchProgressByHash[card.infoHash.lowercase()],
                            isGrid = true,
                            onClick = {
                                mesh.pulseWatching(card.magnet, card.title, safeMode, card.seedersCount)
                                onStreamMagnet(card.magnet)
                            },
                        )
                    }
                }
            }
        } else {
        LazyColumn(
            state = trendingListState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(top = 4.dp, bottom = NavPillClearance),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (trendingCards.isEmpty()) {
                item(key = "empty_trending") {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surfaceVariant.copy(alpha = 0.35f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.padding(24.dp),
                        ) {
                            Icon(
                                Icons.Default.Whatshot,
                                contentDescription = null,
                                tint = Color(0xFFE2B84A),
                                modifier = Modifier.size(44.dp),
                            )
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = "Nothing trending on P2P yet",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = "Trending ranks videos purely by how many TorTube peers are actively playing and sharing them right now.",
                                fontSize = 14.sp,
                                color = colors.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            )
                            Spacer(Modifier.height(18.dp))
                            Button(
                                onClick = onGoToSearch,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text("Search to start watching", maxLines = 1, softWrap = false)
                            }
                        }
                    }
                }
            } else {
                itemsIndexed(
                    items = trendingCards,
                    key = { _, card -> "tr_mesh:${card.infoHash}" },
                ) { idx, card ->
                    val torrent = remember(card) { card.toTorrent() }
                    MeshYouTubeCard(
                        card = card,
                        mesh = mesh,
                        rank = idx + 1,
                        inLibrary = state.library.any { it.key.equals(card.infoHash, ignoreCase = true) },
                        watchProgress = watchProgressByHash[card.infoHash.lowercase()],
                        isGrid = false,
                        onClick = {
                            mesh.pulseWatching(card.magnet, card.title, safeMode, card.seedersCount)
                            onStreamMagnet(card.magnet)
                        },
                    )
                }
            }
        }
        }
        }
    }

    inAppBrowserUrl?.let { url ->
        InAppBrowserDialog(url = url, onDismiss = { inAppBrowserUrl = null })
    }

    if (showMeshDialog) {
        MeshStatusDialog(
            status = meshStatus,
            onToggleSharing = { mesh.setSharingEnabled(!meshStatus.sharingEnabled) },
            onToggleRelayNode = { mesh.setRelayNodeEnabled(!meshStatus.relayNodeEnabled) },
            onSelectBudgetMb = { mesh.setRelayBudgetMb(it) },
            onClearRelayCache = {
                mesh.clearRelayCache()
                scope.launch { snackbar.showSnackbar("P2P relay cache cleared") }
            },
            onDismiss = { showMeshDialog = false },
        )
    }
}

fun seedHealthColor(seeds: Int): Color = when {
    seeds >= 50 -> Color(0xFF00E676) // Bright emerald — instant stream
    seeds >= 15 -> Color(0xFF69F0AE) // Mint green — fast & healthy
    seeds >= 5 -> Color(0xFFFFCA28)  // Amber — moderate
    seeds >= 1 -> Color(0xFFFF8A65)  // Coral orange — low seeds
    else -> Color(0xFFEF5350)        // Soft red — no seeds
}

@Composable
private fun MeshStatusChip(status: MeshStatus, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val activeColor = if (status.sharingEnabled) Color(0xFF4CAF50) else colors.onSurfaceVariant
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceVariant.copy(alpha = 0.6f),
        border = BorderStroke(0.5.dp, activeColor.copy(alpha = 0.5f)),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(activeColor),
            )
            Text(
                text = if (status.sharingEnabled) {
                    "P2P ${status.meshPeersCount}"
                } else {
                    "Stealth"
                },
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = colors.onSurface,
            )
        }
    }
}

@Composable
private fun MeshStatusDialog(
    status: MeshStatus,
    onToggleSharing: () -> Unit,
    onToggleRelayNode: () -> Unit,
    onSelectBudgetMb: (Int) -> Unit,
    onClearRelayCache: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val budgetBytes = status.relayBudgetMb.toLong() * 1024L * 1024L
    val fillRatio = (status.relayUsedBytes.toFloat() / budgetBytes.coerceAtLeast(1L)).coerceIn(0f, 1f)
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                if (status.sharingEnabled) Icons.Default.Hub else Icons.Default.VisibilityOff,
                contentDescription = null,
                tint = colors.primary,
            )
        },
        title = { Text("TorTube P2P Relay Server") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Home & Trending are 100% peer-powered via BitTorrent DHT & local LSD. Even after you delete a video from your Library, TorTube keeps its magnet & HD JPEG XL thumbnail in this relay cache so your device helps sustain the P2P network.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                )
                HorizontalDivider()
                Text(
                    "Mode: ${if (status.sharingEnabled) "Relay Server Active (Safe Mode)" else "Stealth (Browse only)"}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                )
                val peerBreakdown = if (status.sharingEnabled && status.running) {
                    "${status.meshPeersCount} (You + ${status.remotePeersCount} remote)"
                } else {
                    "${status.remotePeersCount} remote"
                }
                Text("Active TorTube Peers: $peerBreakdown", style = MaterialTheme.typography.bodySmall)
                Text(
                    "Shard #${status.shardIndex + 1}/16 · WebRTC: ${status.rtcPeersCount} · WSS: ${status.wssRelaysCount} · DHT: ${status.dhtNodesCount}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "Relay Catalog: ${status.sharedCardsCount} videos · ${status.hdThumbsCount} HD JXL · ${status.pinnedPiecesCount} pinned pieces",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "24/7 Mesh Relay Node",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "Keep P2P mesh & WebRTC relay alive in background",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = status.relayNodeEnabled,
                        onCheckedChange = { onToggleRelayNode() },
                    )
                }
                if (status.peers.isNotEmpty()) {
                    HorizontalDivider()
                    Text(
                        "Connected Remote Peers (${status.peers.size})",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val now = System.currentTimeMillis()
                    status.peers.take(5).forEach { p ->
                        val agoSec = ((now - p.lastSeenMs) / 1000L).coerceAtLeast(0L)
                        Text(
                            "• ${p.peerId.take(8)} · ${p.endpoint}${if (p.btPort > 0) " (BT:${p.btPort})" else ""} · ${agoSec}s ago",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Relay Storage Budget",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "${MeshVideoCard.formatBytes(status.relayUsedBytes)} / ${status.relayBudgetMb} MB",
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                    )
                }
                LinearProgressIndicator(
                    progress = { fillRatio },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    MeshRelayStore.BUDGET_PRESETS_MB.forEach { mb ->
                        val selected = status.relayBudgetMb == mb
                        FilterChip(
                            selected = selected,
                            onClick = { onSelectBudgetMb(mb) },
                            label = { Text("${mb}M", style = MaterialTheme.typography.labelSmall) },
                            modifier = Modifier.height(28.dp),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (status.udpPort > 0) {
                        Text(
                            "UDP Port: ${status.udpPort}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                        )
                    } else {
                        Spacer(Modifier.width(1.dp))
                    }
                    TextButton(
                        onClick = onClearRelayCache,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        Text("Clear Cache", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onToggleSharing) {
                Text(if (status.sharingEnabled) "Switch to Stealth" else "Enable Relay Server")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

@Composable
private fun MeshYouTubeCard(
    card: MeshVideoCard,
    mesh: TorTubeMesh,
    rank: Int?,
    inLibrary: Boolean,
    watchProgress: Float? = null,
    isGrid: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    // Stage 1: Instant preview bitmap decoded OFF the Main thread & cached in RAM
    val previewThumb by produceState(
        initialValue = mesh.cachedPreviewThumb(card.infoHash),
        card.infoHash,
        card.thumbBase64,
    ) {
        if (value == null && card.thumbBase64 != null) {
            value = mesh.loadPreviewThumb(card)
        }
    }
    // Live progressive JXL intermediate passes (DC -> AC) decoded as P2P chunks stream in
    val progressiveTick by mesh.progressiveTick.collectAsState()
    val progressiveThumb = remember(card.infoHash, progressiveTick) {
        mesh.cachedProgressiveThumb(card.infoHash)
    }
    val thumbProgress = remember(card.infoHash, progressiveTick) {
        mesh.thumbDownloadProgress(card.infoHash)
    }
    // Stage 2: Full-clarity 720x405 JPEG XL thumbnail strictly from our 100 MB P2P relay store
    val hdThumb by produceState(
        initialValue = mesh.cachedHighResThumb(card.infoHash),
        card.infoHash,
        card.hasHighResThumb,
    ) {
        if (card.hasHighResThumb) {
            value = mesh.loadHighResThumb(card.infoHash)
        } else if (card.hdThumbBytes > 0) {
            mesh.requestHighResThumb(card.infoHash)
        }
    }
    val hdAlpha by animateFloatAsState(
        targetValue = if (hdThumb != null) 1f else 0f,
        animationSpec = tween(durationMillis = 220),
        label = "jxl_hd_fade",
    )
    val parsedMeta = remember(card.title) { MediaMetadataParser.parse(card.title) }
    val audioSubTags = remember(parsedMeta, card.audioLanguages, card.hasSubtitles) {
        buildList {
            // Real audio track languages from the video file take priority, complemented by title-parsed languages
            val langs = (card.audioLanguages + parsedMeta.languages).distinct().take(3)
            if (parsedMeta.isDualAudio || langs.size >= 2 && card.audioLanguages.size >= 2) {
                if (langs.isEmpty()) add("DUAL AUDIO")
            } else if (parsedMeta.isDub) {
                add("DUB")
            }
            langs.forEach { add(it) }
            if (card.hasSubtitles || parsedMeta.isSub) add("SUB")
        }.take(4)
    }
    val badges = remember(card.title, card.codec, card.resolution, card.isHdr) {
        buildList {
            card.resolution?.let { add(it) }
            card.codec?.let { add(it) }
            if (card.isHdr) add("HDR")
        }
    }
    val displaySeeds = card.seedersCount.coerceAtLeast(card.holdersCount)
    val seedColor = seedHealthColor(displaySeeds)
    val avatarIcon = when {
        card.category.equals("Series", ignoreCase = true) -> Icons.Default.Tv
        else -> Icons.Default.Movie
    }

    Surface(
        onClick = onClick,
        color = colors.background,
        shape = if (isGrid) RoundedCornerShape(12.dp) else RoundedCornerShape(0.dp),
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusRing(shape = if (isGrid) RoundedCornerShape(12.dp) else RoundedCornerShape(0.dp)),
    ) {
        Column {
            // 16:9 thumbnail (edge-to-edge on phone, rounded on tablet/TV grid)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(16f / 9f)
                    .then(if (isGrid) Modifier.clip(RoundedCornerShape(12.dp)) else Modifier)
                    .background(colors.surfaceVariant),
            ) {
                val hdBmp = hdThumb
                val progBmp = progressiveThumb
                val previewBmp = previewThumb
                if (previewBmp != null) {
                    Image(
                        bitmap = previewBmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (hdBmp == null && progBmp == null && card.hdThumbBytes > 0) Modifier.blur(3.dp) else Modifier),
                    )
                }
                if (progBmp != null && hdBmp == null) {
                    Image(
                        bitmap = progBmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                if (hdBmp != null) {
                    Image(
                        bitmap = hdBmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .alpha(hdAlpha),
                    )
                }
                if (previewBmp == null && progBmp == null && hdBmp == null) {
                    val shimmerTransition = rememberInfiniteTransition(label = "yt_shimmer")
                    val shimmerX by shimmerTransition.animateFloat(
                        initialValue = -300f,
                        targetValue = 900f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(durationMillis = 1200, easing = LinearEasing),
                            repeatMode = RepeatMode.Restart,
                        ),
                        label = "shimmer_x",
                    )
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(
                                        colors.surfaceVariant.copy(alpha = 0.65f),
                                        colors.onSurface.copy(alpha = 0.14f),
                                        colors.surfaceVariant.copy(alpha = 0.65f),
                                    ),
                                    start = androidx.compose.ui.geometry.Offset(shimmerX, 0f),
                                    end = androidx.compose.ui.geometry.Offset(shimmerX + 320f, 180f),
                                ),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = colors.onSurfaceVariant.copy(alpha = 0.5f),
                            modifier = Modifier.size(44.dp),
                        )
                    }
                }
                // Top-left: Rank + (personal build only) LIVE indicator + mesh peer badge
                val showLiveBadge = BuildConfig.SHOW_PEER_COUNT && card.watchersCount > 0
                val showPeerBadge = BuildConfig.SHOW_PEER_COUNT && card.holdersCount > 0
                if (rank != null || showLiveBadge || showPeerBadge) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(10.dp),
                    ) {
                        if (rank != null) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = Color.Black.copy(alpha = 0.80f),
                            ) {
                                Text(
                                    text = "#$rank",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = if (rank <= 3) Color(0xFFFFCA28) else Color.White,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                        if (showLiveBadge) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = Color(0xFFD32F2F).copy(alpha = 0.92f),
                            ) {
                                Text(
                                    text = "● ${card.watchersCount} live",
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                )
                            }
                        }
                        if (showPeerBadge) {
                            Surface(
                                shape = RoundedCornerShape(6.dp),
                                color = Color.Black.copy(alpha = 0.72f),
                                border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.18f)),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                ) {
                                    Icon(
                                        Icons.Default.Hub,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = "${card.holdersCount} ${if (card.holdersCount == 1) "peer" else "peers"}",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color.White,
                                    )
                                }
                            }
                        }
                    }
                }
                // Bottom-left: Season/Episode + DUB/SUB/Language overlay badges (regex-extracted from title)
                if (parsedMeta.seasonEpisodeLabel != null || audioSubTags.isNotEmpty()) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 10.dp, bottom = 10.dp),
                    ) {
                        parsedMeta.seasonEpisodeLabel?.let { epLabel ->
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = Color(0xFF1565C0).copy(alpha = 0.92f),
                            ) {
                                Text(
                                    text = epLabel,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        audioSubTags.forEach { tag ->
                            val bg = when (tag) {
                                "DUAL AUDIO", "DUB" -> Color(0xFF2E7D32).copy(alpha = 0.92f)
                                "SUB" -> Color(0xFF00838F).copy(alpha = 0.92f)
                                else -> Color(0xFFEF6C00).copy(alpha = 0.90f)
                            }
                            Surface(
                                shape = RoundedCornerShape(4.dp),
                                color = bg,
                            ) {
                                Text(
                                    text = tag,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                }
                // Bottom-right: Seed count + Resolution/Codec pills (YouTube timestamp-pill style)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(10.dp),
                ) {
                    Surface(
                        shape = RoundedCornerShape(4.dp),
                        color = Color.Black.copy(alpha = 0.82f),
                    ) {
                        Text(
                            text = "▲ $displaySeeds ${if (displaySeeds == 1) "seed" else "seeds"}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = seedColor,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                    badges.forEach { badge ->
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = Color.Black.copy(alpha = 0.82f),
                        ) {
                            Text(
                                text = badge,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
                // YouTube-style red watch progress bar along the bottom edge of the thumbnail
                if (watchProgress != null && watchProgress > 0.01f) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(3.dp)
                            .background(Color.White.copy(alpha = 0.25f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(watchProgress.coerceIn(0.02f, 1f))
                                .background(Color(0xFFFF0000)),
                        )
                    }
                } else if (!card.hasHighResThumb && thumbProgress in 0.01f..0.99f) {
                    // Subtle live progressive JPEG XL streaming bar (DC -> AC -> HD)
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .fillMaxWidth()
                            .height(2.dp)
                            .background(Color.White.copy(alpha = 0.16f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(thumbProgress)
                                .background(Color(0xFFF2CB57)),
                        )
                    }
                }
            }

            // Full-width metadata row: crisp 15sp title + 13sp subtitle + ⋮
            Row(
                verticalAlignment = Alignment.Top,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = if (isGrid) 4.dp else 14.dp,
                        end = if (isGrid) 0.dp else 4.dp,
                        top = if (isGrid) 8.dp else 10.dp,
                        bottom = if (isGrid) 6.dp else 16.dp,
                    ),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = card.title,
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onBackground,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = buildString {
                            append(card.category)
                            if (card.sizeLabel.isNotBlank() && card.sizeLabel != "Unknown") {
                                append(" · ")
                                append(card.sizeLabel)
                            }
                            val ageMs = (System.currentTimeMillis() - card.updatedAtMs).coerceAtLeast(0L)
                            val ageLabel = when {
                                ageMs < 60_000L -> "Just now"
                                ageMs < 3_600_000L -> "${ageMs / 60_000L}m ago"
                                ageMs < 86_400_000L -> "${ageMs / 3_600_000L}h ago"
                                else -> "${ageMs / 86_400_000L}d ago"
                            }
                            append(" · ")
                            append(ageLabel)
                            append(
                                when {
                                    inLibrary -> " · History"
                                    card.isLocal -> " · Serving"
                                    else -> " · P2P"
                                },
                            )
                        },
                        fontSize = 13.sp,
                        lineHeight = 17.sp,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
