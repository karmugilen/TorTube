package kar.tortube.search.domain.model

import kar.tortube.search.filter.TorrentFilterPredicate

import kotlinx.collections.immutable.PersistentList
import kotlinx.collections.immutable.mutate
import kotlinx.collections.immutable.persistentListOf

typealias FiltersBuilder = MutableList<TorrentFilterPredicate>.() -> Unit

data class SearchResults(
    val torrents: PersistentList<Torrent> = persistentListOf(),
    val errors: PersistentList<SearchProviderError> = persistentListOf(),
) {
    fun takeNTorrents(count: Int): SearchResults =
        copy(torrents = torrents.takeN(count))

    fun addResult(result: SearchProviderResult<List<Torrent>>): SearchResults =
        result.fold(onSuccess = { addTorrents(it) }, onError = { addError(it) })

    private fun addTorrents(torrents: List<Torrent>): SearchResults =
        copy(torrents = this.torrents.addAll(torrents))

    private fun addError(error: SearchProviderError): SearchResults =
        copy(errors = errors.add(error))
}

fun PersistentList<Torrent>.filterIfAll(filtersBuilder: FiltersBuilder): PersistentList<Torrent> {
    val predicates = buildList(filtersBuilder)
    if (predicates.isEmpty()) return this

    return this.mutate { torrents ->
        torrents.retainAll { torrent ->
            predicates.all { predicate -> predicate(torrent) }
        }
    }
}

fun PersistentList<Torrent>.takeN(count: Int): PersistentList<Torrent> =
    this.mutate { torrents -> torrents.subList(count, torrents.size).clear() }

fun PersistentList<Torrent>.sortedWithComparator(
    comparator: Comparator<Torrent>,
): PersistentList<Torrent> = this.mutate { it.sortWith(comparator) }