package com.znyh.muti.ox.tv.search

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.site.Title
import com.znyh.muti.ox.tv.ui.OxGlyph
import com.znyh.muti.ox.tv.ui.OxIcon
import kotlinx.coroutines.CancellationException

internal val LocalPosterLoader = staticCompositionLocalOf<suspend (String) -> ImageBitmap?> { { null } }

@Composable
internal fun CatalogGrid(
    groups: List<SiteSearchResult>,
    onSelect: (Site, Title) -> Unit,
    modifier: Modifier = Modifier,
    headings: Boolean = true,
    loadMore: (() -> Unit)? = null,
) {
    LazyVerticalGrid(GridCells.Adaptive(140.dp), modifier,
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        for (result in groups) {
            val titles = result.catalog?.items.orEmpty()
            if (headings) item(span = { GridItemSpan(maxLineSpan) }, key = "site:${result.site.key}") {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(result.site.name, style = MaterialTheme.typography.titleMedium)
                        if (titles.isNotEmpty()) Text("${titles.size} 部", color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelMedium)
                    }
                    val status = result.failure ?: if (titles.isEmpty()) "没有结果" else null
                    if (status != null) Text(status, style = MaterialTheme.typography.bodySmall,
                        color = if (result.failure == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                }
            }
            items(titles, key = { "title:${result.site.key.length}:${result.site.key}${it.catalogKey}" }) { title ->
                PosterCard(title) { onSelect(result.site, title) }
            }
        }
        if (loadMore != null) item(span = { GridItemSpan(maxLineSpan) }) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { TextButton(loadMore) { Text("加载下一页") } }
        }
    }
}

@Composable
internal fun FolderContent(
    folder: FolderPage, busy: Boolean, error: String?, onBack: () -> Unit, loadMore: () -> Unit,
    onSelect: (Site, Title) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        FilledTonalIconButton(onBack, Modifier.semantics { contentDescription = "返回上一级" }) { OxIcon(OxGlyph.Back) }
        Text(folder.title.name.ifBlank { "目录" }, style = MaterialTheme.typography.headlineMedium)
    }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error != null) {
        Text(error, color = MaterialTheme.colorScheme.error)
        TextButton(loadMore) { Text("重试") }
    }
    val catalog = folder.category.catalog
    if (catalog != null && catalog.items.isNotEmpty()) {
        CatalogGrid(listOf(SiteSearchResult(folder.site, catalog)), onSelect, Modifier.fillMaxSize(), headings = false,
            loadMore = loadMore.takeIf { folder.category.canLoadMore && !busy && error == null })
    } else if (!busy && error == null) {
        Text("目录暂无内容", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PosterCard(title: Title, open: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val shape = MaterialTheme.shapes.large
    Column(Modifier.fillMaxWidth().clip(shape).hoverable(interaction).clickable(onClick = open),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(shape)
            .border(1.dp, if (hovered) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, shape)) {
            Poster(title.posterUrl, Modifier.fillMaxSize())
            val remarks = title.remarks.ifBlank { if (title.isFolder) "目录" else "" }
            if (remarks.isNotBlank()) {
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(
                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.82f))),
                ).padding(start = 10.dp, end = 10.dp, top = 16.dp, bottom = 8.dp)) {
                    Text(remarks, color = Color.White, style = MaterialTheme.typography.labelMedium,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Text(title.name.ifBlank { title.id }, Modifier.padding(horizontal = 3.dp), style = MaterialTheme.typography.titleSmall,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (title.year.isNotBlank()) Text(title.year, Modifier.padding(horizontal = 3.dp),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun Poster(url: String, modifier: Modifier = Modifier, backdrop: Boolean = false) {
    val loader = LocalPosterLoader.current
    val image by produceState<ImageBitmap?>(null, url, loader) {
        value = null
        if (url.isNotBlank()) try {
            value = loader(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Some sources do not expose public posters.
        }
    }
    val bitmap = image
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh), contentAlignment = Alignment.Center) {
        if (bitmap != null) Image(bitmap, contentDescription = null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else if (!backdrop) OxIcon(OxGlyph.Film, Modifier.size(32.dp), MaterialTheme.colorScheme.outline)
    }
}

@Composable
internal fun TitleDetail(state: BrowserState, model: SearchViewModel) {
    val selection = state.selection ?: return
    val title = selection.title
    val history = state.playbackHistory.firstOrNull { it.key.site == selection.site.key && it.key.titleId == title.id }
    var lineIndex by remember(selection) { mutableStateOf(title.lines.indexOfFirst { it.flag == history?.key?.line }.coerceAtLeast(0)) }
    val line = title.lines.getOrNull(lineIndex)

    LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        item {
            Box(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.extraLarge)) {
                Poster(title.posterUrl, Modifier.matchParentSize(), backdrop = true)
                Box(Modifier.matchParentSize().background(Brush.horizontalGradient(listOf(
                    Color(0xEE10150E), Color(0xFA10150E), Color(0xD610150E),
                ))))
                Column(Modifier.fillMaxWidth().padding(18.dp)) {
                    FilledTonalIconButton(model::closeDetail, Modifier.semantics { contentDescription = "返回影片列表" }) {
                        OxIcon(OxGlyph.Back)
                    }
                    Row(Modifier.fillMaxWidth().padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Poster(title.posterUrl, Modifier.width(160.dp).aspectRatio(2f / 3f).clip(MaterialTheme.shapes.large))
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            Text(title.name.ifBlank { title.id }, style = MaterialTheme.typography.headlineLarge)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(title.year, title.type, selection.site.name).filter(String::isNotBlank).forEach { label ->
                                    Surface(shape = MaterialTheme.shapes.small, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                                        Text(label, Modifier.padding(horizontal = 9.dp, vertical = 5.dp), style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                            }
                            if (title.description.isNotBlank()) Text(title.description.replace(Regex("<[^>]+>"), " ").trim(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
                            if (line != null && line.episodes.isNotEmpty()) {
                                val resume = history?.takeIf { it.key.line == line.flag && it.progress.resumePositionMillis > 0L }
                                Button({ if (resume == null) model.play(line, 0) else model.resumePlayback(resume) }) {
                                    OxIcon(OxGlyph.Play)
                                    Spacer(Modifier.width(8.dp))
                                    Text(if (resume == null) "播放" else "继续播放")
                                }
                            }
                        }
                    }
                }
            }
        }
        item {
            Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("选集", style = MaterialTheme.typography.titleLarge)
                    if (line == null) Text("站点没有返回剧集", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else {
                        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            itemsIndexed(title.lines) { index, stream ->
                                FilterChip(lineIndex == index, { lineIndex = index }, label = {
                                    Text(stream.flag.ifBlank { "线路 ${index + 1}" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                })
                            }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((index, episode) in line.episodes.withIndex()) {
                                val current = history?.key?.let { it.line == line.flag && it.episodeIndex == index } == true
                                Button({ model.play(line, index) }, shape = MaterialTheme.shapes.small,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = if (current) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                                        contentColor = if (current) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                                    )) { Text(episode.name) }
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(4.dp)) }
    }
}
