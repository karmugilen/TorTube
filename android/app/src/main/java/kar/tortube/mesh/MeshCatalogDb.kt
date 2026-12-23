package kar.tortube.mesh

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import kar.tortube.search.MediaMetadataParser
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * On-disk SQLite + FTS4 (unicode61) catalog store for the TorTube P2P mesh.
 *
 * Replaces the old in-memory `cardMap` + full-file `catalog.jsonl.zst` rewrite:
 * - Constant ~2 MB RAM cache (`PRAGMA cache_size = -2048`) even at 200k+ cards.
 * - < 1 ms crash-safe single-row upserts in WAL mode.
 * - ~2–5 ms full-text prefix search directly on disk via FTS4.
 * - Automatic incremental vacuum when evicting cards to stay under the relay storage budget.
 */
class MeshCatalogDb(
    context: Context,
    private val dbFile: File,
) : SQLiteOpenHelper(context, dbFile.absolutePath, null, DB_VERSION) {

    private val cachedCount = AtomicInteger(-1)

    private fun execPragma(db: SQLiteDatabase, pragma: String) {
        runCatching {
            db.rawQuery("PRAGMA $pragma", null).use { cur ->
                while (cur.moveToNext()) { /* drain cursor so SQLite actually executes the PRAGMA */ }
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // Must run BEFORE enableWriteAheadLogging() / first page write on a new DB.
        execPragma(db, "auto_vacuum=INCREMENTAL")
        db.enableWriteAheadLogging()
        execPragma(db, "busy_timeout=5000")
        execPragma(db, "synchronous=NORMAL")
        execPragma(db, "temp_store=MEMORY")
        execPragma(db, "cache_size=-2048")
        execPragma(db, "journal_size_limit=8388608")
        execPragma(db, "recursive_triggers=ON")
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        // Existing DBs created before v4 had auto_vacuum=NONE because PRAGMA auto_vacuum
        // is ignored inside onCreate()'s transaction. Migrate them once outside any transaction
        // so PRAGMA incremental_vacuum actually reclaims freed pages on disk.
        if (!db.isReadOnly && !db.inTransaction()) {
            runCatching {
                val mode = db.rawQuery("PRAGMA auto_vacuum", null).use { cur ->
                    if (cur.moveToFirst()) cur.getInt(0) else 2
                }
                if (mode != 2) {
                    execPragma(db, "auto_vacuum=INCREMENTAL")
                    db.execSQL("VACUUM")
                    Log.i(TAG, "Migrated catalog.db to auto_vacuum=INCREMENTAL")
                }
            }.onFailure { Log.w(TAG, "auto_vacuum migration skipped: ${it.message}") }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cards (
                info_hash TEXT PRIMARY KEY NOT NULL,
                title TEXT NOT NULL,
                magnet TEXT NOT NULL,
                size_bytes INTEGER NOT NULL DEFAULT 0,
                category TEXT NOT NULL DEFAULT 'Movies',
                codec TEXT,
                resolution TEXT,
                is_hdr INTEGER NOT NULL DEFAULT 0,
                audio_langs TEXT NOT NULL DEFAULT '',
                has_subtitles INTEGER NOT NULL DEFAULT 0,
                has_high_res_thumb INTEGER NOT NULL DEFAULT 0,
                hd_thumb_bytes INTEGER NOT NULL DEFAULT 0,
                pinned_pieces_count INTEGER NOT NULL DEFAULT 0,
                seeders_count INTEGER NOT NULL DEFAULT 0,
                watchers_count INTEGER NOT NULL DEFAULT 0,
                holders_count INTEGER NOT NULL DEFAULT 1,
                updated_at_ms INTEGER NOT NULL DEFAULT 0,
                is_local INTEGER NOT NULL DEFAULT 0,
                origin_peer_id TEXT NOT NULL DEFAULT '',
                search_text TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cards_updated ON cards(updated_at_ms DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cards_watchers ON cards(watchers_count DESC, updated_at_ms DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cards_health ON cards(watchers_count DESC, seeders_count DESC, updated_at_ms DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_cards_seeders ON cards(seeders_count ASC)")
        db.execSQL(
            """
            CREATE VIRTUAL TABLE IF NOT EXISTS cards_fts USING fts4(
                content='cards',
                search_text,
                tokenize=unicode61
            )
            """.trimIndent(),
        )
        createFtsTriggers(db)
    }

    private fun createFtsTriggers(db: SQLiteDatabase) {
        db.execSQL("DROP TRIGGER IF EXISTS cards_ai")
        db.execSQL("DROP TRIGGER IF EXISTS cards_ad")
        db.execSQL("DROP TRIGGER IF EXISTS cards_au")
        db.execSQL("DROP TRIGGER IF EXISTS cards_bu")
        db.execSQL("DROP TRIGGER IF EXISTS cards_bd")
        // Official SQLite FTS4 external-content triggers: DELETE must run BEFORE UPDATE/DELETE
        // so FTS4 can read old.search_text from the content table.
        db.execSQL(
            """
            CREATE TRIGGER cards_bu BEFORE UPDATE OF search_text ON cards
            WHEN old.search_text IS NOT new.search_text BEGIN
                DELETE FROM cards_fts WHERE docid = old.rowid;
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER cards_bd BEFORE DELETE ON cards BEGIN
                DELETE FROM cards_fts WHERE docid = old.rowid;
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER cards_au AFTER UPDATE OF search_text ON cards
            WHEN old.search_text IS NOT new.search_text BEGIN
                INSERT INTO cards_fts(docid, search_text) VALUES (new.rowid, new.search_text);
            END
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TRIGGER cards_ai AFTER INSERT ON cards BEGIN
                INSERT INTO cards_fts(docid, search_text) VALUES (new.rowid, new.search_text);
            END
            """.trimIndent(),
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            createFtsTriggers(db)
            runCatching { db.execSQL("INSERT INTO cards_fts(cards_fts) VALUES('rebuild')") }
        }
        if (oldVersion < 3) {
            runCatching {
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_cards_health ON cards(watchers_count DESC, seeders_count DESC, updated_at_ms DESC)")
            }
        }
        if (oldVersion < 4) {
            runCatching {
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_cards_seeders ON cards(seeders_count ASC)")
            }
        }
        if (oldVersion < 5) {
            createFtsTriggers(db)
        }
    }

    fun diskBytes(): Long {
        var total = 0L
        if (dbFile.exists()) total += dbFile.length()
        val wal = File("${dbFile.absolutePath}-wal")
        if (wal.exists()) total += wal.length()
        val shm = File("${dbFile.absolutePath}-shm")
        if (shm.exists()) total += shm.length()
        return total
    }

    fun count(): Int {
        val cached = cachedCount.get()
        if (cached >= 0) return cached
        return refreshCount()
    }

    private fun refreshCount(): Int {
        val c = runCatching {
            readableDatabase.rawQuery("SELECT COUNT(*) FROM cards", null).use { cur ->
                if (cur.moveToFirst()) cur.getInt(0) else 0
            }
        }.getOrDefault(0)
        cachedCount.set(c)
        return c
    }

    fun contains(infoHash: String): Boolean {
        val h = infoHash.lowercase(Locale.US)
        return runCatching {
            readableDatabase.rawQuery(
                "SELECT 1 FROM cards WHERE info_hash = ? LIMIT 1",
                arrayOf(h),
            ).use { it.moveToFirst() }
        }.getOrDefault(false)
    }

    fun get(infoHash: String): MeshVideoCard? {
        val h = infoHash.lowercase(Locale.US)
        return runCatching {
            readableDatabase.rawQuery(
                "SELECT $ALL_COLS FROM cards WHERE info_hash = ? LIMIT 1",
                arrayOf(h),
            ).use { cur ->
                if (cur.moveToFirst()) readCard(cur) else null
            }
        }.getOrNull()
    }

    /**
     * Inserts or updates a single card in-place without churning rowid (keeps FTS4 index lean
     * and skips FTS4 updates when title/codec/resolution did not change).
     */
    fun upsert(card: MeshVideoCard) {
        val h = card.infoHash.lowercase(Locale.US)
        val cv = toContentValues(card, h)
        runCatching {
            val db = writableDatabase
            val updated = db.update("cards", cv, "info_hash = ?", arrayOf(h))
            if (updated == 0) {
                val rowId = db.insertWithOnConflict("cards", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId != -1L) {
                    val prev = cachedCount.get()
                    if (prev >= 0) cachedCount.incrementAndGet() else refreshCount()
                }
            }
        }.onFailure { Log.w(TAG, "upsert failed for $h: ${it.message}") }
    }

    /**
     * Batch-imports cards inside a single SQLite transaction (used for one-time migration
     * from legacy `catalog.jsonl.zst`). Returns number of cards imported, or -1 on error.
     */
    fun bulkImport(cards: Iterable<MeshVideoCard>): Int {
        val db = writableDatabase
        var imported = 0
        db.beginTransaction()
        try {
            for (card in cards) {
                val h = card.infoHash.lowercase(Locale.US)
                val cv = toContentValues(card, h)
                val updated = db.update("cards", cv, "info_hash = ?", arrayOf(h))
                if (updated == 0) {
                    db.insertWithOnConflict("cards", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                }
                imported++
            }
            db.setTransactionSuccessful()
        } catch (t: Throwable) {
            Log.e(TAG, "bulkImport failed: ${t.message}", t)
            return -1
        } finally {
            db.endTransaction()
            refreshCount()
        }
        return imported
    }

    /**
     * Inserts only cards that are NOT already in SQLite inside a single transaction
     * (used by Bloom delta sync). Never overwrites local flags, watchers, or thumbnails
     * of existing cards. Returns the exact count of newly inserted rows.
     */
    fun bulkInsertNew(cards: Iterable<MeshVideoCard>): Int {
        val db = writableDatabase
        var inserted = 0
        db.beginTransaction()
        try {
            for (card in cards) {
                val h = card.infoHash.lowercase(Locale.US)
                val cv = toContentValues(card, h)
                val rowId = db.insertWithOnConflict("cards", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
                if (rowId != -1L) {
                    inserted++
                }
            }
            db.setTransactionSuccessful()
        } catch (t: Throwable) {
            Log.w(TAG, "bulkInsertNew failed: ${t.message}")
            return 0
        } finally {
            db.endTransaction()
            if (inserted > 0) {
                val prev = cachedCount.get()
                if (prev >= 0) cachedCount.addAndGet(inserted) else refreshCount()
            }
        }
        return inserted
    }

    /** Streams every infoHash from SQLite without loading the catalog into RAM. */
    fun forEachInfoHash(action: (String) -> Unit) {
        runCatching {
            readableDatabase.rawQuery("SELECT info_hash FROM cards", null).use { cur ->
                while (cur.moveToNext()) {
                    action(cur.getString(0))
                }
            }
        }
    }

    /**
     * Computes `(cardCount, digest64)` using an order-independent modular sum of
     * `splitMix64(infoHash)` in a single fast index scan (~3–5 ms for 15k rows).
     */
    fun computeCatalogDigest(): Pair<Int, Long> {
        var count = 0
        var sum = 0L
        forEachInfoHash { ih ->
            count++
            sum += MeshHashMath.digestContribution(ih)
        }
        return count to sum
    }

    /**
     * Returns the seeder floor of the top 50% Hot Core so near-full peers tell senders
     * the real threshold for Hot Core admission (preventing sync-eviction thrashing).
     */
    fun computeMinHotSeeders(): Int = runCatching {
        val total = count()
        if (total <= 10) return@runCatching 0
        val midOffset = total / 2
        readableDatabase.rawQuery(
            "SELECT seeders_count FROM cards ORDER BY watchers_count DESC, seeders_count DESC, updated_at_ms DESC LIMIT 1 OFFSET ?",
            arrayOf(midOffset.toString()),
        ).use { cur ->
            if (cur.moveToFirst()) cur.getInt(0).coerceAtLeast(0) else 0
        }
    }.getOrDefault(0)

    data class HealthPageCursor(
        val watchersCount: Int,
        val seedersCount: Int,
        val updatedAtMs: Long,
        val rowId: Long,
    )

    /**
     * Keyset-paginated health-ordered page (`watchers DESC, seeders DESC, updated DESC, rowid DESC`)
     * so scanning 15k–200k cards during Bloom delta sync stays O(N) instead of O(N²) OFFSET scans,
     * while closing the cursor immediately before any network I/O.
     */
    fun getHealthOrderedPageAfter(
        cursor: HealthPageCursor?,
        limit: Int,
    ): Pair<List<MeshVideoCard>, HealthPageCursor?> {
        if (limit <= 0) return emptyList<MeshVideoCard>() to null
        val out = ArrayList<MeshVideoCard>(limit)
        var lastCursor: HealthPageCursor? = null
        runCatching {
            val sql: String
            val args: Array<String>
            if (cursor == null) {
                sql = "SELECT $ALL_COLS, rowid FROM cards " +
                    "ORDER BY watchers_count DESC, seeders_count DESC, updated_at_ms DESC, rowid DESC LIMIT ?"
                args = arrayOf(limit.toString())
            } else {
                sql = "SELECT $ALL_COLS, rowid FROM cards " +
                    "WHERE (watchers_count < ?) " +
                    "OR (watchers_count = ? AND seeders_count < ?) " +
                    "OR (watchers_count = ? AND seeders_count = ? AND updated_at_ms < ?) " +
                    "OR (watchers_count = ? AND seeders_count = ? AND updated_at_ms = ? AND rowid < ?) " +
                    "ORDER BY watchers_count DESC, seeders_count DESC, updated_at_ms DESC, rowid DESC LIMIT ?"
                val w = cursor.watchersCount.toString()
                val s = cursor.seedersCount.toString()
                val u = cursor.updatedAtMs.toString()
                val r = cursor.rowId.toString()
                args = arrayOf(w, w, s, w, s, u, w, s, u, r, limit.toString())
            }
            readableDatabase.rawQuery(sql, args).use { cur ->
                while (cur.moveToNext()) {
                    val card = readCard(cur)
                    out.add(card)
                    lastCursor = HealthPageCursor(
                        watchersCount = card.watchersCount,
                        seedersCount = card.seedersCount,
                        updatedAtMs = card.updatedAtMs,
                        rowId = cur.getLong(19),
                    )
                }
            }
        }
        return out to lastCursor
    }

    /**
     * Reads one short health-ordered page (`watchers DESC, seeders DESC, updated DESC`)
     * and closes the SQLite cursor immediately before any network I/O so WAL checkpoints
     * are never blocked during WebRTC backpressure.
     */
    fun getHealthOrderedPage(offset: Int, limit: Int): List<MeshVideoCard> {
        if (limit <= 0 || offset < 0) return emptyList()
        val out = ArrayList<MeshVideoCard>(limit)
        runCatching {
            readableDatabase.rawQuery(
                "SELECT $ALL_COLS FROM cards ORDER BY watchers_count DESC, seeders_count DESC, updated_at_ms DESC LIMIT ? OFFSET ?",
                arrayOf(limit.toString(), offset.toString()),
            ).use { cur ->
                while (cur.moveToNext()) out.add(readCard(cur))
            }
        }
        return out
    }

    /** Runs a non-blocking passive WAL checkpoint after bulk delta sync completes. */
    fun checkpointPassive() {
        execPragma(writableDatabase, "wal_checkpoint(PASSIVE)")
    }

    /**
     * Exact live SQLite data size `(page_count - freelist_count) * page_size`.
     * Using live pages instead of raw file size guarantees that an un-reclaimed freelist
     * can never cause repeated eviction loops at the storage budget boundary.
     */
    fun liveDataBytes(): Long {
        return runCatching {
            val db = readableDatabase
            val pageCount = db.rawQuery("PRAGMA page_count", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
            val freelistCount = db.rawQuery("PRAGMA freelist_count", null).use { if (it.moveToFirst()) it.getLong(0) else 0L }
            val pageSize = db.rawQuery("PRAGMA page_size", null).use { if (it.moveToFirst()) it.getLong(0) else 4096L }
            ((pageCount - freelistCount).coerceAtLeast(0L)) * pageSize.coerceAtLeast(512L)
        }.getOrDefault(0L)
    }

    /** Reclaims freed pages and truncates WAL on disk (safe to call after bulk deletes). */
    fun reclaimDiskSpace() {
        checkpointAndVacuum()
    }

    fun delete(infoHash: String): Boolean {
        val h = infoHash.lowercase(Locale.US)
        return runCatching {
            val rows = writableDatabase.delete("cards", "info_hash = ?", arrayOf(h))
            if (rows > 0) {
                val prev = cachedCount.get()
                if (prev > 0) cachedCount.decrementAndGet() else refreshCount()
                true
            } else false
        }.getOrDefault(false)
    }

    fun updateWatchers(infoHash: String, watchersCount: Int, updatedAtMs: Long? = null): Boolean {
        val h = infoHash.lowercase(Locale.US)
        return runCatching {
            val cv = ContentValues().apply {
                put("watchers_count", watchersCount.coerceAtLeast(0))
                if (updatedAtMs != null) put("updated_at_ms", updatedAtMs)
            }
            writableDatabase.update(
                "cards",
                cv,
                "info_hash = ? AND watchers_count != ?",
                arrayOf(h, watchersCount.coerceAtLeast(0).toString()),
            ) > 0
        }.getOrDefault(false)
    }

    fun updateWatchersAndHolders(infoHash: String, watchersCount: Int, holdersCount: Int): Boolean {
        val h = infoHash.lowercase(Locale.US)
        val w = watchersCount.coerceAtLeast(0)
        val hd = holdersCount.coerceAtLeast(0)
        return runCatching {
            val cv = ContentValues().apply {
                put("watchers_count", w)
                put("holders_count", hd)
            }
            writableDatabase.update(
                "cards",
                cv,
                "info_hash = ? AND (watchers_count != ? OR holders_count != ?)",
                arrayOf(h, w.toString(), hd.toString()),
            ) > 0
        }.getOrDefault(false)
    }

    fun updatePinnedPieces(infoHash: String, pinnedPiecesCount: Int) {
        val h = infoHash.lowercase(Locale.US)
        runCatching {
            val cv = ContentValues().apply { put("pinned_pieces_count", pinnedPiecesCount.coerceAtLeast(0)) }
            writableDatabase.update("cards", cv, "info_hash = ?", arrayOf(h))
        }
    }

    fun updateSeeders(infoHash: String, seedersCount: Int): Boolean {
        val h = infoHash.lowercase(Locale.US)
        val s = seedersCount.coerceAtLeast(0)
        return runCatching {
            val cv = ContentValues().apply { put("seeders_count", s) }
            writableDatabase.update(
                "cards",
                cv,
                "info_hash = ? AND seeders_count != ?",
                arrayOf(h, s.toString()),
            ) > 0
        }.getOrDefault(false)
    }

    fun resetLiveWatchersOnBoot() {
        runCatching {
            writableDatabase.execSQL("UPDATE cards SET watchers_count = 0 WHERE watchers_count != 0")
        }
    }

    /** Returns infoHashes of cards currently marked with watchers_count > 0 or holders_count > 0. */
    fun getActivePresenceHashes(): List<String> = runCatching {
        val out = ArrayList<String>()
        readableDatabase.rawQuery(
            "SELECT info_hash FROM cards WHERE watchers_count > 0 OR holders_count > 0",
            null,
        ).use { cur ->
            while (cur.moveToNext()) out.add(cur.getString(0))
        }
        out
    }.getOrDefault(emptyList())

    /** Clears all non-local cards and resets thumb flags (used by Clear Relay Cache). */
    fun clearRemoteCards() {
        runCatching {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.delete("cards", "is_local = 0", null)
                db.execSQL("UPDATE cards SET has_high_res_thumb = 0, hd_thumb_bytes = 0")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            checkpointAndVacuum()
            refreshCount()
        }
    }

    /** Clears every row (used on schema purge). */
    fun clearAll() {
        runCatching {
            writableDatabase.delete("cards", null, null)
            checkpointAndVacuum()
            cachedCount.set(0)
        }
    }

    /**
     * Returns the bounded UI slice: all actively-watched cards (watchers_count > 0)
     * plus the newest [recentLimit] cards, ordered by watchers DESC, updated_at_ms DESC.
     */
    fun getUiFeedCards(recentLimit: Int = 250): List<MeshVideoCard> = runCatching {
        val map = LinkedHashMap<String, MeshVideoCard>(recentLimit + 32)
        readableDatabase.rawQuery(
            "SELECT $ALL_COLS FROM cards WHERE watchers_count > 0 ORDER BY watchers_count DESC, updated_at_ms DESC LIMIT 200",
            null,
        ).use { cur ->
            while (cur.moveToNext()) {
                val c = readCard(cur)
                map[c.infoHash] = c
            }
        }
        readableDatabase.rawQuery(
            "SELECT $ALL_COLS FROM cards ORDER BY updated_at_ms DESC LIMIT ?",
            arrayOf(recentLimit.toString()),
        ).use { cur ->
            while (cur.moveToNext()) {
                val c = readCard(cur)
                map.putIfAbsent(c.infoHash, c)
            }
        }
        map.values.sortedWith(compareByDescending<MeshVideoCard> { it.watchersCount }.thenByDescending { it.updatedAtMs })
    }.getOrDefault(emptyList())

    /** Returns top [limit] hot cards ordered by live watchers, holders, and recency. */
    fun getHotCards(limit: Int): List<MeshVideoCard> = runCatching {
        val out = ArrayList<MeshVideoCard>(limit)
        readableDatabase.rawQuery(
            "SELECT $ALL_COLS FROM cards ORDER BY watchers_count DESC, holders_count DESC, updated_at_ms DESC LIMIT ?",
            arrayOf(limit.coerceAtLeast(1).toString()),
        ).use { cur ->
            while (cur.moveToNext()) out.add(readCard(cur))
        }
        out
    }.getOrDefault(emptyList())

    /**
     * Returns up to [limit] infoHashes for tracker seeder scraping, rotating across the
     * entire catalog (prioritizing unscraped `seeders_count = 0` cards first) so real
     * locally-verified seeder counts populate across all 15k+ cards instead of sticking on 40.
     */
    fun getTopHashesForScrape(limit: Int, offset: Int = 0): List<String> = runCatching {
        val cap = limit.coerceAtLeast(1)
        val out = ArrayList<String>(cap)
        val total = count()
        if (total <= 0) return@runCatching emptyList()
        val unscrapedCount = readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM cards WHERE seeders_count = 0",
            null,
        ).use { cur -> if (cur.moveToFirst()) cur.getInt(0) else 0 }

        if (unscrapedCount > 0) {
            val safeUnscrapedOffset = ((offset % unscrapedCount) + unscrapedCount) % unscrapedCount
            readableDatabase.rawQuery(
                "SELECT info_hash FROM cards WHERE seeders_count = 0 ORDER BY rowid ASC LIMIT ? OFFSET ?",
                arrayOf(cap.toString(), safeUnscrapedOffset.toString()),
            ).use { cur ->
                while (cur.moveToNext()) out.add(cur.getString(0))
            }
            if (out.size < cap && safeUnscrapedOffset > 0) {
                val rem = minOf(cap - out.size, safeUnscrapedOffset)
                readableDatabase.rawQuery(
                    "SELECT info_hash FROM cards WHERE seeders_count = 0 ORDER BY rowid ASC LIMIT ?",
                    arrayOf(rem.toString()),
                ).use { cur ->
                    while (cur.moveToNext()) out.add(cur.getString(0))
                }
            }
        }
        val scrapedCount = total - unscrapedCount
        if (out.size < cap && scrapedCount > 0) {
            val need = cap - out.size
            val safeScrapedOffset = ((offset % scrapedCount) + scrapedCount) % scrapedCount
            readableDatabase.rawQuery(
                "SELECT info_hash FROM cards WHERE seeders_count > 0 ORDER BY rowid ASC LIMIT ? OFFSET ?",
                arrayOf(need.toString(), safeScrapedOffset.toString()),
            ).use { cur ->
                while (cur.moveToNext()) out.add(cur.getString(0))
            }
            if (out.size < cap && safeScrapedOffset > 0) {
                val rem = minOf(cap - out.size, safeScrapedOffset)
                readableDatabase.rawQuery(
                    "SELECT info_hash FROM cards WHERE seeders_count > 0 ORDER BY rowid ASC LIMIT ?",
                    arrayOf(rem.toString()),
                ).use { cur ->
                    while (cur.moveToNext()) out.add(cur.getString(0))
                }
            }
        }
        out
    }.getOrDefault(emptyList())

    /**
     * Returns a rotating slice of [limit] cards starting at [offset] (wrapping cleanly around
     * the end of the table) so gossip walks the entire catalog without loading it into RAM.
     */
    fun getRotatingSlice(offset: Int, limit: Int): List<MeshVideoCard> {
        val total = count()
        if (total <= 0 || limit <= 0) return emptyList()
        val safeOffset = ((offset % total) + total) % total
        val out = ArrayList<MeshVideoCard>(limit)
        runCatching {
            readableDatabase.rawQuery(
                "SELECT $ALL_COLS FROM cards ORDER BY rowid ASC LIMIT ? OFFSET ?",
                arrayOf(limit.toString(), safeOffset.toString()),
            ).use { cur ->
                while (cur.moveToNext()) out.add(readCard(cur))
            }
            val remaining = limit - out.size
            if (remaining > 0 && safeOffset > 0) {
                readableDatabase.rawQuery(
                    "SELECT $ALL_COLS FROM cards ORDER BY rowid ASC LIMIT ?",
                    arrayOf(minOf(remaining, safeOffset).toString()),
                ).use { cur ->
                    while (cur.moveToNext()) out.add(readCard(cur))
                }
            }
        }
        return out
    }

    /**
     * Full-text prefix search via SQLite FTS4 (`unicode61`).
     * Runs in ~2–5 ms even with 200k+ cards on disk.
     */
    fun search(
        query: String,
        safeMode: Boolean,
        blockedHashes: Set<String>,
        excludePrefixes: Set<String> = emptySet(),
        limit: Int = 60,
    ): List<MeshVideoCard> {
        val normalized = normalizeSearchText(query.trim())
        if (normalized.isEmpty()) return emptyList()
        val tokens = normalized.split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        if (tokens.isEmpty()) return emptyList()

        // Build FTS4 prefix query from alphanumeric tokens (unicode61 tokenizes on non-alnum)
        val ftsTerms = tokens.flatMap { tok ->
            ALNUM_TOKEN_REGEX.findAll(tok).map { it.value }.toList()
        }.distinct()

        val fetchLimit = (limit * 4).coerceIn(40, 240)
        val candidates = ArrayList<MeshVideoCard>(fetchLimit)

        if (ftsTerms.isNotEmpty()) {
            val matchExpr = ftsTerms.joinToString(" ") { "$it*" }
            val ftsOk = runCatching {
                readableDatabase.rawQuery(
                    """
                    SELECT $PREFIXED_COLS FROM cards c
                    JOIN cards_fts f ON c.rowid = f.docid
                    WHERE f.search_text MATCH ?
                    ORDER BY c.watchers_count DESC, c.seeders_count DESC, c.holders_count DESC, c.updated_at_ms DESC
                    LIMIT ?
                    """.trimIndent(),
                    arrayOf(matchExpr, fetchLimit.toString()),
                ).use { cur ->
                    while (cur.moveToNext()) candidates.add(readCard(cur))
                }
            }.isSuccess
            if (!ftsOk) {
                fallbackLikeSearch(tokens, fetchLimit, candidates)
            }
        } else {
            fallbackLikeSearch(tokens, fetchLimit, candidates)
        }

        val out = ArrayList<MeshVideoCard>(limit)
        for (card in candidates) {
            if (card.infoHash in blockedHashes) continue
            if (excludePrefixes.isNotEmpty() && card.infoHash.take(8) in excludePrefixes) continue
            if (safeMode && MediaMetadataParser.isNsfw(card.title)) continue
            val hay = normalizeSearchText("${card.title} ${card.codec.orEmpty()} ${card.resolution.orEmpty()}")
            if (tokens.all { it in hay }) {
                out.add(card)
                if (out.size >= limit) break
            }
        }
        return out
    }

    private fun fallbackLikeSearch(tokens: List<String>, fetchLimit: Int, out: MutableList<MeshVideoCard>) {
        runCatching {
            val first = tokens.first().replace("%", "").replace("_", "")
            if (first.isEmpty()) return
            readableDatabase.rawQuery(
                "SELECT $ALL_COLS FROM cards WHERE search_text LIKE ? ORDER BY watchers_count DESC, updated_at_ms DESC LIMIT ?",
                arrayOf("%$first%", fetchLimit.toString()),
            ).use { cur ->
                while (cur.moveToNext()) out.add(readCard(cur))
            }
        }
    }

    /**
     * 50/50 Hot Core + XOR-Affinity eviction:
     * - Never evicts local library cards (`WHERE is_local = 0`).
     * - Protects the top 50% hottest non-local cards (`watchers DESC, seeders DESC, updated DESC`).
     * - Among the remaining cold tail, evicts the cards **farthest in XOR distance** from
     *   [selfNodePrefix] so every peer naturally retains a different long-tail slice of the mesh.
     */
    fun evictColdest(dropCount: Int, selfNodePrefix: Int = 0): List<String> {
        if (dropCount <= 0) return emptyList()
        val evicted = ArrayList<String>(dropCount)
        runCatching {
            val db = writableDatabase
            val nonLocalTotal = db.rawQuery("SELECT COUNT(*) FROM cards WHERE is_local = 0", null).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
            if (nonLocalTotal <= 0) return emptyList()
            val hotProtect = (nonLocalTotal / 2).coerceAtMost((nonLocalTotal - dropCount).coerceAtLeast(0))
            val coldCandidates = ArrayList<Pair<String, UInt>>()
            db.rawQuery(
                "SELECT info_hash FROM cards WHERE is_local = 0 ORDER BY watchers_count DESC, seeders_count DESC, updated_at_ms DESC LIMIT -1 OFFSET ?",
                arrayOf(hotProtect.toString()),
            ).use { cur ->
                while (cur.moveToNext()) {
                    val ih = cur.getString(0)
                    val dist = if (selfNodePrefix != 0) MeshHashMath.xorDistance32(selfNodePrefix, ih) else UInt.MAX_VALUE
                    coldCandidates.add(ih to dist)
                }
            }
            if (coldCandidates.isEmpty()) return emptyList()
            // Evict farthest XOR-distance cards first so this peer keeps its unique neighborhood
            coldCandidates.sortByDescending { it.second }
            val toDrop = coldCandidates.take(dropCount)
            for ((ih, _) in toDrop) evicted.add(ih)
            db.beginTransaction()
            try {
                for (ih in evicted) {
                    db.delete("cards", "info_hash = ? AND is_local = 0", arrayOf(ih))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            checkpointAndVacuum()
            refreshCount()
        }
        return evicted
    }

    private fun checkpointAndVacuum() {
        val db = writableDatabase
        execPragma(db, "incremental_vacuum(2000)")
        execPragma(db, "wal_checkpoint(TRUNCATE)")
    }

    private fun toContentValues(card: MeshVideoCard, normalizedHash: String): ContentValues =
        ContentValues(20).apply {
            put("info_hash", normalizedHash)
            put("title", card.title)
            put("magnet", card.magnet)
            put("size_bytes", card.sizeBytes)
            put("category", card.category)
            put("codec", card.codec)
            put("resolution", card.resolution)
            put("is_hdr", if (card.isHdr) 1 else 0)
            put("audio_langs", card.audioLanguages.take(6).joinToString(","))
            put("has_subtitles", if (card.hasSubtitles) 1 else 0)
            put("has_high_res_thumb", if (card.hasHighResThumb) 1 else 0)
            put("hd_thumb_bytes", card.hdThumbBytes)
            put("pinned_pieces_count", card.pinnedPiecesCount)
            put("seeders_count", card.seedersCount)
            put("watchers_count", card.watchersCount)
            put("holders_count", card.holdersCount)
            put("updated_at_ms", card.updatedAtMs)
            put("is_local", if (card.isLocal) 1 else 0)
            put("origin_peer_id", card.originPeerId)
            put("search_text", normalizeSearchText("${card.title} ${card.codec.orEmpty()} ${card.resolution.orEmpty()}"))
        }

    private fun readCard(cur: Cursor): MeshVideoCard {
        val sizeBytes = cur.getLong(3)
        val audioRaw = cur.getString(8).orEmpty()
        val audioLangs = if (audioRaw.isBlank()) {
            emptyList()
        } else {
            audioRaw.split(',').filter { it.isNotBlank() }
        }
        return MeshVideoCard(
            infoHash = cur.getString(0),
            title = cur.getString(1),
            magnet = cur.getString(2),
            sizeBytes = sizeBytes,
            sizeLabel = MeshVideoCard.formatBytes(sizeBytes),
            category = cur.getString(4),
            codec = cur.getString(5),
            resolution = cur.getString(6),
            isHdr = cur.getInt(7) != 0,
            audioLanguages = audioLangs,
            hasSubtitles = cur.getInt(9) != 0,
            thumbBase64 = null,
            hasHighResThumb = cur.getInt(10) != 0,
            hdThumbBytes = cur.getInt(11),
            pinnedPiecesCount = cur.getInt(12),
            seedersCount = cur.getInt(13),
            watchersCount = cur.getInt(14),
            holdersCount = cur.getInt(15),
            updatedAtMs = cur.getLong(16),
            isLocal = cur.getInt(17) != 0,
            originPeerId = cur.getString(18).orEmpty(),
        )
    }

    companion object {
        private const val TAG = "MeshCatalogDb"
        private const val DB_VERSION = 5

        private const val ALL_COLS =
            "info_hash, title, magnet, size_bytes, category, codec, resolution, is_hdr, " +
                "audio_langs, has_subtitles, has_high_res_thumb, hd_thumb_bytes, " +
                "pinned_pieces_count, seeders_count, watchers_count, holders_count, " +
                "updated_at_ms, is_local, origin_peer_id"

        private const val PREFIXED_COLS =
            "c.info_hash, c.title, c.magnet, c.size_bytes, c.category, c.codec, c.resolution, c.is_hdr, " +
                "c.audio_langs, c.has_subtitles, c.has_high_res_thumb, c.hd_thumb_bytes, " +
                "c.pinned_pieces_count, c.seeders_count, c.watchers_count, c.holders_count, " +
                "c.updated_at_ms, c.is_local, c.origin_peer_id"

        private val DIACRITICS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val ALNUM_TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")

        fun normalizeSearchText(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFD)
                .replace(DIACRITICS_REGEX, "")
                .lowercase(Locale.US)
    }
}
