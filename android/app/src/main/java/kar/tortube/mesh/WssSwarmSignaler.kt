package kar.tortube.mesh

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Non-BitTorrent-UDP global signaling over **WSS (WebSocket Secure, TLS Port 443)** using
 * open decentralized WebTorrent signaling trackers.
 *
 * Why this beats pure UDP/DHT:
 * - Works over standard HTTPS/WSS port 443, punching straight through corporate Wi-Fi,
 *   university firewalls, and symmetric 4G/5G CGNAT where UDP hole-punching is blocked.
 * - Real-time push (<200 ms) of TorTube mesh frames (cards, pulses, live search, endpoint hints)
 *   directly between peers worldwide with zero TorTube-owned servers.
 */
class WssSwarmSignaler(
    private val scope: CoroutineScope,
    meshInfoHashes: List<ByteArray>,
    private val selfPeerId: String,
    private val onRemoteFrame: (relayLabel: String, meshJson: String, fromWssPeerId: String?, offerId: String?, roomInfoHash: String?) -> Unit,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val offline = AtomicBoolean(false)
    private val lowPower = AtomicBoolean(false)
    private val sockets = ConcurrentHashMap<String, WebSocket>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private var auxJob: Job = SupervisorJob()
    private val wakeSignal = AtomicReference(CompletableDeferred<Unit>())

    private val client = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS) // Required for persistent WebSockets
        .pingInterval(55, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // WebTorrent trackers expect 20-byte binary info_hash encoded as ISO-8859-1 string.
    // Index 0 = Global Lobby/Trending Room; Index 1 = Deterministic Home Shard Room (00..15).
    // Both rooms multiplex over the EXACT SAME open WebSocket connections (zero extra sockets!).
    private val infoHashesLatin1: List<String> = meshInfoHashes
        .map { String(it, Charsets.ISO_8859_1) }
        .distinct()
    private val globalRoomHash: String = infoHashesLatin1.first()
    private val shardRoomHash: String = infoHashesLatin1.getOrElse(1) { globalRoomHash }
    private val peerId20: String = ("-TT1000-" + selfPeerId.padEnd(12, '0')).take(20)

    @Volatile private var pendingAnnouncePayloads: List<String> = emptyList()

    private fun signalStateChange() {
        wakeSignal.getAndSet(CompletableDeferred()).complete(Unit)
    }

    private fun closeAllSockets(reason: String) {
        val snapshot = sockets.entries.toList()
        sockets.clear()
        for ((_, ws) in snapshot) {
            runCatching { ws.close(1000, reason) }
        }
    }

    fun start(initialPayloadsProvider: () -> List<String>) {
        if (!running.compareAndSet(false, true)) return
        auxJob = SupervisorJob()
        pendingAnnouncePayloads = initialPayloadsProvider()
        for (url in RELAYS) {
            jobs[url] = scope.launch(Dispatchers.IO) {
                maintainRelay(url, initialPayloadsProvider)
            }
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        signalStateChange()
        auxJob.cancel()
        jobs.values.forEach { it.cancel() }
        jobs.clear()
        closeAllSockets("shutdown")
    }

    fun setLowPowerMode(enabled: Boolean) {
        if (lowPower.getAndSet(enabled) != enabled) {
            signalStateChange()
        }
    }

    fun setNetworkOnline(isOnline: Boolean, networkSwitched: Boolean = false) {
        val wasOffline = offline.getAndSet(!isOnline)
        if (!isOnline) {
            closeAllSockets("offline")
            signalStateChange()
        } else if (wasOffline || networkSwitched) {
            if (networkSwitched) {
                // Force clean reconnect on new interface instead of waiting for ping timeout
                closeAllSockets("network-switch")
            }
            signalStateChange()
        }
    }

    fun setPaused(isPaused: Boolean, payloadsProvider: (() -> List<String>)? = null) {
        val prev = paused.getAndSet(isPaused)
        if (prev == isPaused) return
        if (isPaused) {
            announceStopped()
            closeAllSockets("paused")
            signalStateChange()
        } else if (running.get()) {
            val payloads = payloadsProvider?.invoke()?.take(7) ?: pendingAnnouncePayloads
            if (payloads.isNotEmpty()) {
                pendingAnnouncePayloads = payloads.take(MAX_OFFERS_PER_ANNOUNCE)
            }
            signalStateChange()
        }
    }

    /** Sends a BitTorrent "stopped" event on all joined rooms & relays so trackers immediately drop this peer. */
    fun announceStopped() {
        if (!running.get() || sockets.isEmpty()) return
        for (roomHash in infoHashesLatin1) {
            val packet = buildJsonObject {
                put("action", "announce")
                put("event", "stopped")
                put("info_hash", roomHash)
                put("peer_id", peerId20)
                put("numwant", 0)
                put("uploaded", 0)
                put("downloaded", 0)
                put("left", 1)
            }.toString()
            for ((url, ws) in sockets) {
                if (!ws.send(packet)) {
                    sockets.remove(url)
                }
            }
        }
    }

    /** Push a TorTube TTv1 JSON frame to all connected WSS relays (Global Room + Home Shard Room). */
    fun broadcastFrame(meshJson: String, roomInfoHash: String? = null) {
        broadcastBatch(listOf(meshJson), roomInfoHash)
    }

    /** Push a batch of TTv1 JSON frames inside a single <= 14 KB WSS announce. */
    fun broadcastBatch(frames: List<String>, roomInfoHash: String? = null) {
        if (!running.get() || sockets.isEmpty() || frames.isEmpty()) return
        val targetHash = roomInfoHash ?: globalRoomHash
        val packet = buildAnnounceWithOffers(frames.take(MAX_OFFERS_PER_ANNOUNCE), targetHash)
        for ((url, ws) in sockets) {
            if (!ws.send(packet)) {
                sockets.remove(url)
            }
        }
    }

    /** Refresh announce on all relays across both Global Lobby Room and Home Shard Room. */
    fun announcePayloads(payloads: List<String>) {
        pendingAnnouncePayloads = payloads.take(MAX_OFFERS_PER_ANNOUNCE)
        if (!running.get() || sockets.isEmpty()) return
        val globalPacket = buildAnnounceWithOffers(pendingAnnouncePayloads, globalRoomHash)
        for ((url, ws) in sockets) {
            if (!ws.send(globalPacket)) {
                sockets.remove(url)
            }
        }
        if (shardRoomHash != globalRoomHash) {
            scope.launch(Dispatchers.IO + auxJob) {
                delay(250)
                if (!running.get() || paused.get() || offline.get()) return@launch
                val shardPacket = buildAnnounceWithOffers(pendingAnnouncePayloads, shardRoomHash)
                for ((url, ws) in sockets) {
                    if (!ws.send(shardPacket)) {
                        sockets.remove(url)
                    }
                }
            }
        }
    }

    /**
     * Unicast reply directly to a specific remote peer via WebTorrent's `answer` routing
     * on the exact room (`roomInfoHash`) where the incoming offer arrived.
     */
    fun sendDirectAnswer(
        relayUrl: String,
        toPeerId: String,
        offerId: String,
        meshJson: String,
        roomInfoHash: String? = null,
    ): Boolean {
        if (!running.get()) return false
        val ws = sockets[relayUrl] ?: return false
        val packet = buildJsonObject {
            put("action", "announce")
            put("info_hash", roomInfoHash ?: globalRoomHash)
            put("peer_id", peerId20)
            put("to_peer_id", toPeerId)
            put("offer_id", offerId)
            put(
                "answer",
                buildJsonObject {
                    put("type", "answer")
                    put("sdp", SDP_PREFIX + meshJson)
                },
            )
        }.toString()
        val ok = ws.send(packet)
        if (!ok) sockets.remove(relayUrl)
        return ok
    }

    fun connectedRelayCount(): Int = sockets.size

    private suspend fun maintainRelay(url: String, payloadsProvider: () -> List<String>) {
        var backoffMs = 2_000L
        while (scope.isActive && running.get()) {
            // Suspend with ZERO wakeups while paused or offline
            while (scope.isActive && running.get() && (paused.get() || offline.get())) {
                wakeSignal.get().await()
            }
            if (!scope.isActive || !running.get()) break

            val closedSignal = CompletableDeferred<Unit>()
            val openedAtMs = AtomicLong(0L)
            val request = Request.Builder().url(url).build()
            val ws = client.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        openedAtMs.set(System.currentTimeMillis())
                        sockets[url] = webSocket
                        val payloads = payloadsProvider().ifEmpty { pendingAnnouncePayloads }.take(MAX_OFFERS_PER_ANNOUNCE)
                        webSocket.send(buildAnnounceWithOffers(payloads, globalRoomHash))
                        if (shardRoomHash != globalRoomHash) {
                            scope.launch(Dispatchers.IO + auxJob) {
                                delay(300)
                                if (sockets[url] === webSocket && !paused.get() && !offline.get()) {
                                    webSocket.send(buildAnnounceWithOffers(payloads, shardRoomHash))
                                }
                            }
                        }
                        Log.d(TAG, "WSS connected (global+shard): $url")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        handleRelayMessage(url, text)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        Log.w(TAG, "WSS closing ($code $reason): $url")
                        sockets.remove(url, webSocket)
                        closedSignal.complete(Unit)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        sockets.remove(url, webSocket)
                        closedSignal.complete(Unit)
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        Log.w(TAG, "WSS failure (${t.javaClass.simpleName}: ${t.message}): $url")
                        sockets.remove(url, webSocket)
                        closedSignal.complete(Unit)
                    }
                },
            )
            // Event-driven wait: sleeps for the full announce interval (zero 5s polling!)
            // and wakes immediately if the socket closes or pause/offline state changes.
            var lastAnnounceAt = System.currentTimeMillis()
            while (scope.isActive && running.get() && !closedSignal.isCompleted && !paused.get() && !offline.get()) {
                val interval = if (lowPower.get()) ANNOUNCE_INTERVAL_LOW_POWER_MS else ANNOUNCE_INTERVAL_MS
                val waitMs = (interval - (System.currentTimeMillis() - lastAnnounceAt)).coerceAtLeast(1_000L)
                val sig = wakeSignal.get()
                withTimeoutOrNull(waitMs) {
                    kotlinx.coroutines.selects.select<Unit> {
                        closedSignal.onAwait {}
                        sig.onAwait {}
                    }
                }
                val opened = openedAtMs.get()
                if (opened > 0L && System.currentTimeMillis() - opened >= 15_000L) {
                    backoffMs = 2_000L
                }
                if (closedSignal.isCompleted || paused.get() || offline.get() || !running.get()) break
                val now = System.currentTimeMillis()
                val curInterval = if (lowPower.get()) ANNOUNCE_INTERVAL_LOW_POWER_MS else ANNOUNCE_INTERVAL_MS
                if (now - lastAnnounceAt >= curInterval && sockets[url] === ws) {
                    lastAnnounceAt = now
                    val payloads = payloadsProvider().take(MAX_OFFERS_PER_ANNOUNCE)
                    if (payloads.isNotEmpty()) {
                        ws.send(buildAnnounceWithOffers(payloads, globalRoomHash))
                        if (shardRoomHash != globalRoomHash) {
                            delay(300)
                            if (sockets[url] === ws && !paused.get() && !offline.get()) {
                                ws.send(buildAnnounceWithOffers(payloads, shardRoomHash))
                            }
                        }
                    }
                }
            }
            sockets.remove(url, ws)
            runCatching { ws.cancel() }
            if (!running.get()) break
            if (paused.get() || offline.get()) {
                backoffMs = 2_000L
                continue
            }
            val sig = wakeSignal.get()
            withTimeoutOrNull(backoffMs) { sig.await() }
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private fun handleRelayMessage(relayUrl: String, text: String) {
        val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        val fromPeer = obj["peer_id"]?.jsonPrimitive?.content ?: return
        if (fromPeer == peerId20) return
        val offerId = obj["offer_id"]?.jsonPrimitive?.content
        val roomInfoHash = obj["info_hash"]?.jsonPrimitive?.content
        val payloadObj = obj["offer"]?.jsonObject ?: obj["answer"]?.jsonObject ?: return
        val sdp = payloadObj["sdp"]?.jsonPrimitive?.content ?: return
        if (!sdp.startsWith(SDP_PREFIX)) return
        val meshJson = sdp.removePrefix(SDP_PREFIX)
        if (meshJson.startsWith("{") && meshJson.endsWith("}")) {
            onRemoteFrame(relayUrl, meshJson, fromPeer, offerId, roomInfoHash)
        }
    }

    private fun buildAnnounceWithOffers(
        payloads: List<String>,
        roomInfoHash: String = globalRoomHash,
    ): String {
        val offersArray = buildJsonArray {
            val items = if (payloads.isEmpty()) listOf("{}") else payloads.take(MAX_OFFERS_PER_ANNOUNCE)
            var totalBytes = 256
            var added = 0
            for (payload in items) {
                val estSize = payload.length + 128
                // Keep the entire WebSocket frame strictly under 48 KB so trackers with 64 KB
                // maxPayload (e.g. tracker.webtorrent.dev) never drop the connection.
                if (added > 0 && totalBytes + estSize > MAX_ANNOUNCE_PACKET_BYTES) break
                val offerIdBytes = ByteArray(10)
                random.nextBytes(offerIdBytes)
                val offerId = offerIdBytes.joinToString("") { "%02x".format(it) }
                add(
                    buildJsonObject {
                        put("offer_id", offerId)
                        put(
                            "offer",
                            buildJsonObject {
                                put("type", "offer")
                                put("sdp", SDP_PREFIX + payload)
                            },
                        )
                    },
                )
                totalBytes += estSize
                added++
            }
        }
        val root: JsonObject = buildJsonObject {
            put("action", "announce")
            put("info_hash", roomInfoHash)
            put("peer_id", peerId20)
            put("numwant", 15)
            put("uploaded", 0)
            put("downloaded", 0)
            put("left", 1)
            put("offers", offersArray)
        }
        return root.toString()
    }

    companion object {
        private const val TAG = "WssSwarmSignaler"
        const val SDP_PREFIX = "TTv2:"
        private const val ANNOUNCE_INTERVAL_MS = 60_000L
        private const val ANNOUNCE_INTERVAL_LOW_POWER_MS = 180_000L
        private const val MAX_BACKOFF_MS = 120_000L
        private const val MAX_OFFERS_PER_ANNOUNCE = 2
        // tracker.webtorrent.dev closes with RFC 6455 code 1009 (Message Too Big) above ~16 KB.
        // Keeping every announce packet strictly <= 14 KB keeps ALL relays 100% permanently open.
        private const val MAX_ANNOUNCE_PACKET_BYTES = 14_000

        private val RELAYS = listOf(
            "wss://tracker.openwebtorrent.com",
            "wss://tracker.webtorrent.dev",
            "wss://tracker.novage.com.ua:443/announce",
        )
    }
}
