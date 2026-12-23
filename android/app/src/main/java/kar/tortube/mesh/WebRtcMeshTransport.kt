package kar.tortube.mesh

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Direct encrypted P2P WebRTC DataChannel transport (DTLS + SCTP + ICE/STUN) for global scaling.
 *
 * Uses existing WSS signaling relays ONLY for the tiny ~1.5 KB SDP Offer/Answer handshake
 * (with public STUN servers), then moves all high-volume traffic — catalog card bursts,
 * 2-hop search, and full-clarity binary Progressive JPEG XL thumbnails — directly peer-to-peer
 * with ZERO load on public WebTorrent WSS trackers.
 */
class WebRtcMeshTransport(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val selfPeerId: String,
    private val onSendSignal: (remotePeerId: String, type: String, sdp: String, relayUrl: String?, fromWssPeerId: String?, offerId: String?) -> Unit,
    private val onChannelOpened: (remotePeerId: String) -> Unit,
    private val onChannelClosed: (remotePeerId: String) -> Unit = {},
    private val onTextFrame: (remotePeerId: String, jsonText: String) -> Unit,
    private val onThumbRequest: (remotePeerId: String, infoHash: String) -> Unit,
    private val onThumbResponse: (remotePeerId: String, infoHash: String, jxlBytes: ByteArray) -> Unit,
    private val onSyncDigest: (remotePeerId: String, payload: ByteArray) -> Unit = { _, _ -> },
    private val onBloomOffer: (remotePeerId: String, payload: ByteArray) -> Unit = { _, _ -> },
    private val onDeltaChunk: (remotePeerId: String, compressedPayload: ByteArray) -> Unit = { _, _ -> },
    private val onDeltaEnd: (remotePeerId: String, status: Byte) -> Unit = { _, _ -> },
) {
    private data class RtcPeer(
        val remotePeerId: String,
        val pc: PeerConnection,
        @Volatile var dc: DataChannel? = null,
        val createdAtMs: Long = System.currentTimeMillis(),
        val iceComplete: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private val initialized = AtomicBoolean(false)
    @Volatile private var factory: PeerConnectionFactory? = null
    @Volatile private var lowPowerMode: Boolean = false
    private val peers = ConcurrentHashMap<String, RtcPeer>()
    private val lastOfferAttemptAt = ConcurrentHashMap<String, Long>()

    private fun maxPeers(): Int = if (lowPowerMode) MAX_RTC_PEERS_BG else MAX_RTC_PEERS

    /**
     * In background mode, cap active WebRTC DataChannels to 4 so ICE keepalives
     * don't hold the cellular radio awake across 16 simultaneous sockets.
     */
    fun setLowPowerMode(lowPower: Boolean) {
        if (lowPowerMode == lowPower) return
        lowPowerMode = lowPower
        if (lowPower && peers.size > MAX_RTC_PEERS_BG) {
            val excess = peers.entries
                .sortedBy { it.value.dc?.state() == DataChannel.State.OPEN }
                .take(peers.size - MAX_RTC_PEERS_BG)
            for ((pid, _) in excess) {
                closePeer(pid)
            }
        }
    }

    private val iceServers = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
    )

    private fun ensureFactory(): PeerConnectionFactory? {
        factory?.let { return it }
        if (initialized.compareAndSet(false, true)) {
            runCatching {
                val initOpts = PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(initOpts)
                factory = PeerConnectionFactory.builder()
                    .createPeerConnectionFactory()
                Log.d(TAG, "WebRTC PeerConnectionFactory ready")
            }.onFailure { e ->
                Log.w(TAG, "WebRTC init failed: ${e.message}")
            }
        }
        return factory
    }

    fun openPeerCount(): Int = peers.values.count { it.dc?.state() == DataChannel.State.OPEN }

    fun isPeerOpen(remotePeerId: String): Boolean =
        peers[remotePeerId]?.dc?.state() == DataChannel.State.OPEN

    fun openPeerIds(): List<String> =
        peers.values.filter { it.dc?.state() == DataChannel.State.OPEN }.map { it.remotePeerId }

    fun bufferedAmount(remotePeerId: String): Long =
        peers[remotePeerId]?.dc?.bufferedAmount() ?: Long.MAX_VALUE

    /**
     * Initiates a direct WebRTC DataChannel offer to [remotePeerId] using deterministic tie-breaking
     * (`selfPeerId < remotePeerId`) so two peers never collide with simultaneous offers.
     */
    fun maybeConnect(remotePeerId: String) {
        if (remotePeerId.length < 8 || remotePeerId.equals(selfPeerId, ignoreCase = true)) return
        // Deterministic initiator: lexicographically smaller peerId sends the Offer
        if (selfPeerId >= remotePeerId) return
        val existing = peers[remotePeerId]
        if (existing != null) {
            val state = existing.dc?.state()
            if (state == DataChannel.State.OPEN || state == DataChannel.State.CONNECTING) return
            if (System.currentTimeMillis() - existing.createdAtMs < 15_000L) return
            closePeer(remotePeerId)
        }
        if (peers.size >= maxPeers()) return
        val now = System.currentTimeMillis()
        val prevAttempt = lastOfferAttemptAt[remotePeerId] ?: 0L
        if (now - prevAttempt < 25_000L) return
        lastOfferAttemptAt[remotePeerId] = now

        scope.launch(Dispatchers.IO) {
            val f = ensureFactory() ?: return@launch
            val peer = createPeerConnection(f, remotePeerId) ?: return@launch
            val dcInit = DataChannel.Init().apply {
                ordered = true
                negotiated = false
            }
            val dc = peer.pc.createDataChannel(CHANNEL_LABEL, dcInit)
            peer.dc = dc
            attachDataChannel(remotePeerId, dc, peer)

            val sdp = createSessionDescription(peer.pc, isOffer = true) ?: run {
                closePeerInternal(remotePeerId, peer)
                return@launch
            }
            if (peers[remotePeerId] !== peer) return@launch
            if (!setLocalDescription(peer.pc, sdp)) {
                closePeerInternal(remotePeerId, peer)
                return@launch
            }
            // Wait up to 2.5s for STUN ICE candidates so we send ONE complete self-contained SDP
            withTimeoutOrNull(ICE_GATHER_TIMEOUT_MS) { peer.iceComplete.await() }
            if (peers[remotePeerId] !== peer) return@launch
            val fullSdp = runCatching { peer.pc.localDescription?.description }.getOrNull() ?: sdp.description
            if (fullSdp.isNotBlank() && fullSdp.length <= 10_000) {
                Log.d(TAG, "Sending WebRTC Offer to ${remotePeerId.take(8)} (${fullSdp.length}B)")
                onSendSignal(remotePeerId, "rtc_o", fullSdp, null, null, null)
            }
        }
    }

    /** Handles an incoming WebRTC SDP Offer (`"rtc_o"`) and replies with an Answer (`"rtc_a"`). */
    fun handleOffer(
        remotePeerId: String,
        remoteSdp: String,
        relayUrl: String?,
        fromWssPeerId: String?,
        offerId: String?,
    ) {
        if (remotePeerId.length < 8 || remoteSdp.isBlank()) return
        if (isPeerOpen(remotePeerId)) return
        if (peers.size >= maxPeers() && !peers.containsKey(remotePeerId)) return

        scope.launch(Dispatchers.IO) {
            val f = ensureFactory() ?: return@launch
            val peer = createPeerConnection(f, remotePeerId) ?: return@launch
            val okRemote = setRemoteDescription(
                peer.pc,
                SessionDescription(SessionDescription.Type.OFFER, remoteSdp),
            )
            if (!okRemote || peers[remotePeerId] !== peer) {
                closePeerInternal(remotePeerId, peer)
                return@launch
            }
            val answer = createSessionDescription(peer.pc, isOffer = false) ?: run {
                closePeerInternal(remotePeerId, peer)
                return@launch
            }
            if (peers[remotePeerId] !== peer) return@launch
            if (!setLocalDescription(peer.pc, answer)) {
                closePeerInternal(remotePeerId, peer)
                return@launch
            }
            withTimeoutOrNull(ICE_GATHER_TIMEOUT_MS) { peer.iceComplete.await() }
            if (peers[remotePeerId] !== peer) return@launch
            val fullSdp = runCatching { peer.pc.localDescription?.description }.getOrNull() ?: answer.description
            if (fullSdp.isNotBlank() && fullSdp.length <= 10_000) {
                Log.d(TAG, "Sending WebRTC Answer to ${remotePeerId.take(8)} (${fullSdp.length}B)")
                onSendSignal(remotePeerId, "rtc_a", fullSdp, relayUrl, fromWssPeerId, offerId)
            }
        }
    }

    /** Handles an incoming WebRTC SDP Answer (`"rtc_a"`) to complete the direct P2P channel. */
    fun handleAnswer(remotePeerId: String, remoteSdp: String) {
        if (remotePeerId.length < 8 || remoteSdp.isBlank()) return
        val peer = peers[remotePeerId] ?: return
        if (peer.pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) return
        scope.launch(Dispatchers.IO) {
            val ok = setRemoteDescription(
                peer.pc,
                SessionDescription(SessionDescription.Type.ANSWER, remoteSdp),
            )
            if (ok) {
                Log.d(TAG, "Applied WebRTC Answer from ${remotePeerId.take(8)}")
            } else {
                closePeer(remotePeerId)
            }
        }
    }

    /** Sends a UTF-8 JSON mesh frame to a specific peer over its open WebRTC DataChannel. */
    fun sendText(remotePeerId: String, jsonText: String): Boolean {
        val dc = peers[remotePeerId]?.dc ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        if (dc.bufferedAmount() > MAX_BUFFERED_BYTES) return false
        val bytes = jsonText.toByteArray(StandardCharsets.UTF_8)
        return runCatching {
            dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
        }.getOrDefault(false)
    }

    /** Broadcasts a UTF-8 JSON mesh frame to ALL open WebRTC DataChannel peers. Returns count sent. */
    fun broadcastText(jsonText: String): Int {
        if (peers.isEmpty()) return 0
        val bytes = jsonText.toByteArray(StandardCharsets.UTF_8)
        var sent = 0
        for (peer in peers.values) {
            val dc = peer.dc ?: continue
            if (dc.state() != DataChannel.State.OPEN) continue
            if (dc.bufferedAmount() > MAX_BUFFERED_BYTES) continue
            val ok = runCatching {
                dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
            }.getOrDefault(false)
            if (ok) sent++
        }
        return sent
    }

    /** Requests a full-clarity Progressive JXL thumbnail over an open direct WebRTC DataChannel. */
    fun requestThumb(remotePeerId: String, infoHash: String): Boolean {
        if (infoHash.length != 40) return false
        val dc = peers[remotePeerId]?.dc ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val buf = ByteBuffer.allocate(1 + 40)
        buf.put(BIN_THUMB_REQ)
        buf.put(infoHash.toByteArray(StandardCharsets.US_ASCII))
        buf.flip()
        return runCatching { dc.send(DataChannel.Buffer(buf, true)) }.getOrDefault(false)
    }

    /** Sends raw Progressive JXL thumbnail bytes directly over an open WebRTC DataChannel (zero Base64!). */
    fun sendThumbResponse(remotePeerId: String, infoHash: String, jxlBytes: ByteArray): Boolean {
        if (infoHash.length != 40 || jxlBytes.isEmpty() || jxlBytes.size > ProgressiveJxlThumb.MAX_HD_BYTES) return false
        val dc = peers[remotePeerId]?.dc ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        if (dc.bufferedAmount() > MAX_BUFFERED_BYTES) return false
        val buf = ByteBuffer.allocate(1 + 40 + jxlBytes.size)
        buf.put(BIN_THUMB_RES)
        buf.put(infoHash.toByteArray(StandardCharsets.US_ASCII))
        buf.put(jxlBytes)
        buf.flip()
        return runCatching { dc.send(DataChannel.Buffer(buf, true)) }.getOrDefault(false)
    }

    /** Sends a compact binary Bloom filter offer (`0x03`) over an open WebRTC DataChannel. */
    fun sendBloomOffer(remotePeerId: String, payload: ByteArray): Boolean {
        if (payload.isEmpty() || payload.size > CatalogBloomFilter.MAX_FILTER_BYTES + 16) return false
        val dc = peers[remotePeerId]?.dc ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        if (dc.bufferedAmount() > MAX_BUFFERED_BYTES) return false
        val buf = ByteBuffer.allocate(1 + payload.size)
        buf.put(BIN_BLOOM_OFFER)
        buf.put(payload)
        buf.flip()
        return runCatching { dc.send(DataChannel.Buffer(buf, true)) }.getOrDefault(false)
    }

    /** Sends a Zstd-compressed binary catalog delta chunk (`0x04`) over an open WebRTC DataChannel. */
    fun sendDeltaChunk(remotePeerId: String, compressedPayload: ByteArray): Boolean {
        if (compressedPayload.isEmpty() || compressedPayload.size > MeshDeltaCodec.MAX_COMPRESSED_BYTES) return false
        val dc = peers[remotePeerId]?.dc ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        if (dc.bufferedAmount() > MAX_BUFFERED_BYTES) return false
        val buf = ByteBuffer.allocate(1 + compressedPayload.size)
        buf.put(BIN_DELTA_CHUNK)
        buf.put(compressedPayload)
        buf.flip()
        return runCatching { dc.send(DataChannel.Buffer(buf, true)) }.getOrDefault(false)
    }

    /** Sends a 20-byte binary catalog digest (`0x05`) over an open WebRTC DataChannel. */
    fun sendSyncDigest(remotePeerId: String, payload: ByteArray): Boolean {
        if (payload.size != CatalogDigest.WIRE_BYTES) return false
        val dc = peers[remotePeerId]?.dc ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        if (dc.bufferedAmount() > MAX_BUFFERED_BYTES) return false
        val buf = ByteBuffer.allocate(1 + payload.size)
        buf.put(BIN_SYNC_DIGEST)
        buf.put(payload)
        buf.flip()
        return runCatching { dc.send(DataChannel.Buffer(buf, true)) }.getOrDefault(false)
    }

    /** Sends an explicit EOF marker (`0x06` + status byte) when a delta stream finishes so the receiver releases its sync lock. */
    fun sendDeltaEnd(remotePeerId: String, status: Byte = DELTA_END_COMPLETE): Boolean {
        val dc = peers[remotePeerId]?.dc ?: return false
        if (dc.state() != DataChannel.State.OPEN) return false
        val buf = ByteBuffer.allocate(2)
        buf.put(BIN_DELTA_END)
        buf.put(status)
        buf.flip()
        return runCatching { dc.send(DataChannel.Buffer(buf, true)) }.getOrDefault(false)
    }

    fun closePeer(remotePeerId: String) {
        closePeerInternal(remotePeerId, expectedPeer = null)
    }

    private fun disposePeerResources(peer: RtcPeer) {
        // Dispose off WebRTC's native signaling/observer thread to avoid native deadlock.
        scope.launch(Dispatchers.IO) {
            val dc = peer.dc
            peer.dc = null
            runCatching { dc?.unregisterObserver() }
            runCatching { dc?.close() }
            runCatching { dc?.dispose() }
            runCatching { peer.pc.close() }
            runCatching { peer.pc.dispose() }
        }
    }

    private fun closePeerInternal(remotePeerId: String, expectedPeer: RtcPeer?) {
        val removed = if (expectedPeer != null) {
            if (peers.remove(remotePeerId, expectedPeer)) expectedPeer else null
        } else {
            peers.remove(remotePeerId)
        } ?: return
        disposePeerResources(removed)
        onChannelClosed(remotePeerId)
    }

    fun pruneStale() {
        val now = System.currentTimeMillis()
        for ((pid, peer) in peers) {
            val dcState = peer.dc?.state()
            val connState = peer.pc.connectionState()
            val failed = connState == PeerConnection.PeerConnectionState.FAILED ||
                connState == PeerConnection.PeerConnectionState.CLOSED ||
                dcState == DataChannel.State.CLOSED
            val timedOut = dcState != DataChannel.State.OPEN && now - peer.createdAtMs > 30_000L
            if (failed || timedOut) {
                closePeer(pid)
            }
        }
        lastOfferAttemptAt.entries.removeIf { now - it.value > 120_000L }
    }

    fun closeAllPeers() {
        for (pid in peers.keys.toList()) {
            closePeer(pid)
        }
        lastOfferAttemptAt.clear()
    }

    fun shutdown() {
        for (pid in peers.keys.toList()) {
            closePeer(pid)
        }
        runCatching { factory?.dispose() }
        factory = null
    }

    private fun createPeerConnection(f: PeerConnectionFactory, remotePeerId: String): RtcPeer? {
        val config = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            stableWritableConnectionPingIntervalMs = if (lowPowerMode) 15_000 else 5_000
        }
        var holder: RtcPeer? = null
        val iceComplete = CompletableDeferred<Unit>()
        val pc = f.createPeerConnection(
            config,
            object : PeerConnection.Observer {
                override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                    if (state == PeerConnection.IceConnectionState.FAILED ||
                        state == PeerConnection.IceConnectionState.CLOSED
                    ) {
                        closePeerInternal(remotePeerId, holder)
                    }
                }
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) {
                        iceComplete.complete(Unit)
                    }
                }
                override fun onIceCandidate(candidate: IceCandidate?) {}
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                override fun onAddStream(stream: MediaStream?) {}
                override fun onRemoveStream(stream: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {
                    if (dc == null) return
                    holder?.dc = dc
                    attachDataChannel(remotePeerId, dc, holder)
                }
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
            },
        ) ?: return null
        val rtcPeer = RtcPeer(remotePeerId, pc, iceComplete = iceComplete)
        holder = rtcPeer
        val prev = peers.put(remotePeerId, rtcPeer)
        if (prev != null && prev !== rtcPeer) {
            disposePeerResources(prev)
        }
        return rtcPeer
    }

    private fun attachDataChannel(remotePeerId: String, dc: DataChannel, expectedPeer: RtcPeer? = null) {
        dc.registerObserver(
            object : DataChannel.Observer {
                override fun onBufferedAmountChange(previousAmount: Long) {}
                override fun onStateChange() {
                    val st = dc.state()
                    if (st == DataChannel.State.OPEN) {
                        Log.d(TAG, "WebRTC DataChannel OPEN with ${remotePeerId.take(8)} (total=${openPeerCount()})")
                        onChannelOpened(remotePeerId)
                    } else if (st == DataChannel.State.CLOSED) {
                        Log.d(TAG, "WebRTC DataChannel CLOSED with ${remotePeerId.take(8)}")
                        closePeerInternal(remotePeerId, expectedPeer)
                    }
                }
                override fun onMessage(buffer: DataChannel.Buffer) {
                    val data = buffer.data
                    val bytes = ByteArray(data.remaining())
                    data.get(bytes)
                    if (!buffer.binary) {
                        val text = String(bytes, StandardCharsets.UTF_8)
                        onTextFrame(remotePeerId, text)
                        return
                    }
                    if (bytes.isEmpty()) return
                    val op = bytes[0]
                    when (op) {
                        BIN_SYNC_DIGEST -> {
                            if (bytes.size > 1) {
                                val payload = bytes.copyOfRange(1, bytes.size)
                                scope.launch(Dispatchers.IO) { onSyncDigest(remotePeerId, payload) }
                            }
                            return
                        }
                        BIN_BLOOM_OFFER -> {
                            if (bytes.size > 1) {
                                val payload = bytes.copyOfRange(1, bytes.size)
                                scope.launch(Dispatchers.IO) { onBloomOffer(remotePeerId, payload) }
                            }
                            return
                        }
                        BIN_DELTA_CHUNK -> {
                            if (bytes.size > 1) {
                                val payload = bytes.copyOfRange(1, bytes.size)
                                scope.launch(Dispatchers.IO) { onDeltaChunk(remotePeerId, payload) }
                            }
                            return
                        }
                        BIN_DELTA_END -> {
                            val status = if (bytes.size >= 2) bytes[1] else DELTA_END_COMPLETE
                            scope.launch(Dispatchers.IO) { onDeltaEnd(remotePeerId, status) }
                            return
                        }
                    }
                    if (bytes.size < 41) return
                    val ih = String(bytes, 1, 40, StandardCharsets.US_ASCII)
                    when (op) {
                        BIN_THUMB_REQ -> onThumbRequest(remotePeerId, ih)
                        BIN_THUMB_RES -> {
                            val jxl = bytes.copyOfRange(41, bytes.size)
                            if (jxl.isNotEmpty()) onThumbResponse(remotePeerId, ih, jxl)
                        }
                    }
                }
            },
        )
    }

    private suspend fun createSessionDescription(pc: PeerConnection, isOffer: Boolean): SessionDescription? {
        val result = CompletableDeferred<SessionDescription?>()
        val observer = object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                result.complete(sdp)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) {
                result.complete(null)
            }
            override fun onSetFailure(error: String?) {}
        }
        if (isOffer) {
            pc.createOffer(observer, MediaConstraints())
        } else {
            pc.createAnswer(observer, MediaConstraints())
        }
        return withTimeoutOrNull(4_000L) { result.await() }
    }

    private suspend fun setLocalDescription(pc: PeerConnection, sdp: SessionDescription): Boolean {
        val result = CompletableDeferred<Boolean>()
        pc.setLocalDescription(
            object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() { result.complete(true) }
                override fun onCreateFailure(p0: String?) {}
                override fun onSetFailure(error: String?) { result.complete(false) }
            },
            sdp,
        )
        return withTimeoutOrNull(3_000L) { result.await() } ?: false
    }

    private suspend fun setRemoteDescription(pc: PeerConnection, sdp: SessionDescription): Boolean {
        val result = CompletableDeferred<Boolean>()
        pc.setRemoteDescription(
            object : SdpObserver {
                override fun onCreateSuccess(p0: SessionDescription?) {}
                override fun onSetSuccess() { result.complete(true) }
                override fun onCreateFailure(p0: String?) {}
                override fun onSetFailure(error: String?) { result.complete(false) }
            },
            sdp,
        )
        return withTimeoutOrNull(3_000L) { result.await() } ?: false
    }

    companion object {
        private const val TAG = "WebRtcMesh"
        private const val CHANNEL_LABEL = "tortube-mesh"
        private const val MAX_RTC_PEERS = 16
        private const val MAX_RTC_PEERS_BG = 4
        private const val ICE_GATHER_TIMEOUT_MS = 2_500L
        private const val MAX_BUFFERED_BYTES = 1_048_576L // 1 MB SCTP send buffer cap
        private const val BIN_THUMB_REQ: Byte = 0x01
        private const val BIN_THUMB_RES: Byte = 0x02
        private const val BIN_BLOOM_OFFER: Byte = 0x03
        private const val BIN_DELTA_CHUNK: Byte = 0x04
        private const val BIN_SYNC_DIGEST: Byte = 0x05
        private const val BIN_DELTA_END: Byte = 0x06
        const val DELTA_END_COMPLETE: Byte = 0x00
        const val DELTA_END_PARTIAL: Byte = 0x01
        const val DELTA_END_REFUSED: Byte = 0x02
    }
}
