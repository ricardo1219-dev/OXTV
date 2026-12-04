package com.znyh.muti.ox.tv.playback

data class PlaybackTracks(val audioId: Int? = null, val videoId: Int? = null)

data class PlaybackProgress(
    val positionMillis: Long,
    val durationMillis: Long,
    val tracks: PlaybackTracks = PlaybackTracks(),
    val completed: Boolean = false,
) {
    val resumePositionMillis: Long
        get() = if (completed || positionMillis >= durationMillis) 0L else positionMillis.coerceAtLeast(0)
}

// Resolve the episode from fresh spider detail, without storing its potentially signed media address.
data class PlaybackHistoryKey(
    val subscription: String,
    val site: String,
    val titleId: String,
    val line: String,
    val episodeIndex: Int,
    val episodeName: String,
)

data class PlaybackHistoryEntry(
    val key: PlaybackHistoryKey,
    val title: String,
    val siteName: String,
    val progress: PlaybackProgress,
    val posterUrl: String? = null,
) {
    val episodeName: String get() = key.episodeName
}
