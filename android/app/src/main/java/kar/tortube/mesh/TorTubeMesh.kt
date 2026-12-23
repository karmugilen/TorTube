package kar.tortube.mesh

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDrm
import android.net.Uri
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.Base64
import android.util.Log
import kar.tortube.BuildConfig
import kar.tortube.DownloadEntry
import kar.tortube.NetworkSnapshot
import kar.tortube.ThumbnailRepository
import kar.tortube.search.MediaMetadataParser
import kar.tortube.search.domain.model.Category
import kar.tortube.search.domain.model.MagnetUri
import kar.tortube.search.domain.model.Torrent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class MeshVideoCard(
    val infoHash: String,
    val title: String,
    val magnet: String,
    val sizeBytes: Long = 0L,
    val sizeLabel: String = "",
    val category: String = Category.Movies.name,
    val codec: String? = null,
    val resolution: String? = null,
    val isHdr: Boolean = false,
    /** Audio track language codes probed directly from the video file (e.g. ["KAN", "TAM", "ENG"]). */
    val audioLanguages: List<String> = emptyList(),
    /** True when the video file has embedded or sidecar subtitle tracks. */
    val hasSubtitles: Boolean = false,
    /** Stage 1 instant-load preview (<= 3.6 KB JXL/WebP base64). */
    val thumbBase64: String? = null,
    /** True when Stage 2 full-clarity 720x405 JPEG XL thumbnail is stored locally in the relay cache. */
    val hasHighResThumb: Boolean = false,
    /** Byte size of the Stage 2 full-clarity JPEG XL thumbnail (0 if unknown/unavailable). */
    val hdThumbBytes: Int = 0,
    /** Number of pinned starting/ending video pieces held locally or advertised by peers. */
    val pinnedPiecesCount: Int = 0,
    /** Known BitTorrent swarm seed count (from search indexers or live engine peers). */
    val seedersCount: Int = 0,
    val watchersCount: Int = 0,
    val holdersCount: Int = 1,
    val updatedAtMs: Long = System.currentTimeMillis(),
    val isLocal: Boolean = false,
    val originPeerId: String = "",
) {
    /** True when this card has a fetched thumbnail (instant preview or full progressive JXL). */
    fun hasThumbnail(): Boolean = !thumbBase64.isNullOrBlank() || hasHighResThumb || hdThumbBytes > 0

    fun decodePreviewThumbnail(): Bitmap? {
        val b64 = thumbBase64 ?: return null
        return ProgressiveJxlThumb.decodeBase64(b64)
    }

    fun toTorrent(): Torrent = Torrent(
        id = "mesh:$infoHash",
        name = title,
        size = sizeLabel.ifBlank { formatBytes(sizeBytes) },
        seeders = (if (seedersCount > 0) seedersCount else if (BuildConfig.PERSONAL) watchersCount.coerceAtLeast(1) else 0).toUInt(),
        peers = watchersCount.coerceAtLeast(0).toUInt(),
        providerName = PROVIDER_NAME,
        uploadDate = java.time.Instant.ofEpochMilli(updatedAtMs),
        category = Category.entries.firstOrNull { it.name == category } ?: Category.Movies,
        detailsPageUrl = null,
        magnetUri = MagnetUri.Available(magnet),
    )

    companion object {
        const val PROVIDER_NAME = "TorTube P2P"

        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "Unknown"
            val kb = 1024.0
            val mb = kb * 1024.0
            val gb = mb * 1024.0
            return when {
                bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
                bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
                bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
                else -> "$bytes B"
            }
        }
    }
}

data class PeerSnapshot(
    val peerId: String,
    val endpoint: String,
    val btPort: Int,
    val lastSeenMs: Long,
)

data class MeshStatus(
    val sharingEnabled: Boolean = true,
    val running: Boolean = false,
    val udpPort: Int = 0,
    /** Total contributing TorTube peers in the mesh (live verified remote peers + 1 for this device when active). */
    val meshPeersCount: Int = 1,
    /** Verified remote TorTube peers currently reachable over the mesh protocol. */
    val remotePeersCount: Int = 0,
    val dhtNodesCount: Int = 0,
    val sharedCardsCount: Int = 0,
    val hdThumbsCount: Int = 0,
    val pinnedPiecesCount: Int = 0,
    val relayUsedBytes: Long = 0L,
    val relayBudgetMb: Int = MeshRelayStore.DEFAULT_BUDGET_MB,
    /** Connected port-443 WSS signaling relays (punches through symmetric 4G/5G CGNAT). */
    val wssRelaysCount: Int = 0,
    /** Direct encrypted P2P WebRTC DataChannel peers (zero relay load for cards & HD JXL). */
    val rtcPeersCount: Int = 0,
    /** Optional 24/7 foreground Mesh Relay Node mode (keeps mesh alive with screen off). */
    val relayNodeEnabled: Boolean = false,
    /** Deterministic WSS room shard index (0..15) paired with the Global Trending/Lobby room. */
    val shardIndex: Int = 0,
    /** Live verified remote TorTube peers for diagnostics & 2-device testing. */
    val peers: List<PeerSnapshot> = emptyList(),
)

/**
 * Self-sustaining TorTube P2P Mesh & Persistent Relay Server over standard BitTorrent protocols:
 * - BEP-5 Mainline DHT (get_peers / announce_peer on SHA1("tortube:mesh:v1"))
 * - BEP-14 Local Service Discovery (LSD multicast 239.192.152.143:6771)
 * - Multiplexed UDP Gossip, Distributed Search & Progressive JPEG XL Thumbnail Transfer ("TTv1" frames)
 * - Dedicated 100 MB (configurable) persistent Relay Store: even after a user deletes a multi-GB
 *   video from their Library, this device keeps serving its card, magnet, and full-clarity JXL
 *   thumbnail to strengthen the mesh.
 */
