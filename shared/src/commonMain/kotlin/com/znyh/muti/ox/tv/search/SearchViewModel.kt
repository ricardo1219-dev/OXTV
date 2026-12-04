package com.znyh.muti.ox.tv.search

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.Subscription
import com.znyh.muti.ox.tv.playback.PlaybackHistoryEntry
import com.znyh.muti.ox.tv.playback.PlaybackHistoryKey
import com.znyh.muti.ox.tv.playback.PlaybackProgress
import com.znyh.muti.ox.tv.site.Catalog
import com.znyh.muti.ox.tv.site.Episode
import com.znyh.muti.ox.tv.site.MediaRequest
import com.znyh.muti.ox.tv.site.PlayLine
import com.znyh.muti.ox.tv.site.Title
import com.znyh.muti.ox.tv.spider.SpiderSourceClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class SearchSession(
    val subscription: Subscription,
    val client: SpiderSourceClient,
    val spiderConfigUrls: Map<String, String> = emptyMap(),
    val historyScope: String? = null,
)
data class Selection(val site: Site, val title: Title)
data class SpiderConfigPage(val site: Site, val url: String)
data class Playback(
    val request: MediaRequest,
    val site: Site? = null,
    val localFile: Boolean = false,
    val episode: EpisodePlayback? = null,
    val resume: PlaybackProgress? = null,
    val historyKey: PlaybackHistoryKey? = null,
)

data class EpisodePlayback(val title: String, val titleId: String, val line: PlayLine, val index: Int, val posterUrl: String = "") {
    val current: Episode get() = line.episodes[index]
    val hasPrevious: Boolean get() = index > 0
    val hasNext: Boolean get() = index < line.episodes.lastIndex
}

data class BrowserState(
    val sites: List<Site> = emptyList(),
    val importBusy: Boolean = false,
    val imported: Boolean = false,
    val homeSite: Site? = null,
    val home: Catalog? = null,
    val homeBusy: Boolean = false,
    val homeError: String? = null,
    val searchBusy: Boolean = false,
    val results: List<SiteSearchResult> = emptyList(),
    val history: List<String> = emptyList(),
    val selection: Selection? = null,
    val detailBusy: Boolean = false,
    val page: Int = 1,
    val canLoadMore: Boolean = false,
    val playback: Playback? = null,
    val openingPlayback: Boolean = false,
    val playbackError: String? = null,
    val playbackHistory: List<PlaybackHistoryEntry> = emptyList(),
    val privatePlayback: Boolean = false,
    val message: String? = null,
    val spiderConfigSiteKeys: Set<String> = emptySet(),
    val spiderConfig: SpiderConfigPage? = null,
    val searchSettings: SearchSettings = SearchSettings(),
    val savingSearchSettings: Boolean = false,
)

sealed interface ImportInput {
    data class Text(val text: String) : ImportInput
    data class Url(val url: String) : ImportInput
    data class File(val uri: String) : ImportInput
}

