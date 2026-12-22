package kar.tortube.mesh

import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import kar.tortube.search.MediaMetadataParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * 20-byte catalog fingerprint exchanged first on WebRTC DataChannel open (`BIN_SYNC_DIGEST = 0x05`).
 *
 * Uses `cardCount + 64-bit modular sum of splitMix64(infoHash)` (order-independent and immune to
 * trivial XOR cancellation) so two already-synced peers finish in 20 bytes and skip Bloom exchange.
 */
data class CatalogDigest(
    val count: Int,
    val digest64: Long,
    val nodePrefix: Int,
    val fillPct: Int,
    val minHotSeeders: Int,
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(WIRE_BYTES)
        buf.put(VERSION)
        buf.putInt(count.coerceAtLeast(0))
        buf.putLong(digest64)
        buf.putInt(nodePrefix)
        buf.put(fillPct.coerceIn(0, 100).toByte())
        buf.putShort(minHotSeeders.coerceIn(0, 65535).toShort())
        return buf.array()
    }

    companion object {
        private const val VERSION: Byte = 1
        const val WIRE_BYTES = 20

        fun decode(payload: ByteArray): CatalogDigest? {
            if (payload.size != WIRE_BYTES) return null
            val buf = ByteBuffer.wrap(payload)
            if (buf.get() != VERSION) return null
            val count = buf.getInt().coerceAtLeast(0)
            val digest64 = buf.getLong()
            val nodePrefix = buf.getInt()
            val fillPct = (buf.get().toInt() and 0xFF).coerceIn(0, 100)
            val minHotSeeders = buf.getShort().toInt() and 0xFFFF
            return CatalogDigest(count, digest64, nodePrefix, fillPct, minHotSeeders)
        }
    }
}

/** Shared deterministic hash & XOR-affinity utilities for 40-char hex SHA-1 infohashes. */
object MeshHashMath {
    /** Parses the first 8 hex chars (32 bits) of an infoHash or nodeId into a signed Int. */
    fun prefix32(hex: String): Int {
        if (hex.length < 8) return 0
        var acc = 0
        for (i in 0 until 8) {
            val c = hex[i]
            val d = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> return 0
            }
            acc = (acc shl 4) or d
        }
        return acc
    }

    /** Unsigned 32-bit Kademlia XOR distance between [nodePrefix] and the first 4 bytes of [infoHash]. */
    fun xorDistance32(nodePrefix: Int, infoHash: String): UInt =
        (nodePrefix xor prefix32(infoHash)).toUInt()

    /** Order-independent 64-bit contribution of an infoHash to the modular-sum catalog digest. */
    fun digestContribution(infoHash: String): Long {
        val raw = parseHexLong(infoHash, 0) ?: return 0L
        return splitMix64(raw)
    }

    internal fun parseHexLong(s: String, offset: Int): Long? {
        if (s.length < offset + 16) return null
        var acc = 0L
        for (i in offset until offset + 16) {
            val c = s[i]
            val d = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'f' -> c - 'a' + 10
                in 'A'..'F' -> c - 'A' + 10
                else -> return null
            }
            acc = (acc shl 4) or d.toLong()
        }
        return acc
    }

    internal fun splitMix64(z0: Long): Long {
        var z = z0 + -7046029254386353131L
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }
}

/**
 * Compact salted Bloom filter over 40-char hex SHA-1 BitTorrent infohashes (`BIN_BLOOM_OFFER = 0x03`).
 *
 * Includes [nodePrefix], [fillPct], and [minHotSeeders] in the 15-byte header so when a peer
 * approaches its 100 MB storage cap (`fillPct >= 80`), senders only transmit Hot Core cards or
 * cards in that peer's unique XOR neighborhood — preventing sync-eviction thrashing and ensuring
 * every peer retains a distinct long-tail slice of the mesh.
 */
