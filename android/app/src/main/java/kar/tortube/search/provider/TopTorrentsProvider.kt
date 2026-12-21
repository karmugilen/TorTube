package kar.tortube.search.provider

import kar.tortube.search.domain.model.Category
import kar.tortube.search.domain.model.Torrent

/**
 * A [SearchProvider] that can provide the top/trending torrents.
 */
interface TopTorrentsProvider : SearchProvider {
    /**
     * Fetches top/trending torrents of the given [category].
     */
    suspend fun getTopTorrents(category: Category = Category.All): List<Torrent>
}