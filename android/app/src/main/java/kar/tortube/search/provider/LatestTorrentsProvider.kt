package kar.tortube.search.provider

import kar.tortube.search.domain.model.Category
import kar.tortube.search.domain.model.Torrent

/**
 * A [SearchProvider] that can provide the latest/recent torrents.
 */
interface LatestTorrentsProvider : SearchProvider {
    /**
     * Fetches latest torrents of the given [category].
     */
    suspend fun getLastestTorrents(category: Category = Category.All): List<Torrent>
}