class CatalogBloomFilter(
    val seed: Int,
    val k: Int,
    val bits: ByteArray,
    val nodePrefix: Int = 0,
    val fillPct: Int = 0,
    val minHotSeeders: Int = 0,
) {
    val bitCount: Int = bits.size * 8

    fun isEmptyFilter(): Boolean = bits.isEmpty()

    fun isNearFull(): Boolean = fillPct >= NEAR_FULL_PCT

    fun add(infoHash: String) {
        if (bitCount <= 0) return
        val (h1, h2) = hashPair(infoHash, seed) ?: return
        val m = bitCount.toLong()
        for (i in 0 until k) {
            val combined = (h1 + i.toLong() * h2) and Long.MAX_VALUE
            val bit = (combined % m).toInt()
            bits[bit ushr 3] = (bits[bit ushr 3].toInt() or (1 shl (bit and 7))).toByte()
        }
    }

    fun mightContain(infoHash: String): Boolean {
        if (bitCount <= 0) return false
        val (h1, h2) = hashPair(infoHash, seed) ?: return false
        val m = bitCount.toLong()
        for (i in 0 until k) {
            val combined = (h1 + i.toLong() * h2) and Long.MAX_VALUE
            val bit = (combined % m).toInt()
            if ((bits[bit ushr 3].toInt() and (1 shl (bit and 7))) == 0) {
                return false
            }
        }
        return true
    }

    /**
     * Returns true when this peer should receive [infoHash] during delta sync:
     * - Never if [mightContain] says the peer already has it.
     * - Below 80% storage fill: accept all missing cards (full replication for fast local search).
     * - At >= 80% storage fill: accept only Hot Core cards (live watchers or seeders >= [minHotSeeders])
     *   OR cards inside this peer's unique XOR neighborhood (top 50% closest, tightening to 25% at >= 92%).
     */
    fun acceptsCard(infoHash: String, seedersCount: Int, watchersCount: Int): Boolean {
        if (mightContain(infoHash)) return false
        if (!isNearFull()) return true
        val hotFloor = minHotSeeders.coerceAtLeast(10)
        if (watchersCount > 0 || seedersCount >= hotFloor) return true
        val dist = MeshHashMath.xorDistance32(nodePrefix, infoHash)
        val maxDist = if (fillPct >= 92) 0x3FFF_FFFFu else 0x7FFF_FFFFu
        return dist <= maxDist
    }

    /**
     * Wire format (15-byte header + [bits]):
     * [version:1B][seed:4B BE][k:1B][fillPct:1B][minHotSeeders:2B BE][nodePrefix:4B BE][byteLen:2B BE][bits...]
     */
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(HEADER_BYTES + bits.size)
        buf.put(VERSION)
        buf.putInt(seed)
        buf.put(k.coerceIn(1, 16).toByte())
        buf.put(fillPct.coerceIn(0, 100).toByte())
        buf.putShort(minHotSeeders.coerceIn(0, 65535).toShort())
        buf.putInt(nodePrefix)
        buf.putShort(bits.size.toShort())
        if (bits.isNotEmpty()) {
            buf.put(bits)
        }
        return buf.array()
    }

    companion object {
        private const val VERSION: Byte = 2
        private const val HEADER_BYTES = 15
        const val NEAR_FULL_PCT = 80
        const val MIN_FILTER_BYTES = 1024
        const val MAX_FILTER_BYTES = 48_000 // Safe headroom under 64 KB WebRTC SCTP limit
        private const val BITS_PER_ITEM_TARGET = 9.6 // ~1% FPR at k = 7

        fun createForCount(
            expectedItems: Int,
            seed: Int,
            nodePrefix: Int = 0,
            fillPct: Int = 0,
            minHotSeeders: Int = 0,
        ): CatalogBloomFilter {
            if (expectedItems <= 0) {
                return CatalogBloomFilter(
                    seed = seed,
                    k = 1,
                    bits = ByteArray(0),
                    nodePrefix = nodePrefix,
                    fillPct = fillPct,
                    minHotSeeders = minHotSeeders,
                )
            }
            val rawBytes = ceil(expectedItems * BITS_PER_ITEM_TARGET / 8.0).toInt()
            val clampedBytes = rawBytes.coerceIn(MIN_FILTER_BYTES, MAX_FILTER_BYTES)
            val bitCount = clampedBytes * 8
            val optimalK = ((bitCount.toDouble() / expectedItems.toDouble()) * ln(2.0))
                .roundToInt()
                .coerceIn(2, 7)
            return CatalogBloomFilter(
                seed = seed,
                k = optimalK,
                bits = ByteArray(clampedBytes),
                nodePrefix = nodePrefix,
                fillPct = fillPct,
                minHotSeeders = minHotSeeders,
            )
        }

        fun decode(payload: ByteArray): CatalogBloomFilter? {
            if (payload.size < HEADER_BYTES) return null
            val buf = ByteBuffer.wrap(payload)
            if (buf.get() != VERSION) return null
            val seed = buf.getInt()
            val k = buf.get().toInt() and 0xFF
            val fillPct = (buf.get().toInt() and 0xFF).coerceIn(0, 100)
            val minHotSeeders = buf.getShort().toInt() and 0xFFFF
            val nodePrefix = buf.getInt()
            val byteLen = buf.getShort().toInt() and 0xFFFF
            if (k !in 1..16) return null
            if (byteLen > MAX_FILTER_BYTES || payload.size != HEADER_BYTES + byteLen) return null
            val bits = ByteArray(byteLen)
            if (byteLen > 0) buf.get(bits)
            return CatalogBloomFilter(
                seed = seed,
                k = k,
                bits = bits,
                nodePrefix = nodePrefix,
                fillPct = fillPct,
                minHotSeeders = minHotSeeders,
            )
        }

        private fun hashPair(infoHash: String, seed: Int): Pair<Long, Long>? {
            if (infoHash.length < 32) return null
            val raw1 = MeshHashMath.parseHexLong(infoHash, 0) ?: return null
            val raw2 = MeshHashMath.parseHexLong(infoHash, 16) ?: return null
            val s = seed.toLong()
            val h1 = MeshHashMath.splitMix64(raw1 xor (s * -7046029254386353131L))
            var h2 = MeshHashMath.splitMix64(raw2 xor (s * -4658895280553007687L) xor h1)
            if (h2 == 0L) h2 = 0x9e3779b97f4a7c15uL.toLong()
            return h1 to h2
        }
    }
}

