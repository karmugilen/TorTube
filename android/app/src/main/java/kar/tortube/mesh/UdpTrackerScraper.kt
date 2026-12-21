package kar.tortube.mesh

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Pure BitTorrent BEP-15 UDP Tracker Scraper.
 * Queries standard open BitTorrent UDP trackers in a single batched UDP packet (up to 40 hashes)
 * to keep live `seeders` counts accurate on Home & Trending cards with zero central servers.
 */
object UdpTrackerScraper {
    private const val PROTOCOL_ID = 0x41727101980L
    private const val ACTION_CONNECT = 0
    private const val ACTION_SCRAPE = 2
    private const val SOCKET_TIMEOUT_MS = 2_500
    private const val MAX_BATCH = 40

    private val random = SecureRandom()

    private val TRACKERS = listOf(
        "tracker.opentrackr.org" to 1337,
        "open.stealth.si" to 80,
        "tracker.torrent.eu.org" to 451,
        "exodus.desync.com" to 6969,
    )

    data class ScrapeResult(
        val seeders: Int,
        val completed: Int,
        val leechers: Int,
    )

    /**
     * Scrapes live seeder/leecher counts for up to [MAX_BATCH] 40-char hex infoHashes.
     * Returns a map of lowercase infoHash -> best [ScrapeResult] across responding trackers.
     */
    suspend fun scrape(infoHashes: List<String>): Map<String, ScrapeResult> = withContext(Dispatchers.IO) {
        val clean = infoHashes
            .map { it.lowercase().filter { c -> c in '0'..'9' || c in 'a'..'f' } }
            .filter { it.length == 40 }
            .distinct()
            .take(MAX_BATCH)
        if (clean.isEmpty()) return@withContext emptyMap()

        val hashBytes = clean.mapNotNull(::hexToBytes20)
        if (hashBytes.isEmpty()) return@withContext emptyMap()

        val merged = HashMap<String, ScrapeResult>(clean.size)
        for ((host, port) in TRACKERS) {
            val res = runCatching { scrapeTracker(host, port, clean, hashBytes) }.getOrNull() ?: continue
            for ((ih, sr) in res) {
                val prev = merged[ih]
                if (prev == null || sr.seeders > prev.seeders) {
                    merged[ih] = sr
                }
            }
            // If we already got fresh non-zero counts from 2 trackers, stop early to save battery/bandwidth
            if (merged.values.count { it.seeders > 0 } >= (clean.size / 2).coerceAtLeast(1) &&
                host != TRACKERS.first().first
            ) {
                break
            }
        }
        merged
    }

    private fun scrapeTracker(
        host: String,
        port: Int,
        hashes: List<String>,
        hashBytes: List<ByteArray>,
    ): Map<String, ScrapeResult> {
        val addr = InetSocketAddress(InetAddress.getByName(host), port)
        DatagramSocket().use { sock ->
            sock.soTimeout = SOCKET_TIMEOUT_MS

            // 1. BEP-15 Connect
            val connectTx = random.nextInt()
            val connectReq = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                .putLong(PROTOCOL_ID)
                .putInt(ACTION_CONNECT)
                .putInt(connectTx)
                .array()
            sock.send(DatagramPacket(connectReq, connectReq.size, addr))

            val connectBuf = ByteArray(32)
            val connectRespPkt = DatagramPacket(connectBuf, connectBuf.size)
            sock.receive(connectRespPkt)
            if (connectRespPkt.length < 16) return emptyMap()
            val cr = ByteBuffer.wrap(connectBuf, 0, connectRespPkt.length).order(ByteOrder.BIG_ENDIAN)
            if (cr.int != ACTION_CONNECT || cr.int != connectTx) return emptyMap()
            val connectionId = cr.long

            // 2. BEP-15 Scrape
            val scrapeTx = random.nextInt()
            val scrapeReq = ByteBuffer.allocate(16 + hashBytes.size * 20).order(ByteOrder.BIG_ENDIAN)
                .putLong(connectionId)
                .putInt(ACTION_SCRAPE)
                .putInt(scrapeTx)
            for (hb in hashBytes) {
                scrapeReq.put(hb)
            }
            val reqBytes = scrapeReq.array()
            sock.send(DatagramPacket(reqBytes, reqBytes.size, addr))

            val respBuf = ByteArray(8 + hashBytes.size * 12 + 64)
            val respPkt = DatagramPacket(respBuf, respBuf.size)
            sock.receive(respPkt)
            if (respPkt.length < 8) return emptyMap()

            val sr = ByteBuffer.wrap(respBuf, 0, respPkt.length).order(ByteOrder.BIG_ENDIAN)
            if (sr.int != ACTION_SCRAPE || sr.int != scrapeTx) return emptyMap()

            val out = HashMap<String, ScrapeResult>(hashes.size)
            for (i in hashes.indices) {
                if (sr.remaining() < 12) break
                val seeders = sr.int.coerceAtLeast(0)
                val completed = sr.int.coerceAtLeast(0)
                val leechers = sr.int.coerceAtLeast(0)
                out[hashes[i]] = ScrapeResult(seeders, completed, leechers)
            }
            return out
        }
    }

    private fun hexToBytes20(hex: String): ByteArray? {
        if (hex.length != 40) return null
        val out = ByteArray(20)
        for (i in 0 until 20) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
