package kar.tortube.search.domain.model

enum class SortCriteria {
    Name,
    Seeders,
    Peers,
    FileSize,
    Date;

    companion object {
        val Default = Seeders
    }
}

enum class SortOrder {
    Ascending,
    Descending;

    companion object {
        val Default = Descending
    }
}

data class SortOptions(
    val criteria: SortCriteria = SortCriteria.Default,
    val order: SortOrder = SortOrder.Default,
)
