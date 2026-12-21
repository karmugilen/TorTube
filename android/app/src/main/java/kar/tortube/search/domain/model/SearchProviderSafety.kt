package kar.tortube.search.domain.model

/**
 * Provider safety indication.
 */
sealed interface SearchProviderSafety {
    /**
     * Provider is safe and trustworthy.
     */
    data object Safe : SearchProviderSafety

    /**
     * Provider is not safe and should be used carefully.
     */
    data class Unsafe(val reason: String) : SearchProviderSafety
}

/**
 * Returns `true` if the status is [SearchProviderSafety.Unsafe].
 */
fun SearchProviderSafety.isUnsafe(): Boolean = this is SearchProviderSafety.Unsafe