package com.znyh.muti.ox.tv.search

data class SitePreferences(
    val homeKey: String? = null,
    val visibility: Map<String, Boolean> = emptyMap(),
    val searchDisabled: Set<String> = emptySet(),
)

data class SavedSubscription(
    val id: String,
    val name: String,
    val kind: Kind,
    val value: String,
    val sites: SitePreferences = SitePreferences(),
) {
    enum class Kind { Url, File, Text }

    val input: ImportInput get() = when (kind) {
        Kind.Url -> ImportInput.Url(value)
        Kind.File -> ImportInput.File(value)
        Kind.Text -> ImportInput.Text(value)
    }
}

data class SubscriptionLibrary(
    val entries: List<SavedSubscription> = emptyList(),
    val activeId: String? = null,
) {
    val active: SavedSubscription? get() = entries.firstOrNull { it.id == activeId }
}

class SubscriptionLoadFailure(val library: SubscriptionLibrary, cause: Exception) :
    Exception(cause.message, cause)
