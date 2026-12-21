package kar.tortube.mesh

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.util.LruCache
import kar.tortube.BuildConfig
import java.io.File

/**
 * Persistent P2P Relay Storage (default 100 MB) that turns every TorTube device into a strong
 * distributed catalog & HD JPEG XL thumbnail server — even after the user deletes the multi-GB
 * video file from their local Library.
 */
class MeshRelayStore(
    context: Context,
    private val prefs: SharedPreferences,
) {
    val rootDir: File = File(context.filesDir, "tortube_mesh_store").apply { mkdirs() }
    val thumbsDir: File = File(rootDir, "thumbs").apply { mkdirs() }
    val piecesDir: File = File(rootDir, "pieces").apply { mkdirs() }
    val engineStartupRoot: File = File(File(context.filesDir, "webtorrent-rust"), ".startup")
    val catalogFile: File = File(rootDir, "catalog.jsonl")
    private val legacyCatalogFile: File = File(context.filesDir, "tortube_mesh_catalog.jsonl")

    // In-memory LRU of decoded HD JXL Bitmaps (up to 24 MB) for silky-smooth scrolling
    private val bitmapCache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    init {
        // Purge old v1 mesh store on first run after protocol v2 migration
        if (prefs.getInt(KEY_STORE_SCHEMA_VERSION, 1) < CURRENT_STORE_SCHEMA_VERSION) {
            purgeAll()
            prefs.edit().putInt(KEY_STORE_SCHEMA_VERSION, CURRENT_STORE_SCHEMA_VERSION).apply()
        } else if (!BuildConfig.PERSONAL) {
            // Public build is strictly text-only: never retain any thumbnails on disk
            thumbsDir.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    fun purgeAll() {
        bitmapCache.evictAll()
        runCatching { catalogFile.delete() }
        runCatching { legacyCatalogFile.delete() }
        thumbsDir.listFiles()?.forEach { runCatching { it.delete() } }
        piecesDir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
    }

    fun budgetMb(): Int = prefs.getInt(KEY_BUDGET_MB, DEFAULT_BUDGET_MB).coerceIn(MIN_BUDGET_MB, MAX_BUDGET_MB)

    fun budgetBytes(): Long = budgetMb().toLong() * 1024L * 1024L

    fun setBudgetMb(mb: Int) {
        prefs.edit().putInt(KEY_BUDGET_MB, mb.coerceIn(MIN_BUDGET_MB, MAX_BUDGET_MB)).apply()
    }

    fun thumbFile(infoHash: String): File = File(thumbsDir, "${sanitize(infoHash)}.jxl")

    fun hasThumb(infoHash: String): Boolean {
        if (!BuildConfig.PERSONAL) return false
        val f = thumbFile(infoHash)
        return f.exists() && f.length() > 0L
    }

    fun thumbSize(infoHash: String): Int {
        if (!BuildConfig.PERSONAL) return 0
        val f = thumbFile(infoHash)
        return if (f.exists()) f.length().toInt() else 0
    }

    fun readThumbBytes(infoHash: String): ByteArray? {
        if (!BuildConfig.PERSONAL) return null
        val f = thumbFile(infoHash)
        if (!f.exists() || f.length() <= 0L) return null
        return runCatching { f.readBytes() }.getOrNull()
    }

    fun getCachedBitmap(infoHash: String): Bitmap? =
        if (!BuildConfig.PERSONAL) null else bitmapCache.get(infoHash)

    fun loadBitmap(infoHash: String): Bitmap? {
        if (!BuildConfig.PERSONAL) return null
        bitmapCache.get(infoHash)?.let { if (!it.isRecycled) return it }
        val bmp = ProgressiveJxlThumb.decodeFile(thumbFile(infoHash)) ?: return null
        bitmapCache.put(infoHash, bmp)
        return bmp
    }

    fun saveThumb(infoHash: String, bytes: ByteArray): Boolean {
        if (!BuildConfig.PERSONAL) return false
        if (bytes.isEmpty() || bytes.size > ProgressiveJxlThumb.MAX_HD_BYTES) return false
        if (!ProgressiveJxlThumb.isValidJxl(bytes)) return false
        val target = thumbFile(infoHash)
        val tmp = File(thumbsDir, "${sanitize(infoHash)}.jxl.tmp")
        return runCatching {
            tmp.writeBytes(bytes)
            if (target.exists()) target.delete()
            val ok = tmp.renameTo(target)
            if (!ok) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            // Invalidate stale bitmap cache entry so fresh HD version loads immediately
            bitmapCache.remove(infoHash)
            true
        }.getOrDefault(false)
    }

    fun usedBytes(): Long {
        val catBytes = if (catalogFile.exists()) catalogFile.length() else 0L
        val thumbBytes = thumbsDir.listFiles()?.sumOf { it.length() } ?: 0L
        val pieceBytes = piecesDir.listFiles()?.sumOf { dir ->
            if (dir.isDirectory) dir.listFiles()?.sumOf { it.length() } ?: 0L else dir.length()
        } ?: 0L
        return catBytes + thumbBytes + pieceBytes
    }

    fun thumbCount(): Int = thumbsDir.listFiles()?.count { it.name.endsWith(".jxl") } ?: 0

    fun pinnedPiecesCount(): Int = piecesDir.listFiles()?.sumOf { dir ->
        if (dir.isDirectory) dir.listFiles()?.count { it.name.endsWith(".piece") } ?: 0 else 0
    } ?: 0

    fun pinnedPieceIndices(infoHash: String): List<Int> {
        val dir = File(piecesDir, sanitize(infoHash))
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.mapNotNull { f ->
                if (f.isFile && f.length() > 0L && f.name.endsWith(".piece")) {
                    f.name.removeSuffix(".piece").toIntOrNull()
                } else null
            }
            ?.sorted()
            .orEmpty()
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
        cards: Map<String, MeshVideoCard>,
        selfPeerId: String = "",
    ): Set<String> {
        val limit = budgetBytes()
        val pieceCap = (limit * 0.60).toLong() // Keep >=40% (~40 MB of 100 MB) free for ~1,000+ JXL thumbs & magnets
        val evictedCardHashes = LinkedHashSet<String>()

        // 0. Sweep orphaned temp files and orphan thumbs/pieces not in catalog so 100 MB stays 100% useful
        thumbsDir.listFiles()?.forEach { f ->
            if (f.name.endsWith(".tmp")) {
                f.delete()
            } else if (f.name.endsWith(".jxl")) {
                val hash = f.name.removeSuffix(".jxl")
                if (cards.isNotEmpty() && !cards.containsKey(hash)) {
                    f.delete()
                    bitmapCache.remove(hash)
                }
            }
        }
        piecesDir.listFiles()?.forEach { dir ->
            if (dir.isDirectory) {
                dir.listFiles()?.filter { it.name.endsWith(".tmp") }?.forEach { it.delete() }
                val remaining = dir.listFiles()
                if (remaining == null || remaining.isEmpty() || (cards.isNotEmpty() && !cards.containsKey(dir.name))) {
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
            val xorDist = selfPrefix xor cardPrefix // 0..65535 (smaller = closer to this device's shard)
            val closeness = (65535 - xorDist).toDouble() / 65535.0
            // Up to +48h retention bonus for cards in this device's natural shard
            return (closeness * 48.0 * 3_600_000.0).toLong()
        }

        fun scoreHash(ih: String): Long {
            val card = cards[ih] ?: return 0L
            val pop = (card.watchersCount * 4L + card.holdersCount * 2L) * 3_600_000L
            val localBonus = if (card.isLocal) 7L * 24L * 3_600_000L else 0L
            return card.updatedAtMs + pop + localBonus + shardAffinityBonusMs(ih)
        }

        // 1a. Enforce 60% piece sub-cap so heavy video chunks never crowd out relayed magnets & JXL thumbnails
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

        // 2. Evict coldest HD thumbnails outside this device's shard (keep lightweight ~300B magnet card searchable!)
        val files = thumbsDir.listFiles()?.filter { it.name.endsWith(".jxl") }.orEmpty()
        val scored = files.sortedBy { file -> scoreHash(file.name.removeSuffix(".jxl")) }
        for (file in scored) {
            if (current <= target) break
            val hash = file.name.removeSuffix(".jxl")
            val len = file.length()
            if (file.delete()) {
                current -= len
                bitmapCache.remove(hash)
            }
        }

        // 3. Evict oldest cards from catalog when disk is still over budget (supports unlimited text-only catalog up to 100 MB)
        if (current > limit && cards.size > 1) {
            val catalogTarget = (limit * 0.95).toLong()
            val bytesToFree = (current - catalogTarget).coerceAtLeast(1L)
            val catalogBytes = catalogFile.length().coerceAtLeast(1L)
            val avgCardBytes = (catalogBytes / cards.size.coerceAtLeast(1)).coerceAtLeast(256L)
            val dropCount = ((bytesToFree + avgCardBytes - 1L) / avgCardBytes)
                .toInt()
                .coerceIn(1, (cards.size - 1).coerceAtLeast(1))
            val oldestCards = cards.values
                .filter { it.infoHash !in evictedCardHashes }
                .sortedBy { if (BuildConfig.PERSONAL) scoreHash(it.infoHash) else it.updatedAtMs }
                .take(dropCount)
            for (card in oldestCards) {
                evictedCardHashes.add(card.infoHash)
            }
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
