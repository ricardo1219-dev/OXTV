package com.znyh.muti.ox.tv.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.playback.PlaybackHistoryScreen
import com.znyh.muti.ox.tv.site.Title
import com.znyh.muti.ox.tv.ui.OxGlyph
import com.znyh.muti.ox.tv.ui.OxIcon
import kotlin.math.roundToLong

private enum class Page(val label: String, val icon: OxGlyph) {
    Home("首页", OxGlyph.Home), Search("搜索", OxGlyph.Search), History("播放记录", OxGlyph.History), Settings("设置", OxGlyph.Settings),
}

data class ImageCacheState(val sizeBytes: Long? = null, val clearing: Boolean = false, val error: String? = null)

@Composable
fun SearchScreen(
    state: BrowserState,
    model: SearchViewModel,
    pickSubscription: () -> Unit,
    pickMedia: () -> Unit,
    modifier: Modifier = Modifier,
    initialSubscriptionUrl: String = "",
    loadPoster: suspend (String) -> ImageBitmap? = { null },
    spiderConfigContent: @Composable (String, Boolean) -> Unit = { _, _ -> },
    imageCacheSettings: @Composable () -> Unit = {},
) {
    var page by remember { mutableStateOf(Page.Home) }
    var keyword by remember { mutableStateOf("") }
    var subscriptionDraft by remember(initialSubscriptionUrl) { mutableStateOf(initialSubscriptionUrl) }
    var searchSiteKey by remember(state.subscriptionLibrary.activeId) { mutableStateOf<String?>(null) }
    var mediaMenu by remember { mutableStateOf(false) }
    var showMediaUrl by remember { mutableStateOf(false) }
    val mediaPopupVisible = mediaMenu || showMediaUrl
    val pageState = rememberSaveableStateHolder()
    val firstBrowseSite = state.preferredHomeSite
    val searchable = remember(state.sites, state.spiderConfigSiteKeys) {
        state.sites.filter { it.searchable && it.key !in state.spiderConfigSiteKeys }
    }
    val searchSite = searchable.firstOrNull { it.key == searchSiteKey }

    LaunchedEffect(page, state.homeSite, firstBrowseSite, state.spiderConfig) {
        if (page == Page.Home && state.spiderConfig == null && state.homeSite == null) firstBrowseSite?.let(model::loadHome)
    }

    fun navigate(destination: Page) {
        if (page != destination) model.closeSpiderConfig()
        model.closeDetail()
        model.closeFolders()
        page = destination
    }

    fun searchHomeTitle(title: Title) {
        val name = title.name.ifBlank { title.id }.trim()
        keyword = name
        searchSiteKey = null
        navigate(Page.Search)
        model.search(name, siteKey = null, quick = false, interpretSiteSuffix = false)
    }

    CompositionLocalProvider(LocalPosterLoader provides loadPoster) {
        Column(modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.primary) {
                        Box(Modifier.size(34.dp), contentAlignment = Alignment.Center) { OxIcon(OxGlyph.Play) }
                    }
                    Text("OXTV", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold)
                    Spacer(Modifier.width(12.dp))
                    for (destination in Page.entries) {
                        val navigateTo = { navigate(destination) }
                        val label: @Composable () -> Unit = {
                            OxIcon(destination.icon, Modifier.size(17.dp))
                            Spacer(Modifier.width(7.dp))
                            Text(destination.label, maxLines = 1)
                        }
                        if (page == destination) FilledTonalButton(navigateTo, content = { label() })
                        else TextButton(navigateTo, content = { label() })
                    }
                    Spacer(Modifier.weight(1f))
                    Box {
                        TextButton({ mediaMenu = true }) {
                            OxIcon(OxGlyph.Add, Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("打开媒体")
                        }
                        DropdownMenu(mediaMenu, { mediaMenu = false }) {
                            DropdownMenuItem(text = { Text("打开媒体文件") }, onClick = { mediaMenu = false; pickMedia() })
                            DropdownMenuItem(text = { Text("打开播放链接") }, onClick = { mediaMenu = false; showMediaUrl = true })
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Column(Modifier.fillMaxSize().padding(start = 26.dp, end = 26.dp, top = 22.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                state.message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
                val browsing = page == Page.Home || page == Page.Search
                val folder = state.folders.lastOrNull()
                if (browsing && state.detailBusy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(model::closeDetail) { Text("返回影片列表") }
                } else if (browsing && state.selection != null) {
                    TitleDetail(state, model)
                } else if (browsing && folder != null) {
                    key(folder.site.key, folder.title.id, state.folders.size) {
                        FolderContent(folder, state.folderBusy, state.folderError, model::closeFolder,
                            model::loadMoreFolder, model::openTitle)
                    }
                } else pageState.SaveableStateProvider(page.name) {
                    when (page) {
                        Page.Home -> HomePage(state, model, state.spiderConfig?.site ?: state.homeSite ?: firstBrowseSite,
                            spiderConfigContent, mediaPopupVisible, ::searchHomeTitle) { navigate(Page.Settings) }
                        Page.Search -> SearchPage(state, model, keyword, { keyword = it }, searchable, searchSite,
                            { searchSiteKey = it?.key }, { navigate(Page.Settings) })
                        Page.History -> PlaybackHistoryScreen(state.playbackHistory, state.privatePlayback,
                            model::setPrivatePlayback, model::resumePlayback, model::clearPlaybackHistory) { url, modifier ->
                            Poster(url, modifier)
                        }
                        Page.Settings -> SubscriptionSettings(state, model, subscriptionDraft, { subscriptionDraft = it },
                            pickSubscription, imageCacheSettings)
                    }
                }
            }
        }
    }

    if (showMediaUrl) OpenMediaDialog({ showMediaUrl = false }) {
        showMediaUrl = false
        model.openMedia(it)
    }
}

@Composable
private fun HomePage(
    state: BrowserState, model: SearchViewModel, selected: Site?,
    spiderConfigContent: @Composable (String, Boolean) -> Unit, mediaPopupVisible: Boolean,
    searchTitle: (Title) -> Unit, configure: () -> Unit,
) {
    if (!state.imported) {
        if (state.importBusy) SubscriptionLoading()
        else BrowseEmpty(OxGlyph.Film, "开始观影", "添加订阅后可查看推荐、搜索和播放影片。", "添加订阅", configure)
        return
    }
    val config = state.spiderConfig
    val site = state.homeSite
    val home = state.home
    val category = state.homeCategory
    val categories = if (config == null) home?.categories.orEmpty() else emptyList()
    var choosingSite by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(selected?.name ?: "推荐影片", if (categories.isEmpty()) Modifier.weight(1f) else Modifier.widthIn(max = 220.dp),
            style = MaterialTheme.typography.headlineMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (categories.isNotEmpty()) key(site?.key) {
            LazyRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (home?.items?.isNotEmpty() == true) item(key = "recommendations") {
                    FilterChip(selected = category == null, onClick = { model.selectHomeCategory(null) },
                        label = { Text("推荐") })
                }
                items(categories, key = { "category:${it.id}" }) { entry ->
                    FilterChip(selected = category?.id == entry.id, onClick = { model.selectHomeCategory(entry.id) },
                        label = { Text(entry.name.ifBlank { entry.id }, maxLines = 1, overflow = TextOverflow.Ellipsis) })
                }
            }
        }
        SitePicker(state.sites, selected, allSites = false, onExpandedChange = { choosingSite = it }) { it?.let(model::loadHome) }
    }
    if (config != null) {
        spiderConfigContent(config.url, choosingSite || mediaPopupVisible)
        return
    }
    val catalog = if (category == null) home else category.catalog
    if ((state.homeBusy && catalog?.items.isNullOrEmpty()) || (site == null && selected != null)) {
        LoadingMessage(if (category == null) "正在加载推荐影片…" else "正在加载分类…")
        return
    }
    if (catalog != null && site != null && catalog.items.isNotEmpty()) {
        if (state.homeBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
        state.homeError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        key(site.key, category?.id) {
            CatalogGrid(listOf(SiteSearchResult(site, catalog)), { source, title ->
                if (title.isFolder) model.openTitle(source, title) else searchTitle(title)
            },
                Modifier.fillMaxSize(), headings = false,
                loadMore = (model::loadMoreHomeCategory).takeIf { category?.canLoadMore == true && !state.homeBusy })
        }
    } else {
        val title = when {
            category == null && state.homeError == null -> "暂无推荐"
            category == null -> "推荐加载失败"
            state.homeError == null -> "分类暂无内容"
            else -> "分类加载失败"
        }
        BrowseEmpty(OxGlyph.Film, title,
            state.homeError ?: "可以更换站点，或在搜索页查找影片。",
            if (site != null) "重新加载" else null, model::reloadHome)
    }
}

@Composable
fun SubscriptionLoading() = LoadingMessage("正在加载订阅配置…")

@Composable
private fun LoadingMessage(message: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            CircularProgressIndicator(Modifier.size(32.dp))
            Text(message, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SearchPage(
    state: BrowserState, model: SearchViewModel, keyword: String, edit: (String) -> Unit,
    sites: List<Site>, selected: Site?, select: (Site?) -> Unit, configure: () -> Unit,
) {
    Text("搜索影片", style = MaterialTheme.typography.headlineMedium)
    val canSearch = state.imported && keyword.isNotBlank()
    val submit = { if (canSearch) model.search(keyword, selected?.key, false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(keyword, edit, Modifier.weight(1f).onPreviewKeyEvent {
            if ((it.key == Key.Enter || it.key == Key.NumPadEnter) && it.type == KeyEventType.KeyUp && canSearch) {
                submit()
                true
            } else false
        }, placeholder = { Text("搜索电影、剧集、动漫…") }, singleLine = true,
            leadingIcon = { OxIcon(OxGlyph.Search) }, shape = MaterialTheme.shapes.extraLarge)
        SitePicker(sites, selected, allSites = true, onSelect = select)
        Button(submit, enabled = canSearch) { Text("搜索") }
        if (state.searchBusy) TextButton(model::cancelSearch) { Text("取消") }
        else TextButton({ model.search(keyword, selected?.key, true) }, enabled = canSearch) { Text("快速搜索") }
    }
    if (state.searchBusy || state.importBusy && state.imported) LinearProgressIndicator(Modifier.fillMaxWidth())
    when {
        state.importBusy && !state.imported -> SubscriptionLoading()
        state.results.isNotEmpty() -> CatalogGrid(state.results, model::openTitle, Modifier.fillMaxSize(),
            loadMore = (model::loadMore).takeIf { state.canLoadMore && !state.searchBusy })
        !state.imported && !state.importBusy -> BrowseEmpty(OxGlyph.Search, "添加订阅后搜索", "可同时搜索多个站点，也可指定单站。", "添加订阅", configure)
        state.searchBusy -> Unit
        state.history.isNotEmpty() -> {
            Text("最近搜索", style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (entry in state.history.take(12)) FilledTonalButton({ edit(entry); model.search(entry, selected?.key, false) }) { Text(entry) }
            }
        }
        else -> BrowseEmpty(OxGlyph.Search, "查找影片", "输入片名，或用「片名@站点」搜索。")
    }
}

@Composable
private fun SitePicker(
    sites: List<Site>, selected: Site?, allSites: Boolean,
    onExpandedChange: (Boolean) -> Unit = {}, onSelect: (Site?) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    fun expand(open: Boolean) {
        expanded = open
        onExpandedChange(open)
    }
    Box {
        FilledTonalButton({ expand(true) }, enabled = sites.isNotEmpty()) {
            Text(selected?.name ?: if (allSites) "全部站点" else "选择站点", Modifier.widthIn(max = 150.dp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.width(5.dp))
            OxIcon(OxGlyph.Chevron, Modifier.size(16.dp))
        }
        DropdownMenu(expanded, { expand(false) }, Modifier.heightIn(max = 480.dp)) {
            if (allSites) {
                DropdownMenuItem(text = { Text("全部站点") }, onClick = { expand(false); onSelect(null) })
            } else {
                Text("共 ${sites.size} 个站点", Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            for (site in sites) DropdownMenuItem(text = { Text(site.name) }, onClick = { expand(false); onSelect(site) })
        }
    }
}

@Composable
private fun SubscriptionSettings(
    state: BrowserState, model: SearchViewModel, source: String, edit: (String) -> Unit, pick: () -> Unit,
    imageCacheSettings: @Composable () -> Unit,
) {
    val busy = state.importBusy || state.savingSubscriptions
    var manageSubscriptions by remember { mutableStateOf(false) }
    var manageSites by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("设置", style = MaterialTheme.typography.headlineMedium)
        Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("订阅", style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(source, edit, Modifier.fillMaxWidth(), label = { Text("订阅 URL 或 JSON") }, maxLines = 3)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button({
                        val text = source.trim()
                        val input = when {
                            text.startsWith('{') || text.startsWith('\uFEFF') -> ImportInput.Text(text)
                            text.startsWith("file:", ignoreCase = true) -> ImportInput.File(text)
                            else -> ImportInput.Url(text)
                        }
                        model.importSubscription(input)
                    }, enabled = source.isNotBlank() && !busy) { Text("导入订阅") }
                    FilledTonalButton(pick, enabled = !busy) { Text("选择订阅文件") }
                    TextButton(model::refresh, enabled = state.subscriptionLibrary.active != null && !busy) { Text("刷新") }
                    if (state.subscriptionLibrary.entries.isNotEmpty()) {
                        TextButton({ manageSubscriptions = true }) { Text("管理订阅") }
                    }
                    if (state.imported) {
                        TextButton({ manageSites = true }, enabled = !busy) { Text("管理站点") }
                    }
                }
                if (state.importBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.subscriptionLibrary.active?.let {
                    Text(it.name, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (state.imported) {
                    Text("显示 ${state.sites.size} / ${state.subscriptionSites.size} 个站点",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        SearchSettingsCard(state.searchSettings, state.savingSearchSettings, model::updateSearchSettings)
        imageCacheSettings()
    }
    if (manageSubscriptions) {
        SubscriptionListDialog(state.subscriptionLibrary, state.imported, busy, { manageSubscriptions = false },
            select = { manageSubscriptions = false; model.selectSubscription(it) }, remove = model::removeSubscription)
    }
    if (manageSites) {
        SubscriptionSitesDialog(state.subscriptionSites, state.sites, state.preferredHomeSite?.key,
            state.spiderConfigSiteKeys, busy, { manageSites = false }, model::setDefaultSite,
            model::setSiteVisible, model::setSiteSearchEnabled)
    }
}

@Composable
fun ImageCacheSettings(state: ImageCacheState, clear: () -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("图片缓存", style = MaterialTheme.typography.titleLarge)
                    val size = state.sizeBytes?.let(::formatCacheBytes) ?: if (state.error == null) "正在计算…" else "无法读取大小"
                    Text(size, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(clear, enabled = !state.clearing) { Text(if (state.clearing) "正在清除…" else "清除缓存") }
            }
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}

private fun formatCacheBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = listOf("KiB", "MiB", "GiB", "TiB")
    var size = bytes / 1024.0
    var unit = 0
    while (size >= 1024 && unit < units.lastIndex) {
        size /= 1024
        unit++
    }
    val tenths = (size * 10).roundToLong()
    return "${tenths / 10}.${tenths % 10} ${units[unit]}"
}

@Composable
private fun SearchSettingsCard(settings: SearchSettings, saving: Boolean, apply: (SearchSettings) -> Unit) {
    var timeout by rememberSaveable(settings.siteTimeoutSeconds) { mutableStateOf(settings.siteTimeoutSeconds.toString()) }
    var concurrency by rememberSaveable(settings.concurrency) { mutableStateOf(settings.concurrency.toString()) }
    val timeoutValue = timeout.trim().toIntOrNull()?.takeIf { it > 0 }
    val concurrencyValue = concurrency.trim().toIntOrNull()?.takeIf { it > 0 }
    val updated = if (timeoutValue != null && concurrencyValue != null) SearchSettings(timeoutValue, concurrencyValue) else null
    val numericInput = KeyboardOptions(keyboardType = KeyboardType.Number)
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("搜索", style = MaterialTheme.typography.titleLarge)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(timeout, { timeout = it }, Modifier.weight(1f), enabled = !saving, singleLine = true,
                    label = { Text("单源超时（秒）") }, isError = timeoutValue == null, keyboardOptions = numericInput)
                OutlinedTextField(concurrency, { concurrency = it }, Modifier.weight(1f), enabled = !saving, singleLine = true,
                    label = { Text("搜索并发数") }, isError = concurrencyValue == null, keyboardOptions = numericInput)
            }
            if (updated == null) Text("请输入正整数。", color = MaterialTheme.colorScheme.error)
            Button({ updated?.let(apply) }, enabled = !saving && updated != null && updated != settings) {
                Text(if (saving) "正在保存…" else "保存搜索设置")
            }
        }
    }
}

@Composable
private fun BrowseEmpty(glyph: OxGlyph, title: String, message: String, action: String? = null, click: () -> Unit = {}) {
    Box(Modifier.fillMaxSize().padding(bottom = 42.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 510.dp).fillMaxWidth().background(
            Brush.verticalGradient(listOf(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.colorScheme.surfaceContainerLow)),
            MaterialTheme.shapes.extraLarge,
        ).padding(horizontal = 26.dp, vertical = 34.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer) {
                Box(Modifier.size(58.dp), contentAlignment = Alignment.Center) { OxIcon(glyph, Modifier.size(28.dp)) }
            }
            Text(title, style = MaterialTheme.typography.headlineSmall)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (action != null) {
                Spacer(Modifier.height(4.dp))
                Button(click) { Text(action) }
            }
        }
    }
}

@Composable
private fun OpenMediaDialog(close: () -> Unit, play: (String) -> Unit) {
    var url by remember { mutableStateOf("") }
    AlertDialog(onDismissRequest = close, title = { Text("打开播放链接") },
        text = { OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("播放 URL") }, singleLine = true) },
        confirmButton = { Button({ play(url.trim()) }, enabled = url.isNotBlank()) { Text("播放") } },
        dismissButton = { TextButton(close) { Text("取消") } })
}
