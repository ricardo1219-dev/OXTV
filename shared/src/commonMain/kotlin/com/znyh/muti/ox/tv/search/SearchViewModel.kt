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
import kotlinx.coroutines.currentCoroutineContext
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
    val library: SubscriptionLibrary? = null,
)
data class Selection(val site: Site, val title: Title)
data class SpiderConfigPage(val site: Site, val url: String)
data class CategoryPage(
    val id: String,
    val catalog: Catalog? = null,
    val page: Int = 0,
    val canLoadMore: Boolean = false,
)
data class FolderPage(val site: Site, val title: Title, val category: CategoryPage = CategoryPage(title.id))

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
    val homeCategory: CategoryPage? = null,
    val homeBusy: Boolean = false,
    val homeError: String? = null,
    val searchBusy: Boolean = false,
    val results: List<SiteSearchResult> = emptyList(),
    val history: List<String> = emptyList(),
    val selection: Selection? = null,
    val detailBusy: Boolean = false,
    val folders: List<FolderPage> = emptyList(),
    val folderBusy: Boolean = false,
    val folderError: String? = null,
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
    val subscriptionLibrary: SubscriptionLibrary = SubscriptionLibrary(),
    val subscriptionSites: List<Site> = emptyList(),
    val savingSubscriptions: Boolean = false,
) {
    val preferredHomeSite: Site? get() {
        val key = subscriptionLibrary.active?.sites?.homeKey
        return sites.firstOrNull { it.key == key && it.key !in spiderConfigSiteKeys }
            ?: sites.firstOrNull { it.key !in spiderConfigSiteKeys }
    }
}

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
    initialSubscriptions: SubscriptionLibrary = SubscriptionLibrary(),
    private val saveSubscriptions: suspend (SubscriptionLibrary) -> Unit = {},
) {
    private data class Query(val title: String, val sites: List<Site>, val quick: Boolean)
    private val mutableState = MutableStateFlow(BrowserState(history = initialHistory, privatePlayback = initialPrivatePlayback,
        searchSettings = initialSearchSettings, subscriptionLibrary = initialSubscriptions))
    val state = mutableState.asStateFlow()
    private var session: SearchSession? = null
    private var input: ImportInput? = null
    private var importJob: Job? = null
    private var searchJob: Job? = null
    private var homeJob: Job? = null
    private var detailJob: Job? = null
    private var folderJob: Job? = null
    private var playbackJob: Job? = null
    private var current: Query? = null
    private var playbackHistory = initialPlaybackHistory
    private var ignoredPlayback: Playback? = null

    fun importSubscription(source: ImportInput) {
        if (importJob?.isActive == true || state.value.savingSubscriptions) return
        mutableState.update { it.copy(importBusy = true, message = null) }
        importJob = scope.launch {
            try {
                val updated = import(source)
                searchJob?.cancel()
                homeJob?.cancel()
                detailJob?.cancel()
                folderJob?.cancel()
                playbackJob?.cancel()
                current = null
                session = updated
                input = updated.library?.active?.input ?: source
                mutableState.update { BrowserState(
                    imported = true, history = it.history, subscriptionSites = updated.subscription.sites,
                    privatePlayback = it.privatePlayback,
                    searchSettings = it.searchSettings, savingSearchSettings = it.savingSearchSettings,
                    playbackHistory = playbackHistory.filter { entry -> entry.key.subscription == updated.historyScope })
                    .withSubscriptionSites(updated, updated.library ?: it.subscriptionLibrary) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.update { it.copy(importBusy = false, message = failure.message ?: "订阅导入失败",
                    subscriptionLibrary = (failure as? SubscriptionLoadFailure)?.library ?: it.subscriptionLibrary) }
            }
        }
    }

    fun refresh() {
        (input ?: state.value.subscriptionLibrary.active?.input)?.let(::importSubscription)
    }

    fun selectSubscription(subscription: SavedSubscription) {
        if (!state.value.imported || subscription.id != state.value.subscriptionLibrary.activeId) {
            importSubscription(subscription.input)
        }
    }

    fun removeSubscription(subscription: SavedSubscription) {
        val library = state.value.subscriptionLibrary
        if (subscription.id == library.activeId) return
        updateSubscriptions(library.copy(entries = library.entries.filterNot { it.id == subscription.id }))
    }

    fun setDefaultSite(key: String) {
        if (state.value.sites.none { it.key == key } || key in state.value.spiderConfigSiteKeys) return
        editSitePreferences { it.copy(homeKey = key) }
    }

    fun setSiteVisible(key: String, visible: Boolean) {
        if (state.value.subscriptionSites.none { it.key == key }) return
        editSitePreferences { it.copy(visibility = it.visibility + (key to visible)) }
    }

    fun setSiteSearchEnabled(key: String, enabled: Boolean) {
        val active = session ?: return
        if (active.subscription.sites.none { it.key == key && it.searchable } || key in active.spiderConfigUrls) return
        editSitePreferences {
            it.copy(searchDisabled = if (enabled) it.searchDisabled - key else it.searchDisabled + key)
        }
    }

    private fun editSitePreferences(edit: (SitePreferences) -> SitePreferences) {
        val library = state.value.subscriptionLibrary
        val active = library.active ?: return
        val updated = active.copy(sites = edit(active.sites))
        updateSubscriptions(library.copy(entries = library.entries.map { if (it.id == active.id) updated else it }))
    }

    private fun updateSubscriptions(library: SubscriptionLibrary) {
        val before = state.value
        if (before.importBusy || before.savingSubscriptions || before.subscriptionLibrary == library) return
        mutableState.update { it.copy(savingSubscriptions = true, message = null) }
        scope.launch {
            try {
                saveSubscriptions(library)
                val active = session
                val refreshSites = active != null && before.subscriptionLibrary.active?.sites != library.active?.sites
                if (refreshSites) {
                    current = null
                    cancelSearch()
                }
                mutableState.update { previous ->
                    val updated = previous.copy(savingSubscriptions = false, subscriptionLibrary = library)
                    if (!refreshSites) return@update updated
                    val next = updated.withSubscriptionSites(active, library)
                    val retainHome = next.sites.any { it.key == previous.homeSite?.key } &&
                        previous.subscriptionLibrary.active?.sites?.homeKey == library.active?.sites?.homeKey
                    if (!retainHome) homeJob?.cancel()
                    val searchableKeys = next.sites.filter { it.searchable }.mapTo(mutableSetOf(), Site::key)
                    next.copy(
                        homeSite = previous.homeSite.takeIf { retainHome },
                        home = previous.home.takeIf { retainHome },
                        homeCategory = previous.homeCategory.takeIf { retainHome },
                        homeBusy = previous.homeBusy && retainHome,
                        homeError = previous.homeError.takeIf { retainHome },
                        spiderConfig = previous.spiderConfig?.takeIf { it.site.key in next.spiderConfigSiteKeys },
                        results = previous.results.filter { it.site.key in searchableKeys },
                        canLoadMore = false,
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.update { it.copy(savingSubscriptions = false, message = failure.message ?: "无法保存订阅设置") }
            }
        }
    }

    private fun BrowserState.withSubscriptionSites(active: SearchSession, library: SubscriptionLibrary): BrowserState {
        val preferences = library.active?.sites ?: SitePreferences()
        val visible = active.subscription.sites.filter { preferences.visibility[it.key] ?: !it.hidden }
            .map { if (it.key in preferences.searchDisabled) it.copy(searchable = false) else it }
        val configKeys = visible.mapNotNull { it.key.takeIf(active.spiderConfigUrls::containsKey) }.toSet()
        return copy(sites = visible, spiderConfigSiteKeys = configKeys, subscriptionLibrary = library)
    }

    fun loadHome(site: Site) {
        val currentSession = session ?: return
        if (state.value.sites.none { it.key == site.key }) return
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
        val siteKey = site.key.lineSequence().first().take(80)
        println("[OXTV.Home] start site=$siteKey protocol=${site.protocol}")
        mutableState.update { it.copy(homeSite = site, home = null, homeCategory = null,
            homeBusy = true, homeError = null, spiderConfig = null) }
        homeJob = launchHomeRequest(site) {
            val catalog = currentSession.client.home(site, fallbackToCategory = false)
            val categories = catalog.categories.filter { it.id.isNotBlank() }.distinctBy { it.id }
            val firstCategory = categories.firstOrNull()?.takeIf { catalog.items.isEmpty() }
                ?.let { CategoryPage(it.id) }
            ensureActive()
            println("[OXTV.Home] loaded site=$siteKey items=${catalog.items.size} categories=${categories.size}")
            mutableState.update { it.copy(home = catalog.copy(categories = categories),
                homeCategory = firstCategory, homeBusy = firstCategory != null) }
            if (firstCategory != null) {
                fetchHomeCategory(currentSession.client, site, firstCategory)
            }
        }
    }

    fun selectHomeCategory(id: String?) {
        val current = state.value
        val site = current.homeSite ?: return
        val home = current.home ?: return
        if (id == current.homeCategory?.id) return
        if (id == null) {
            if (home.items.isEmpty()) return
            homeJob?.cancel()
            mutableState.update { it.copy(homeCategory = null, homeBusy = false, homeError = null) }
        } else if (home.categories.any { it.id == id }) {
            loadHomeCategory(site, CategoryPage(id))
        }
    }

    fun loadMoreHomeCategory() {
        val current = state.value
        val site = current.homeSite ?: return
        val category = current.homeCategory ?: return
        if (!current.homeBusy && category.canLoadMore) loadHomeCategory(site, category)
    }

    private fun loadHomeCategory(site: Site, category: CategoryPage) {
        val client = session?.client ?: return
        homeJob?.cancel()
        mutableState.update { it.copy(homeCategory = category, homeBusy = true, homeError = null) }
        homeJob = launchHomeRequest(site) { fetchHomeCategory(client, site, category) }
    }

    private suspend fun fetchHomeCategory(client: SpiderSourceClient, site: Site, category: CategoryPage) {
        val loaded = fetchCategoryPage(client, site, category)
        mutableState.update { it.copy(homeCategory = loaded, homeBusy = false) }
    }

    private suspend fun fetchCategoryPage(client: SpiderSourceClient, site: Site, category: CategoryPage): CategoryPage {
        val page = category.page + 1
        val next = client.category(site, category.id, page, emptyMap())
        currentCoroutineContext().ensureActive()
        val existing = category.catalog?.items.orEmpty()
        val combined = (existing + next.items).distinctBy(Title::catalogKey)
        val canLoadMore = combined.size > existing.size && (next.pages?.let { it > page } ?: true)
        return category.copy(catalog = next.copy(items = combined), page = page, canLoadMore = canLoadMore)
    }

    private fun launchHomeRequest(site: Site, request: suspend CoroutineScope.() -> Unit) = scope.launch {
        val siteKey = site.key.lineSequence().first().take(80)
        try {
            request()
        } catch (cancelled: CancellationException) {
            println("[OXTV.Home] cancelled site=$siteKey")
            throw cancelled
        } catch (failure: Exception) {
            ensureActive()
            println("[OXTV.Home] loadFailed site=$siteKey error=${failure::class.simpleName}")
            mutableState.update {
                val fallback = if (it.homeCategory != null) "分类加载失败" else "推荐加载失败"
                it.copy(homeBusy = false, homeError = failure.message ?: fallback)
            }
        }
    }

    fun reloadHome() {
        val current = state.value
        val site = current.homeSite ?: return
        println("[OXTV.Home] retry site=${site.key.lineSequence().first().take(80)}")
        val category = current.homeCategory
        if (category == null) loadHome(site) else loadHomeCategory(site, CategoryPage(category.id))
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
        val sites = state.value.sites.filter { it.key !in state.value.spiderConfigSiteKeys &&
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
        if (page == 1) {
            detailJob?.cancel()
            closeFolders()
        }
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
                    val (withItems, withoutItems) = merged.partition { !it.catalog?.items.isNullOrEmpty() }
                    val hasNextPage = query.sites.size == 1 &&
                        (next.failure != null && page > 1 ||
                            (next.catalog?.pages?.let { it > page } ?: next.catalog?.items?.isNotEmpty() == true))
                    state.copy(results = withItems + withoutItems, canLoadMore = hasNextPage,
                        page = if (next.failure != null && page > 1) page - 1 else page)
                }
            }
            mutableState.update { it.copy(searchBusy = false) }
        }
    }

    fun openTitle(site: Site, title: Title) {
        val source = session?.client ?: return
        if (title.isFolder) {
            closeDetail()
            val folder = FolderPage(site, title)
            mutableState.update { it.copy(folders = it.folders + folder) }
            loadFolderPage(source, folder)
            return
        }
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

    fun loadMoreFolder() {
        val client = session?.client ?: return
        val current = state.value
        val folder = current.folders.lastOrNull() ?: return
        if (!current.folderBusy && (folder.category.page == 0 || folder.category.canLoadMore)) {
            loadFolderPage(client, folder)
        }
    }

    private fun loadFolderPage(client: SpiderSourceClient, folder: FolderPage) {
        folderJob?.cancel()
        mutableState.update { it.copy(folderBusy = true, folderError = null) }
        folderJob = scope.launch {
            try {
                val category = fetchCategoryPage(client, folder.site, folder.category)
                mutableState.update { it.copy(folders = it.folders.dropLast(1) + folder.copy(category = category), folderBusy = false) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                ensureActive()
                mutableState.update { it.copy(folderBusy = false, folderError = failure.message ?: "目录加载失败") }
            }
        }
    }

    fun closeFolder() {
        folderJob?.cancel()
        mutableState.update { it.copy(folders = it.folders.dropLast(1), folderBusy = false, folderError = null, message = null) }
    }

    fun closeFolders() {
        folderJob?.cancel()
        mutableState.update { it.copy(folders = emptyList(), folderBusy = false, folderError = null) }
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
