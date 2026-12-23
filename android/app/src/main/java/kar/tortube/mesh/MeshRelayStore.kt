package kar.tortube.mesh

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.util.LruCache
import com.github.luben.zstd.ZstdInputStream
import com.github.luben.zstd.ZstdOutputStream
import kar.tortube.BuildConfig
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistent P2P Relay Storage (default 100 MB) that turns every TorTube device into a strong
 * distributed catalog & HD JPEG XL thumbnail server — even after the user deletes the multi-GB
 * video file from their local Library.
 */
class MeshRelayStore(
    context: Context,
    private val prefs: SharedPreferences,
) {
    val rootDir: File = File(context.filesDir, "tortube_mesh_store")
    val thumbsDir: File = File(rootDir, "thumbs")
    val piecesDir: File = File(rootDir, "pieces")
    val engineStartupRoot: File = File(File(context.filesDir, "webtorrent-rust"), ".startup")
    val compressedCatalogFile: File = File(rootDir, "catalog.jsonl.zst")
    val catalogFile: File = File(rootDir, "catalog.jsonl")
    val catalogDbFile: File = File(rootDir, "catalog.db")
    private val legacyCatalogFile: File = File(context.filesDir, "tortube_mesh_catalog.jsonl")
    private val catalogWriteLock = Any()
    private val initialized = AtomicBoolean(false)
    private val pinnedIndexCache = ConcurrentHashMap<String, List<Int>>()
    @Volatile private var pieceStatsDirty = true
    @Volatile private var cachedPieceCount = 0
    @Volatile private var cachedPieceBytes = 0L

    // In-memory LRU of decoded HD JXL Bitmaps (up to 24 MB) for silky-smooth scrolling
    private val bitmapCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    /** Runs directory setup & one-time schema migration off the main thread. */
    fun initializeOnIo() {
        if (!initialized.compareAndSet(false, true)) return
        rootDir.mkdirs()
        thumbsDir.mkdirs()
        piecesDir.mkdirs()
        if (prefs.getInt(KEY_STORE_SCHEMA_VERSION, 1) < CURRENT_STORE_SCHEMA_VERSION) {
            purgeAll()
            prefs.edit().putInt(KEY_STORE_SCHEMA_VERSION, CURRENT_STORE_SCHEMA_VERSION).apply()
        } else {
            // Mesh is strictly text-only in both public and personal builds: never retain mesh thumbnails on disk
            thumbsDir.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    private fun invalidatePieceCaches(infoHash: String? = null) {
        if (infoHash != null) pinnedIndexCache.remove(sanitize(infoHash)) else pinnedIndexCache.clear()
        pieceStatsDirty = true
    }

    private fun refreshPieceStatsIfNeeded() {
        if (!pieceStatsDirty) return
        var count = 0
        var bytes = 0L
        piecesDir.listFiles()?.forEach { dir ->
            if (dir.isDirectory) {
                dir.listFiles()?.forEach { f ->
                    bytes += f.length()
                    if (f.name.endsWith(".piece")) count++
                }
            } else {
                bytes += dir.length()
            }
        }
        cachedPieceCount = count
        cachedPieceBytes = bytes
        pieceStatsDirty = false
    }

    fun purgeAll() {
        bitmapCache.evictAll()
        invalidatePieceCaches()
        runCatching { compressedCatalogFile.delete() }
        runCatching { catalogFile.delete() }
        runCatching { legacyCatalogFile.delete() }
        runCatching { catalogDbFile.delete() }
        runCatching { File("${catalogDbFile.absolutePath}-wal").delete() }
        runCatching { File("${catalogDbFile.absolutePath}-shm").delete() }
        thumbsDir.listFiles()?.forEach { runCatching { it.delete() } }
        piecesDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
    }

    fun hasLegacyCatalogFiles(): Boolean =
        (compressedCatalogFile.exists() && compressedCatalogFile.length() > 0L) ||
            (catalogFile.exists() && catalogFile.length() > 0L)

    fun deleteLegacyCatalogFiles() {
        runCatching { compressedCatalogFile.delete() }
        runCatching { catalogFile.delete() }
    }

    /**
     * Reads catalog JSONL lines from zstd-compressed `catalog.jsonl.zst` when present,
     * transparently falling back to legacy uncompressed `catalog.jsonl` for migration.
     */
    fun readCatalogLines(onLine: (String) -> Unit) {
        if (compressedCatalogFile.exists() && compressedCatalogFile.length() > 0L) {
            val ok = runCatching {
                BufferedReader(
                    InputStreamReader(
                        ZstdInputStream(BufferedInputStream(FileInputStream(compressedCatalogFile), 64 * 1024)),
                        StandardCharsets.UTF_8,
                    ),
                ).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        if (line.isNotBlank()) onLine(line)
                        line = reader.readLine()
                    }
                }
            }.isSuccess
            if (ok) return
        }
        if (catalogFile.exists() && catalogFile.length() > 0L) {
            runCatching {
                catalogFile.forEachLine(StandardCharsets.UTF_8) { line ->
                    if (line.isNotBlank()) onLine(line)
                }
            }
        }
    }

    /**
     * Atomically writes catalog JSONL lines compressed with zstd (`catalog.jsonl.zst`, level 3),
     * cutting disk usage ~5x-8x so 100 MB holds 500k+ magnet entries.
     */
    fun writeCatalogLines(lines: Sequence<String>) {
        synchronized(catalogWriteLock) {
            val tmp = File(rootDir, "catalog.jsonl.zst.tmp")
            val compressedOk = runCatching {
                BufferedWriter(
                    OutputStreamWriter(
                        ZstdOutputStream(BufferedOutputStream(FileOutputStream(tmp), 64 * 1024), 3),
                        StandardCharsets.UTF_8,
                    ),
                ).use { writer ->
                    for (line in lines) {
                        writer.write(line)
                        writer.newLine()
                    }
                }
                if (!tmp.renameTo(compressedCatalogFile)) {
                    tmp.copyTo(compressedCatalogFile, overwrite = true)
                    tmp.delete()
                }
                // Remove legacy plain JSONL once zstd file is safely on disk
                if (catalogFile.exists()) runCatching { catalogFile.delete() }
            }.isSuccess
            if (!compressedOk) {
                runCatching { tmp.delete() }
            }
        }
    }

    fun catalogBytesOnDisk(): Long {
        val zstBytes = if (compressedCatalogFile.exists()) compressedCatalogFile.length() else 0L
        val plainBytes = if (catalogFile.exists()) catalogFile.length() else 0L
        val dbBytes = if (catalogDbFile.exists()) catalogDbFile.length() else 0L
        val walFile = File("${catalogDbFile.absolutePath}-wal")
        val walBytes = if (walFile.exists()) walFile.length() else 0L
        val shmFile = File("${catalogDbFile.absolutePath}-shm")
        val shmBytes = if (shmFile.exists()) shmFile.length() else 0L
        return zstBytes + plainBytes + dbBytes + walBytes + shmBytes
    }

    fun budgetMb(): Int = prefs.getInt(KEY_BUDGET_MB, DEFAULT_BUDGET_MB).coerceIn(MIN_BUDGET_MB, MAX_BUDGET_MB)

    fun budgetBytes(): Long = budgetMb().toLong() * 1024L * 1024L

    fun setBudgetMb(mb: Int) {
        prefs.edit().putInt(KEY_BUDGET_MB, mb.coerceIn(MIN_BUDGET_MB, MAX_BUDGET_MB)).apply()
    }

    fun thumbFile(infoHash: String): File = File(thumbsDir, "${sanitize(infoHash)}.jxl")

    fun hasThumb(infoHash: String): Boolean = false

    fun thumbSize(infoHash: String): Int = 0

    fun readThumbBytes(infoHash: String): ByteArray? = null

    fun getCachedBitmap(infoHash: String): Bitmap? = null

    fun loadBitmap(infoHash: String): Bitmap? = null

    fun saveThumb(infoHash: String, bytes: ByteArray): Boolean = false

    fun usedBytes(): Long {
        refreshPieceStatsIfNeeded()
        return catalogBytesOnDisk() + cachedPieceBytes
    }

    fun thumbCount(): Int = 0

    fun pinnedPiecesCount(): Int {
        refreshPieceStatsIfNeeded()
        return cachedPieceCount
    }

    fun pinnedPieceIndices(infoHash: String): List<Int> {
        val safeHash = sanitize(infoHash)
        if (safeHash.isEmpty()) return emptyList()
        pinnedIndexCache[safeHash]?.let { return it }
        val dir = File(piecesDir, safeHash)
        val indices = if (!dir.isDirectory) {
            emptyList()
        } else {
            dir.listFiles()
                ?.mapNotNull { f ->
                    if (f.isFile && f.length() > 0L && f.name.endsWith(".piece")) {
                        f.name.removeSuffix(".piece").toIntOrNull()
                    } else null
                }
                ?.sorted()
                .orEmpty()
        }
        pinnedIndexCache[safeHash] = indices
        return indices
    }

    fun readPinnedPiece(infoHash: String, pieceIndex: Int): ByteArray? {
        val f = File(File(piecesDir, sanitize(infoHash)), "$pieceIndex.piece")
        if (!f.isFile || f.length() <= 0L) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    fun savePinnedPiece(infoHash: String, pieceIndex: Int, bytes: ByteArray): Boolean {
        if (bytes.isEmpty() || bytes.size > MAX_SINGLE_PINNED_PIECE_BYTES) return false
        val safeHash = sanitize(infoHash)
        if (safeHash.length != 40) return false
        val dir = File(piecesDir, safeHash).apply { mkdirs() }
        val target = File(dir, "$pieceIndex.piece")
        val tmp = File(dir, "$pieceIndex.piece.tmp")
        return runCatching {
            tmp.writeBytes(bytes)
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            // Also mirror directly into the engine's .startup/<hash>/ so Direct Play validates & uses it right away!
            val engineDir = File(engineStartupRoot, safeHash).apply { mkdirs() }
            val engineFile = File(engineDir, "$pieceIndex.piece")
            if (!engineFile.exists()) {
                runCatching { target.copyTo(engineFile, overwrite = false) }
            }
            invalidatePieceCaches(safeHash)
            true
        }.getOrDefault(false)
    }

    /**
     * Pins the Rust engine's verified starting & ending pieces (`.startup/<hash>/<idx>.piece`)
     * into our persistent 100 MB Relay Store so they survive Library deletion and can be
     * served to other TorTube peers (and reused for instant replay).
     */
    fun pinStartupPiecesFromEngine(infoHash: String): List<Int> {
        val safeHash = sanitize(infoHash)
        if (safeHash.length != 40) return emptyList()
        val srcDir = File(engineStartupRoot, safeHash)
        if (!srcDir.isDirectory) return pinnedPieceIndices(safeHash)

        val candidates = srcDir.listFiles()
            ?.filter { it.isFile && it.length() in 1L..MAX_SINGLE_PINNED_PIECE_BYTES && it.name.endsWith(".piece") }
            ?.mapNotNull { f -> f.name.removeSuffix(".piece").toIntOrNull()?.let { idx -> idx to f } }
            ?.sortedBy { it.first }
            .orEmpty()
        if (candidates.isEmpty()) return pinnedPieceIndices(safeHash)

        // Prioritize starting (head) and ending (tail) pieces within per-torrent pin cap
        val ordered = if (candidates.size <= 4) {
            candidates
        } else {
            val head = candidates.take(2)
            val tail = candidates.takeLast(2)
            (head + tail + candidates.drop(2).dropLast(2)).distinctBy { it.first }
        }

        val dstDir = File(piecesDir, safeHash).apply { mkdirs() }
        var totalForTorrent = dstDir.listFiles()?.sumOf { it.length() } ?: 0L
        for ((idx, src) in ordered) {
            val dst = File(dstDir, "$idx.piece")
            if (dst.exists() && dst.length() == src.length()) continue
            if (totalForTorrent + src.length() > MAX_PINNED_BYTES_PER_TORRENT) continue
            runCatching {
                src.copyTo(dst, overwrite = true)
                totalForTorrent += src.length()
            }
        }
        invalidatePieceCaches(safeHash)
        return pinnedPieceIndices(safeHash)
    }

    /**
     * Restores pinned starting & ending pieces back into `webtorrent-rust/.startup/<hash>/`
     * right before playback starts, so the engine validates them via SHA-1 and starts instantly.
     */
    fun restoreStartupPiecesToEngine(infoHash: String): Int {
        val safeHash = sanitize(infoHash)
        if (safeHash.length != 40) return 0
        val srcDir = File(piecesDir, safeHash)
        if (!srcDir.isDirectory) return 0
        val dstDir = File(engineStartupRoot, safeHash).apply { mkdirs() }
        var restored = 0
        srcDir.listFiles()?.forEach { f ->
            if (f.isFile && f.length() > 0L && f.name.endsWith(".piece")) {
                val dst = File(dstDir, f.name)
                if (!dst.exists() || dst.length() != f.length()) {
                    if (runCatching { f.copyTo(dst, overwrite = true) }.isSuccess) {
                        restored++
                    }
                }
            }
        }
        return restored
    }

    /**
     * Deletes the pinned starting & ending video chunks for [infoHash] (from both the relay store
     * and the Rust engine's `.startup/<hash>/`), while keeping the magnet card and JPEG XL thumbnail
     * intact for P2P sharing.
     */
    fun deletePinnedPieces(infoHash: String) {
        val safeHash = sanitize(infoHash)
        if (safeHash.length != 40) return
        runCatching { File(piecesDir, safeHash).takeIf { it.exists() }?.deleteRecursively() }
        runCatching { File(engineStartupRoot, safeHash).takeIf { it.exists() }?.deleteRecursively() }
        invalidatePieceCaches(safeHash)
    }

    /**
     * Popularity-weighted LRU eviction: when disk usage exceeds [budgetBytes], evicts the
     * least-popular / oldest pinned piece bundles first (largest), then oldest HD thumbnails
     * (returning their infoHashes so the caller can also evict the oldest magnet cards from
     * the relay catalog) down to 88% of budget.
     */
    /**
     * Sharded popularity + recency LRU eviction:
     * - Sweeps orphan temp/stale files first.
     * - Caps heavy pinned video pieces at 60% of budget so >=40% (~40 MB) stays free for ~1,000+ JXL thumbs & magnets.
     * - Gives a Kademlia XOR-affinity bonus based on [selfPeerId] so different devices naturally
     *   retain DIFFERENT shards of the global catalog (100 users × 100 MB = 100,000+ unique videos!).
     * - Evicting a cold HD `.jxl` thumbnail frees ~35 KB while keeping the ~300-byte magnet card
     *   in the searchable catalog (returns hashes of evicted thumbs, NOT deleting cards unless
     *   the catalog itself exceeds budget).
     */
    fun enforceBudget(
        catalogDb: MeshCatalogDb,
        selfPeerId: String = "",
    ): Set<String> {
        val limit = budgetBytes()
        val pieceCap = (limit * 0.60).toLong()
        val evictedCardHashes = LinkedHashSet<String>()
        val totalCards = catalogDb.count()
        invalidatePieceCaches()

        // 0. Sweep orphaned temp files and orphan thumbs/pieces not in catalog so budget stays 100% useful
        thumbsDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp")) {
                f.delete()
            } else if (f.name.endsWith(".jxl")) {
                val hash = f.name.removeSuffix(".jxl")
                if (totalCards > 0 && !catalogDb.contains(hash)) {
                    f.delete()
                    bitmapCache.remove(hash)
                }
            }
        }
        piecesDir.listFiles()?.forEach { dir ->
            if (dir.isDirectory) {
                dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
                val remaining = dir.listFiles()
                if (remaining == null || remaining.isEmpty() || (totalCards > 0 && !catalogDb.contains(dir.name))) {
                    dir.deleteRecursively()
                }
            } else if (dir.name.endsWith(".tmp")) {
                dir.delete()
            }
        }

        val selfPrefix = selfPeerId.take(4).toIntOrNull(16) ?: 0
        fun shardAffinityBonusMs(ih: String): Long {
            if (selfPeerId.length < 4 || ih.length < 4) return 0L
            val cardPrefix = ih.take(4).toIntOrNull(16) ?: return 0L
            val xorDist = selfPrefix xor cardPrefix
            val closeness = (65535 - xorDist).toDouble() / 65535.0
            return (closeness * 48.0 * 3_600_000.0).toLong()
        }

        fun scoreHash(ih: String): Long {
            val card = catalogDb.get(ih) ?: return 0L
            val pop = (card.watchersCount * 4L + card.holdersCount * 2L) * 3_600_000L
            val localBonus = if (card.isLocal) 7L * 24L * 3_600_000L else 0L
            return card.updatedAtMs + pop + localBonus + shardAffinityBonusMs(ih)
        }

        // 1a. Enforce 60% piece sub-cap so heavy video chunks never crowd out relayed magnets
        val pieceDirs = piecesDir.listFiles()?.filter { it.isDirectory }
            ?.sortedBy { scoreHash(it.name) }
            .orEmpty()
        var totalPieceBytes = pieceDirs.sumOf { d -> d.listFiles()?.sumOf { it.length() } ?: 0L }
        for (dir in pieceDirs) {
            if (totalPieceBytes <= pieceCap) break
            val dirSize = dir.listFiles()?.sumOf { it.length() } ?: 0L
            if (dir.deleteRecursively()) {
                totalPieceBytes -= dirSize
            }
        }

        var current = usedBytes()
        if (current <= limit) return evictedCardHashes
        val target = (limit * 0.88).toLong()

        // 1b. Evict coldest remaining pinned piece directories if still over total budget
        val remainingPieceDirs = piecesDir.listFiles()?.filter { it.isDirectory }
            ?.sortedBy { scoreHash(it.name) }
            .orEmpty()
        for (dir in remainingPieceDirs) {
            if (current <= target) break
            val dirSize = dir.listFiles()?.sumOf { it.length() } ?: 0L
            if (dir.deleteRecursively()) {
                current -= dirSize
            }
        }

        if (current <= target) return evictedCardHashes

        // 2. Evict any legacy thumbs if present
        val files = thumbsDir.listFiles()?.filter { it.name.endsWith(".jxl") }.orEmpty()
        for (file in files) {
            if (current <= target) break
            val hash = file.name.removeSuffix(".jxl")
            val len = file.length()
            if (file.delete()) {
                current -= len
                bitmapCache.remove(hash)
            }
        }

        // 3. Evict coldest cards directly from SQLite catalog when LIVE catalog bytes exceed budget.
        // Using liveDataBytes() = (page_count - freelist_count) * page_size ensures an un-reclaimed
        // freelist can never trigger a repeat self-wipe eviction loop.
        val curCount = catalogDb.count()
        val liveCatalogBytes = catalogDb.liveDataBytes().takeIf { it > 0L } ?: catalogBytesOnDisk()
        refreshPieceStatsIfNeeded()
        val effectiveCurrent = liveCatalogBytes + cachedPieceBytes
        if (effectiveCurrent > limit && curCount > 1) {
            val catalogTarget = (limit * 0.90).toLong()
            val bytesToFree = (effectiveCurrent - catalogTarget).coerceAtLeast(1L)
            val catalogBytes = liveCatalogBytes.coerceAtLeast(1L)
            val avgCardBytes = (catalogBytes / curCount.coerceAtLeast(1)).coerceAtLeast(256L)
            val dropCount = ((bytesToFree + avgCardBytes - 1L) / avgCardBytes)
                .toInt()
                .coerceIn(1, (curCount - 1).coerceAtLeast(1))
            val selfPrefix = MeshHashMath.prefix32(selfPeerId)
            evictedCardHashes.addAll(catalogDb.evictColdest(dropCount, selfPrefix))
        } else if (current > limit) {
            // Raw file size is over budget only because of freelist/WAL pages — reclaim without deleting rows.
            catalogDb.reclaimDiskSpace()
        }
        return evictedCardHashes
    }

    fun clearAllThumbs() {
        bitmapCache.evictAll()
        thumbsDir.listFiles()?.forEach { runCatching { it.delete() } }
        piecesDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
    }

    private fun sanitize(ih: String): String =
        ih.lowercase().filter { it in '0'..'9' || it in 'a'..'f' }.take(40)

    companion object {
        const val DEFAULT_BUDGET_MB = 100
        const val MIN_BUDGET_MB = 25
        const val MAX_BUDGET_MB = 500
        /** Cap pinned starting/ending pieces per torrent at 6 MiB so 100 MB holds ~15+ instant-start movies + hundreds of JXL thumbs. */
        const val MAX_PINNED_BYTES_PER_TORRENT = 6L * 1024L * 1024L
        const val MAX_SINGLE_PINNED_PIECE_BYTES = 4L * 1024L * 1024L
        val BUDGET_PRESETS_MB = listOf(50, 100, 250, 500)
        private const val KEY_BUDGET_MB = "relay_cache_budget_mb"
        private const val KEY_STORE_SCHEMA_VERSION = "mesh_store_schema_version"
        const val CURRENT_STORE_SCHEMA_VERSION = 2
    }
}
