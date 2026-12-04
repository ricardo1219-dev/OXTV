package com.znyh.muti.ox.tv.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.znyh.muti.ox.tv.playback.PlaybackLoading
import com.znyh.muti.ox.tv.playback.PlaybackProgress
import com.znyh.muti.ox.tv.playback.PlaybackTracks
import com.znyh.muti.ox.tv.search.Playback
import com.znyh.muti.ox.tv.ui.OxGlyph
import com.znyh.muti.ox.tv.ui.OxIcon
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.sample
import org.openani.mediamp.ExperimentalMediampApi
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.PlaybackEvent
import org.openani.mediamp.features.AudioLevelController
import org.openani.mediamp.features.NetworkStats
import org.openani.mediamp.features.PlaybackSpeed
import org.openani.mediamp.isLoadingOrBuffering
import org.openani.mediamp.mpv.MPVHandle
import org.openani.mediamp.mpv.MpvMediampPlayer
import org.openani.mediamp.mpv.MpvMediampPlayerFactory
import org.openani.mediamp.mpv.compose.MpvMediampPlayerSurface
import org.openani.mediamp.source.UriMediaData

@OptIn(ExperimentalMediampApi::class, ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
internal fun DesktopPlayer(
    playback: Playback,
    services: DesktopServices,
    playerLibraries: Deferred<Result<Unit>>,
    fullscreen: Boolean,
    toggleFullscreen: () -> Unit,
    close: () -> Unit,
    openingEpisode: Boolean,
    episodeError: String?,
    previousEpisode: () -> Unit,
    nextEpisode: () -> Unit,
    recordPlayback: (PlaybackProgress) -> Unit,
) {
    val created by produceState<Result<MpvMediampPlayer>?>(null, playerLibraries) {
        val result = try {
            playerLibraries.await().getOrThrow()
            Result.success(MpvMediampPlayerFactory().create(Unit, coroutineContext))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        } catch (failure: LinkageError) {
            Result.failure(failure)
        }
        value = result
        awaitDispose { result.getOrNull()?.close() }
    }
    val player = created?.getOrNull()
    if (player == null) {
        PendingDesktopPlayer(close, created?.exceptionOrNull()?.let { "播放器启动失败：${it.message.orEmpty()}" })
        return
    }

    var request by remember(playback) { mutableStateOf(playback.request) }
    var startPosition by remember(playback) { mutableStateOf(playback.resume?.resumePositionMillis ?: 0L) }
    var selectedTracks by remember(playback) { mutableStateOf(playback.resume?.tracks ?: PlaybackTracks()) }
    var error by remember(playback, request) { mutableStateOf<String?>(null) }
    var loading by remember(playback, request) { mutableStateOf(true) }
    var activeMedia by remember(playback, request) { mutableStateOf<UriMediaData?>(null) }
    val state by player.state.collectAsState()
    val properties by player.mediaProperties.collectAsState()
    val position by player.currentPositionMillis.collectAsState()
    val duration = properties?.durationMillis?.coerceAtLeast(0L) ?: 0L
    val audio = player.features[AudioLevelController]
    val volume = audio?.volume?.collectAsState()?.value
    val speed = player.features[PlaybackSpeed]
    val downloadRate = player.features[NetworkStats]?.downloadSpeedBytesPerSecond
        ?.collectAsState(initial = NetworkStats.UNKNOWN_SPEED)?.value
    val handle = player.impl as? MPVHandle
    var seek by remember(playback, request) { mutableStateOf<Float?>(null) }
    var seeking by remember(playback, request) { mutableStateOf(false) }

    fun saveProgress() {
        if (playback.historyKey == null || activeMedia == null || player.mediaData.value !== activeMedia || seeking) return
        val status = player.state.value.mediaStatus
        if (status != MediaStatus.Ready && status != MediaStatus.Ended) return
        val total = player.mediaProperties.value?.durationMillis?.takeIf { it > 0 } ?: return
        val positionMillis = player.currentPositionMillis.value.coerceIn(0L, total)
        recordPlayback(PlaybackProgress(positionMillis, total, selectedTracks, completed = status == MediaStatus.Ended))
    }

    fun seekTo(positionMillis: Long) {
        val status = player.state.value.mediaStatus
        if (status == MediaStatus.Ready || status == MediaStatus.Ended) {
            // mpv may still be fetching the seek target before it reports a cache stall.
            seeking = true
            player.seekTo(positionMillis)
        }
    }

    LaunchedEffect(player, playback, request) {
        player.events.collect { event ->
            when (event) {
                is PlaybackEvent.SeekCompleted -> {
                    seeking = false
                    saveProgress()
                }
                is PlaybackEvent.MediaEnded -> if (event.mediaData === activeMedia) {
                    seeking = false
                    saveProgress()
                    nextEpisode()
                }
                else -> Unit
            }
        }
    }
    LaunchedEffect(player, playback, request) {
        if (playback.historyKey != null) player.currentPositionMillis.sample(5_000).collect { saveProgress() }
    }
    DisposableEffect(player, playback, request) {
        onDispose { saveProgress() }
    }
    LaunchedEffect(player, playback, request) {
        player.stopPlayback()
        try {
            val uri = services.mediaUrl(playback.copy(request = request))
            val media = UriMediaData(uri)
            activeMedia = media
            player.setMediaData(media, playWhenReady = true, startPositionMillis = startPosition)
            if (handle != null) {
                selectedTracks = PlaybackTracks(
                    audioId = restoreTrack(handle, "audio", "aid", selectedTracks.audioId),
                    videoId = restoreTrack(handle, "video", "vid", selectedTracks.videoId),
                )
            }
            saveProgress()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "播放器加载失败"
        } finally {
            loading = false
        }
    }

    val episode = playback.episode
    val videoInteraction = remember { MutableInteractionSource() }
    val videoHovered by videoInteraction.collectIsHoveredAsState()
    fun togglePlayback() {
        if (player.state.value.playWhenReady) {
            saveProgress()
            player.pause()
        } else player.play()
    }
    val playbackGlyph = if (state.playWhenReady) OxGlyph.Pause else OxGlyph.Play
    val playbackLabel = if (state.playWhenReady) "暂停" else "播放"
    Column(Modifier.fillMaxSize().background(Color(0xFF0A0D0A))) {
        if (!fullscreen) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically) {
            PlayerIcon(OxGlyph.Back, "返回", { saveProgress(); close() })
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(episode?.title ?: properties?.title.orEmpty().ifBlank { "播放器" },
                    style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (episode != null) Text(listOf(episode.current.name, playback.site?.name.orEmpty(), episode.line.flag)
                    .filter(String::isNotBlank).joinToString(" · "), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black).hoverable(videoInteraction), contentAlignment = Alignment.Center) {
            MpvMediampPlayerSurface(player, Modifier.fillMaxSize())
            val message = error ?: (state.mediaStatus as? MediaStatus.Error)?.error?.message
            if (message != null) Text(message, color = Color.White, modifier = Modifier.padding(20.dp))
            else if (openingEpisode || loading || state.isLoadingOrBuffering || seeking && state.mediaStatus == MediaStatus.Ready) {
                PlaybackLoading(downloadRate.takeUnless { openingEpisode })
            } else if (videoHovered && (state.mediaStatus == MediaStatus.Ended || state.mediaStatus == MediaStatus.Ready)) {
                FilledTonalIconButton(::togglePlayback, Modifier.size(60.dp).semantics { contentDescription = playbackLabel },
                    colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = Color.Black.copy(alpha = 0.55f), contentColor = Color.White)) {
                    OxIcon(playbackGlyph, Modifier.size(28.dp))
                }
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            if (episodeError != null) {
                Text("切集失败：$episodeError", color = MaterialTheme.colorScheme.error, maxLines = 2)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(clock(seek?.let { (it * duration).toLong() } ?: position), style = MaterialTheme.typography.labelMedium)
                Slider(seek ?: if (duration > 0L) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f,
                    { seek = it }, Modifier.weight(1f), enabled = duration > 0L, onValueChangeFinished = {
                        seek?.let { seekTo((it * duration).toLong()) }
                        seek = null
                    }, thumb = {
                        Box(Modifier.size(11.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                    }, track = {
                        SliderDefaults.Track(it, Modifier.height(4.dp), enabled = duration > 0L,
                            drawStopIndicator = null, thumbTrackGapSize = 2.dp, trackInsideCornerSize = 1.dp)
                    })
                Text(clock(duration), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (episode != null) {
                        PlayerIcon(OxGlyph.Previous, "上一集", { saveProgress(); previousEpisode() }, enabled = episode.hasPrevious && !openingEpisode)
                    }
                    TextButton({ seekTo(player.currentPositionMillis.value - 10_000) }, enabled = duration > 0L) { Text("−10 秒") }
                    PlayerIcon(playbackGlyph, playbackLabel, ::togglePlayback)
                    TextButton({ seekTo(player.currentPositionMillis.value + 10_000) }, enabled = duration > 0L) { Text("+10 秒") }
                    if (episode != null) {
                        PlayerIcon(OxGlyph.Next, "下一集", { saveProgress(); nextEpisode() }, enabled = episode.hasNext && !openingEpisode)
                    }
                    if (audio != null && volume != null) {
                        Spacer(Modifier.width(8.dp))
                        Text("音量")
                        Slider(volume.coerceIn(0f, audio.maxVolume), audio::setVolume,
                            Modifier.width(84.dp).padding(horizontal = 8.dp), valueRange = 0f..audio.maxVolume)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (speed != null) PlayerMenu("倍速", { listOf(0.5f, 1f, 1.25f, 1.5f, 2f).map {
                        "${it}×" to { speed.set(it) }
                    } })
                    if (handle != null && properties != null) {
                        PlayerMenu("音轨", {
                            tracks(handle, "audio") { id ->
                                if (handle.setPropertyInt("aid", id)) {
                                    selectedTracks = selectedTracks.copy(audioId = id)
                                    saveProgress()
                                }
                            }
                        })
                        PlayerMenu("视轨", {
                            tracks(handle, "video") { id ->
                                if (handle.setPropertyInt("vid", id)) {
                                    selectedTracks = selectedTracks.copy(videoId = id)
                                    saveProgress()
                                }
                            }
                        })
                    }
                    if (playback.request.qualities.size > 1) PlayerMenu("清晰度", {
                        playback.request.qualities.mapIndexed { i, quality ->
                            quality.name.ifBlank { "线路 ${i + 1}" } to {
                                saveProgress()
                                startPosition = if (player.state.value.mediaStatus == MediaStatus.Ready) player.currentPositionMillis.value else 0L
                                request = playback.request.copy(url = quality.url)
                            }
                        }
                    })
                    PlayerIcon(OxGlyph.Fullscreen, if (fullscreen) "退出全屏" else "全屏", toggleFullscreen)
                }
            }
        }
    }
}

@Composable
private fun PlayerIcon(glyph: OxGlyph, label: String, click: () -> Unit, enabled: Boolean = true) {
    IconButton(click, Modifier.semantics { contentDescription = label }, enabled = enabled) { OxIcon(glyph) }
}

@Composable
internal fun PendingDesktopPlayer(close: () -> Unit, error: String? = null) {
    Column(Modifier.fillMaxSize()) {
        TextButton(close, Modifier.padding(horizontal = 12.dp)) { Text("返回") }
        Box(Modifier.weight(1f).fillMaxWidth().background(Color.Black), contentAlignment = Alignment.Center) {
            if (error == null) PlaybackLoading()
            else Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(20.dp))
        }
    }
}

@Composable
private fun PlayerMenu(label: String, entries: () -> List<Pair<String, () -> Unit>>) {
    var visible by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf(emptyList<Pair<String, () -> Unit>>()) }
    Box {
        TextButton({ options = entries(); visible = true }) { Text(label) }
        DropdownMenu(visible, { visible = false }) {
            if (options.isEmpty()) DropdownMenuItem({ Text("无可选项") }, {}, enabled = false)
            for ((name, select) in options) DropdownMenuItem({ Text(name) }, { visible = false; select() })
        }
    }
}

private fun tracks(handle: MPVHandle, type: String, onSelect: (Int) -> Unit): List<Pair<String, () -> Unit>> {
    val count = handle.getPropertyInt("track-list/count")
    return (0 until count).mapNotNull { i ->
        val path = "track-list/$i"
        if (handle.getPropertyString("$path/type") != type) return@mapNotNull null
        val id = handle.getPropertyInt("$path/id")
        val name = handle.getPropertyString("$path/title").orEmpty().ifBlank {
            handle.getPropertyString("$path/lang").orEmpty().ifBlank { "轨道 $id" }
        }
        val selected = handle.getPropertyBoolean("$path/selected")
        val select: () -> Unit = { onSelect(id) }
        (if (selected) "✓ $name" else name) to select
    }
}

private fun restoreTrack(handle: MPVHandle, type: String, property: String, id: Int?): Int? {
    if (id == null) return null
    val count = handle.getPropertyInt("track-list/count")
    val available = (0 until count).any { index ->
        val track = "track-list/$index"
        handle.getPropertyString("$track/type") == type && handle.getPropertyInt("$track/id") == id
    }
    return id.takeIf { available && handle.setPropertyInt(property, it) }
}

private fun clock(milliseconds: Long): String {
    val seconds = milliseconds.coerceAtLeast(0L) / 1000L
    return "%d:%02d".format(seconds / 60, seconds % 60)
}