/**
 * Zstd-compressed JSONL batch codec for WebRTC delta sync (`BIN_DELTA_CHUNK = 0x04`).
 *
 * - Automatically splits oversized batches so every compressed frame stays <= [SAFE_CHUNK_BYTES].
 * - Enforces a strict decompressed byte ceiling against zip-bomb frames.
 * - Clamps remote timestamps (`<= now`) and caps unverified remote `seedersCount` (`<= 250`)
 *   so a malicious peer cannot hijack the Hot Core or search ranking.
 */
object MeshDeltaCodec {
    private val json = Json { ignoreUnknownKeys = true }
    const val MAX_COMPRESSED_BYTES = 56_000
    const val SAFE_CHUNK_BYTES = 44_000
    const val MAX_REMOTE_SEEDERS = 250
    private const val MAX_DECOMPRESSED_BYTES = 1_500_000 // 1.5 MB safety cap per chunk
    private const val MAX_CARDS_PER_CHUNK = 400

    /** Encodes [cards] into one or more Zstd chunks guaranteed to fit under [maxCompressedBytes]. */
    fun encodeChunks(
        cards: List<MeshVideoCard>,
        maxCompressedBytes: Int = SAFE_CHUNK_BYTES,
    ): List<ByteArray> {
        if (cards.isEmpty()) return emptyList()
        val single = encodeSingleChunk(cards)
        if (single.size <= maxCompressedBytes || cards.size <= 1) {
            return if (single.size <= MAX_COMPRESSED_BYTES) listOf(single) else emptyList()
        }
        val mid = cards.size / 2
        return encodeChunks(cards.subList(0, mid), maxCompressedBytes) +
            encodeChunks(cards.subList(mid, cards.size), maxCompressedBytes)
    }