class SearchViewModel(
    private val scope: CoroutineScope,
    private val import: suspend (ImportInput) -> SearchSession,
    initialHistory: List<String> = emptyList(),
    private val saveHistory: (List<String>) -> Unit = {},
    initialPlaybackHistory: List<PlaybackHistoryEntry> = emptyList(),
    private val savePlaybackHistory: (List<PlaybackHistoryEntry>) -> Unit = {},
    initialPrivatePlayback: Boolean = false,
    private val savePrivatePlayback: (Boolean) -> Unit = {},
    initialSearchSettings: SearchSettings = SearchSettings(),
    private val saveSearchSettings: suspend (SearchSettings) -> Unit = {},
) {
    private data class Query(val title: String, val sites: List<Site>, val quick: Boolean)
    private val mutableState = MutableStateFlow(BrowserState(history = initialHistory, privatePlayback = initialPrivatePlayback,
        searchSettings = initialSearchSettings))
    val state = mutableState.asStateFlow()
    private var session: SearchSession? = null
    private var input: ImportInput? = null
    private var importJob: Job? = null
    private var searchJob: Job? = null
    private var homeJob: Job? = null
    private var detailJob: Job? = null
    private var playbackJob: Job? = null
    private var current: Query? = null
    private var playbackHistory = initialPlaybackHistory
    private var ignoredPlayback: Playback? = null

    fun importSubscription(source: ImportInput) {
        if (importJob?.isActive == true) return
        mutableState.update { it.copy(importBusy = true, message = null) }
        importJob = scope.launch {
            try {
                val updated = import(source)
                searchJob?.cancel()
                homeJob?.cancel()
                detailJob?.cancel()
                playbackJob?.cancel()
                current = null
                session = updated
                input = source
                mutableState.update { BrowserState(sites = updated.subscription.sites,
                    imported = true, history = it.history, spiderConfigSiteKeys = updated.spiderConfigUrls.keys,
                    privatePlayback = it.privatePlayback,
                    searchSettings = it.searchSettings, savingSearchSettings = it.savingSearchSettings,
                    playbackHistory = playbackHistory.filter { entry -> entry.key.subscription == updated.historyScope }) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.update { it.copy(importBusy = false, message = failure.message ?: "订阅导入失败") }
            }
        }
    }

    fun refresh() {
        input?.let(::importSubscription)
    }

    fun loadHome(site: Site) {
        val currentSession = session ?: return
        currentSession.spiderConfigUrls[site.key]?.let { url ->
            mutableState.update { it.copy(spiderConfig = SpiderConfigPage(site, url)) }
            return
        }
        val visible = state.value
        if (visible.spiderConfig != null && visible.homeSite?.key == site.key) {
            closeSpiderConfig()
            return
        }
        homeJob?.cancel()
        mutableState.update { it.copy(homeSite = site, home = null, homeBusy = true, homeError = null, spiderConfig = null) }
        homeJob = scope.launch {
            try {
                val catalog = currentSession.client.home(site)
                ensureActive()
                mutableState.update { it.copy(home = catalog, homeBusy = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                mutableState.update { it.copy(homeBusy = false, homeError = failure.message ?: "推荐加载失败") }
            }
        }
    }

    fun openSpiderConfig() {
        val active = session ?: return
        val site = active.subscription.sites.firstOrNull { it.key in active.spiderConfigUrls } ?: return
        loadHome(site)
    }

    fun closeSpiderConfig() {
        mutableState.update { it.copy(spiderConfig = null) }
    }

    fun updateSearchSettings(settings: SearchSettings) {
        val current = state.value
        if (current.savingSearchSettings || current.searchSettings == settings) return
        mutableState.update { it.copy(savingSearchSettings = true, message = null) }
        scope.launch {
            try {
                saveSearchSettings(settings)
                mutableState.update { it.copy(searchSettings = settings, savingSearchSettings = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableState.update { it.copy(savingSearchSettings = false, message = "无法保存搜索设置") }
            }
        }
    }

    fun search(input: String, siteKey: String?, quick: Boolean, interpretSiteSuffix: Boolean = true) {
        val subscription = session?.subscription ?: return
        val text = input.trim()
        val suffix = if (interpretSiteSuffix) text.substringAfterLast('@', "").trim() else ""
        val named = if (suffix.isBlank()) null else subscription.sites.firstOrNull {
            it.key.equals(suffix, true) || it.name.equals(suffix, true)
        }
        val keyword = if (named == null) text else text.substringBeforeLast('@').trim()
        if (keyword.isBlank()) return
        val target = named?.key ?: siteKey
        val sites = subscription.sites.filter { it.key !in state.value.spiderConfigSiteKeys &&
            (target == null || it.key == target) && it.searchable &&
            (!quick || it.quickSearch) }
        if (sites.isEmpty()) {
            mutableState.update { it.copy(message = "没有符合条件的可搜索站点") }
            return
        }

        val history = (listOf(text) + state.value.history).distinct().take(30)
        runCatching { saveHistory(history) }
        mutableState.update { it.copy(history = history) }
        Query(keyword, sites, quick).also { current = it; runQuery(it, 1) }
    }

    fun cancelSearch() {
        searchJob?.cancel()
        mutableState.update { it.copy(searchBusy = false) }
    }

    fun loadMore() {
        val query = current ?: return
        val value = state.value
        if (value.canLoadMore && !value.searchBusy) runQuery(query, value.page + 1)
    }

    private fun runQuery(query: Query, page: Int) {
        val source = session?.client ?: return
        val searchService = SearchService(source, state.value.searchSettings)
        searchJob?.cancel()
        if (page == 1) detailJob?.cancel()
        mutableState.update {
            it.copy(searchBusy = true, message = null, page = page, canLoadMore = false,
                selection = it.selection.takeIf { page > 1 },
                detailBusy = page > 1 && it.detailBusy,
                results = if (page == 1) emptyList() else it.results)
        }
        searchJob = scope.launch {
            searchService.search(query.sites, query.title, query.quick, page).collect { next ->
                mutableState.update { state ->
                    val before = state.results.firstOrNull { it.site.key == next.site.key }
                    val catalog = next.catalog?.let { updated ->
                        updated.copy(items = (before?.catalog?.items.orEmpty() + updated.items).distinctBy(Title::id))
                    } ?: before?.catalog
                    val merged = if (before == null) state.results + next.copy(catalog = catalog) else {
                        state.results.map { if (it.site.key == next.site.key) next.copy(catalog = catalog) else it }
                    }
                    val hasNextPage = query.sites.size == 1 &&
                        (next.failure != null && page > 1 ||
                            (next.catalog?.pages?.let { it > page } ?: next.catalog?.items?.isNotEmpty() == true))
                    state.copy(results = merged, canLoadMore = hasNextPage,
                        page = if (next.failure != null && page > 1) page - 1 else page)
                }
            }
            mutableState.update { it.copy(searchBusy = false) }
        }
    }

    fun detail(site: Site, title: Title) {
        val source = session?.client ?: return
        detailJob?.cancel()
        mutableState.update { it.copy(selection = null, detailBusy = true, message = null) }
        detailJob = scope.launch {
            try {
                val details = source.detail(site, title.id)
                ensureActive()
                val displayed = details.copy(posterUrl = details.posterUrl.ifBlank { title.posterUrl })
                mutableState.update { it.copy(selection = Selection(site, displayed), detailBusy = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.update { it.copy(detailBusy = false, message = failure.message ?: "详情加载失败") }
            }
        }
    }

    fun closeDetail() {
        detailJob?.cancel()
        mutableState.update { it.copy(selection = null, detailBusy = false, message = null) }
    }

    fun play(line: PlayLine, index: Int) {
        val selection = state.value.selection ?: return
        if (index !in line.episodes.indices) return
        val title = selection.title
        playEpisode(selection.site, EpisodePlayback(title.name, title.id, line, index, title.posterUrl))
    }

    fun previousEpisode(playback: Playback) = moveEpisode(playback, -1)

    fun nextEpisode(playback: Playback) = moveEpisode(playback, 1)

    private fun moveEpisode(playback: Playback, offset: Int) {
        val current = state.value
        if (current.openingPlayback || current.playback !== playback) return
        val episode = playback.episode ?: return
        val site = playback.site ?: return
        val index = episode.index + offset
        if (index in episode.line.episodes.indices) playEpisode(site, episode.copy(index = index))
    }

    fun resumePlayback(entry: PlaybackHistoryEntry) {
        val active = session ?: return
        val key = entry.key
        if (active.historyScope != key.subscription || entry !in playbackHistory) return
        val site = active.subscription.sites.firstOrNull { it.key == key.site } ?: return
        requestEpisode(site, entry.progress) {
            val title = active.client.detail(site, key.titleId)
            val line = title.lines.firstOrNull { it.flag == key.line } ?: error("原播放线路已不可用")
            val index = key.episodeIndex.takeIf { line.episodes.getOrNull(it)?.name == key.episodeName }
                ?: line.episodes.indices.singleOrNull { line.episodes[it].name == key.episodeName }
                ?: error("原剧集已不可用")
            val posterUrl = title.posterUrl.ifBlank { entry.posterUrl.orEmpty() }
            EpisodePlayback(title.name, title.id, line, index, posterUrl) to Selection(site, title.copy(posterUrl = posterUrl))
        }
    }

    private fun playEpisode(site: Site, episode: EpisodePlayback) = requestEpisode(site) { episode to null }

    private fun requestEpisode(
        site: Site,
        requestedResume: PlaybackProgress? = null,
        resolveEpisode: suspend () -> Pair<EpisodePlayback, Selection?>,
    ) {
        val active = session ?: return
        playbackJob?.cancel()
        mutableState.update { it.copy(openingPlayback = true, playbackError = null, message = null) }
        playbackJob = scope.launch {
            try {
                val (episode, selection) = resolveEpisode()
                val request = active.client.playback(site, episode.line.flag, episode.current.id, active.subscription.flags)
                ensureActive()
                val key = active.historyScope?.let {
                    PlaybackHistoryKey(it, site.key, episode.titleId, episode.line.flag, episode.index, episode.current.name)
                }
                val resume = requestedResume ?: playbackHistory.firstOrNull {
                    !state.value.privatePlayback && it.key == key
                }?.progress
                ignoredPlayback = null
                val playback = Playback(request, site, episode = episode, resume = resume, historyKey = key)
                mutableState.update { it.copy(playback = playback, selection = selection ?: it.selection, openingPlayback = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                val message = failure.message ?: "取流失败"
                mutableState.update {
                    if (it.playback != null) it.copy(openingPlayback = false, playbackError = message)
                    else it.copy(openingPlayback = false, message = message)
                }
            }
        }
    }

    fun recordPlayback(playback: Playback, progress: PlaybackProgress) {
        val current = state.value
        if (current.playback !== playback || current.privatePlayback || playback === ignoredPlayback) return
        val key = playback.historyKey ?: return
        val episode = playback.episode ?: return
        if (progress.durationMillis <= 0) return
        // Persist plain HTTPS covers only. Loopback proxy URLs and signed or header-bearing covers can contain tokens.
        val posterUrl = episode.posterUrl.takeIf { url ->
            url.startsWith("https://", true) && url.none { it == '@' || it == '?' || it == '#' }
        } ?: playbackHistory.firstOrNull { it.key == key }?.posterUrl
        val entry = PlaybackHistoryEntry(key, episode.title, playback.site?.name.orEmpty(), progress, posterUrl)
        if (playbackHistory.firstOrNull() == entry) return
        updatePlaybackHistory(listOf(entry) + playbackHistory.filterNot { it.key == key })
    }

    fun setPrivatePlayback(enabled: Boolean) {
        if (enabled || state.value.privatePlayback) ignoredPlayback = state.value.playback
        mutableState.update { it.copy(privatePlayback = enabled) }
        savePrivatePlayback(enabled)
    }

    fun clearPlaybackHistory() {
        val scope = session?.historyScope ?: return
        ignoredPlayback = state.value.playback
        updatePlaybackHistory(playbackHistory.filterNot { it.key.subscription == scope })
    }

    private fun updatePlaybackHistory(entries: List<PlaybackHistoryEntry>) {
        playbackHistory = entries
        val scope = session?.historyScope
        mutableState.update { it.copy(playbackHistory = entries.filter { entry -> entry.key.subscription == scope }) }
        savePlaybackHistory(entries)
    }

    fun openMedia(value: String, localFile: Boolean = false) {
        val url = value.trim()
        if (url.isEmpty()) return
        playbackJob?.cancel()
        detailJob?.cancel()
        mutableState.update { it.copy(playback = Playback(MediaRequest(url), localFile = localFile),
            openingPlayback = false, playbackError = null, detailBusy = false, message = null) }
    }

    fun closePlayback() {
        playbackJob?.cancel()
        mutableState.update { it.copy(playback = null, openingPlayback = false, playbackError = null) }
    }
}