class TorTubeMesh(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    val relayStore = MeshRelayStore(appContext, prefs)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json { ignoreUnknownKeys = true }

    private val nodeId: ByteArray = loadOrCreateNodeId()
    private val nodeIdHex: String = nodeId.toHex()
    private val selfPeerId: String = nodeIdHex.take(16)
    /** Install-local random ID used strictly for on-device XOR sharding (never sent on the wire). */
    private val localShardId: String = loadOrCreateLocalShardId()
    // Deterministic WSS room shard (0..15) so 100,000+ simultaneous users split across 16 shard rooms + 1 global lobby
    private val shardIndex: Int = (selfPeerId.take(2).toIntOrNull(16) ?: 0) and 0x0F
    private val shardInfoHash: ByteArray = MessageDigest.getInstance("SHA-1")
        .digest(String.format(Locale.US, "tortube:mesh:v2:shard:%02d", shardIndex).toByteArray(StandardCharsets.UTF_8))

    private val _sharingEnabled = MutableStateFlow(
        prefs.getBoolean(KEY_SHARING_ENABLED, BuildConfig.PERSONAL),
    )
    val sharingEnabled: StateFlow<Boolean> = _sharingEnabled.asStateFlow()

    private val _relayNodeEnabled = MutableStateFlow(
        if (!BuildConfig.PERSONAL) _sharingEnabled.value
        else prefs.getBoolean(KEY_RELAY_NODE_ENABLED, true),
    )
    val relayNodeEnabled: StateFlow<Boolean> = _relayNodeEnabled.asStateFlow()

    private val _needsOptInPrompt = MutableStateFlow(
        !BuildConfig.PERSONAL && !prefs.getBoolean(KEY_MESH_OPT_IN_ASKED, false),
    )
    val needsOptInPrompt: StateFlow<Boolean> = _needsOptInPrompt.asStateFlow()

    private val blockedHashes: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply {
        addAll(prefs.getStringSet(KEY_BLOCKED_HASHES, emptySet()).orEmpty())
    }
    private val playbackBuffering = java.util.concurrent.atomic.AtomicBoolean(false)
    private val helloGossipAt = ConcurrentHashMap<String, Long>()

    private val _cards = MutableStateFlow<List<MeshVideoCard>>(emptyList())
    val cards: StateFlow<List<MeshVideoCard>> = _cards.asStateFlow()

    private val _status = MutableStateFlow(
        MeshStatus(
            sharingEnabled = _sharingEnabled.value,
            meshPeersCount = if (_sharingEnabled.value) 1 else 0,
            remotePeersCount = 0,
            relayBudgetMb = relayStore.budgetMb(),
            relayNodeEnabled = _relayNodeEnabled.value,
        ),
    )
    val status: StateFlow<MeshStatus> = _status.asStateFlow()

    private data class VerifiedPeer(
        val peerId: String,
        val address: InetSocketAddress,
        val lastSeenMs: Long,
        val btPort: Int = 0,
        val tcpPort: Int = 0,
    )

    private class PieceDownloadSession(
        val infoHash: String,
        val pieceIndex: Int,
        val totalChunks: Int,
        val sourcePeer: InetSocketAddress,
        val startedAtMs: Long = System.currentTimeMillis(),
    ) {
        val chunks = arrayOfNulls<ByteArray>(totalChunks)
        @Volatile var lastRequestedAtMs: Long = 0L

        fun receivedCount(): Int = chunks.count { it != null }
        fun isComplete(): Boolean = chunks.all { it != null }
        fun missingIndices(limit: Int): List<Int> {
            val res = ArrayList<Int>(limit)
            for (i in chunks.indices) {
                if (chunks[i] == null) {
                    res.add(i)
                    if (res.size >= limit) break
                }
            }
            return res
        }

        fun assemble(): ByteArray {
            val totalSize = chunks.sumOf { it?.size ?: 0 }
            val out = ByteArray(totalSize)
            var pos = 0
            for (chunk in chunks) {
                if (chunk != null) {
                    System.arraycopy(chunk, 0, out, pos, chunk.size)
                    pos += chunk.size
                }
            }
            return out
        }
    }

    private val catalogDb = MeshCatalogDb(appContext, relayStore.catalogDbFile)

    /** Direct O(1) primary-key lookup from the on-disk SQLite catalog. */
    fun getCard(infoHash: String): MeshVideoCard? = catalogDb.get(infoHash)
    // infoHash -> (peerId -> lastSeenMs) for live "Playing Now" count
    private val watchers = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()
    // infoHashes this device is actively watching right now (heartbeated until stopWatching())
    private val activeLocalWatchHashes = ConcurrentHashMap.newKeySet<String>()
    // infoHash -> (peerId -> lastSeenMs) for library/relay holders
    private val holders = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()
    // infoHash -> (peerAddress -> advertised pinned piece indices) across MULTIPLE peers
    private val remotePinnedIndex = ConcurrentHashMap<String, ConcurrentHashMap<InetSocketAddress, List<Int>>>()
    // Unverified candidate endpoints from DHT/LSD (probed with hello, NEVER counted until verified)
    private val candidatePeers = ConcurrentHashMap<InetSocketAddress, Long>()
    // Verified, live, unique TorTube peers keyed by remote peerId (self excluded)
    private val verifiedPeers = ConcurrentHashMap<String, VerifiedPeer>()
    // Anti-spam per-peer card rate window: remotePeerId -> (windowStartMs, countInWindow)
    private val peerCardRate = ConcurrentHashMap<String, Pair<Long, Int>>()
    // Known DHT routing nodes (socket address -> lastSeenMs) + optional 20-byte nodeId for XOR routing
    private val dhtNodes = ConcurrentHashMap<InetSocketAddress, Long>()
    private val dhtNodeIds = ConcurrentHashMap<InetSocketAddress, ByteArray>()
    // Pending BEP-15 UDP tracker transactions on our main udpSocket: txId -> (trackerAddr, isConnect)
    private val trackerPendingTx = ConcurrentHashMap<Int, Pair<InetSocketAddress, Boolean>>()
    private val trackerRandom = SecureRandom()
    @Volatile private var lastScrapeAtMs: Long = 0L
    @Volatile private var lastTrackerAnnounceAtMs: Long = 0L
    private sealed class SearchOrigin {
        data class Udp(val address: InetSocketAddress) : SearchOrigin()
        data class Rtc(val peerId: String) : SearchOrigin()
        data class Wss(val relayUrl: String, val fromWssPeerId: String?, val offerId: String?) : SearchOrigin()
    }

    // Active P2P search listeners (reqId -> callback)
    private val searchListeners = ConcurrentHashMap<String, (MeshVideoCard) -> Unit>()
    // Multi-hop search forwarding dedup & return routing across WebRTC, UDP, and WSS
    private val seenSearchIds = ConcurrentHashMap<String, Long>()
    private val searchForwardOrigin = ConcurrentHashMap<String, SearchOrigin>()
    private val gossipDiverseCursor = AtomicInteger(0)
    private val emitCardsScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    private val updateStatusScheduled = java.util.concurrent.atomic.AtomicBoolean(false)
    // In-flight progressive HD JXL thumbnail downloads from peers
    private val thumbDownloads = ConcurrentHashMap<String, ThumbDownloadSession>()
    // In-flight pinned starting/ending piece downloads from peers ("infoHash:pieceIndex")
    private val pieceDownloads = ConcurrentHashMap<String, PieceDownloadSession>()
    private val txSeq = AtomicInteger(1)

    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var tcpServerSocket: ServerSocket? = null
    @Volatile private var lsdSocket: MulticastSocket? = null
    @Volatile private var tcpListenPort: Int = 0
    @Volatile private var btListenPort: Int = 0
    @Volatile private var started = false
    @Volatile private var presencePaused = false
    private val appInForeground = java.util.concurrent.atomic.AtomicBoolean(false)
    private val networkOnline = java.util.concurrent.atomic.AtomicBoolean(true)
    @Volatile private var lastNetworkGeneration: Long = -1L
    private val presenceSignal = java.util.concurrent.atomic.AtomicReference(CompletableDeferred<Unit>())
    private val tcpClientSemaphore = Semaphore(8)
    @Volatile private var lastDhtQueryAtMs: Long = 0L

    // 6 MB RAM cache for Stage-1 preview bitmaps so Compose NEVER decodes on the Main thread
    private val previewBitmapCache = object : android.util.LruCache<String, Bitmap>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    // 12 MB RAM cache for live intermediate progressive JXL passes (DC -> mid-AC) while chunks stream in
    private val progressiveBitmapCache = object : android.util.LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }
    private val _progressiveTick = MutableStateFlow(0)
    val progressiveTick: StateFlow<Int> = _progressiveTick.asStateFlow()
    private val thumbProgressMap = ConcurrentHashMap<String, Float>()
    private val lastProgressiveDecodedChunks = ConcurrentHashMap<String, Int>()
    private val wssLastReplyAt = ConcurrentHashMap<String, Long>()
    private val wssThumbReqAt = ConcurrentHashMap<String, Long>()
    private val wssThumbServeAt = ConcurrentHashMap<String, Long>()
    private val wssThumbBuffers = ConcurrentHashMap<String, Array<ByteArray?>>()
    private val tcpThumbInFlight = ConcurrentHashMap.newKeySet<String>()
    private val rtcThumbReqAt = ConcurrentHashMap<String, Long>()
    private val selfNodePrefix: Int = MeshHashMath.prefix32(localShardId)
    private val bloomCapablePeers = ConcurrentHashMap<String, Long>()
    private val lastSyncedRemoteDigest = ConcurrentHashMap<String, Pair<Int, Long>>()
    private val lastRemoteDigest = ConcurrentHashMap<String, CatalogDigest>()
    private val bloomServeAt = ConcurrentHashMap<String, Long>()
    private val activeDeltaSenders = ConcurrentHashMap<String, Job>()
    private val outboundDeltaSemaphore = Semaphore(2)
    private val syncLockMutex = Any()
    @Volatile private var activeSyncPullPeer: String? = null
    @Volatile private var activeSyncPullStartedAtMs: Long = 0L
    @Volatile private var lastDeltaChunkAtMs: Long = 0L
    @Volatile private var activeSyncPullCardsReceived: Int = 0
    private val pendingSyncPeers = LinkedHashSet<String>()
    private val scrapeCursor = AtomicInteger(0)
    @Volatile private var lastDigestResyncAtMs: Long = 0L

    private val rtcTransport: WebRtcMeshTransport = WebRtcMeshTransport(
        appContext = appContext,
        scope = scope,
        selfPeerId = selfPeerId,
        onSendSignal = { remotePeerId, type, sdp, relayUrl, fromWssPeerId, offerId ->
            val signal = buildJsonObject {
                put("t", type)
                put("p", selfPeerId)
                put("to", remotePeerId)
                put("sdp", sdp)
            }.toString()
            val sentDirect = type == "rtc_a" &&
                relayUrl != null &&
                fromWssPeerId != null &&
                offerId != null &&
                wssSignaler.sendDirectAnswer(relayUrl, fromWssPeerId, offerId, signal)
            if (!sentDirect) {
                wssSignaler.broadcastFrame(signal)
            }
        },
        onChannelOpened = { remotePeerId ->
            updateStatus()
            if (_sharingEnabled.value && !presencePaused) {
                scope.launch(Dispatchers.IO) {
                    // 1. Fast-path: send 20-byte catalog digest (0x05) immediately.
                    // Equal peers finish in 20 bytes; differing peers negotiate Bloom + Zstd delta sync.
                    sendDigestToPeer(remotePeerId)
                    // 2. Backward compatibility for v1.0.3 / v1.0.4 peers: wait 3.5s for a binary
                    // digest/Bloom frame; only if none arrives, fall back to a small legacy JSON trickle.
                    delay(3_500)
                    if (!rtcTransport.isPeerOpen(remotePeerId)) return@launch
                    if (bloomCapablePeers.containsKey(remotePeerId)) return@launch
                    val cards = pickWssRotatingCards(40)
                    for (card in cards) {
                        if (!rtcTransport.isPeerOpen(remotePeerId) || bloomCapablePeers.containsKey(remotePeerId)) break
                        rtcTransport.sendText(remotePeerId, buildCardJson(card, type = "card").toString())
                        delay(10)
                    }
                }
            }
        },
        onChannelClosed = { remotePeerId ->
            activeDeltaSenders.remove(remotePeerId)?.cancel()
            releaseSyncPullLock(remotePeerId)
        },
        onTextFrame = { remotePeerId, jsonText ->
            handleDirectRtcFrame(remotePeerId, jsonText)
        },
        onThumbRequest = { remotePeerId, infoHash ->
            if (!BuildConfig.PERSONAL || !_sharingEnabled.value) return@WebRtcMeshTransport
            val raw = relayStore.readThumbBytes(infoHash) ?: return@WebRtcMeshTransport
            rtcTransport.sendThumbResponse(remotePeerId, infoHash, raw)
        },
        onThumbResponse = { _, infoHash, jxlBytes ->
            if (!BuildConfig.PERSONAL) return@WebRtcMeshTransport
            if (relayStore.hasThumb(infoHash)) return@WebRtcMeshTransport
            if (ProgressiveJxlThumb.decodeBytes(jxlBytes) == null) return@WebRtcMeshTransport
            if (relayStore.saveThumb(infoHash, jxlBytes)) {
                relayStore.loadBitmap(infoHash)
                clearProgressiveState(infoHash)
                onHighResThumbCached(infoHash, jxlBytes.size)
            }
        },
        onSyncDigest = { remotePeerId, payload ->
            handleSyncDigest(remotePeerId, payload)
        },
        onBloomOffer = { remotePeerId, payload ->
            handleBloomOffer(remotePeerId, payload)
        },
        onDeltaChunk = { remotePeerId, compressedPayload ->
            handleDeltaChunk(remotePeerId, compressedPayload)
        },
        onDeltaEnd = { remotePeerId, status ->
            handleDeltaEnd(remotePeerId, status)
        },
    )

    private val mdnsDiscovery = MdnsPeerDiscovery(
        context = appContext,
        selfPeerId = selfPeerId,
        onPeerDiscovered = { udpEp, tcpPort ->
            probeCandidatePeer(udpEp)
            if (tcpPort in 1..65535 && tcpPort != udpEp.port) {
                scope.launch {
                    sendTcpFrame(buildHelloJson(), InetSocketAddress(udpEp.address, tcpPort))
                }
            }
        },
    )

    private val wssSignaler = WssSwarmSignaler(
        scope = scope,
        meshInfoHashes = listOf(MESH_INFO_HASH, shardInfoHash),
        selfPeerId = selfPeerId,
        onRemoteFrame = { relayUrl, meshJson, fromWssPeerId, offerId, roomInfoHash ->
            handleWssMeshFrame(relayUrl, meshJson, fromWssPeerId, offerId, roomInfoHash)
        },
    )

    private class ThumbDownloadSession(
        val infoHash: String,
        val totalChunks: Int,
        val sourcePeer: InetSocketAddress,
        val startedAtMs: Long = System.currentTimeMillis(),
    ) {
        val chunks = arrayOfNulls<ByteArray>(totalChunks)
        @Volatile var lastRequestedAtMs: Long = 0L

        fun receivedCount(): Int = chunks.count { it != null }
        fun isComplete(): Boolean = chunks.all { it != null }
        fun missingIndices(limit: Int): List<Int> {
            val res = ArrayList<Int>(limit)
            for (i in chunks.indices) {
                if (chunks[i] == null) {
                    res.add(i)
                    if (res.size >= limit) break
                }
            }
            return res
        }

        fun assemble(): ByteArray {
            val totalSize = chunks.sumOf { it?.size ?: 0 }
            val out = ByteArray(totalSize)
            var pos = 0
            for (chunk in chunks) {
                if (chunk != null) {
                    System.arraycopy(chunk, 0, out, pos, chunk.size)
                    pos += chunk.size
                }
            }
            return out
        }
    }

    init {
        loadCatalogFromDisk()
    }

    private fun signalPresenceChange() {
        presenceSignal.getAndSet(CompletableDeferred()).complete(Unit)
    }

    private fun updateLanDiscoveryState() {
        val wantLan = started && !presencePaused && appInForeground.get() && networkOnline.get() && _sharingEnabled.value
        if (wantLan) {
            val uPort = udpSocket?.localPort ?: 0
            val tPort = tcpListenPort
            if (uPort in 1..65535 && tPort in 1..65535) {
                mdnsDiscovery.start(uPort, tPort)
            }
        } else {
            mdnsDiscovery.stop()
            // Close active MulticastSocket so runLsdListener releases MulticastLock immediately
            runCatching { lsdSocket?.close() }
        }
        signalPresenceChange()
    }

    fun setAppForeground(foreground: Boolean) {
        if (appInForeground.getAndSet(foreground) == foreground) return
        wssSignaler.setLowPowerMode(!foreground)
        rtcTransport.setLowPowerMode(!foreground)
        updateLanDiscoveryState()
    }

    /**
     * Pauses background mesh gossip & bulk delta transfers while the built-in player is
     * actively buffering a torrent stream so 100% of radio & CPU go to starting playback.
     */
    fun setPlaybackBuffering(buffering: Boolean) {
        if (playbackBuffering.getAndSet(buffering) == buffering) return
        if (buffering) {
            for (job in activeDeltaSenders.values) job.cancel()
            activeDeltaSenders.clear()
        }
    }

    private fun isLanAddress(addr: InetSocketAddress?): Boolean {
        val inet = addr?.takeIf { !it.isUnresolved }?.address ?: return false
        return inet.isSiteLocalAddress || inet.isLinkLocalAddress
    }

    private fun isLanPeer(peerId: String): Boolean = isLanAddress(verifiedPeers[peerId]?.address)

    fun onNetworkChanged(snapshot: NetworkSnapshot) {
        val prevGen = lastNetworkGeneration
        lastNetworkGeneration = snapshot.generation
        val switched = prevGen >= 0L && prevGen != snapshot.generation
        val prevOnline = networkOnline.getAndSet(snapshot.connected)
        wssSignaler.setNetworkOnline(snapshot.connected, networkSwitched = switched)
        if (prevOnline != snapshot.connected || switched) {
            updateLanDiscoveryState()
        }
    }

    /** Called by MeshRelayService.onTimeout() when Android 15+ expires the 6-hour background FGS window. */
    fun onRelayServiceTimeout() {
        if (appInForeground.get()) return
        presencePaused = true
        announceOffline(keepSignalerRunning = true)
        wssSignaler.setPaused(true)
        updateLanDiscoveryState()
    }

    fun start() {
        if (started) return
        started = true
        scope.launch { runUdpLoop() }
        scope.launch { runTcpServerLoop() }
        scope.launch { runLsdListener() }
        scope.launch { runPeriodicDiscoveryAndGossip() }
        scope.launch {
            // Wait briefly for UDP & TCP sockets to bind before registering mDNS (foreground only)
            delay(500)
            updateLanDiscoveryState()
        }
        wssSignaler.setLowPowerMode(!appInForeground.get())
        wssSignaler.start { buildWssAnnouncePayloads() }
        if (shouldRunRelayService()) {
            MeshRelayService.start(appContext)
        }
    }

    private fun shouldRunRelayService(): Boolean =
        if (!BuildConfig.PERSONAL) _sharingEnabled.value else (_sharingEnabled.value && _relayNodeEnabled.value)

    fun isPresencePaused(): Boolean = presencePaused

    /** Enables or disables 24/7 foreground Mesh Relay Node mode (keeps mesh alive with screen off). */
    fun setRelayNodeEnabled(enabled: Boolean) {
        val effective = if (!BuildConfig.PERSONAL) _sharingEnabled.value else enabled
        if (_relayNodeEnabled.value == effective) return
        _relayNodeEnabled.value = effective
        prefs.edit().putBoolean(KEY_RELAY_NODE_ENABLED, effective).apply()
        if (effective && _sharingEnabled.value) {
            MeshRelayService.start(appContext)
            setForegroundPresence(true)
        } else {
            MeshRelayService.stop(appContext)
        }
        updateStatus()
    }

    /** Registers this device's live Rust BitTorrent listen port so TorTube peers can connect directly via x.pe. */
    fun setBitTorrentPort(port: Int) {
        if (port in 1..65535) {
            btListenPort = port
        }
    }

    /**
     * Predictive Instant-Start pre-warm: restores pinned startup pieces and requests missing
     * head/tail pieces from mesh peers on Dispatchers.IO as soon as the user opens a torrent's
     * details or prepares playback, shaving seconds off first-frame time.
     */
    fun prewarmMagnet(magnet: String) {
        val hash = MediaMetadataParser.extractInfoHash(magnet) ?: return
        scope.launch(Dispatchers.IO) {
            relayStore.restoreStartupPiecesToEngine(hash)
            if (relayStore.pinnedPieceIndices(hash).isEmpty()) {
                requestPinnedPiecesFromPeers(hash)
            }
        }
    }

    /**
     * Prepares a magnet link for instant P2P startup before handing it to the Rust engine:
     * 1. Restores any pinned starting & ending pieces from the 100 MB Relay Store into `.startup/<hash>/`.
     * 2. Appends `&x.pe=<ip>:<btPort>` for verified TorTube peers so the engine dials them immediately.
     * 3. Kicks off UDP transfer of pinned starting/ending pieces from peers if not yet cached locally.
     */
    fun prepareMagnetForInstantPlay(magnet: String): String {
        val hash = MediaMetadataParser.extractInfoHash(magnet) ?: return magnet
        // 1. Restore pinned head/tail pieces into engine's .startup/<hash>/
        relayStore.restoreStartupPiecesToEngine(hash)

        // 2. Kick off background P2P pull of pinned head/tail pieces if peers advertised them
        if (relayStore.pinnedPieceIndices(hash).isEmpty()) {
            requestPinnedPiecesFromPeers(hash)
        }

        // 3. Inject verified TorTube peers' BitTorrent endpoints as x.pe parameters (up to 6 peers),
        // strictly prioritizing LAN peers first for zero-internet multi-MB/s local transfers.
        val holderPeerIds = holders[hash]?.keys.orEmpty()
        val prioritizedPeers = verifiedPeers.values
            .filter { it.btPort in 1..65535 }
            .sortedWith(
                compareByDescending<VerifiedPeer> { isLanAddress(it.address) }
                    .thenByDescending { it.peerId in holderPeerIds }
                    .thenByDescending { it.lastSeenMs },
            )
            .take(6)

        if (prioritizedPeers.isEmpty()) return magnet
        val sb = StringBuilder(magnet)
        for (vp in prioritizedPeers) {
            val host = vp.address.address?.hostAddress ?: continue
            val endpoint = "$host:${vp.btPort}"
            if (!magnet.contains(endpoint)) {
                sb.append("&x.pe=").append(Uri.encode(endpoint))
            }
        }
        return sb.toString()
    }

    fun setSharingEnabled(enabled: Boolean) {
        _sharingEnabled.value = enabled
        prefs.edit().putBoolean(KEY_SHARING_ENABLED, enabled).apply()
        if (!BuildConfig.PERSONAL) {
            _relayNodeEnabled.value = enabled
            prefs.edit().putBoolean(KEY_RELAY_NODE_ENABLED, enabled).apply()
        }
        if (!enabled) {
            MeshRelayService.stop(appContext)
            announceOffline(keepSignalerRunning = true)
        } else {
            setForegroundPresence(true)
        }
        updateStatus()
    }

    /** Records the user's answer to the first-run Share & Get opt-in dialog (public build). */
    fun respondToMeshOptIn(optIn: Boolean) {
        _needsOptInPrompt.value = false
        prefs.edit().putBoolean(KEY_MESH_OPT_IN_ASKED, true).apply()
        setSharingEnabled(optIn)
        setRelayNodeEnabled(optIn)
    }

    /** Hides and permanently blocks a reported infoHash so this device stops showing or relaying it. */
    fun hideAndBlockCard(infoHashOrId: String) {
        val hash = infoHashOrId.removePrefix("mesh:").lowercase(Locale.US).trim()
        if (hash.isBlank()) return
        blockedHashes.add(hash)
        prefs.edit().putStringSet(KEY_BLOCKED_HASHES, blockedHashes.toSet()).apply()
        catalogDb.delete(hash)
        watchers.remove(hash)
        holders.remove(hash)
        remotePinnedIndex.remove(hash)
        thumbDownloads.remove(hash)
        scope.launch {
            relayStore.deletePinnedPieces(hash)
            runCatching { relayStore.thumbFile(hash).delete() }
            emitCards()
            updateStatus()
        }
    }

    fun isBlocked(infoHash: String): Boolean =
        infoHash.lowercase(Locale.US) in blockedHashes

    /**
     * Toggles active mesh presence when the app moves between foreground and background.
     * In background (no active playback), announces "bye" + stops WSS/UDP heartbeats so other
     * peers immediately see this device go offline instead of staying stuck at N peers.
     */
    fun setForegroundPresence(active: Boolean, ensureRelayService: Boolean = true) {
        if (active) {
            if (ensureRelayService && shouldRunRelayService()) {
                MeshRelayService.start(appContext)
            }
            if (!presencePaused) {
                updateLanDiscoveryState()
                return
            }
            presencePaused = false
            wssSignaler.start { buildWssAnnouncePayloads() }
            wssSignaler.setPaused(false) { buildWssAnnouncePayloads() }
            updateLanDiscoveryState()
            scope.launch { refreshNow() }
        } else {
            // Keep running in low-power background mode when Mesh Relay Node mode is active
            if (shouldRunRelayService()) {
                updateLanDiscoveryState()
                return
            }
            if (presencePaused) return
            presencePaused = true
            announceOffline(keepSignalerRunning = true)
            wssSignaler.setPaused(true)
            updateLanDiscoveryState()
        }
    }

    /**
     * Stops mesh networking and background relay for app exit (e.g. notification Stop button)
     * WITHOUT disabling persisted sharing/relay preferences, so reopening the app restores both.
     */
    fun stopForAppExit() {
        presencePaused = true
        appInForeground.set(false)
        MeshRelayService.stop(appContext)
        mdnsDiscovery.stop()
        runCatching { lsdSocket?.close() }
        announceOffline(keepSignalerRunning = false)
        rtcTransport.closeAllPeers()
        signalPresenceChange()
    }

    /** Immediately notifies connected peers that this device is leaving the mesh. */
    fun announceOffline(keepSignalerRunning: Boolean = false) {
        val activeHashes = activeLocalWatchHashes.toList()
        activeLocalWatchHashes.clear()
        for (h in activeHashes) {
            watchers[h]?.remove(selfPeerId)
            watchers[h]?.remove(nodeIdHex)
            val rem = watchers[h]?.size ?: 0
            catalogDb.updateWatchers(h, rem)
        }
        scope.launch {
            for (h in activeHashes) {
                val stopMsg = buildJsonObject {
                    put("t", "stop")
                    put("ih", h)
                    put("p", selfPeerId)
                }.toString()
                broadcastMeshFrame(stopMsg)
            }
            val byeMsg = buildJsonObject {
                put("t", "bye")
                put("p", selfPeerId)
            }.toString()
            broadcastMeshFrame(byeMsg)
            delay(150)
            if (keepSignalerRunning) {
                wssSignaler.announceStopped()
            } else {
                wssSignaler.announceStopped()
                wssSignaler.stop()
            }
        }
    }

    /**
     * Called when a user deletes a video from their History/Library:
     * - Clears the front & back pinned video chunks (`pieces/<hash>/` & `.startup/<hash>/`).
     * - Keeps the magnet link, seed count/metadata, and progressive JPEG XL thumbnail in the
     *   100 MB relay store so this device keeps sharing them across the P2P mesh.
     */
    fun onLibraryEntryDeleted(infoHash: String) {
        val hash = infoHash.lowercase(Locale.US).filter { it in '0'..'9' || it in 'a'..'f' }.take(40)
        if (hash.length != 40) return
        scope.launch {
            relayStore.deletePinnedPieces(hash)
            catalogDb.updatePinnedPieces(hash, 0)
            emitCards()
            updateStatus()
        }
    }

    private fun enforceRelayBudget(): Boolean {
        val evicted = relayStore.enforceBudget(catalogDb, localShardId)
        if (evicted.isEmpty()) return false
        for (ih in evicted) {
            watchers.remove(ih)
            holders.remove(ih)
            remotePinnedIndex.remove(ih)
            thumbDownloads.remove(ih)
        }
        return true
    }

    fun setRelayBudgetMb(mb: Int) {
        relayStore.setBudgetMb(mb)
        scope.launch {
            val evicted = enforceRelayBudget()
            if (evicted) {
                emitCards()
            }
            updateStatus()
        }
    }

    fun clearRelayCache() {
        scope.launch {
            relayStore.clearAllThumbs()
            thumbDownloads.clear()
            catalogDb.clearRemoteCards()
            emitCards()
            updateStatus()
        }
    }

    /** Fast synchronous memory cache lookup for full-clarity JXL bitmap. */
    fun cachedHighResThumb(infoHash: String): Bitmap? =
        if (!BuildConfig.PERSONAL) null else relayStore.getCachedBitmap(infoHash)

    /** Fast synchronous memory cache lookup for live progressive JXL pass (DC / intermediate AC). */
    fun cachedProgressiveThumb(infoHash: String): Bitmap? =
        if (!BuildConfig.PERSONAL) null else progressiveBitmapCache.get(infoHash)?.takeIf { !it.isRecycled }

    /** Returns contiguous progressive download progress (0f..1f) for an in-flight JXL thumbnail. */
    fun thumbDownloadProgress(infoHash: String): Float =
        if (!BuildConfig.PERSONAL) 0f else (thumbProgressMap[infoHash] ?: 0f)

    /** Fast synchronous memory cache lookup for Stage-1 instant preview bitmap. */
    fun cachedPreviewThumb(infoHash: String): Bitmap? =
        if (!BuildConfig.PERSONAL) null else previewBitmapCache.get(infoHash)

    /**
     * Attempts true codestream-level progressive JPEG XL decoding on the current contiguous
     * byte prefix [chunks[0..k]] as chunks arrive over UDP or WSS.
     * As soon as the DC pass (~10-15%) or an AC pass (~35-65%) completes, publishes the
     * sharper intermediate Bitmap immediately to the UI.
     */
    private fun tryDecodeProgressivePrefix(infoHash: String, chunks: Array<ByteArray?>, totalChunks: Int) {
        if (!NativeProgressiveJxl.isAvailable || relayStore.hasThumb(infoHash)) return
        var contiguous = 0
        var prefixLen = 0
        while (contiguous < chunks.size) {
            val part = chunks[contiguous] ?: break
            prefixLen += part.size
            contiguous++
        }
        val received = chunks.count { it != null }
        val progress = (received.toFloat() / totalChunks.coerceAtLeast(1)).coerceIn(0f, 0.99f)
        thumbProgressMap[infoHash] = progress
        if (contiguous <= 0 || prefixLen < 512) {
            _progressiveTick.value = _progressiveTick.value + 1
            return
        }
        val prevDecoded = lastProgressiveDecodedChunks[infoHash] ?: 0
        if (contiguous <= prevDecoded) return
        lastProgressiveDecodedChunks[infoHash] = contiguous

        val prefix = ByteArray(prefixLen)
        var pos = 0
        for (i in 0 until contiguous) {
            val part = chunks[i] ?: break
            System.arraycopy(part, 0, prefix, pos, part.size)
            pos += part.size
        }
        scope.launch(Dispatchers.Default) {
            val res = ProgressiveJxlThumb.decodeProgressivePrefix(prefix)
            if (res != null && !relayStore.hasThumb(infoHash)) {
                progressiveBitmapCache.put(infoHash, res.bitmap)
                _progressiveTick.value = _progressiveTick.value + 1
            }
        }
    }

    private fun clearProgressiveState(infoHash: String) {
        progressiveBitmapCache.remove(infoHash)
        thumbProgressMap.remove(infoHash)
        lastProgressiveDecodedChunks.remove(infoHash)
        _progressiveTick.value = _progressiveTick.value + 1
    }

    /** Decodes Stage-1 preview off the Main thread and caches it in RAM. */
    suspend fun loadPreviewThumb(card: MeshVideoCard): Bitmap? {
        if (!BuildConfig.PERSONAL) return null
        previewBitmapCache.get(card.infoHash)?.let { if (!it.isRecycled) return it }
        val b64 = card.thumbBase64 ?: return null
        return withContext(Dispatchers.Default) {
            ProgressiveJxlThumb.decodeBase64(b64)?.also { bmp ->
                previewBitmapCache.put(card.infoHash, bmp)
            }
        }
    }

    /**
     * YouTube-style rolling scroll-ahead pre-decoder & progressive JXL prefetcher.
     * Pre-warms RAM bitmaps and kicks off progressive HD JXL fetching for [lookaheadCount] cards
     * starting at [startIndex] so upcoming cards are already sharp before scrolling into view.
     */
    fun prefetchFeedThumbs(
        cards: List<MeshVideoCard>,
        startIndex: Int = 0,
        lookaheadCount: Int = 12,
    ) {
        if (!BuildConfig.PERSONAL || cards.isEmpty() || lookaheadCount <= 0) return
        val from = startIndex.coerceIn(0, cards.lastIndex)
        val to = (from + lookaheadCount).coerceAtMost(cards.size)
        val window = cards.subList(from, to)
        scope.launch(Dispatchers.Default) {
            for (card in window) {
                if (card.hasHighResThumb) {
                    if (relayStore.getCachedBitmap(card.infoHash) == null) {
                        relayStore.loadBitmap(card.infoHash)
                    }
                } else {
                    if (card.thumbBase64 != null && previewBitmapCache.get(card.infoHash) == null) {
                        ProgressiveJxlThumb.decodeBase64(card.thumbBase64)?.let {
                            previewBitmapCache.put(card.infoHash, it)
                        }
                    }
                    if (card.hdThumbBytes > 0) {
                        requestHighResThumb(card.infoHash)
                    }
                }
            }
        }
    }

    @Volatile private var lastMorePullAtMs: Long = 0L
    private val peerMoreServeAt = ConcurrentHashMap<String, Long>()

    /**
     * Pulls a fresh rotating batch of diverse video cards from connected peers (UDP + WSS)
     * when the user scrolls near the bottom of Home or Trending, like infinite YouTube scroll.
     */
    fun requestMoreFeedCards(batchSize: Int = 12) {
        val now = System.currentTimeMillis()
        if (now - lastMorePullAtMs < 6_000L) return
        lastMorePullAtMs = now
        val payload = buildJsonObject {
            put("t", "more")
            put("p", selfPeerId)
            put("n", batchSize.coerceIn(6, 16))
        }.toString()
        scope.launch {
            broadcastMeshFrame(payload)
        }
    }

    /** Decodes the full-clarity 720x405 JPEG XL thumbnail from the local 100 MB relay store. */
    suspend fun loadHighResThumb(infoHash: String): Bitmap? = withContext(Dispatchers.IO) {
        if (!BuildConfig.PERSONAL) null else relayStore.loadBitmap(infoHash)
    }

    /**
     * Requests the full-clarity JPEG XL thumbnail from connected peers if we only have the
     * instant preview so far. Tries 1-RTT TCP bulk transfer first (~15-40 ms), falling back
     * seamlessly to UDP chunked transfer. Safe to call repeatedly from UI composables.
     */
    fun requestHighResThumb(infoHash: String) {
        if (!BuildConfig.PERSONAL) return
        if (relayStore.hasThumb(infoHash)) return
        val card = catalogDb.get(infoHash) ?: return
        if (card.hdThumbBytes <= 0) return
        val holderIds = holders[infoHash]?.keys.orEmpty()

        // 1st priority (global scale): direct encrypted WebRTC DataChannel (zero WSS relay load!)
        val openRtcPeers = rtcTransport.openPeerIds()
            .sortedByDescending { if (it in holderIds) 1 else 0 }
        if (openRtcPeers.isNotEmpty()) {
            val now = System.currentTimeMillis()
            val prev = rtcThumbReqAt[infoHash] ?: 0L
            if (now - prev >= 2_500L) {
                rtcThumbReqAt[infoHash] = now
                var requested = false
                for (pid in openRtcPeers.take(2)) {
                    if (rtcTransport.requestThumb(pid, infoHash)) {
                        requested = true
                    }
                }
                if (requested) return
            } else {
                return
            }
        }

        // 2nd priority: 1-RTT TCP bulk HD JXL transfer — prioritize peers known to hold this infoHash,
        // trying up to 3 reachable TCP peers before falling back to UDP chunked transfer.
        val tcpPeers = verifiedPeers.values
            .filter { it.tcpPort in 1..65535 && !it.address.isUnresolved }
            .sortedByDescending { (if (it.peerId in holderIds) 1_000_000_000L else 0L) + it.lastSeenMs }
            .take(3)
        if (tcpPeers.isNotEmpty() && tcpThumbInFlight.add(infoHash)) {
            scope.launch {
                try {
                    var ok = false
                    for (tp in tcpPeers) {
                        if (relayStore.hasThumb(infoHash)) {
                            ok = true
                            break
                        }
                        if (fetchHdThumbViaTcp(infoHash, InetSocketAddress(tp.address.address, tp.tcpPort))) {
                            ok = true
                            break
                        }
                    }
                    if (!ok && !relayStore.hasThumb(infoHash)) {
                        requestHighResThumbUdp(infoHash, card)
                    }
                } finally {
                    tcpThumbInFlight.remove(infoHash)
                }
            }
            return
        }
        requestHighResThumbUdp(infoHash, card)
    }

    private fun requestHighResThumbUdp(infoHash: String, card: MeshVideoCard) {
        val totalChunks = ((card.hdThumbBytes + THUMB_CHUNK_BYTES - 1) / THUMB_CHUNK_BYTES)
            .coerceIn(1, MAX_THUMB_CHUNKS)
        val existing = thumbDownloads[infoHash]
        val now = System.currentTimeMillis()
        if (existing != null && now - existing.lastRequestedAtMs < 2_500L) return
        val holderIds = holders[infoHash]?.keys.orEmpty()
        val peer = existing?.sourcePeer?.takeIf { !it.isUnresolved }
            ?: verifiedPeers.values
                .filter { !it.address.isUnresolved }
                .sortedByDescending { (if (it.peerId in holderIds) 1_000_000_000L else 0L) + it.lastSeenMs }
                .firstOrNull()?.address
        if (peer == null) {
            requestHighResThumbViaWss(infoHash)
            return
        }
        val session = existing ?: ThumbDownloadSession(infoHash, totalChunks, peer).also {
            thumbDownloads[infoHash] = it
        }
        session.lastRequestedAtMs = now
        scope.launch { requestNextThumbChunks(session) }
    }

    private fun fetchHdThumbViaTcp(infoHash: String, target: InetSocketAddress): Boolean {
        val hashBytes = infoHash.toByteArray(StandardCharsets.US_ASCII)
        if (hashBytes.size != 40) return false
        return runCatching {
            Socket().use { sock ->
                sock.connect(target, 2_500)
                sock.soTimeout = 4_000
                val out = DataOutputStream(sock.getOutputStream())
                val inp = DataInputStream(sock.getInputStream())
                out.writeInt(4 + hashBytes.size)
                out.write(THUMB_BULK_MAGIC)
                out.write(hashBytes)
                out.flush()
                val respLen = inp.readInt()
                if (respLen !in 1..ProgressiveJxlThumb.MAX_HD_BYTES) return false
                val bytes = ByteArray(respLen)
                inp.readFully(bytes)
                if (ProgressiveJxlThumb.decodeBytes(bytes) == null) return false
                if (!relayStore.saveThumb(infoHash, bytes)) return false
                relayStore.loadBitmap(infoHash)
                onHighResThumbCached(infoHash, bytes.size)
                true
            }
        }.getOrDefault(false)
    }

    /**
     * Auto-publishes safe video entries from the user's library (both magnets AND external .torrent files)
     * into the persistent P2P relay store. Note: entries deleted from the Library stay in the
     * relay store so this device continues serving the mesh!
     */
    fun syncFromLibrary(
        entries: List<DownloadEntry>,
        thumbnails: ThumbnailRepository,
        safeMode: Boolean,
    ) {
        scope.launch {
            var changed = false
            val now = System.currentTimeMillis()
            for (entry in entries) {
                if (upsertEntry(entry, thumbnails, safeMode, now)) {
                    changed = true
                }
            }
            if (changed) {
                enforceRelayBudget()
                emitCards()
                updateStatus()
                if (_sharingEnabled.value) {
                    gossipTopCards()
                    wssSignaler.announcePayloads(buildWssAnnouncePayloads())
                }
            }
        }
    }

    /**
     * Immediately publishes + pulses watching for a library entry (magnet OR external .torrent file),
     * extracting a full-clarity 720x405 JPEG XL thumbnail + instant preview if not yet stored.
     */
    fun pulseEntry(
        entry: DownloadEntry,
        thumbnails: ThumbnailRepository,
        safeMode: Boolean,
    ) {
        if (!BuildConfig.PERSONAL) return
        scope.launch {
            val now = System.currentTimeMillis()
            val changed = upsertEntry(entry, thumbnails, safeMode, now)
            val hash = extractEntryHash(entry) ?: return@launch
            if (safeMode && MediaMetadataParser.isNsfw(entry.title)) return@launch
            activeLocalWatchHashes.add(hash)
            val count = recordWatcher(hash, selfPeerId, now)
            val watchUpdated = catalogDb.updateWatchers(hash, count, now)
            if (changed || watchUpdated) {
                enforceRelayBudget()
                emitCards()
                updateStatus()
            }
            if (_sharingEnabled.value) {
                val payload = buildJsonObject {
                    put("t", "pulse")
                    put("ih", hash)
                    put("p", selfPeerId)
                    put("ts", now)
                }.toString()
                broadcastMeshFrame(payload)
                gossipTopCards()
                catalogDb.get(hash)?.let { c ->
                    wssSignaler.broadcastFrame(buildCardJson(c, type = "card").toString())
                }
            }
        }
    }

    private suspend fun upsertEntry(
        entry: DownloadEntry,
        thumbnails: ThumbnailRepository,
        safeMode: Boolean,
        now: Long,
    ): Boolean {
        val hash = extractEntryHash(entry) ?: return false
        val title = entry.title.trim()
        if (title.isBlank()) return false
        if (safeMode && MediaMetadataParser.isNsfw(title)) return false

        val magnet = if (entry.source.startsWith("magnet:", ignoreCase = true)) {
            entry.source
        } else {
            buildCanonicalMagnet(hash, title)
        }

        val existing = catalogDb.get(hash)
        val previewB64: String? = null
        val hasHd = false
        val hdBytes = 0

        val parsed = MediaMetadataParser.parse(title)
        // NEVER mark an item as actively watching just for being in History/Library!
        recordHolder(hash, selfPeerId, now)
        val liveWatchers = watchers[hash]?.size ?: 0
        val liveHolders = computeLiveHoldersCount(hash, existing).coerceAtLeast(if (_sharingEnabled.value) 1 else 0)
        val pinnedIndices = relayStore.pinStartupPiecesFromEngine(hash)
        val livePeers = entry.status?.numPeers ?: 0
        val bestSeeds = maxOf(livePeers, existing?.seedersCount ?: 0)
        val sizeTotal = entry.total
        val updated = MeshVideoCard(
            infoHash = hash,
            title = title,
            magnet = magnet,
            sizeBytes = sizeTotal.coerceAtLeast(existing?.sizeBytes ?: 0L),
            sizeLabel = MeshVideoCard.formatBytes(sizeTotal.coerceAtLeast(existing?.sizeBytes ?: 0L)),
            category = existing?.category ?: inferCategory(title),
            codec = parsed.codec?.shortLabel ?: existing?.codec,
            resolution = parsed.resolution?.label ?: existing?.resolution,
            isHdr = parsed.isHdr || (existing?.isHdr == true),
            audioLanguages = existing?.audioLanguages.orEmpty(),
            hasSubtitles = existing?.hasSubtitles == true,
            thumbBase64 = previewB64,
            hasHighResThumb = hasHd,
            hdThumbBytes = hdBytes,
            pinnedPiecesCount = maxOf(pinnedIndices.size, existing?.pinnedPiecesCount ?: 0),
            seedersCount = bestSeeds,
            watchersCount = liveWatchers,
            holdersCount = liveHolders,
            updatedAtMs = now,
            isLocal = true,
            originPeerId = selfPeerId,
        )
        val thumbImproved = (existing?.thumbBase64 == null && previewB64 != null) ||
            (existing?.hasHighResThumb != true && hasHd) ||
            (pinnedIndices.size > (existing?.pinnedPiecesCount ?: 0)) ||
            (bestSeeds > (existing?.seedersCount ?: 0))
        if (existing == null || thumbImproved || existing.title != title) {
            catalogDb.upsert(updated)
            return true
        }
        return false
    }

    private fun extractEntryHash(entry: DownloadEntry): String? =
        MediaMetadataParser.extractInfoHash(entry.source)
            ?: entry.key.lowercase(Locale.US).takeIf { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }

    private fun buildCanonicalMagnet(infoHash: String, title: String): String {
        val encodedName = Uri.encode(title)
        val trackers = DEFAULT_MAGNET_TRACKERS.joinToString("") { "&tr=${Uri.encode(it)}" }
        return "magnet:?xt=urn:btih:$infoHash&dn=$encodedName$trackers"
    }

    fun hasMissingThumbnails(entries: List<DownloadEntry>): Boolean = false

    /**
     * Records real media clarity/codec/audio/subtitle info and peak seed count probed while playing,
     * persists them, and shares the enriched card to peers when sharing is enabled.
     */
    fun updatePlaybackMetadata(
        infoHashOrMagnet: String?,
        title: String? = null,
        sizeBytes: Long = 0L,
        seedersCount: Int = 0,
        codec: String? = null,
        resolution: String? = null,
        isHdr: Boolean = false,
        audioLanguages: List<String> = emptyList(),
        hasSubtitles: Boolean = false,
        safeMode: Boolean = true,
    ) {
        if (infoHashOrMagnet.isNullOrBlank()) return
        if (!BuildConfig.PERSONAL && !_sharingEnabled.value) return
        val hash = MediaMetadataParser.extractInfoHash(infoHashOrMagnet)
            ?: infoHashOrMagnet.lowercase(Locale.US).takeIf { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            ?: return
        if (isBlocked(hash)) return
        val cleanLangs = audioLanguages
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.length in 2..4 }
            .distinct()
            .take(6)
        val cleanCodec = codec?.trim()?.takeIf { it.isNotBlank() }
        val cleanRes = resolution?.trim()?.takeIf { it.isNotBlank() }
        val existing = catalogDb.get(hash)
        val now = System.currentTimeMillis()
        val updated = if (existing != null) {
            val bestSeeds = maxOf(seedersCount.coerceAtLeast(0), existing.seedersCount)
            val mergedCodec = cleanCodec ?: existing.codec
            val mergedRes = cleanRes ?: existing.resolution
            val mergedHdr = existing.isHdr || isHdr
            val mergedLangs = if (cleanLangs.isNotEmpty()) (existing.audioLanguages + cleanLangs).distinct().take(6) else existing.audioLanguages
            val mergedSubs = existing.hasSubtitles || hasSubtitles
            val bestSize = maxOf(sizeBytes, existing.sizeBytes)
            if (bestSeeds == existing.seedersCount &&
                mergedCodec == existing.codec &&
                mergedRes == existing.resolution &&
                mergedHdr == existing.isHdr &&
                mergedLangs == existing.audioLanguages &&
                mergedSubs == existing.hasSubtitles &&
                bestSize == existing.sizeBytes
            ) return
            existing.copy(
                sizeBytes = bestSize,
                sizeLabel = MeshVideoCard.formatBytes(bestSize),
                seedersCount = bestSeeds,
                codec = mergedCodec,
                resolution = mergedRes,
                isHdr = mergedHdr,
                audioLanguages = mergedLangs,
                hasSubtitles = mergedSubs,
                updatedAtMs = now,
            )
        } else {
            val cleanTitle = title?.trim()?.takeIf { it.isNotBlank() } ?: return
            if (safeMode && MediaMetadataParser.isNsfw(cleanTitle)) return
            val parsed = MediaMetadataParser.parse(cleanTitle)
            val magnet = if (infoHashOrMagnet.startsWith("magnet:", ignoreCase = true)) {
                infoHashOrMagnet
            } else {
                buildCanonicalMagnet(hash, cleanTitle)
            }
            MeshVideoCard(
                infoHash = hash,
                title = cleanTitle,
                magnet = magnet,
                sizeBytes = sizeBytes.coerceAtLeast(0L),
                sizeLabel = MeshVideoCard.formatBytes(sizeBytes.coerceAtLeast(0L)),
                category = inferCategory(cleanTitle),
                codec = cleanCodec ?: parsed.codec?.shortLabel,
                resolution = cleanRes ?: parsed.resolution?.label,
                isHdr = isHdr || parsed.isHdr,
                audioLanguages = cleanLangs,
                hasSubtitles = hasSubtitles,
                seedersCount = seedersCount.coerceAtLeast(0),
                watchersCount = 0,
                holdersCount = 1,
                updatedAtMs = now,
                isLocal = true,
                originPeerId = selfPeerId,
            )
        }
        catalogDb.upsert(updated)
        enforceRelayBudget()
        emitCards()
        if (_sharingEnabled.value) {
            scope.launch(Dispatchers.IO) {
                broadcastMeshFrame(buildCardJson(updated, type = "card").toString())
            }
        }
    }

    /**
     * Records real audio track languages and subtitle presence probed from the playing media
     * file (via mpv track-list), persists them, and gossips the enriched card to peers.
     */
    fun updateAudioTracks(
        infoHashOrMagnet: String?,
        audioLanguages: List<String>,
        hasSubtitles: Boolean,
    ) {
        if (infoHashOrMagnet.isNullOrBlank()) return
        val hash = MediaMetadataParser.extractInfoHash(infoHashOrMagnet)
            ?: infoHashOrMagnet.lowercase(Locale.US).takeIf { it.length == 40 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
            ?: return
        val cleanLangs = audioLanguages
            .map { it.trim().uppercase(Locale.US) }
            .filter { it.length in 2..4 }
            .distinct()
            .take(6)
        if (cleanLangs.isEmpty() && !hasSubtitles) return
        val existing = catalogDb.get(hash) ?: return
        val mergedLangs = if (cleanLangs.isNotEmpty()) cleanLangs else existing.audioLanguages
        val mergedSubs = existing.hasSubtitles || hasSubtitles
        if (mergedLangs == existing.audioLanguages && mergedSubs == existing.hasSubtitles) return
        val updated = existing.copy(
            audioLanguages = mergedLangs,
            hasSubtitles = mergedSubs,
            updatedAtMs = System.currentTimeMillis(),
        )
        catalogDb.upsert(updated)
        emitCards()
        if (_sharingEnabled.value) {
            scope.launch(Dispatchers.IO) {
                broadcastMeshFrame(buildCardJson(updated, type = "card").toString())
            }
        }
    }

    /** Records that this device is actively streaming/watching a torrent and pulses connected peers. */
    fun pulseWatching(
        magnet: String,
        title: String? = null,
        safeMode: Boolean = true,
        seedersCount: Int = 0,
    ) {
        if (!BuildConfig.PERSONAL) return
        val hash = MediaMetadataParser.extractInfoHash(magnet) ?: return
        if (safeMode && title != null && MediaMetadataParser.isNsfw(title)) return
        val now = System.currentTimeMillis()
        activeLocalWatchHashes.add(hash)
        val count = recordWatcher(hash, selfPeerId, now)
        val existing = catalogDb.get(hash)
        if (existing != null) {
            catalogDb.upsert(
                existing.copy(
                    watchersCount = count,
                    seedersCount = maxOf(seedersCount, existing.seedersCount),
                    updatedAtMs = now,
                ),
            )
            emitCards()
        } else if (!title.isNullOrBlank()) {
            val parsed = MediaMetadataParser.parse(title)
            catalogDb.upsert(
                MeshVideoCard(
                    infoHash = hash,
                    title = title.trim(),
                    magnet = magnet,
                    category = inferCategory(title),
                    codec = parsed.codec?.shortLabel,
                    resolution = parsed.resolution?.label,
                    isHdr = parsed.isHdr,
                    seedersCount = seedersCount,
                    watchersCount = count,
                    holdersCount = 1,
                    updatedAtMs = now,
                    isLocal = true,
                    originPeerId = nodeIdHex,
                ),
            )
            emitCards()
        }
        if (_sharingEnabled.value) {
            scope.launch {
                val payload = buildJsonObject {
                    put("t", "pulse")
                    put("ih", hash)
                    put("p", selfPeerId)
                    put("ts", now)
                }.toString()
                broadcastMeshFrame(payload)
            }
        }
    }

    /**
     * Immediately marks this device as no longer actively playing [infoHashOrKey]
     * (called when closing the player or removing an item from History) and notifies peers
     * so `● N live` disappears right away instead of waiting for TTL expiry.
     */
    fun stopWatching(infoHashOrKey: String) {
        val hash = MediaMetadataParser.extractInfoHash(infoHashOrKey)
            ?: infoHashOrKey.lowercase(Locale.US).takeIf { it.length == 40 }
            ?: return
        activeLocalWatchHashes.remove(hash)
        val map = watchers[hash]
        map?.remove(nodeIdHex)
        map?.remove(selfPeerId)
        val remaining = map?.size ?: 0
        if (catalogDb.updateWatchers(hash, remaining)) {
            emitCards()
        }
        if (_sharingEnabled.value) {
            scope.launch {
                val payload = buildJsonObject {
                    put("t", "stop")
                    put("ih", hash)
                    put("p", selfPeerId)
                }.toString()
                broadcastMeshFrame(payload)
            }
        }
    }

    /**
     * Searches both the local persistent P2P relay catalog and connected TorTube peers in parallel.
     * Matching cards from remote peers arrive via [onRemoteCard].
     */
    private fun normalizeSearchText(text: String): String =
        java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
            .replace(DIACRITICS_REGEX, "")
            .lowercase(Locale.US)

    fun searchMesh(query: String, safeMode: Boolean, onRemoteCard: (MeshVideoCard) -> Unit): List<MeshVideoCard> {
        val q = normalizeSearchText(query.trim())
        if (q.isEmpty()) return emptyList()

        val localMatches = catalogDb.search(
            query = q,
            safeMode = safeMode,
            blockedHashes = blockedHashes,
            limit = 80,
        )

        val reqId = ByteArray(8).also { SecureRandom().nextBytes(it) }.toHex()
        seenSearchIds[reqId] = System.currentTimeMillis()
        val havePrefixes = localMatches
            .asSequence()
            .map { it.infoHash.take(8) }
            .distinct()
            .take(MAX_SEARCH_HAVE_PREFIXES)
            .joinToString(",")
        searchListeners[reqId] = { card ->
            if (!isBlocked(card.infoHash) && (!safeMode || !MediaMetadataParser.isNsfw(card.title))) {
                onRemoteCard(card)
            }
        }
        scope.launch {
            val payload = buildJsonObject {
                put("t", "sreq")
                put("id", reqId)
                put("q", q)
                put("ttl", MAX_SEARCH_TTL)
                if (havePrefixes.isNotEmpty()) put("have", havePrefixes)
            }.toString()
            broadcastSearchFrame(payload)
            delay(8_000)
            searchListeners.remove(reqId)
        }
        return localMatches
    }

    private fun broadcastSearchFrame(
        payload: String,
        excludePeerId: String? = null,
        excludeAddr: InetSocketAddress? = null,
    ) {
        val skipPeer = excludePeerId?.takeIf { it.isNotBlank() }
        // 1. All open direct WebRTC DataChannels (fastest, zero relay load)
        for (peerId in rtcTransport.openPeerIds()) {
            if (skipPeer != null && peerId.equals(skipPeer, ignoreCase = true)) continue
            rtcTransport.sendText(peerId, payload)
        }
        // 2. All verified direct UDP peers (LAN / open NAT)
        verifiedPeers.values
            .asSequence()
            .filter {
                !it.address.isUnresolved &&
                    (skipPeer == null || !it.peerId.equals(skipPeer, ignoreCase = true)) &&
                    (excludeAddr == null || it.address != excludeAddr)
            }
            .take(MAX_SEARCH_UDP_FANOUT)
            .forEach { vp -> sendMeshFrame(payload, vp.address) }
        // 3. WSS signaling relays for peers whose direct WebRTC DataChannel isn't open yet (first hop only)
        if (skipPeer == null && excludeAddr == null) {
            wssSignaler.broadcastFrame(payload)
        }
    }

    private fun handleSearchRequest(
        obj: JsonObject,
        remotePeerId: String,
        origin: SearchOrigin,
    ) {
        val reqId = obj["id"]?.jsonPrimitive?.content ?: return
        val q = normalizeSearchText(obj["q"]?.jsonPrimitive?.content?.trim() ?: return)
        if (q.isEmpty()) return
        val now = System.currentTimeMillis()
        if (seenSearchIds.putIfAbsent(reqId, now) != null) return

        val havePrefixes = obj["have"]?.jsonPrimitive?.content
            ?.split(",")
            ?.asSequence()
            ?.map { it.trim().lowercase(Locale.US) }
            ?.filter { it.length == 8 }
            ?.toHashSet()
            ?: HashSet()

        val maxResults = if (origin is SearchOrigin.Wss) 8 else 16
        val matches = catalogDb.search(
            query = q,
            safeMode = BuildConfig.PERSONAL,
            blockedHashes = blockedHashes,
            excludePrefixes = havePrefixes,
            limit = maxResults,
        )

        if (matches.isNotEmpty()) {
            when (origin) {
                is SearchOrigin.Udp -> {
                    for (match in matches) {
                        sendMeshFrame(buildCardJson(match, type = "sres", reqId = reqId).toString(), origin.address)
                    }
                }
                is SearchOrigin.Rtc -> {
                    scope.launch {
                        for (match in matches) {
                            if (!rtcTransport.isPeerOpen(origin.peerId)) break
                            rtcTransport.sendText(origin.peerId, buildCardJson(match, type = "sres", reqId = reqId).toString())
                        }
                    }
                }
                is SearchOrigin.Wss -> {
                    val bundle = buildWssBundleJson(matches.map { buildCardJson(it, type = "sres", reqId = reqId) })
                    val sentDirect = origin.fromWssPeerId != null &&
                        origin.offerId != null &&
                        wssSignaler.sendDirectAnswer(origin.relayUrl, origin.fromWssPeerId, origin.offerId, bundle)
                    if (!sentDirect) {
                        wssSignaler.broadcastFrame(bundle)
                    }
                }
            }
        }

        // Multi-hop P2P search fan-out across ALL open WebRTC & UDP peers (excluding sender)
        val ttl = (obj["ttl"]?.jsonPrimitive?.intOrNull ?: 1).coerceIn(0, MAX_SEARCH_TTL)
        if (ttl > 1) {
            searchForwardOrigin[reqId] = origin
            val combinedHave = LinkedHashSet<String>(havePrefixes.size + matches.size)
            combinedHave.addAll(havePrefixes)
            for (m in matches) {
                if (combinedHave.size >= MAX_SEARCH_HAVE_PREFIXES) break
                combinedHave.add(m.infoHash.take(8))
            }
            val fwdPayload = buildJsonObject {
                put("t", "sreq")
                put("id", reqId)
                put("q", q)
                put("ttl", ttl - 1)
                if (combinedHave.isNotEmpty()) {
                    put("have", combinedHave.take(MAX_SEARCH_HAVE_PREFIXES).joinToString(","))
                }
            }.toString()
            val excludeAddr = (origin as? SearchOrigin.Udp)?.address
            broadcastSearchFrame(fwdPayload, excludePeerId = remotePeerId, excludeAddr = excludeAddr)
        }
    }

    private fun handleSearchResponse(
        obj: JsonObject,
        remotePeerId: String,
        sender: InetSocketAddress,
    ) {
        val reqId = obj["id"]?.jsonPrimitive?.content ?: return
        val card = parseCardJson(obj) ?: return
        if (isBlocked(card.infoHash) || (BuildConfig.PERSONAL && MediaMetadataParser.isNsfw(card.title))) return
        recordHolder(card.infoHash, remotePeerId, System.currentTimeMillis())
        mergeRemoteCard(card, sender)
        searchListeners[reqId]?.invoke(card)
        // If this was a multi-hop forwarded search, relay the result back along the origin transport
        searchForwardOrigin[reqId]?.let { orig ->
            val cardJson = buildCardJson(card, type = "sres", reqId = reqId)
            when (orig) {
                is SearchOrigin.Udp -> {
                    if (orig.address != sender && !orig.address.isUnresolved) {
                        sendMeshFrame(cardJson.toString(), orig.address)
                    }
                }
                is SearchOrigin.Rtc -> {
                    if (!orig.peerId.equals(remotePeerId, ignoreCase = true) && rtcTransport.isPeerOpen(orig.peerId)) {
                        rtcTransport.sendText(orig.peerId, cardJson.toString())
                    }
                }
                is SearchOrigin.Wss -> {
                    val bundle = buildWssBundleJson(listOf(cardJson))
                    if (orig.fromWssPeerId != null && orig.offerId != null) {
                        wssSignaler.sendDirectAnswer(orig.relayUrl, orig.fromWssPeerId, orig.offerId, bundle)
                    } else {
                        wssSignaler.broadcastFrame(bundle)
                    }
                }
            }
        }
    }

    private fun openStableUdpSocket(): DatagramSocket? {
        val savedPort = prefs.getInt(KEY_UDP_PORT, 0)
        val preferred = if (savedPort in 49152..59999) {
            savedPort
        } else {
            49152 + SecureRandom().nextInt(10848)
        }
        val sock = runCatching { DatagramSocket(preferred) }.getOrNull()
            ?: runCatching { DatagramSocket(0) }.getOrNull()
            ?: return null
        if (sock.localPort in 49152..59999 && sock.localPort != savedPort) {
            prefs.edit().putInt(KEY_UDP_PORT, sock.localPort).apply()
        }
        return sock
    }

    private suspend fun runUdpLoop() {
        val sock = openStableUdpSocket() ?: run {
            Log.w(TAG, "Failed to open mesh UDP socket")
            return
        }
        sock.soTimeout = 0
        udpSocket = sock
        updateStatus()

        val buf = ByteArray(16 * 1024)
        while (scope.isActive && !sock.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                sock.receive(packet)
            } catch (_: Throwable) {
                if (sock.isClosed) break
                continue
            }
            val len = packet.length
            if (len < 4) continue
            val sender = InetSocketAddress(packet.address, packet.port)
            val data = packet.data
            if (data[0] == MAGIC[0] && data[1] == MAGIC[1] && data[2] == MAGIC[2] && data[3] == MAGIC[3]) {
                val body = String(data, 4, len - 4, StandardCharsets.UTF_8)
                handleMeshFrame(body, sender)
            } else if (data[0] == 'd'.code.toByte()) {
                handleDhtPacket(data, len, sender)
            } else if (len >= 16 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() &&
                (data[3] == 0.toByte() || data[3] == 1.toByte())
            ) {
                handleUdpTrackerPacket(data, len, sender)
            }
        }
    }

    /**
     * TCP Mesh Server for networks where UDP is blocked or throttled (strict mobile CGNAT / Wi-Fi).
     * Speaks the exact same length-prefixed `TTv1` JSON frames as UDP.
     */
    private suspend fun runTcpServerLoop() {
        val preferred = prefs.getInt(KEY_UDP_PORT, 0)
        val server = (if (preferred in 49152..59999) runCatching { ServerSocket(preferred) }.getOrNull() else null)
            ?: runCatching { ServerSocket(0) }.getOrNull()
            ?: return
        tcpServerSocket = server
        tcpListenPort = server.localPort
        updateStatus()

        try {
            while (scope.isActive && !server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: Throwable) {
                    if (server.isClosed) break
                    continue
                }
                if (!tcpClientSemaphore.tryAcquire()) {
                    runCatching { client.close() }
                    continue
                }
                scope.launch {
                    try {
                        handleTcpClient(client)
                    } finally {
                        tcpClientSemaphore.release()
                    }
                }
            }
        } finally {
            runCatching { server.close() }
        }
    }

    private fun handleTcpClient(socket: Socket) {
        try {
            socket.soTimeout = 6_000
            val remoteAddr = socket.remoteSocketAddress as? InetSocketAddress ?: return
            val input = DataInputStream(socket.getInputStream())
            val output = DataOutputStream(socket.getOutputStream())
            var framesRead = 0
            while (framesRead < 32) {
                val frameLen = try { input.readInt() } catch (_: Throwable) { break }
                if (frameLen !in 5..65_536) break
                val buf = ByteArray(frameLen)
                input.readFully(buf)
                if (buf[0] == MAGIC[0] && buf[1] == MAGIC[1] && buf[2] == MAGIC[2] && buf[3] == MAGIC[3]) {
                    val body = String(buf, 4, frameLen - 4, StandardCharsets.UTF_8)
                    handleMeshFrame(body, remoteAddr)
                    framesRead++
                } else if (
                    frameLen == 44 &&
                    buf[0] == THUMB_BULK_MAGIC[0] && buf[1] == THUMB_BULK_MAGIC[1] &&
                    buf[2] == THUMB_BULK_MAGIC[2] && buf[3] == THUMB_BULK_MAGIC[3]
                ) {
                    // 1-RTT bulk HD JPEG XL thumbnail serve (~15-40 ms for full 720x405 JXL)
                    val ih = String(buf, 4, 40, StandardCharsets.US_ASCII).lowercase(Locale.US)
                    val bytes = if (BuildConfig.PERSONAL && _sharingEnabled.value) relayStore.readThumbBytes(ih) else null
                    if (bytes != null && bytes.size in 1..ProgressiveJxlThumb.MAX_HD_BYTES) {
                        output.writeInt(bytes.size)
                        output.write(bytes)
                    } else {
                        output.writeInt(0)
                    }
                    output.flush()
                    break
                }
            }
        } catch (_: Throwable) {
            // Peer closed or timed out
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun sendTcpFrame(payload: String, target: InetSocketAddress): Boolean {
        val body = payload.toByteArray(StandardCharsets.UTF_8)
        if (body.size > 64_000) return false
        return runCatching {
            Socket().use { sock ->
                sock.connect(target, 3_000)
                sock.soTimeout = 3_000
                val out = DataOutputStream(sock.getOutputStream())
                out.writeInt(4 + body.size)
                out.write(MAGIC)
                out.write(body)
                out.flush()
            }
            true
        }.getOrDefault(false)
    }

    /**
     * Announces `MESH_INFO_HASH` on standard open BitTorrent UDP trackers (BEP-15) through our
     * MAIN `udpSocket`. This gives global cross-network discovery (4G/5G <-> Wi-Fi worldwide)
     * in <1 second AND exposes our exact NAT-mapped UDP port for hole punching.
     */
    private fun announceToGlobalTrackers(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastTrackerAnnounceAtMs < TRACKER_ANNOUNCE_INTERVAL_MS) return
        if (udpSocket == null) return
        lastTrackerAnnounceAtMs = now
        for ((host, port) in GLOBAL_UDP_TRACKERS) {
            runCatching {
                val addr = InetSocketAddress(InetAddress.getByName(host), port)
                val txId = trackerRandom.nextInt()
                trackerPendingTx[txId] = addr to true
                val req = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                    .putLong(0x41727101980L)
                    .putInt(0) // action = connect
                    .putInt(txId)
                    .array()
                sendRaw(req, addr)
            }
        }
        // Keep pending map bounded
        if (trackerPendingTx.size > 64) trackerPendingTx.clear()
    }

    private fun handleUdpTrackerPacket(data: ByteArray, len: Int, sender: InetSocketAddress) {
        val bb = ByteBuffer.wrap(data, 0, len).order(ByteOrder.BIG_ENDIAN)
        val action = bb.int
        val txId = bb.int
        val pending = trackerPendingTx.remove(txId) ?: return
        val port = udpSocket?.localPort ?: return
        if (port !in 1..65535) return

        when (action) {
            0 -> { // Connect response -> send BEP-15 Announce (98 bytes)
                if (len < 16) return
                val connectionId = bb.long
                val annTx = trackerRandom.nextInt()
                trackerPendingTx[annTx] = pending.first to false
                val req = ByteBuffer.allocate(98).order(ByteOrder.BIG_ENDIAN)
                    .putLong(connectionId)
                    .putInt(1) // action = announce
                    .putInt(annTx)
                    .put(MESH_INFO_HASH) // 20 bytes
                    .put(nodeId)         // 20 bytes peer_id
                    .putLong(0L)         // downloaded
                    .putLong(0L)         // left
                    .putLong(0L)         // uploaded
                    .putInt(0)           // event = none
                    .putInt(0)           // IP = default (use sender IP)
                    .putInt(trackerRandom.nextInt()) // key
                    .putInt(50)          // num_want
                    .putShort(port.toShort()) // port
                    .array()
                sendRaw(req, sender)
            }
            1 -> { // Announce response -> parse compact 6-byte IPv4:port peers starting at offset 20
                if (len < 20) return
                // interval (4), leechers (4), seeders (4) already skipped by reading 3 ints
                bb.int; bb.int; bb.int
                while (bb.remaining() >= 6) {
                    val compact = ByteArray(6)
                    bb.get(compact)
                    parseCompactPeer(compact)?.let(::probeCandidatePeer)
                }
            }
        }
    }

    /**
     * Listens for BitTorrent LSD multicast ONLY while the app is actively in the foreground,
     * online, and sharing is enabled. Releases `MulticastLock` & closes the socket immediately
     * when backgrounded/screen-off/paused so Wi-Fi hardware multicast filtering saves battery.
     */
    private suspend fun runLsdListener() {
        val buf = ByteArray(1024)
        while (scope.isActive) {
            while (scope.isActive && (presencePaused || !appInForeground.get() || !networkOnline.get() || !_sharingEnabled.value)) {
                presenceSignal.get().await()
            }
            if (!scope.isActive) break

            val multicastLock = runCatching {
                val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                wm?.createMulticastLock("tortube-mesh-lsd")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.getOrNull()
            val group = runCatching { InetAddress.getByName(LSD_MULTICAST_ADDR) }.getOrNull()
            val sock = if (group != null) {
                runCatching {
                    MulticastSocket(LSD_PORT).apply {
                        reuseAddress = true
                        @Suppress("DEPRECATION")
                        joinGroup(group)
                    }
                }.getOrNull()
            } else null
            if (sock == null) {
                runCatching { multicastLock?.release() }
                val sig = presenceSignal.get()
                withTimeoutOrNull(30_000L) { sig.await() }
                continue
            }
            lsdSocket = sock
            try {
                while (scope.isActive && !sock.isClosed && !presencePaused && appInForeground.get() && networkOnline.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(packet)
                    } catch (_: Throwable) {
                        break
                    }
                    val msg = String(packet.data, 0, packet.length, StandardCharsets.UTF_8)
                    if (!msg.contains(MESH_INFO_HASH_HEX, ignoreCase = true)) continue
                    if (msg.contains("tortube-$nodeIdHex")) continue
                    val portLine = msg.lineSequence().firstOrNull { it.startsWith("Port:", ignoreCase = true) } ?: continue
                    val port = portLine.substringAfter(":").trim().toIntOrNull() ?: continue
                    if (port in 1..65535) {
                        val peer = InetSocketAddress(packet.address, port)
                        probeCandidatePeer(peer)
                    }
                }
            } finally {
                if (lsdSocket === sock) lsdSocket = null
                runCatching { sock.close() }
                runCatching { multicastLock?.release() }
            }
        }
    }

    /** Triggers an immediate peer discovery, global tracker announce, WSS push, gossip sync, and BEP-15 live seed scrape. */
    suspend fun refreshNow() {
        withContext(Dispatchers.IO) {
            sendLsdAnnounce()
            announceToGlobalTrackers(force = true)
            queryDhtForMeshPeers()
            pingVerifiedPeers()
            if (_sharingEnabled.value) {
                gossipTopCards()
                wssSignaler.announcePayloads(buildWssAnnouncePayloads())
            }
            scrapeCatalogSeeders(force = true)
            updateStatus()
        }
    }

    private suspend fun scrapeCatalogSeeders(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastScrapeAtMs < SCRAPE_INTERVAL_MS) return
        val offset = scrapeCursor.getAndAdd(40) and 0x7fffffff
        val hashes = catalogDb.getTopHashesForScrape(40, offset)
        if (hashes.isEmpty()) return
        lastScrapeAtMs = now
        val results = runCatching { UdpTrackerScraper.scrape(hashes) }.getOrDefault(emptyMap())
        if (results.isEmpty()) return
        var changed = false
        for ((ih, sr) in results) {
            if (catalogDb.updateSeeders(ih, sr.seeders)) {
                changed = true
            }
        }
        if (changed) {
            emitCards()
        }
    }

    private suspend fun runPeriodicDiscoveryAndGossip() {
        delay(600)
        if (!presencePaused && networkOnline.get()) {
            bootstrapDht()
            if (appInForeground.get()) sendLsdAnnounce()
            announceToGlobalTrackers(force = true)
            delay(4_000)
            if (!presencePaused && networkOnline.get()) {
                queryDhtForMeshPeers()
                lastDhtQueryAtMs = System.currentTimeMillis()
                if (appInForeground.get()) sendLsdAnnounce()
                if (appInForeground.get()) scrapeCatalogSeeders(force = true)
                updateStatus()
            }
        }
        while (scope.isActive) {
            // Suspend with ZERO CPU/radio wakeups while paused or offline
            while (scope.isActive && (presencePaused || !networkOnline.get())) {
                presenceSignal.get().await()
            }
            if (!scope.isActive) break

            val fg = appInForeground.get()
            val now = System.currentTimeMillis()
            if (fg) {
                // Active foreground cadence: LAN LSD + DHT only when needed + UDP pings + tracker scrape
                sendLsdAnnounce()
                announceToGlobalTrackers(force = false)
                val dhtInterval = if (verifiedPeers.size >= 4) 120_000L else 20_000L
                if (now - lastDhtQueryAtMs >= dhtInterval) {
                    lastDhtQueryAtMs = now
                    queryDhtForMeshPeers()
                }
                pingVerifiedPeers()
            } else {
                // Low-power background relay mode: keep WebRTC peers & global tracker alive
                // without blasting LAN multicast, DHT floods, or UDP tracker scrapes.
                announceToGlobalTrackers(force = false)
                if (verifiedPeers.size < 2 && now - lastDhtQueryAtMs >= 300_000L) {
                    lastDhtQueryAtMs = now
                    queryDhtForMeshPeers()
                }
            }

            if (_sharingEnabled.value) {
                // Heartbeat any videos actively being watched on this device so live count never expires mid-playback
                for (watchHash in activeLocalWatchHashes) {
                    val c = recordWatcher(watchHash, selfPeerId, now)
                    catalogDb.updateWatchers(watchHash, c)
                    val pulseMsg = buildJsonObject {
                        put("t", "pulse")
                        put("ih", watchHash)
                        put("p", selfPeerId)
                        put("ts", now)
                    }.toString()
                    broadcastMeshFrame(pulseMsg)
                }
                val buffering = playbackBuffering.get()
                if (fg && !buffering) {
                    gossipTopCards()
                }
                checkSyncPullWatchdog()
                if (!buffering && now - lastDigestResyncAtMs >= DIGEST_RESYNC_INTERVAL_MS) {
                    lastDigestResyncAtMs = now
                    for (pid in rtcTransport.openPeerIds()) {
                        sendDigestToPeer(pid)
                    }
                }
            }
            if (fg) {
                retryPendingThumbDownloads()
                scrapeCatalogSeeders(force = false)
            }
            pruneStaleEntries()
            updateStatus()
            val sleepMs = if (fg) 20_000L else 90_000L
            val sig = presenceSignal.get()
            withTimeoutOrNull(sleepMs) { sig.await() }
        }
    }

    private fun bootstrapDht() {
        for ((host, port) in DHT_BOOTSTRAP) {
            runCatching {
                val addr = InetSocketAddress(InetAddress.getByName(host), port)
                dhtNodes[addr] = System.currentTimeMillis()
                sendDhtGetPeers(addr)
            }
        }
    }

    private fun queryDhtForMeshPeers() {
        if (dhtNodes.isEmpty()) {
            bootstrapDht()
            return
        }
        // Kademlia XOR-distance routing: query the 24 DHT nodes closest to MESH_INFO_HASH
        // so global peer lookup converges across the internet instead of hitting random nodes.
        val targets = dhtNodes.keys
            .sortedBy { addr -> xorDistancePrefix(dhtNodeIds[addr], MESH_INFO_HASH) }
            .take(24)
        for (addr in targets) {
            sendDhtGetPeers(addr)
        }
    }

    private fun xorDistancePrefix(nodeId: ByteArray?, target: ByteArray): Long {
        if (nodeId == null || nodeId.size < 8 || target.size < 8) return Long.MAX_VALUE
        var dist = 0L
        for (i in 0 until 7) {
            val x = (nodeId[i].toInt() xor target[i].toInt()) and 0xFF
            dist = (dist shl 8) or x.toLong()
        }
        return dist
    }

    private fun sendLsdAnnounce() {
        val port = udpSocket?.localPort ?: return
        if (port <= 0) return
        val msg = "BT-SEARCH * HTTP/1.1\r\n" +
            "Host: $LSD_MULTICAST_ADDR:$LSD_PORT\r\n" +
            "Port: $port\r\n" +
            "Infohash: $MESH_INFO_HASH_HEX\r\n" +
            "cookie: tortube-$nodeIdHex\r\n\r\n"
        val bytes = msg.toByteArray(StandardCharsets.US_ASCII)
        runCatching {
            val target = InetAddress.getByName(LSD_MULTICAST_ADDR)
            udpSocket?.send(DatagramPacket(bytes, bytes.size, target, LSD_PORT))
        }
    }

    private fun sendDhtGetPeers(target: InetSocketAddress) {
        val tx = txSeq.getAndIncrement().toString().toByteArray(StandardCharsets.US_ASCII)
        val msg = Bencode.dict(
            "t" to Bencode.bytes(tx),
            "y" to Bencode.str("q"),
            "q" to Bencode.str("get_peers"),
            "a" to Bencode.dict(
                "id" to Bencode.bytes(nodeId),
                "info_hash" to Bencode.bytes(MESH_INFO_HASH),
            ),
        )
        sendRaw(Bencode.encode(msg), target)
    }

    private fun sendDhtAnnouncePeer(target: InetSocketAddress, token: ByteArray) {
        val port = udpSocket?.localPort ?: return
        val tx = txSeq.getAndIncrement().toString().toByteArray(StandardCharsets.US_ASCII)
        val msg = Bencode.dict(
            "t" to Bencode.bytes(tx),
            "y" to Bencode.str("q"),
            "q" to Bencode.str("announce_peer"),
            "a" to Bencode.dict(
                "id" to Bencode.bytes(nodeId),
                "implied_port" to Bencode.int(1),
                "info_hash" to Bencode.bytes(MESH_INFO_HASH),
                "port" to Bencode.int(port.toLong()),
                "token" to Bencode.bytes(token),
            ),
        )
        sendRaw(Bencode.encode(msg), target)
    }

    private fun handleDhtPacket(data: ByteArray, len: Int, sender: InetSocketAddress) {
        val root = Bencode.decode(data, len) as? BVal.DictVal ?: return
        val y = root.str("y") ?: return
        when (y) {
            "r" -> {
                val r = root.dict("r") ?: return
                dhtNodes[sender] = System.currentTimeMillis()
                r.bytes("token")?.let { token ->
                    sendDhtAnnouncePeer(sender, token)
                }
                r.list("values")?.forEach { v ->
                    val compact = (v as? BVal.Bytes)?.value ?: return@forEach
                    parseCompactPeer(compact)?.let(::probeCandidatePeer)
                }
                r.bytes("nodes")?.let { nodesBytes ->
                    var i = 0
                    while (i + 26 <= nodesBytes.size && dhtNodes.size < MAX_DHT_NODES) {
                        val nid = nodesBytes.copyOfRange(i, i + 20)
                        val peerAddr = parseCompactPeer(nodesBytes.copyOfRange(i + 20, i + 26))
                        if (peerAddr != null && !dhtNodes.containsKey(peerAddr)) {
                            dhtNodes[peerAddr] = System.currentTimeMillis()
                            dhtNodeIds[peerAddr] = nid
                            sendDhtGetPeers(peerAddr)
                        }
                        i += 26
                    }
                }
                updateStatus()
            }
            "q" -> {
                val tx = root.bytes("t") ?: return
                val q = root.str("q") ?: return
                if (q == "ping") {
                    val reply = Bencode.dict(
                        "t" to Bencode.bytes(tx),
                        "y" to Bencode.str("r"),
                        "r" to Bencode.dict("id" to Bencode.bytes(nodeId)),
                    )
                    sendRaw(Bencode.encode(reply), sender)
                }
            }
        }
    }

    /**
     * Probes an unverified candidate address discovered via DHT, LSD, or PEX with a
     * 3-packet UDP hole-punch burst (`0ms`, `250ms`, `800ms`) so NAT routers open outbound
     * pinholes cleanly without any central STUN/relay server.
     * Candidates are NEVER counted as active TorTube peers until they reply with a valid
     * TTv1 frame carrying a distinct remote `peerId`.
     */
    private fun probeCandidatePeer(peer: InetSocketAddress) {
        if (peer.port !in 1..65535) return
        val now = System.currentTimeMillis()
        val lastProbed = candidatePeers[peer]
        if (lastProbed != null && now - lastProbed < CANDIDATE_PROBE_COOLDOWN_MS) return
        candidatePeers[peer] = now
        sendHello(peer)
        scope.launch {
            delay(250)
            if (verifiedPeers.values.none { it.address == peer }) sendHello(peer)
            delay(550)
            if (verifiedPeers.values.none { it.address == peer }) {
                sendHello(peer)
                // Also try TCP fallback in case UDP is blocked by mobile carrier / firewall
                sendTcpFrame(buildHelloJson(), peer)
            }
        }
    }

    private fun sendPexTo(target: InetSocketAddress, excludePeerId: String) {
        val peers = verifiedPeers.values
            .filter { !it.peerId.equals(excludePeerId, ignoreCase = true) && it.address != target }
            .take(8)
        if (peers.isEmpty()) return
        val listStr = peers.mapNotNull { vp ->
            val ip = vp.address.address?.hostAddress ?: return@mapNotNull null
            "$ip:${vp.address.port}"
        }.joinToString(",")
        if (listStr.isBlank()) return
        val pex = buildJsonObject {
            put("t", "pex")
            put("p", selfPeerId)
            put("ps", listStr)
        }.toString()
        sendMeshFrame(pex, target)
        // Also send pure-P2P hole-punch hints to up to 3 existing peers so both sides punch simultaneously
        val targetIp = target.address?.hostAddress ?: return
        val targetSpec = "$targetIp:${target.port}"
        peers.take(3).forEach { vp ->
            val punch = buildJsonObject {
                put("t", "punch")
                put("p", selfPeerId)
                put("ep", targetSpec)
            }.toString()
            sendMeshFrame(punch, vp.address)
        }
    }

    private fun isPeerCardRateAllowed(remotePeerId: String): Boolean {
        val now = System.currentTimeMillis()
        val prev = peerCardRate[remotePeerId]
        if (prev == null || now - prev.first > 60_000L) {
            peerCardRate[remotePeerId] = now to 1
            return true
        }
        if (prev.second >= MAX_CARDS_PER_PEER_PER_MIN) return false
        peerCardRate[remotePeerId] = prev.first to (prev.second + 1)
        return true
    }

    private fun parseEndpointString(spec: String): InetSocketAddress? {
        val idx = spec.lastIndexOf(':')
        if (idx <= 0) return null
        val rawHost = spec.substring(0, idx).trim()
        val host = rawHost.removePrefix("[").removeSuffix("]")
        val port = spec.substring(idx + 1).trim().toIntOrNull() ?: return null
        if (host.isBlank() || port !in 1..65535) return null
        // Reject arbitrary hostnames before InetAddress.getByName() so untrusted peers cannot
        // stall the UDP receive loop with blocking DNS lookups.
        val isIpLiteral = host.all { it in '0'..'9' || it == '.' || it == ':' || it in 'a'..'f' || it in 'A'..'F' }
        if (!isIpLiteral) return null
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress) return null
        return InetSocketAddress(addr, port)
    }

    private fun buildHelloJson(): String = buildJsonObject {
        put("t", "hello")
        put("p", selfPeerId)
        put("c", catalogDb.count())
        if (btListenPort in 1..65535) put("bt", btListenPort)
        if (tcpListenPort in 1..65535) put("tp", tcpListenPort)
    }.toString()

    private fun sendHello(target: InetSocketAddress) {
        sendMeshFrame(buildHelloJson(), target)
    }

    private fun sendAck(target: InetSocketAddress) {
        val ack = buildJsonObject {
            put("t", "ack")
            put("p", selfPeerId)
            put("c", catalogDb.count())
            if (btListenPort in 1..65535) put("bt", btListenPort)
            if (tcpListenPort in 1..65535) put("tp", tcpListenPort)
        }.toString()
        sendMeshFrame(ack, target)
    }

    private fun sendKeepalivePing(target: InetSocketAddress) {
        val ping = buildJsonObject {
            put("t", "ping")
            put("p", selfPeerId)
            if (btListenPort in 1..65535) put("bt", btListenPort)
            if (tcpListenPort in 1..65535) put("tp", tcpListenPort)
        }.toString()
        sendMeshFrame(ping, target)
    }

    private fun pingVerifiedPeers() {
        val now = System.currentTimeMillis()
        helloGossipAt.entries.removeIf { now - it.value > 180_000L }
        for (vp in verifiedPeers.values) {
            if (vp.address.isUnresolved) continue
            // Skip UDP keepalives for peers that already have an open WebRTC DataChannel
            if (rtcTransport.isPeerOpen(vp.peerId)) continue
            sendKeepalivePing(vp.address)
        }
    }

    private fun markPeerVerified(
        remotePeerId: String,
        sender: InetSocketAddress,
        btPort: Int = 0,
        tcpPort: Int = 0,
    ): Boolean {
        val existing = verifiedPeers[remotePeerId]
        val wasNew = existing == null
        verifiedPeers[remotePeerId] = VerifiedPeer(
            peerId = remotePeerId,
            address = sender,
            lastSeenMs = System.currentTimeMillis(),
            btPort = if (btPort in 1..65535) btPort else (existing?.btPort ?: 0),
            tcpPort = if (tcpPort in 1..65535) tcpPort else (existing?.tcpPort ?: 0),
        )
        return wasNew
    }

    private fun handleMeshFrame(body: String, sender: InetSocketAddress) {
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return
        val msgType = obj["t"]?.jsonPrimitive?.content
        if (msgType == "sreq") {
            val peerHint = obj["p"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (peerHint.equals(selfPeerId, ignoreCase = true)) return
            handleSearchRequest(obj, peerHint, SearchOrigin.Udp(sender))
            return
        }
        val remotePeerId = obj["p"]?.jsonPrimitive?.content?.trim().orEmpty()
        // Ignore malformed packets or our own loopback/hairpinned packets
        if (remotePeerId.length < 8 || remotePeerId.equals(selfPeerId, ignoreCase = true)) return
        if (msgType == "bye") {
            val existing = verifiedPeers[remotePeerId]
            if (existing != null && !existing.address.isUnresolved && existing.address.address != sender.address) {
                return
            }
            removeRemotePeer(remotePeerId)
            return
        }
        val remoteBtPort = obj["bt"]?.jsonPrimitive?.intOrNull ?: 0
        val remoteTcpPort = obj["tp"]?.jsonPrimitive?.intOrNull ?: 0
        val isNewPeer = markPeerVerified(remotePeerId, sender, remoteBtPort, remoteTcpPort)

        when (msgType) {
            "ping" -> {
                // Lightweight keepalive: markPeerVerified already refreshed lastSeenMs; no burst reply.
            }
            "hello" -> {
                sendAck(sender)
                val now = System.currentTimeMillis()
                val prevGossip = helloGossipAt[remotePeerId] ?: 0L
                if (now - prevGossip >= 60_000L) {
                    helloGossipAt[remotePeerId] = now
                    sendPexTo(sender, remotePeerId)
                    if (_sharingEnabled.value && !playbackBuffering.get()) gossipTopCardsTo(sender)
                }
            }
            "more" -> {
                if (!_sharingEnabled.value) return
                val now = System.currentTimeMillis()
                val prev = peerMoreServeAt[remotePeerId] ?: 0L
                if (now - prev < 4_000L) return
                peerMoreServeAt[remotePeerId] = now
                val count = (obj["n"]?.jsonPrimitive?.intOrNull ?: 40).coerceIn(12, 60)
                val selected = pickDiverseGossipCards(count)
                scope.launch {
                    for (card in selected) {
                        sendMeshFrame(buildCardJson(card, type = "card").toString(), sender)
                        delay(15)
                    }
                }
            }
            "ack" -> {
                if (isNewPeer) {
                    sendPexTo(sender, remotePeerId)
                    if (_sharingEnabled.value) gossipTopCardsTo(sender)
                }
            }
            "pex" -> {
                val ps = obj["ps"]?.jsonPrimitive?.content.orEmpty()
                ps.split(',').take(8).forEach { spec ->
                    parseEndpointString(spec)?.let(::probeCandidatePeer)
                }
            }
            "punch" -> {
                val ep = obj["ep"]?.jsonPrimitive?.content.orEmpty()
                parseEndpointString(ep)?.let(::probeCandidatePeer)
            }
            "card" -> {
                if (!isPeerCardRateAllowed(remotePeerId)) return
                val card = parseCardJson(obj) ?: return
                if (isBlocked(card.infoHash)) return
                if ((BuildConfig.PERSONAL && MediaMetadataParser.isNsfw(card.title)) || !MediaMetadataParser.isLikelyVideo(card.title)) return
                val hCount = recordHolder(card.infoHash, remotePeerId, System.currentTimeMillis())
                val advertisedPieces = obj["sp"]?.jsonPrimitive?.content
                    ?.split(',')
                    ?.mapNotNull { it.trim().toIntOrNull() }
                    .orEmpty()
                if (advertisedPieces.isNotEmpty() && !sender.isUnresolved) {
                    val peerMap = remotePinnedIndex.computeIfAbsent(card.infoHash) { ConcurrentHashMap() }
                    peerMap[sender] = advertisedPieces
                    if (peerMap.size > 16) {
                        peerMap.keys.firstOrNull()?.let { peerMap.remove(it) }
                    }
                }
                mergeRemoteCard(
                    card.copy(
                        holdersCount = maxOf(card.holdersCount, hCount),
                        pinnedPiecesCount = maxOf(card.pinnedPiecesCount, advertisedPieces.size),
                    ),
                    sender,
                )
            }
            "pulse" -> {
                val ih = obj["ih"]?.jsonPrimitive?.content ?: return
                val count = recordWatcher(ih, remotePeerId, System.currentTimeMillis())
                if (catalogDb.updateWatchers(ih, count)) {
                    emitCards()
                }
            }
            "stop" -> {
                val ih = obj["ih"]?.jsonPrimitive?.content?.lowercase(Locale.US) ?: return
                val map = watchers[ih]
                map?.remove(remotePeerId)
                val remaining = map?.size ?: 0
                if (catalogDb.updateWatchers(ih, remaining)) {
                    emitCards()
                }
            }
            "bye" -> {
                removeRemotePeer(remotePeerId)
            }
            "treq" -> return
            "tchk" -> return
            "preq" -> {
                if (!_sharingEnabled.value) return
                val ih = obj["ih"]?.jsonPrimitive?.content?.lowercase(Locale.US) ?: return
                val pieceIdx = obj["pi"]?.jsonPrimitive?.intOrNull ?: return
                val startChunk = (obj["i"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0)
                val count = (obj["n"]?.jsonPrimitive?.intOrNull ?: 8).coerceIn(1, 12)
                scope.launch { servePinnedPieceChunks(ih, pieceIdx, startChunk, count, sender) }
            }
            "pchk" -> {
                val ih = obj["ih"]?.jsonPrimitive?.content?.lowercase(Locale.US) ?: return
                val pieceIdx = obj["pi"]?.jsonPrimitive?.intOrNull ?: return
                val idx = obj["i"]?.jsonPrimitive?.intOrNull ?: return
                val tot = obj["tot"]?.jsonPrimitive?.intOrNull ?: return
                val dataB64 = obj["d"]?.jsonPrimitive?.content ?: return
                if (tot !in 1..MAX_PIECE_CHUNKS || idx !in 0 until tot) return
                val chunkBytes = runCatching { Base64.decode(dataB64, Base64.DEFAULT) }.getOrNull() ?: return
                handleIncomingPieceChunk(ih, pieceIdx, idx, tot, chunkBytes, sender)
            }
            "sreq" -> {
                handleSearchRequest(obj, remotePeerId, SearchOrigin.Udp(sender))
            }
            "sres" -> {
                handleSearchResponse(obj, remotePeerId, sender)
            }
        }
        updateStatus()
    }

    private fun requestPinnedPiecesFromPeers(infoHash: String) {
        val peerMap = remotePinnedIndex[infoHash] ?: return
        if (peerMap.isEmpty()) return
        val local = relayStore.pinnedPieceIndices(infoHash).toSet()
        // Build piece -> list of peers holding that piece so we can pull different pieces
        // from multiple peers in parallel (true multi-peer swarming for head & tail chunks!)
        val pieceHolders = LinkedHashMap<Int, MutableList<InetSocketAddress>>()
        for ((peer, indices) in peerMap) {
            if (peer.isUnresolved) continue
            for (idx in indices) {
                if (idx !in local) {
                    pieceHolders.getOrPut(idx) { ArrayList() }.add(peer)
                }
            }
        }
        if (pieceHolders.isEmpty()) return
        val entries = pieceHolders.entries.take(3).toList()
        for ((i, entry) in entries.withIndex()) {
            val pieceIdx = entry.key
            val key = "$infoHash:$pieceIdx"
            if (pieceDownloads.containsKey(key)) continue
            val chosenPeer = entry.value[i % entry.value.size]
            val req = buildJsonObject {
                put("t", "preq")
                put("p", selfPeerId)
                put("ih", infoHash)
                put("pi", pieceIdx)
                put("i", 0)
                put("n", PIECE_WINDOW_CHUNKS)
            }.toString()
            sendMeshFrame(req, chosenPeer)
        }
    }

    private fun servePinnedPieceChunks(
        ih: String,
        pieceIdx: Int,
        startChunk: Int,
        count: Int,
        target: InetSocketAddress,
    ) {
        val bytes = relayStore.readPinnedPiece(ih, pieceIdx) ?: return
        val totalChunks = (bytes.size + PIECE_CHUNK_BYTES - 1) / PIECE_CHUNK_BYTES
        if (totalChunks !in 1..MAX_PIECE_CHUNKS) return
        val end = (startChunk + count).coerceAtMost(totalChunks)
        for (i in startChunk until end) {
            val offset = i * PIECE_CHUNK_BYTES
            val len = (bytes.size - offset).coerceAtMost(PIECE_CHUNK_BYTES)
            if (len <= 0) break
            val slice = bytes.copyOfRange(offset, offset + len)
            val frame = buildJsonObject {
                put("t", "pchk")
                put("p", selfPeerId)
                put("ih", ih)
                put("pi", pieceIdx)
                put("i", i)
                put("tot", totalChunks)
                put("d", Base64.encodeToString(slice, Base64.NO_WRAP))
            }.toString()
            sendMeshFrame(frame, target)
        }
    }

    private fun handleIncomingPieceChunk(
        ih: String,
        pieceIdx: Int,
        idx: Int,
        totalChunks: Int,
        chunkBytes: ByteArray,
        sender: InetSocketAddress,
    ) {
        val key = "$ih:$pieceIdx"
        val session = pieceDownloads.computeIfAbsent(key) {
            PieceDownloadSession(ih, pieceIdx, totalChunks, sender)
        }
        if (session.totalChunks != totalChunks || idx !in session.chunks.indices) return
        session.chunks[idx] = chunkBytes

        if (session.isComplete()) {
            pieceDownloads.remove(key)
            val fullBytes = session.assemble()
            if (relayStore.savePinnedPiece(ih, pieceIdx, fullBytes)) {
                enforceRelayBudget()
                val pinned = relayStore.pinnedPieceIndices(ih).size
                catalogDb.get(ih)?.let { existing ->
                    catalogDb.updatePinnedPieces(ih, maxOf(existing.pinnedPiecesCount, pinned))
                }
                emitCards()
                updateStatus()
            }
        } else {
            val now = System.currentTimeMillis()
            if (session.receivedCount() % PIECE_WINDOW_CHUNKS == 0 || now - session.lastRequestedAtMs > 1_000L) {
                session.lastRequestedAtMs = now
                scope.launch { requestNextPieceChunks(session) }
            }
        }
    }

    private fun requestNextPieceChunks(session: PieceDownloadSession) {
        val missing = session.missingIndices(PIECE_WINDOW_CHUNKS)
        if (missing.isEmpty()) return
        val start = missing.first()
        var runLen = 1
        while (runLen < missing.size && missing[runLen] == start + runLen) {
            runLen++
        }
        val req = buildJsonObject {
            put("t", "preq")
            put("p", selfPeerId)
            put("ih", session.infoHash)
            put("pi", session.pieceIndex)
            put("i", start)
            put("n", runLen)
        }.toString()
        sendMeshFrame(req, session.sourcePeer)
    }

    private fun serveThumbChunks(ih: String, startIdx: Int, count: Int, target: InetSocketAddress) {
        val bytes = relayStore.readThumbBytes(ih) ?: return
        val totalChunks = (bytes.size + THUMB_CHUNK_BYTES - 1) / THUMB_CHUNK_BYTES
        if (totalChunks !in 1..MAX_THUMB_CHUNKS) return
        val end = (startIdx + count).coerceAtMost(totalChunks)
        for (i in startIdx until end) {
            val offset = i * THUMB_CHUNK_BYTES
            val len = (bytes.size - offset).coerceAtMost(THUMB_CHUNK_BYTES)
            if (len <= 0) break
            val slice = bytes.copyOfRange(offset, offset + len)
            val frame = buildJsonObject {
                put("t", "tchk")
                put("p", selfPeerId)
                put("ih", ih)
                put("i", i)
                put("tot", totalChunks)
                put("d", Base64.encodeToString(slice, Base64.NO_WRAP))
            }.toString()
            sendMeshFrame(frame, target)
        }
    }

    private fun handleIncomingThumbChunk(
        ih: String,
        idx: Int,
        totalChunks: Int,
        chunkBytes: ByteArray,
        sender: InetSocketAddress,
    ) {
        if (relayStore.hasThumb(ih)) {
            thumbDownloads.remove(ih)
            return
        }
        val session = thumbDownloads.computeIfAbsent(ih) {
            ThumbDownloadSession(ih, totalChunks, sender)
        }
        if (session.totalChunks != totalChunks || idx !in session.chunks.indices) return
        session.chunks[idx] = chunkBytes

        if (session.isComplete()) {
            thumbDownloads.remove(ih)
            val fullBytes = session.assemble()
            // Verify it actually decodes cleanly before caching & relaying
            if (ProgressiveJxlThumb.decodeBytes(fullBytes) != null && relayStore.saveThumb(ih, fullBytes)) {
                clearProgressiveState(ih)
                relayStore.loadBitmap(ih)
                onHighResThumbCached(ih, fullBytes.size)
            }
        } else {
            tryDecodeProgressivePrefix(ih, session.chunks, session.totalChunks)
            val now = System.currentTimeMillis()
            if (session.receivedCount() % THUMB_WINDOW_CHUNKS == 0 || now - session.lastRequestedAtMs > 1_200L) {
                session.lastRequestedAtMs = now
                scope.launch { requestNextThumbChunks(session) }
            }
        }
    }

    private fun requestNextThumbChunks(session: ThumbDownloadSession) {
        val missing = session.missingIndices(THUMB_WINDOW_CHUNKS)
        if (missing.isEmpty()) return
        val start = missing.first()
        var runLen = 1
        while (runLen < missing.size && missing[runLen] == start + runLen) {
            runLen++
        }
        val req = buildJsonObject {
            put("t", "treq")
            put("p", selfPeerId)
            put("ih", session.infoHash)
            put("i", start)
            put("n", runLen)
        }.toString()
        sendMeshFrame(req, session.sourcePeer)
    }

    private fun retryPendingThumbDownloads() {
        val now = System.currentTimeMillis()
        for ((ih, session) in thumbDownloads) {
            if (now - session.startedAtMs > 45_000L) {
                thumbDownloads.remove(ih)
            } else if (now - session.lastRequestedAtMs > 4_000L) {
                session.lastRequestedAtMs = now
                requestNextThumbChunks(session)
            }
        }
        // Retry only in-flight progressive JXL downloads requested on-scroll (never eagerly mirror whole catalog)
        if (wssSignaler.connectedRelayCount() > 0 && wssThumbBuffers.isNotEmpty()) {
            for (ih in wssThumbBuffers.keys.take(4)) {
                if (!relayStore.hasThumb(ih)) {
                    requestHighResThumbViaWss(ih)
                } else {
                    wssThumbBuffers.remove(ih)
                }
            }
        }
    }

    /**
     * Called whenever this device finishes caching a remote video's progressive JPEG XL thumbnail
     * into the 100 MB Relay Store (via TCP, UDP, or WSS). Marks this device as a live relay holder,
     * enforces the 100 MB storage cap, and immediately re-broadcasts the card to the internet so
     * other peers can fetch the magnet & thumbnail directly from us too (viral P2P resilience).
     */
    private fun onHighResThumbCached(ih: String, bytesSize: Int) {
        val now = System.currentTimeMillis()
        recordHolder(ih, selfPeerId, now)
        val updated = catalogDb.get(ih)?.let { cur ->
            val liveH = computeLiveHoldersCount(ih, cur)
            cur.copy(
                hasHighResThumb = true,
                hdThumbBytes = bytesSize,
                holdersCount = liveH,
            ).also { catalogDb.upsert(it) }
        }
        enforceRelayBudget()
        emitCards()
        updateStatus()
        if (_sharingEnabled.value && !presencePaused && updated != null) {
            scope.launch {
                val frame = buildCardJson(updated, type = "card").toString()
                broadcastMeshFrame(frame)
                wssSignaler.announcePayloads(buildWssAnnouncePayloads())
            }
        }
    }

    private fun computeLiveHoldersCount(infoHash: String, existing: MeshVideoCard? = catalogDb.get(infoHash)): Int {
        val remoteLive = holders[infoHash]?.keys?.count { pid ->
            pid != selfPeerId && pid != nodeIdHex && verifiedPeers.containsKey(pid)
        } ?: 0
        val selfHas = _sharingEnabled.value && (existing?.isLocal == true || relayStore.hasThumb(infoHash))
        return remoteLive + if (selfHas) 1 else 0
    }

    private fun removeRemotePeer(remotePeerId: String) {
        activeDeltaSenders.remove(remotePeerId)?.cancel()
        bloomCapablePeers.remove(remotePeerId)
        lastRemoteDigest.remove(remotePeerId)
        releaseSyncPullLock(remotePeerId)
        rtcTransport.closePeer(remotePeerId)
        val removed = verifiedPeers.remove(remotePeerId) != null
        var cardsChanged = false
        val touchedHashes = LinkedHashSet<String>()
        for ((ih, map) in watchers) {
            if (map.remove(remotePeerId) != null) touchedHashes.add(ih)
        }
        for ((ih, map) in holders) {
            if (map.remove(remotePeerId) != null) touchedHashes.add(ih)
        }
        for (ih in touchedHashes) {
            val card = catalogDb.get(ih) ?: continue
            val liveW = watchers[ih]?.size ?: 0
            val liveH = computeLiveHoldersCount(ih, card)
            if (catalogDb.updateWatchersAndHolders(ih, liveW, liveH)) {
                cardsChanged = true
            }
        }
        if (cardsChanged) emitCards()
        if (removed || cardsChanged) updateStatus()
    }

    private fun mergeRemoteCard(incoming: MeshVideoCard, sender: InetSocketAddress?) {
        val now = System.currentTimeMillis()
        val safeTs = if (incoming.updatedAtMs in 1L..now) incoming.updatedAtMs else now
        val safeSeeders = incoming.seedersCount.coerceIn(0, MeshDeltaCodec.MAX_REMOTE_SEEDERS)
        val existing = catalogDb.get(incoming.infoHash)
        val hasLocalHd = relayStore.hasThumb(incoming.infoHash)
        // Live watcher & holder counts come strictly from live peers (never stale gossip maxOf)
        val liveWatchers = watchers[incoming.infoHash]?.size ?: 0
        val liveHolders = computeLiveHoldersCount(incoming.infoHash, existing ?: incoming)
        val merged = if (existing == null) {
            incoming.copy(
                hasHighResThumb = hasLocalHd,
                watchersCount = liveWatchers,
                holdersCount = liveHolders.coerceAtLeast(1),
                seedersCount = safeSeeders,
                updatedAtMs = safeTs,
            )
        } else {
            existing.copy(
                title = existing.title.ifBlank { incoming.title },
                thumbBase64 = existing.thumbBase64 ?: incoming.thumbBase64,
                hasHighResThumb = hasLocalHd,
                hdThumbBytes = maxOf(existing.hdThumbBytes, incoming.hdThumbBytes),
                codec = existing.codec ?: incoming.codec,
                resolution = existing.resolution ?: incoming.resolution,
                isHdr = existing.isHdr || incoming.isHdr,
                audioLanguages = (existing.audioLanguages + incoming.audioLanguages).distinct().take(6),
                hasSubtitles = existing.hasSubtitles || incoming.hasSubtitles,
                watchersCount = liveWatchers,
                holdersCount = liveHolders,
                seedersCount = maxOf(existing.seedersCount, safeSeeders),
                updatedAtMs = maxOf(existing.updatedAtMs, safeTs),
            )
        }
        if (existing != null && merged == existing) return
        catalogDb.upsert(merged)
        emitCards()
        // Budget enforcement runs in the 10s periodic loop & post-delta-sync (avoiding per-card disk scans).
    }

    /**
     * Picks a balanced gossip mix directly from SQLite: half top-trending/live cards +
     * half rotating diverse slice across the entire on-disk catalog (zero full-table RAM copy).
     */
    private fun pickDiverseGossipCards(limit: Int): List<MeshVideoCard> {
        val total = catalogDb.count()
        if (total <= 0) return emptyList()
        val hotCount = (limit / 2).coerceAtLeast(2)
        val picked = LinkedHashMap<String, MeshVideoCard>(limit)
        for (c in catalogDb.getHotCards(hotCount * 2)) {
            if (isBlocked(c.infoHash)) continue
            if (BuildConfig.PERSONAL && MediaMetadataParser.isNsfw(c.title)) continue
            picked[c.infoHash] = c
            if (picked.size >= hotCount) break
        }
        val need = (limit - picked.size).coerceAtLeast(0)
        if (need > 0) {
            val start = (gossipDiverseCursor.getAndAdd(need) and 0x7fffffff) % total
            for (c in catalogDb.getRotatingSlice(start, need * 2)) {
                if (c.infoHash in picked || isBlocked(c.infoHash)) continue
                if (BuildConfig.PERSONAL && MediaMetadataParser.isNsfw(c.title)) continue
                picked[c.infoHash] = c
                if (picked.size >= limit) break
            }
        }
        return picked.values.toList()
    }

    private fun gossipTopCards() {
        // Only UDP-gossip to peers that have a real UDP address AND do NOT already have an open
        // WebRTC DataChannel (WebRTC peers use zero-duplicate Digest + Bloom delta sync).
        val peers = verifiedPeers.values
            .filter { !it.address.isUnresolved && !rtcTransport.isPeerOpen(it.peerId) }
            .map { it.address }
            .take(16)
        if (peers.isEmpty()) return
        val selected = pickDiverseGossipCards(36)
        scope.launch {
            for (card in selected) {
                val frame = buildCardJson(card, type = "card").toString()
                for (peer in peers) {
                    sendMeshFrame(frame, peer)
                }
                delay(15)
            }
        }
    }

    private fun gossipTopCardsTo(peer: InetSocketAddress) {
        val selected = pickDiverseGossipCards(40)
        scope.launch {
            for (card in selected) {
                sendMeshFrame(buildCardJson(card, type = "card").toString(), peer)
                delay(15)
            }
        }
    }

    private fun broadcastMeshFrame(payload: String) {
        // 1. Direct encrypted WebRTC DataChannels (fastest, zero relay load, scales globally)
        rtcTransport.broadcastText(payload)
        // 2. Direct UDP peers (LAN / open NAT)
        val peers = verifiedPeers.values.map { it.address }.take(20)
        for (peer in peers) {
            sendMeshFrame(payload, peer)
        }
        // 3. Port-443 WSS signaling relays for peers whose WebRTC DataChannel isn't open yet
        wssSignaler.broadcastFrame(payload)
    }

    private val wssCursor = AtomicInteger(0)

    private fun buildWssBundleJson(items: List<JsonObject>): String =
        buildJsonObject {
            put("t", "bundle")
            put("p", selfPeerId)
            put("bt", btListenPort)
            put("tp", tcpListenPort)
            put(
                "items",
                buildJsonArray {
                    items.forEach { add(it) }
                },
            )
        }.toString()

    /**
     * Packs up to [maxBundles] <= 11 KB WSS "bundle" frames from [cards], fitting up to 5 cards
     * per bundle so every WebSocket announce stays strictly under 14 KB (zero 1009 disconnects
     * on tracker.webtorrent.dev) while still streaming the full catalog in fast paced waves.
     */
    private fun packCardsIntoWssBundles(
        cards: List<MeshVideoCard>,
        maxBundles: Int = 12,
        maxPerBundle: Int = 5,
    ): List<String> {
        if (cards.isEmpty()) return emptyList()
        val bundles = ArrayList<String>(maxBundles)
        val batch = ArrayList<JsonObject>(maxPerBundle)
        var batchBytes = 96
        for (card in cards) {
            val cardObj = buildCardJson(card, type = "card")
            val sz = cardObj.toString().length
            if (batch.isNotEmpty() && (batchBytes + sz > 11_000 || batch.size >= maxPerBundle)) {
                bundles.add(buildWssBundleJson(batch.toList()))
                if (bundles.size >= maxBundles) return bundles
                batch.clear()
                batchBytes = 96
            }
            batch.add(cardObj)
            batchBytes += sz + 2
        }
        if (batch.isNotEmpty() && bundles.size < maxBundles) {
            bundles.add(buildWssBundleJson(batch.toList()))
        }
        return bundles
    }

    /**
     * Picks the next rotating slice of eligible catalog cards for WSS `offers[0]`.
     * Always rotates through the ENTIRE catalog (both locally played AND cached P2P videos)
     * so 2-peer CGNAT swarms never get stuck repeating only the top 3 cards.
     */
    private fun pickWssRotatingCards(limit: Int): List<MeshVideoCard> {
        val total = catalogDb.count()
        if (total <= 0) return emptyList()
        val picked = LinkedHashMap<String, MeshVideoCard>(limit)
        // Include 1 top live card only if someone is actively watching it,
        // and fill the rest with a rotating slice across the ENTIRE SQLite catalog.
        val topLive = catalogDb.getHotCards(4).firstOrNull {
            it.watchersCount > 0 && !isBlocked(it.infoHash) && (!BuildConfig.PERSONAL || !MediaMetadataParser.isNsfw(it.title))
        }
        if (topLive != null) picked[topLive.infoHash] = topLive
        val need = (limit - picked.size).coerceAtLeast(1)
        val start = (wssCursor.getAndAdd(need) and 0x7fffffff) % total
        for (c in catalogDb.getRotatingSlice(start, need * 2)) {
            if (c.infoHash in picked || isBlocked(c.infoHash)) continue
            if (BuildConfig.PERSONAL && MediaMetadataParser.isNsfw(c.title)) continue
            picked[c.infoHash] = c
            if (picked.size >= limit) break
        }
        return picked.values.toList()
    }

    private fun buildWssAnnouncePayloads(): List<String> {
        if (!_sharingEnabled.value) return listOf(buildHelloJson())
        val selected = pickWssRotatingCards(10)
        if (selected.isEmpty()) return listOf(buildHelloJson())
        val bundles = packCardsIntoWssBundles(selected, maxBundles = 2, maxPerBundle = 5)
        if (bundles.isEmpty()) return listOf(buildHelloJson())
        // Single <= 11 KB bundle per announce keeps every WSS relay (incl. tracker.webtorrent.dev) 100% stable
        return listOf(bundles.first())
    }

    /** Handles a JSON mesh frame received directly over an encrypted P2P WebRTC DataChannel. */
    private fun handleDirectRtcFrame(remotePeerId: String, body: String) {
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return
        val msgType = obj["t"]?.jsonPrimitive?.content ?: return
        if (msgType == "bye") {
            removeRemotePeer(remotePeerId)
            return
        }
        val syntheticAddr = verifiedPeers[remotePeerId]?.address
            ?: InetSocketAddress.createUnresolved("webrtc", 0)
        markPeerVerified(
            remotePeerId = remotePeerId,
            sender = syntheticAddr,
            btPort = obj["bt"]?.jsonPrimitive?.intOrNull ?: 0,
            tcpPort = obj["tp"]?.jsonPrimitive?.intOrNull ?: 0,
        )
        when (msgType) {
            "more" -> {
                if (!_sharingEnabled.value) return
                val now = System.currentTimeMillis()
                val prev = peerMoreServeAt[remotePeerId] ?: 0L
                if (now - prev < 4_000L) return
                peerMoreServeAt[remotePeerId] = now
                val picked = pickWssRotatingCards(60)
                scope.launch {
                    for (card in picked) {
                        if (!rtcTransport.isPeerOpen(remotePeerId)) break
                        rtcTransport.sendText(remotePeerId, buildCardJson(card, type = "card").toString())
                        delay(10)
                    }
                }
            }
            "sreq" -> {
                handleSearchRequest(obj, remotePeerId, SearchOrigin.Rtc(remotePeerId))
            }
            "sres" -> {
                handleSearchResponse(obj, remotePeerId, syntheticAddr)
            }
            "bundle" -> {
                val items = runCatching { obj["items"]?.jsonArray }.getOrNull() ?: return
                for (el in items) {
                    val itemObj = runCatching { el.jsonObject }.getOrNull() ?: continue
                    handleWssInnerObject("webrtc", itemObj, remotePeerId, syntheticAddr, null, null)
                }
            }
            else -> {
                handleWssInnerObject("webrtc", obj, remotePeerId, syntheticAddr, null, null)
            }
        }
        updateStatus()
    }

    private fun handleWssMeshFrame(
        relayUrl: String,
        body: String,
        fromWssPeerId: String? = null,
        offerId: String? = null,
        roomInfoHash: String? = null,
    ) {
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return
        val msgType = obj["t"]?.jsonPrimitive?.content
        if (msgType == "sreq") {
            val peerHint = obj["p"]?.jsonPrimitive?.content?.trim().orEmpty()
            if (peerHint.equals(selfPeerId, ignoreCase = true)) return
            handleSearchRequest(obj, peerHint, SearchOrigin.Wss(relayUrl, fromWssPeerId, offerId))
            return
        }
        val remotePeerId = obj["p"]?.jsonPrimitive?.content?.trim().orEmpty()
        if (remotePeerId.length < 8 || remotePeerId.equals(selfPeerId, ignoreCase = true)) return
        if (msgType == "bye") {
            val expectedPrefix = fromWssPeerId
                ?.takeIf { it.startsWith("-TT1000-") }
                ?.removePrefix("-TT1000-")
            if (expectedPrefix != null && !remotePeerId.startsWith(expectedPrefix, ignoreCase = true)) {
                return
            }
            removeRemotePeer(remotePeerId)
            return
        }
        val isNewPeer = !verifiedPeers.containsKey(remotePeerId)
        // Record peer via WSS even if direct UDP/TCP isn't open yet
        val syntheticAddr = verifiedPeers[remotePeerId]?.address
            ?: InetSocketAddress.createUnresolved(relayUrl.substringAfter("://").substringBefore("/"), 443)
        markPeerVerified(
            remotePeerId = remotePeerId,
            sender = syntheticAddr,
            btPort = obj["bt"]?.jsonPrimitive?.intOrNull ?: 0,
            tcpPort = obj["tp"]?.jsonPrimitive?.intOrNull ?: 0,
        )
        // Upgrade this cross-network peer to a direct encrypted WebRTC DataChannel (zero WSS load!)
        if (!presencePaused && !rtcTransport.isPeerOpen(remotePeerId)) {
            rtcTransport.maybeConnect(remotePeerId)
        }
        // Instant bidirectional cross-network sync over WSS ONLY when WebRTC is NOT already open
        // (once WebRTC is open, Bloom + Zstd delta sync handles it with zero WSS duplicate blasts).
        if (!rtcTransport.isPeerOpen(remotePeerId) && (isNewPeer || msgType == "hello" || msgType == "bundle")) {
            val now = System.currentTimeMillis()
            val lastReply = wssLastReplyAt[remotePeerId] ?: 0L
            if (now - lastReply >= 15_000L) {
                wssLastReplyAt[remotePeerId] = now
                scope.launch {
                    val cards = if (_sharingEnabled.value) pickWssRotatingCards(60) else emptyList()
                    val bundles = packCardsIntoWssBundles(cards, maxBundles = 12, maxPerBundle = 5)
                    if (bundles.isEmpty()) {
                        val hello = buildHelloJson()
                        val sentDirect = fromWssPeerId != null &&
                            offerId != null &&
                            wssSignaler.sendDirectAnswer(relayUrl, fromWssPeerId, offerId, hello, roomInfoHash)
                        if (!sentDirect) {
                            wssSignaler.announcePayloads(listOf(hello))
                        }
                    } else {
                        val sentDirect = fromWssPeerId != null &&
                            offerId != null &&
                            wssSignaler.sendDirectAnswer(relayUrl, fromWssPeerId, offerId, bundles.first(), roomInfoHash)
                        if (!sentDirect) {
                            wssSignaler.announcePayloads(listOf(bundles.first()))
                        }
                        for (i in 1 until bundles.size) {
                            delay(350)
                            if (presencePaused || rtcTransport.isPeerOpen(remotePeerId)) break
                            wssSignaler.broadcastFrame(bundles[i], roomInfoHash)
                        }
                    }
                }
            }
        }
        if (msgType == "bundle") {
            val items = runCatching { obj["items"]?.jsonArray }.getOrNull() ?: return
            for (el in items) {
                val itemObj = runCatching { el.jsonObject }.getOrNull() ?: continue
                handleWssInnerObject(relayUrl, itemObj, remotePeerId, syntheticAddr, fromWssPeerId, offerId)
            }
            updateStatus()
            return
        }
        handleWssInnerObject(relayUrl, obj, remotePeerId, syntheticAddr, fromWssPeerId, offerId)
        updateStatus()
    }

    private fun handleWssInnerObject(
        relayUrl: String,
        obj: JsonObject,
        remotePeerId: String,
        syntheticAddr: InetSocketAddress,
        fromWssPeerId: String?,
        offerId: String?,
    ) {
        when (obj["t"]?.jsonPrimitive?.content) {
            "hello" -> {
                // Already recorded & replied above
            }
            "rtc_o" -> {
                val target = obj["to"]?.jsonPrimitive?.content.orEmpty()
                if (!target.equals(selfPeerId, ignoreCase = true)) return
                val sdp = obj["sdp"]?.jsonPrimitive?.content.orEmpty()
                if (sdp.isNotBlank()) {
                    rtcTransport.handleOffer(remotePeerId, sdp, relayUrl, fromWssPeerId, offerId)
                }
            }
            "rtc_a" -> {
                val target = obj["to"]?.jsonPrimitive?.content.orEmpty()
                if (!target.equals(selfPeerId, ignoreCase = true)) return
                val sdp = obj["sdp"]?.jsonPrimitive?.content.orEmpty()
                if (sdp.isNotBlank()) {
                    rtcTransport.handleAnswer(remotePeerId, sdp)
                }
            }
            "more" -> {
                if (!_sharingEnabled.value) return
                val now = System.currentTimeMillis()
                val prev = peerMoreServeAt[remotePeerId] ?: 0L
                if (now - prev < 4_000L) return
                peerMoreServeAt[remotePeerId] = now
                val picked = pickWssRotatingCards(48)
                if (picked.isEmpty()) return
                val bundles = packCardsIntoWssBundles(picked, maxBundles = 8, maxPerBundle = 6)
                scope.launch {
                    bundles.forEachIndexed { idx, b ->
                        if (presencePaused) return@launch
                        val sentDirect = idx == 0 &&
                            fromWssPeerId != null &&
                            offerId != null &&
                            wssSignaler.sendDirectAnswer(relayUrl, fromWssPeerId, offerId, b)
                        if (!sentDirect) {
                            wssSignaler.broadcastFrame(b)
                        }
                        if (idx < bundles.lastIndex) delay(350)
                    }
                }
            }
            "card" -> {
                if (!isPeerCardRateAllowed(remotePeerId)) return
                val card = parseCardJson(obj) ?: return
                if (isBlocked(card.infoHash)) return
                if ((BuildConfig.PERSONAL && MediaMetadataParser.isNsfw(card.title)) || !MediaMetadataParser.isLikelyVideo(card.title)) return
                val hCount = recordHolder(card.infoHash, remotePeerId, System.currentTimeMillis())
                mergeRemoteCard(card.copy(holdersCount = maxOf(card.holdersCount, hCount)), syntheticAddr)
            }
            "pulse" -> {
                val ih = obj["ih"]?.jsonPrimitive?.content ?: return
                val count = recordWatcher(ih, remotePeerId, System.currentTimeMillis())
                if (catalogDb.updateWatchers(ih, count)) {
                    emitCards()
                }
            }
            "stop" -> {
                val ih = obj["ih"]?.jsonPrimitive?.content?.lowercase(Locale.US) ?: return
                val map = watchers[ih]
                map?.remove(remotePeerId)
                val remaining = map?.size ?: 0
                if (catalogDb.updateWatchers(ih, remaining)) {
                    emitCards()
                }
            }
            "bye" -> {
                removeRemotePeer(remotePeerId)
            }
            "sreq" -> {
                handleSearchRequest(obj, remotePeerId, SearchOrigin.Wss(relayUrl, fromWssPeerId, offerId))
            }
            "sres" -> {
                handleSearchResponse(obj, remotePeerId, syntheticAddr)
            }
            "jtreq" -> {
                if (!BuildConfig.PERSONAL || !_sharingEnabled.value) return
                val ih = obj["ih"]?.jsonPrimitive?.content?.lowercase(Locale.US)?.takeIf { it.length == 40 } ?: return
                val now = System.currentTimeMillis()
                val lastServe = wssThumbServeAt[ih] ?: 0L
                if (now - lastServe < 5_000L) return
                val rawBytes = relayStore.readThumbBytes(ih) ?: return
                if (rawBytes.size !in 1..ProgressiveJxlThumb.MAX_HD_BYTES) return
                wssThumbServeAt[ih] = now
                // Pack 2 chunks (~7.2 KB binary = ~9.6 KB Base64) inside ONE "bundle" offer[0]
                // so 100% of progressive JXL chunks are delivered even in a 2-peer swarm.
                val chunkSize = WSS_THUMB_CHUNK_BYTES
                val total = (rawBytes.size + chunkSize - 1) / chunkSize
                if (total !in 1..WSS_MAX_THUMB_CHUNKS) return
                val requestedMissing = obj["m"]?.jsonPrimitive?.content
                    ?.split(",")
                    ?.mapNotNull { it.trim().toIntOrNull() }
                    ?.filter { it in 0 until total }
                    ?.distinct()
                    .orEmpty()
                val indicesToSend = if (requestedMissing.isNotEmpty()) requestedMissing else (0 until total).toList()
                scope.launch {
                    val batches = indicesToSend.chunked(2)
                    var sentFirstDirect = false
                    for (batch in batches) {
                        val items = batch.map { i ->
                            val start = i * chunkSize
                            val end = minOf(start + chunkSize, rawBytes.size)
                            val slice = rawBytes.copyOfRange(start, end)
                            buildJsonObject {
                                put("t", "jtres")
                                put("p", selfPeerId)
                                put("ih", ih)
                                put("i", i)
                                put("n", total)
                                put("d", Base64.encodeToString(slice, Base64.NO_WRAP))
                            }
                        }
                        val bundle = buildWssBundleJson(items)
                        if (!sentFirstDirect && fromWssPeerId != null && offerId != null) {
                            sentFirstDirect = true
                            wssSignaler.sendDirectAnswer(relayUrl, fromWssPeerId, offerId, bundle)
                        } else {
                            wssSignaler.broadcastFrame(bundle)
                        }
                        delay(280)
                    }
                }
            }
            "jtres" -> {
                if (!BuildConfig.PERSONAL) return
                val ih = obj["ih"]?.jsonPrimitive?.content?.lowercase(Locale.US)?.takeIf { it.length == 40 } ?: return
                if (relayStore.hasThumb(ih)) return
                val idx = obj["i"]?.jsonPrimitive?.intOrNull ?: return
                val total = obj["n"]?.jsonPrimitive?.intOrNull ?: return
                if (total !in 1..WSS_MAX_THUMB_CHUNKS || idx !in 0 until total) return
                val dataB64 = obj["d"]?.jsonPrimitive?.content ?: return
                val chunk = runCatching { Base64.decode(dataB64, Base64.DEFAULT) }.getOrNull() ?: return
                val buf = wssThumbBuffers.compute(ih) { _, existing ->
                    if (existing != null && existing.size == total) existing else arrayOfNulls(total)
                } ?: return
                buf[idx] = chunk
                if (buf.all { it != null }) {
                    wssThumbBuffers.remove(ih)
                    val totalLen = buf.sumOf { it?.size ?: 0 }
                    val assembled = ByteArray(totalLen)
                    var pos = 0
                    for (part in buf) {
                        if (part != null) {
                            System.arraycopy(part, 0, assembled, pos, part.size)
                            pos += part.size
                        }
                    }
                    if (ProgressiveJxlThumb.decodeBytes(assembled) != null && relayStore.saveThumb(ih, assembled)) {
                        clearProgressiveState(ih)
                        relayStore.loadBitmap(ih)
                        onHighResThumbCached(ih, assembled.size)
                    }
                } else {
                    tryDecodeProgressivePrefix(ih, buf, total)
                }
            }
        }
    }

    private fun requestHighResThumbViaWss(infoHash: String) {
        if (relayStore.hasThumb(infoHash)) return
        if (wssSignaler.connectedRelayCount() <= 0) return
        val now = System.currentTimeMillis()
        val lastReq = wssThumbReqAt[infoHash] ?: 0L
        if (now - lastReq < 8_000L) return
        wssThumbReqAt[infoHash] = now
        val missing = wssThumbBuffers[infoHash]?.let { buf ->
            buf.indices.filter { buf[it] == null }.take(16)
        }.orEmpty()
        val req = buildJsonObject {
            put("t", "jtreq")
            put("p", selfPeerId)
            put("ih", infoHash)
            if (missing.isNotEmpty()) {
                put("m", missing.joinToString(","))
            }
        }.toString()
        scope.launch { wssSignaler.broadcastFrame(req) }
    }

    private fun sendMeshFrame(payload: String, target: InetSocketAddress) {
        val body = payload.toByteArray(StandardCharsets.UTF_8)
        if (body.size > 11_000) return
        val frame = ByteArray(4 + body.size)
        System.arraycopy(MAGIC, 0, frame, 0, 4)
        System.arraycopy(body, 0, frame, 4, body.size)
        sendRaw(frame, target)
    }

    private fun sendRaw(bytes: ByteArray, target: InetSocketAddress) {
        if (target.isUnresolved) return
        runCatching {
            udpSocket?.send(DatagramPacket(bytes, bytes.size, target))
        }
    }

    private fun recordWatcher(infoHash: String, peerId: String, now: Long): Int {
        val map = watchers.computeIfAbsent(infoHash) { ConcurrentHashMap() }
        map[peerId] = now
        val cutoff = now - WATCHER_TTL_MS
        map.entries.removeIf { it.value < cutoff }
        return map.size
    }

    private fun recordHolder(infoHash: String, peerId: String, now: Long): Int {
        val map = holders.computeIfAbsent(infoHash) { ConcurrentHashMap() }
        map[peerId] = now
        val cutoff = now - HOLDER_TTL_MS
        map.entries.removeIf { it.value < cutoff }
        return map.size
    }

    private fun computeStorageFillPct(): Int {
        val budget = relayStore.budgetBytes().coerceAtLeast(1L)
        return ((relayStore.usedBytes() * 100L) / budget).toInt().coerceIn(0, 100)
    }

    private fun buildLocalCatalogDigest(): CatalogDigest {
        val (count, digest64) = catalogDb.computeCatalogDigest()
        val fillPct = computeStorageFillPct()
        val minHot = if (fillPct >= CatalogBloomFilter.NEAR_FULL_PCT) catalogDb.computeMinHotSeeders() else 0
        return CatalogDigest(
            count = count,
            digest64 = digest64,
            nodePrefix = selfNodePrefix,
            fillPct = fillPct,
            minHotSeeders = minHot,
        )
    }

    private fun sendDigestToPeer(remotePeerId: String) {
        if (!_sharingEnabled.value || presencePaused || !rtcTransport.isPeerOpen(remotePeerId)) return
        val digest = buildLocalCatalogDigest()
        rtcTransport.sendSyncDigest(remotePeerId, digest.encode())
    }

    private fun sendBloomOfferToPeer(remotePeerId: String) {
        if (!_sharingEnabled.value || presencePaused || !rtcTransport.isPeerOpen(remotePeerId)) return
        val count = catalogDb.count()
        val fillPct = computeStorageFillPct()
        val minHot = if (fillPct >= CatalogBloomFilter.NEAR_FULL_PCT) catalogDb.computeMinHotSeeders() else 0
        val seed = trackerRandom.nextInt()
        val filter = CatalogBloomFilter.createForCount(
            expectedItems = count,
            seed = seed,
            nodePrefix = selfNodePrefix,
            fillPct = fillPct,
            minHotSeeders = minHot,
        )
        if (!filter.isEmptyFilter()) {
            catalogDb.forEachInfoHash { ih -> filter.add(ih) }
        }
        val encoded = filter.encode()
        Log.d(TAG, "Sending Bloom offer to ${remotePeerId.take(8)} (cards=$count, fill=$fillPct%, bytes=${encoded.size})")
        rtcTransport.sendBloomOffer(remotePeerId, encoded)
    }

    private fun handleSyncDigest(remotePeerId: String, payload: ByteArray) {
        if (!_sharingEnabled.value || presencePaused) return
        val remote = CatalogDigest.decode(payload) ?: return
        val now = System.currentTimeMillis()
        bloomCapablePeers[remotePeerId] = now
        lastRemoteDigest[remotePeerId] = remote
        val syntheticAddr = verifiedPeers[remotePeerId]?.address
            ?: InetSocketAddress.createUnresolved("webrtc", 0)
        markPeerVerified(remotePeerId, syntheticAddr)

        val local = buildLocalCatalogDigest()
        val remoteKey = remote.count to remote.digest64
        if ((remote.count == local.count && remote.digest64 == local.digest64) ||
            lastSyncedRemoteDigest[remotePeerId] == remoteKey
        ) {
            Log.d(TAG, "Digest match with ${remotePeerId.take(8)} (cards=${remote.count}) — 0B sync")
            return
        }
        if (remote.count <= 0) return

        // Multi-Peer Sync Lock: pull from 1 peer at a time so 3 peers never blast the same 15k cards at once.
        val shouldPullNow = synchronized(syncLockMutex) {
            if (activeSyncPullPeer == null || activeSyncPullPeer == remotePeerId) {
                activeSyncPullPeer = remotePeerId
                activeSyncPullStartedAtMs = now
                lastDeltaChunkAtMs = now
                activeSyncPullCardsReceived = 0
                pendingSyncPeers.remove(remotePeerId)
                true
            } else {
                pendingSyncPeers.add(remotePeerId)
                false
            }
        }
        if (shouldPullNow) {
            sendBloomOfferToPeer(remotePeerId)
        }
    }

    private fun handleBloomOffer(remotePeerId: String, payload: ByteArray) {
        if (!_sharingEnabled.value || presencePaused) return
        val filter = CatalogBloomFilter.decode(payload) ?: return
        val now = System.currentTimeMillis()
        bloomCapablePeers[remotePeerId] = now
        val syntheticAddr = verifiedPeers[remotePeerId]?.address
            ?: InetSocketAddress.createUnresolved("webrtc", 0)
        markPeerVerified(remotePeerId, syntheticAddr)

        // Anti-DoS cooldown (60s) and playback-buffering yield
        val prevServe = bloomServeAt[remotePeerId] ?: 0L
        if (playbackBuffering.get() || now - prevServe < BLOOM_SERVE_COOLDOWN_MS) {
            rtcTransport.sendDeltaEnd(remotePeerId, WebRtcMeshTransport.DELTA_END_REFUSED)
            return
        }
        bloomServeAt[remotePeerId] = now

        activeDeltaSenders.remove(remotePeerId)?.cancel()
        val job = scope.launch(Dispatchers.IO) {
            outboundDeltaSemaphore.withPermit {
                var pageCursor: MeshCatalogDb.HealthPageCursor? = null
                var sentCards = 0
                var sentChunks = 0
                var endStatus = WebRtcMeshTransport.DELTA_END_COMPLETE
                val missingBatch = ArrayList<MeshVideoCard>(DELTA_BATCH_CARDS)
                try {
                    while (isActive && !playbackBuffering.get() && rtcTransport.isPeerOpen(remotePeerId) && sentCards < MAX_DELTA_CARDS_PER_SYNC) {
                        // Short keyset-paginated query: O(N) scan and cursor closes BEFORE any network I/O
                        val (page, nextCursor) = catalogDb.getHealthOrderedPageAfter(pageCursor, 250)
                        if (page.isEmpty() || nextCursor == null) break
                        pageCursor = nextCursor
                        for (card in page) {
                            if (isBlocked(card.infoHash)) continue
                            if (BuildConfig.PERSONAL && MediaMetadataParser.isNsfw(card.title)) continue
                            if (!filter.acceptsCard(card.infoHash, card.seedersCount, card.watchersCount)) continue
                            missingBatch.add(card)
                            if (missingBatch.size >= DELTA_BATCH_CARDS || sentCards + missingBatch.size >= MAX_DELTA_CARDS_PER_SYNC) {
                                if (!flushDeltaBatch(remotePeerId, missingBatch)) {
                                    endStatus = WebRtcMeshTransport.DELTA_END_PARTIAL
                                    return@withPermit
                                }
                                sentCards += missingBatch.size
                                sentChunks++
                                missingBatch.clear()
                                if (sentCards >= MAX_DELTA_CARDS_PER_SYNC) {
                                    endStatus = WebRtcMeshTransport.DELTA_END_PARTIAL
                                    break
                                }
                            }
                        }
                    }
                    if (!isActive || playbackBuffering.get()) {
                        endStatus = WebRtcMeshTransport.DELTA_END_PARTIAL
                    } else if (missingBatch.isNotEmpty() && rtcTransport.isPeerOpen(remotePeerId)) {
                        if (flushDeltaBatch(remotePeerId, missingBatch)) {
                            sentCards += missingBatch.size
                            sentChunks++
                        } else {
                            endStatus = WebRtcMeshTransport.DELTA_END_PARTIAL
                        }
                        missingBatch.clear()
                    }
                } finally {
                    if (rtcTransport.isPeerOpen(remotePeerId)) {
                        rtcTransport.sendDeltaEnd(remotePeerId, endStatus)
                    }
                    Log.d(TAG, "Bloom delta sent to ${remotePeerId.take(8)}: $sentCards cards in $sentChunks chunks (status=$endStatus)")
                }
            }
        }
        activeDeltaSenders[remotePeerId] = job
    }

    private suspend fun flushDeltaBatch(remotePeerId: String, batch: List<MeshVideoCard>): Boolean {
        val chunks = MeshDeltaCodec.encodeChunks(batch)
        for (chunk in chunks) {
            // Respect SCTP backpressure so we never silently drop frames or stall search
            var waitedMs = 0L
            while (rtcTransport.isPeerOpen(remotePeerId) && rtcTransport.bufferedAmount(remotePeerId) > DELTA_BACKPRESSURE_BYTES) {
                delay(25)
                waitedMs += 25
                if (waitedMs > 8_000L) return false
            }
            if (!rtcTransport.isPeerOpen(remotePeerId)) return false
            if (!rtcTransport.sendDeltaChunk(remotePeerId, chunk)) return false
        }
        return true
    }

    private fun handleDeltaChunk(remotePeerId: String, compressedPayload: ByteArray) {
        if (!_sharingEnabled.value || presencePaused) return
        val now = System.currentTimeMillis()
        bloomCapablePeers[remotePeerId] = now
        val accepted = synchronized(syncLockMutex) {
            if (activeSyncPullPeer == null) {
                activeSyncPullPeer = remotePeerId
                activeSyncPullStartedAtMs = now
                activeSyncPullCardsReceived = 0
            }
            if (activeSyncPullPeer != remotePeerId) return@synchronized false
            if (activeSyncPullCardsReceived >= MAX_DELTA_CARDS_PER_SYNC) return@synchronized false
            lastDeltaChunkAtMs = now
            true
        }
        if (!accepted) return

        val decoded = MeshDeltaCodec.decodeChunk(compressedPayload, remotePeerId, ::buildCanonicalMagnet)
        if (decoded.isEmpty()) return
        val valid = decoded.filter { card ->
            !isBlocked(card.infoHash) &&
                MediaMetadataParser.isLikelyVideo(card.title) &&
                (!BuildConfig.PERSONAL || !MediaMetadataParser.isNsfw(card.title))
        }
        if (valid.isEmpty()) return

        val added = catalogDb.bulkInsertNew(valid)
        synchronized(syncLockMutex) {
            if (activeSyncPullPeer == remotePeerId) {
                activeSyncPullCardsReceived += added.coerceAtLeast(1)
            }
        }
        if (added > 0) {
            emitCards()
            updateStatus()
        }
    }

    private fun handleDeltaEnd(remotePeerId: String, status: Byte) {
        if (status == WebRtcMeshTransport.DELTA_END_COMPLETE) {
            lastRemoteDigest[remotePeerId]?.let { d ->
                lastSyncedRemoteDigest[remotePeerId] = d.count to d.digest64
            }
        }
        val wasHolder = releaseSyncPullLock(remotePeerId)
        if (wasHolder) {
            catalogDb.checkpointPassive()
            if (enforceRelayBudget()) {
                emitCards()
            }
            updateStatus()
        }
    }

    private fun releaseSyncPullLock(remotePeerId: String): Boolean {
        val nextPeer: String?
        val released: Boolean
        synchronized(syncLockMutex) {
            pendingSyncPeers.remove(remotePeerId)
            if (activeSyncPullPeer != remotePeerId) return false
            activeSyncPullPeer = null
            released = true
            // Prioritize LAN peers first for fast local Wi-Fi sync, then largest catalog
            nextPeer = pendingSyncPeers
                .filter { rtcTransport.isPeerOpen(it) }
                .maxWithOrNull(
                    compareBy<String> { isLanPeer(it) }
                        .thenBy { lastRemoteDigest[it]?.count ?: 0 },
                )
            if (nextPeer != null) {
                val now = System.currentTimeMillis()
                activeSyncPullPeer = nextPeer
                activeSyncPullStartedAtMs = now
                lastDeltaChunkAtMs = now
                activeSyncPullCardsReceived = 0
                pendingSyncPeers.remove(nextPeer)
            }
        }
        if (nextPeer != null) {
            scope.launch(Dispatchers.IO) {
                sendBloomOfferToPeer(nextPeer)
            }
        }
        return released
    }

    private fun checkSyncPullWatchdog() {
        val now = System.currentTimeMillis()
        val stalePeer = synchronized(syncLockMutex) {
            val holder = activeSyncPullPeer ?: return
            val inactive = now - lastDeltaChunkAtMs > SYNC_PULL_IDLE_TIMEOUT_MS
            val hardCap = now - activeSyncPullStartedAtMs > SYNC_PULL_HARD_TIMEOUT_MS
            val closed = !rtcTransport.isPeerOpen(holder)
            if (inactive || hardCap || closed) holder else null
        }
        if (stalePeer != null) {
            Log.d(TAG, "Releasing stalled sync lock from ${stalePeer.take(8)}")
            releaseSyncPullLock(stalePeer)
        }
    }

    private fun pruneStaleEntries() {
        rtcTransport.pruneStale()
        val now = System.currentTimeMillis()
        val peersBefore = verifiedPeers.size
        // Keep peers alive in verifiedPeers while their direct WebRTC DataChannel is OPEN
        verifiedPeers.entries.removeIf { (pid, vp) ->
            !rtcTransport.isPeerOpen(pid) && (now - vp.lastSeenMs > VERIFIED_PEER_TTL_MS)
        }
        candidatePeers.entries.removeIf { now - it.value > CANDIDATE_TTL_MS }
        dhtNodes.entries.removeIf { now - it.value > DHT_NODE_TTL_MS }
        dhtNodeIds.keys.retainAll(dhtNodes.keys)
        seenSearchIds.entries.removeIf { now - it.value > 60_000L }
        searchForwardOrigin.keys.removeIf { !seenSearchIds.containsKey(it) }
        pieceDownloads.entries.removeIf { now - it.value.startedAtMs > 60_000L }
        thumbDownloads.entries.removeIf { now - it.value.startedAtMs > 60_000L }
        peerCardRate.entries.removeIf { now - it.value.first > 120_000L }
        wssLastReplyAt.entries.removeIf { now - it.value > 300_000L }
        wssThumbReqAt.entries.removeIf { now - it.value > 300_000L }
        wssThumbServeAt.entries.removeIf { now - it.value > 300_000L }
        rtcThumbReqAt.entries.removeIf { now - it.value > 300_000L }
        peerMoreServeAt.entries.removeIf { now - it.value > 300_000L }
        bloomServeAt.entries.removeIf { now - it.value > 300_000L }
        bloomCapablePeers.entries.removeIf { (pid, ts) -> !rtcTransport.isPeerOpen(pid) && now - ts > 600_000L }
        lastSyncedRemoteDigest.keys.retainAll(verifiedPeers.keys)
        lastRemoteDigest.keys.retainAll(verifiedPeers.keys)
        if (wssThumbBuffers.size > 32) wssThumbBuffers.clear()
        // Expire stale active-watcher & holder entries and sync EVERY card to currently live peers
        var cardsChanged = false
        val watcherCutoff = now - WATCHER_TTL_MS
        val holderCutoff = now - HOLDER_TTL_MS
        for ((_, map) in watchers) {
            map.entries.removeIf { (pid, ts) ->
                ts < watcherCutoff || (pid != selfPeerId && pid != nodeIdHex && !verifiedPeers.containsKey(pid))
            }
        }
        watchers.entries.removeIf { it.value.isEmpty() }
        for ((_, map) in holders) {
            map.entries.removeIf { (pid, ts) ->
                ts < holderCutoff || (pid != selfPeerId && pid != nodeIdHex && !verifiedPeers.containsKey(pid))
            }
        }
        holders.entries.removeIf { it.value.isEmpty() }
        val activeHashes = catalogDb.getActivePresenceHashes()
        for (ih in activeHashes) {
            val card = catalogDb.get(ih) ?: continue
            val liveW = watchers[ih]?.size ?: 0
            val liveH = computeLiveHoldersCount(ih, card)
            if (catalogDb.updateWatchersAndHolders(ih, liveW, liveH)) {
                cardsChanged = true
            }
        }
        if (enforceRelayBudget()) {
            cardsChanged = true
        }
        if (cardsChanged) emitCards()
        if (verifiedPeers.size != peersBefore || cardsChanged) updateStatus()
    }

    private fun emitCards() {
        if (!emitCardsScheduled.compareAndSet(false, true)) return
        scope.launch(Dispatchers.Default) {
            delay(350L)
            emitCardsScheduled.set(false)
            emitCardsNow()
        }
    }

    private fun emitCardsNow() {
        _cards.value = catalogDb.getUiFeedCards(recentLimit = 250)
    }

    private fun updateStatus() {
        if (!updateStatusScheduled.compareAndSet(false, true)) return
        scope.launch(Dispatchers.IO) {
            delay(400L)
            updateStatusScheduled.set(false)
            updateStatusNow()
        }
    }

    private fun updateStatusNow() {
        val isRunning = udpSocket != null && udpSocket?.isClosed == false
        val remote = verifiedPeers.size
        val totalContributors = remote + if (_sharingEnabled.value && isRunning) 1 else 0
        val peerSnapshots = verifiedPeers.values
            .sortedByDescending { it.lastSeenMs }
            .take(12)
            .map { vp ->
                val ep = if (vp.address.isUnresolved) {
                    "wss:${vp.address.hostString}"
                } else {
                    "${vp.address.address?.hostAddress ?: "?"}:${vp.address.port}"
                }
                PeerSnapshot(
                    peerId = vp.peerId,
                    endpoint = ep,
                    btPort = vp.btPort,
                    lastSeenMs = vp.lastSeenMs,
                )
            }
        _status.value = MeshStatus(
            sharingEnabled = _sharingEnabled.value,
            running = isRunning,
            udpPort = udpSocket?.localPort ?: 0,
            meshPeersCount = totalContributors,
            remotePeersCount = remote,
            dhtNodesCount = dhtNodes.size,
            sharedCardsCount = catalogDb.count(),
            hdThumbsCount = relayStore.thumbCount(),
            pinnedPiecesCount = relayStore.pinnedPiecesCount(),
            relayUsedBytes = relayStore.usedBytes(),
            relayBudgetMb = relayStore.budgetMb(),
            wssRelaysCount = wssSignaler.connectedRelayCount(),
            rtcPeersCount = rtcTransport.openPeerCount(),
            relayNodeEnabled = _relayNodeEnabled.value,
            shardIndex = shardIndex,
            peers = peerSnapshots,
        )
    }

    private fun buildCardJson(
        card: MeshVideoCard,
        type: String,
        reqId: String? = null,
        forDisk: Boolean = false,
    ): JsonObject =
        buildJsonObject {
            put("t", type)
            if (reqId != null) put("id", reqId)
            put("ih", card.infoHash)
            put("ti", card.title.take(180))
            put("mg", card.magnet.take(600))
            put("sz", card.sizeBytes)
            put("cat", card.category)
            card.codec?.let { put("co", it) }
            card.resolution?.let { put("res", it) }
            if (card.isHdr) put("hdr", 1)
            if (card.audioLanguages.isNotEmpty()) put("la", card.audioLanguages.take(6).joinToString(","))
            if (card.hasSubtitles) put("sb", 1)
            put("w", card.watchersCount)
            put("h", card.holdersCount)
            if (card.seedersCount > 0) put("se", card.seedersCount)
            put("p", selfPeerId)
            put("ts", card.updatedAtMs)
            // Only persist isLocal to local disk; never leak local ownership onto remote peers
            if (forDisk && card.isLocal) put("loc", 1)
            val pinned = relayStore.pinnedPieceIndices(card.infoHash)
            if (pinned.isNotEmpty()) put("sp", pinned.take(8).joinToString(","))
        }

    private fun parseCardJson(obj: JsonObject, fromDisk: Boolean = false): MeshVideoCard? {
        val ih = obj["ih"]?.jsonPrimitive?.content?.lowercase(Locale.US)?.takeIf { it.length == 40 } ?: return null
        val title = obj["ti"]?.jsonPrimitive?.content?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val magnet = obj["mg"]?.jsonPrimitive?.content?.takeIf { it.startsWith("magnet:", ignoreCase = true) } ?: return null
        val sizeBytes = obj["sz"]?.jsonPrimitive?.longOrNull ?: 0L
        val parsed = MediaMetadataParser.parse(title)
        return MeshVideoCard(
            infoHash = ih,
            title = title,
            magnet = magnet,
            sizeBytes = sizeBytes,
            sizeLabel = MeshVideoCard.formatBytes(sizeBytes),
            category = obj["cat"]?.jsonPrimitive?.content ?: inferCategory(title),
            codec = obj["co"]?.jsonPrimitive?.content ?: parsed.codec?.shortLabel,
            resolution = obj["res"]?.jsonPrimitive?.content ?: parsed.resolution?.label,
            isHdr = (obj["hdr"]?.jsonPrimitive?.intOrNull == 1) || parsed.isHdr,
            audioLanguages = obj["la"]?.jsonPrimitive?.content
                ?.split(",")
                ?.map { it.trim().uppercase(Locale.US) }
                ?.filter { it.length in 2..4 }
                ?.distinct()
                ?.take(6)
                .orEmpty(),
            hasSubtitles = obj["sb"]?.jsonPrimitive?.intOrNull == 1,
            thumbBase64 = null,
            hasHighResThumb = false,
            hdThumbBytes = 0,
            seedersCount = (obj["se"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0),
            watchersCount = (obj["w"]?.jsonPrimitive?.intOrNull ?: 0).coerceAtLeast(0),
            holdersCount = (obj["h"]?.jsonPrimitive?.intOrNull ?: 1).coerceAtLeast(1),
            updatedAtMs = obj["ts"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis(),
            isLocal = fromDisk && (obj["loc"]?.jsonPrimitive?.intOrNull == 1),
        )
    }

    private fun loadCatalogFromDisk() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                relayStore.initializeOnIo()
                catalogDb.resetLiveWatchersOnBoot()
                if (relayStore.hasLegacyCatalogFiles()) {
                    val legacyCards = ArrayList<MeshVideoCard>(1024)
                    relayStore.readCatalogLines { line ->
                        val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return@readCatalogLines
                        val card = parseCardJson(obj, fromDisk = true) ?: return@readCatalogLines
                        val initialHolders = if (card.isLocal) 1 else 0
                        legacyCards.add(card.copy(watchersCount = 0, holdersCount = initialHolders))
                    }
                    if (legacyCards.isNotEmpty()) {
                        val imported = catalogDb.bulkImport(legacyCards)
                        if (imported >= 0) {
                            relayStore.deleteLegacyCatalogFiles()
                            Log.i(TAG, "Migrated $imported cards from legacy catalog.jsonl.zst into SQLite FTS4")
                        }
                    } else {
                        relayStore.deleteLegacyCatalogFiles()
                    }
                }
                emitCardsNow()
                updateStatus()
            }.onFailure { Log.e(TAG, "loadCatalogFromDisk failed: ${it.message}", it) }
        }
    }

    private fun inferCategory(title: String): String {
        val t = title.lowercase(Locale.US)
        return when {
            Regex("""s\d{1,2}e\d{1,2}|season\s?\d|complete\s?series""").containsMatchIn(t) -> Category.Series.name
            Regex("""anime|subsplease|nyaa|erai-raws|horriblesubs""").containsMatchIn(t) -> Category.Anime.name
            else -> Category.Movies.name
        }
    }

    private fun parseCompactPeer(bytes: ByteArray): InetSocketAddress? {
        if (bytes.size != 6) return null
        val ip = byteArrayOf(bytes[0], bytes[1], bytes[2], bytes[3])
        val port = ((bytes[4].toInt() and 0xFF) shl 8) or (bytes[5].toInt() and 0xFF)
        if (port !in 1..65535) return null
        val addr = runCatching { InetAddress.getByAddress(ip) }.getOrNull() ?: return null
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress) return null
        return InetSocketAddress(addr, port)
    }

    /**
     * Hardware-bound deterministic 20-byte device peer ID.
     * Derived from Android's `Settings.Secure.ANDROID_ID` (unique per device + signing key + user,
     * survives app uninstall/reinstall and Clear Data) with Widevine `MediaDrm` hardware ID fallback.
     * Prevents peer cloning or inflated peer counts when a user reinstalls or clears data.
     */
    /**
     * Daily-rotating random 20-byte mesh peer ID.
     * Rotates automatically every UTC day and uses pure cryptographic randomness (no ANDROID_ID
     * or hardware DRM identifiers) so peers and public WSS relays cannot link activity across days
     * or across reinstalls.
     */
    private fun loadOrCreateNodeId(): ByteArray {
        val todayUtc = System.currentTimeMillis() / 86_400_000L
        val savedDay = prefs.getLong(KEY_NODE_ID_DAY, -1L)
        val saved = prefs.getString(KEY_NODE_ID, null)
        if (savedDay == todayUtc && saved != null && saved.length == 40) {
            runCatching {
                return ByteArray(20) { i -> saved.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
            }
        }
        val bytes = ByteArray(20)
        SecureRandom().nextBytes(bytes)
        prefs.edit()
            .putString(KEY_NODE_ID, bytes.toHex())
            .putLong(KEY_NODE_ID_DAY, todayUtc)
            .apply()
        return bytes
    }

    /** Install-local random ID kept strictly on-device for stable XOR catalog sharding. */
    private fun loadOrCreateLocalShardId(): String {
        val saved = prefs.getString(KEY_LOCAL_SHARD_ID, null)
        if (saved != null && saved.length == 16) return saved
        val bytes = ByteArray(8)
        SecureRandom().nextBytes(bytes)
        val hex = bytes.toHex()
        prefs.edit().putString(KEY_LOCAL_SHARD_ID, hex).apply()
        return hex
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "TorTubeMesh"
        private const val PREFS_NAME = "tortube_mesh"
        private const val KEY_NODE_ID = "node_id"
        private const val KEY_NODE_ID_DAY = "node_id_day"
        private const val KEY_LOCAL_SHARD_ID = "local_shard_id"
        private const val KEY_UDP_PORT = "udp_port"
        private const val KEY_SHARING_ENABLED = "sharing_enabled"
        private const val KEY_RELAY_NODE_ENABLED = "relay_node_enabled"
        private const val KEY_MESH_OPT_IN_ASKED = "mesh_opt_in_asked"
        private const val KEY_BLOCKED_HASHES = "blocked_info_hashes"
        private const val LSD_MULTICAST_ADDR = "239.192.152.143"
        private const val LSD_PORT = 6771
        private const val WATCHER_TTL_MS = 2 * 60 * 1000L
        private const val HOLDER_TTL_MS = 50 * 1000L
        private const val VERIFIED_PEER_TTL_MS = 45 * 1000L
        private const val CANDIDATE_PROBE_COOLDOWN_MS = 30 * 1000L
        private const val CANDIDATE_TTL_MS = 10 * 60 * 1000L
        private const val DHT_NODE_TTL_MS = 20 * 60 * 1000L
        private const val MAX_DHT_NODES = 128
        private const val MAX_CATALOG_CARDS = 10_000
        private const val MAX_SEARCH_TTL = 3
        private const val MAX_SEARCH_HAVE_PREFIXES = 64
        private const val MAX_SEARCH_UDP_FANOUT = 48
        private const val MAX_CARDS_PER_PEER_PER_MIN = 300
        private const val SCRAPE_INTERVAL_MS = 5 * 60 * 1000L
        private const val DIGEST_RESYNC_INTERVAL_MS = 5 * 60 * 1000L // 20-byte digest check every 5 min
        private const val BLOOM_SERVE_COOLDOWN_MS = 60_000L // anti-DoS per-peer Bloom diff cooldown
        private const val SYNC_PULL_IDLE_TIMEOUT_MS = 10_000L // release sync lock if sender stalls
        private const val SYNC_PULL_HARD_TIMEOUT_MS = 45_000L // max duration per sync pull lock
        private const val DELTA_BATCH_CARDS = 200
        private const val MAX_DELTA_CARDS_PER_SYNC = 20_000
        private const val DELTA_BACKPRESSURE_BYTES = 256_000L
        private const val TRACKER_ANNOUNCE_INTERVAL_MS = 2 * 60 * 1000L

        private val GLOBAL_UDP_TRACKERS = listOf(
            "tracker.opentrackr.org" to 1337,
            "open.stealth.si" to 80,
            "tracker.torrent.eu.org" to 451,
            "exodus.desync.com" to 6969,
        )
        private const val THUMB_CHUNK_BYTES = 1_024
        private const val THUMB_WINDOW_CHUNKS = 6
        private const val MAX_THUMB_CHUNKS = 240
        private const val WSS_THUMB_CHUNK_BYTES = 3_600
        private const val WSS_MAX_THUMB_CHUNKS = 64
        private const val PIECE_CHUNK_BYTES = 4_096
        private const val PIECE_WINDOW_CHUNKS = 8
        private const val MAX_PIECE_CHUNKS = 1_024

        internal val MAGIC = byteArrayOf('T'.code.toByte(), 'T'.code.toByte(), 'v'.code.toByte(), '2'.code.toByte())
        private val THUMB_BULK_MAGIC = byteArrayOf('T'.code.toByte(), 'T'.code.toByte(), 'H'.code.toByte(), 'B'.code.toByte())
        private val DIACRITICS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")

        internal const val MESH_PROTOCOL_ID = "tortube:mesh:v2"
        private val MESH_INFO_HASH: ByteArray = MessageDigest.getInstance("SHA-1")
            .digest(MESH_PROTOCOL_ID.toByteArray(StandardCharsets.UTF_8))
        private val MESH_INFO_HASH_HEX: String = MESH_INFO_HASH.joinToString("") { "%02x".format(it) }

        private val DHT_BOOTSTRAP = listOf(
            "router.bittorrent.com" to 6881,
            "dht.transmissionbt.com" to 6881,
            "router.utorrent.com" to 6881,
            "dht.aelitis.com" to 6881,
            "dht.libtorrent.org" to 25401,
        )

        private val DEFAULT_MAGNET_TRACKERS = listOf(
            "udp://tracker.opentrackr.org:1337/announce",
            "udp://open.stealth.si:80/announce",
            "udp://tracker.torrent.eu.org:451/announce",
            "udp://explodie.org:6969/announce",
        )
    }
}
