package kar.tortube.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class MeshBloomSyncTest {

    private fun fakeSha1(i: Int): String {
        val md = MessageDigest.getInstance("SHA-1")
        return md.digest("tortube-card-$i".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    @Test
    fun emptyBloomFilterAlwaysReturnsFalse() {
        val f = CatalogBloomFilter.createForCount(0, seed = 42, nodePrefix = 0x12345678, fillPct = 0, minHotSeeders = 0)
        assertTrue(f.isEmptyFilter())
        val wire = f.encode()
        assertEquals(15, wire.size)
        val decoded = CatalogBloomFilter.decode(wire)
        assertNotNull(decoded)
        assertTrue(decoded!!.isEmptyFilter())
        assertFalse(decoded.mightContain(fakeSha1(1)))
        assertTrue(decoded.acceptsCard(fakeSha1(1), seedersCount = 0, watchersCount = 0))
    }

    @Test
    fun bloomFilterZeroFalseNegativesAndLowFprFor15kCards() {
        val count = 15_000
        val hashes = (0 until count).map { fakeSha1(it) }
        val filter = CatalogBloomFilter.createForCount(count, seed = 1337, nodePrefix = 0x11223344, fillPct = 20, minHotSeeders = 5)
        for (h in hashes) filter.add(h)

        val wire = filter.encode()
        assertTrue("Expected compact <= 20 KB wire frame, got ${wire.size}", wire.size <= 20_000)

        val decoded = CatalogBloomFilter.decode(wire)!!
        assertEquals(1337, decoded.seed)
        assertEquals(0x11223344, decoded.nodePrefix)
        assertEquals(20, decoded.fillPct)
        assertEquals(5, decoded.minHotSeeders)

        // 0% false negatives guaranteed
        for (h in hashes) {
            assertTrue("False negative for $h", decoded.mightContain(h))
        }

        // Measure false positive rate on 5,000 unseen hashes (should be ~1%, strictly < 3%)
        var fp = 0
        for (i in count until count + 5_000) {
            if (decoded.mightContain(fakeSha1(i))) fp++
        }
        val fpr = fp.toDouble() / 5_000.0
        assertTrue("FPR too high: $fpr ($fp/5000)", fpr < 0.03)
    }

    @Test
    fun nearFullPeerFiltersByHotCoreOrXorNeighborhood() {
        val nodePrefix = 0x00000000
        val filter = CatalogBloomFilter.createForCount(
            expectedItems = 100,
            seed = 7,
            nodePrefix = nodePrefix,
            fillPct = 85,
            minHotSeeders = 50,
        )
        assertTrue(filter.isNearFull())

        val closeHash = "00001111" + "a".repeat(32) // XOR distance = 0x00001111 (close!)
        val farHash = "ffff1111" + "b".repeat(32)   // XOR distance = 0xffff1111 (far!)

        // Far & cold -> rejected (prevents sync-eviction thrashing)
        assertFalse(filter.acceptsCard(farHash, seedersCount = 2, watchersCount = 0))
        // Far & hot (seeders >= 50 or live watcher) -> accepted (Hot Core)
        assertTrue(filter.acceptsCard(farHash, seedersCount = 60, watchersCount = 0))
        assertTrue(filter.acceptsCard(farHash, seedersCount = 0, watchersCount = 1))
        // Close & cold -> accepted (unique peer XOR neighborhood)
        assertTrue(filter.acceptsCard(closeHash, seedersCount = 0, watchersCount = 0))
    }

    @Test
    fun catalogDigestIsOrderIndependentAndRoundTrips() {
        val h1 = fakeSha1(1)
        val h2 = fakeSha1(2)
        val h3 = fakeSha1(3)
        val sumA = MeshHashMath.digestContribution(h1) + MeshHashMath.digestContribution(h2) + MeshHashMath.digestContribution(h3)
        val sumB = MeshHashMath.digestContribution(h3) + MeshHashMath.digestContribution(h1) + MeshHashMath.digestContribution(h2)
        assertEquals(sumA, sumB)

        val d = CatalogDigest(count = 15_008, digest64 = sumA, nodePrefix = 0x5a5a5a5a, fillPct = 12, minHotSeeders = 15)
        val wire = d.encode()
        assertEquals(CatalogDigest.WIRE_BYTES, wire.size)
        assertEquals(d, CatalogDigest.decode(wire))
    }

    @Test
    fun deltaCodecCompressesAndClampsRemoteFields() {
        val futureTs = System.currentTimeMillis() + 999_999_999L
        val cards = (0 until 200).map { i ->
            val ih = fakeSha1(i)
            MeshVideoCard(
                infoHash = ih,
                title = "Sample Video Release $i 2026 1080p WEB-DL x265",
                magnet = "magnet:?xt=urn:btih:$ih",
                sizeBytes = 1_500_000_000L + i,
                seedersCount = 999_999, // maliciously high
                updatedAtMs = futureTs, // maliciously in the future
            )
        }
        val chunks = MeshDeltaCodec.encodeChunks(cards)
        assertEquals(1, chunks.size)
        assertTrue("Expected strong Zstd compression (< 12 KB), got ${chunks[0].size}", chunks[0].size < 12_000)

        val nowAfter = System.currentTimeMillis() + 1_000L
        val decoded = MeshDeltaCodec.decodeChunk(chunks[0], "peer1234567890ab") { ih, title ->
            "magnet:?xt=urn:btih:$ih&dn=$title&tr=udp://tracker.opentrackr.org:1337/announce"
        }
        assertEquals(200, decoded.size)
        for (c in decoded) {
            assertTrue("Seeders must be capped at ${MeshDeltaCodec.MAX_REMOTE_SEEDERS}", c.seedersCount <= MeshDeltaCodec.MAX_REMOTE_SEEDERS)
            assertTrue("Future timestamp must be clamped", c.updatedAtMs <= nowAfter)
            assertTrue("Canonical magnet must include trackers", c.magnet.contains("&tr="))
        }
    }
}