    fun encodeSingleChunk(cards: List<MeshVideoCard>): ByteArray {
        if (cards.isEmpty()) return ByteArray(0)
        val baos = ByteArrayOutputStream(8192)
        ZstdOutputStream(baos, 3).use { zos ->
            for (card in cards) {
                val obj = buildJsonObject {
                    put("ih", card.infoHash)
                    put("ti", card.title.take(160))
                    if (card.sizeBytes > 0L) put("sz", card.sizeBytes)
                    if (card.category.isNotBlank() && card.category != "Movies") put("cat", card.category)
                    card.codec?.takeIf { it.isNotBlank() }?.let { put("co", it) }
                    card.resolution?.takeIf { it.isNotBlank() }?.let { put("re", it) }
                    if (card.isHdr) put("hd", true)
                    if (card.audioLanguages.isNotEmpty()) put("al", card.audioLanguages.joinToString(","))
                    if (card.hasSubtitles) put("su", true)
                    if (card.seedersCount > 0) put("sc", card.seedersCount.coerceAtMost(MAX_REMOTE_SEEDERS))
                    if (card.updatedAtMs > 0L) put("ts", card.updatedAtMs)
                }
                val line = obj.toString() + "\n"
                zos.write(line.toByteArray(StandardCharsets.UTF_8))
            }
        }
        return baos.toByteArray()
    }

    fun decodeChunk(
        compressed: ByteArray,
        originPeerId: String,
        magnetBuilder: (infoHash: String, title: String) -> String,
    ): List<MeshVideoCard> {
        if (compressed.isEmpty() || compressed.size > MAX_COMPRESSED_BYTES) return emptyList()
        val raw = runCatching {
            val out = ByteArrayOutputStream(compressed.size * 4)
            ZstdInputStream(ByteArrayInputStream(compressed)).use { zis ->
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val n = zis.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_DECOMPRESSED_BYTES) return emptyList()
                    out.write(buf, 0, n)
                }
            }
            out.toString(StandardCharsets.UTF_8.name())
        }.getOrNull() ?: return emptyList()

        val now = System.currentTimeMillis()
        val cards = ArrayList<MeshVideoCard>(128)
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val obj = runCatching { json.parseToJsonElement(line).jsonObject }.getOrNull() ?: continue
            val ih = obj["ih"]?.jsonPrimitive?.content?.trim()?.lowercase()?.take(40) ?: continue
            if (ih.length != 40 || !ih.all { it in '0'..'9' || it in 'a'..'f' }) continue
            val title = obj["ti"]?.jsonPrimitive?.content?.trim()?.take(160) ?: continue
            if (title.isBlank()) continue
            val parsed = MediaMetadataParser.parse(title)
            val audio = obj["al"]?.jsonPrimitive?.content
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.take(6)
                ?: parsed.languages
            val rawTs = obj["ts"]?.jsonPrimitive?.longOrNull ?: now
            val ts = if (rawTs in 1L..now) rawTs else now
            val remoteSeeders = (obj["sc"]?.jsonPrimitive?.intOrNull ?: 0)
                .coerceIn(0, MAX_REMOTE_SEEDERS)
            cards.add(
                MeshVideoCard(
                    infoHash = ih,
                    title = title,
                    magnet = magnetBuilder(ih, title),
                    sizeBytes = obj["sz"]?.jsonPrimitive?.longOrNull?.coerceAtLeast(0L) ?: 0L,
                    category = obj["cat"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "Movies",
                    codec = obj["co"]?.jsonPrimitive?.content ?: parsed.codec?.shortLabel,
                    resolution = obj["re"]?.jsonPrimitive?.content ?: parsed.resolution?.label,
                    isHdr = obj["hd"]?.jsonPrimitive?.booleanOrNull ?: parsed.isHdr,
                    audioLanguages = audio,
                    hasSubtitles = obj["su"]?.jsonPrimitive?.booleanOrNull ?: parsed.isSub,
                    seedersCount = remoteSeeders,
                    holdersCount = 1,
                    updatedAtMs = ts,
                    isLocal = false,
                    originPeerId = originPeerId,
                ),
            )
            if (cards.size >= MAX_CARDS_PER_CHUNK) break
        }
        return cards
    }
}
