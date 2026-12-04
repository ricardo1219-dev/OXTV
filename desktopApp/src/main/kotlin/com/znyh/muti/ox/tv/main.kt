package com.znyh.muti.ox.tv

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.znyh.muti.ox.tv.desktop.DesktopPlayer
import com.znyh.muti.ox.tv.desktop.DesktopBrowser
import com.znyh.muti.ox.tv.desktop.DesktopServices
import com.znyh.muti.ox.tv.desktop.PendingDesktopPlayer
import com.znyh.muti.ox.tv.desktop.SpiderConfigBrowser
import com.znyh.muti.ox.tv.search.ImportInput
import com.znyh.muti.ox.tv.search.ImageCacheSettings
import com.znyh.muti.ox.tv.search.SearchScreen
import com.znyh.muti.ox.tv.search.SearchViewModel
import com.znyh.muti.ox.tv.search.SubscriptionLoading
import com.znyh.muti.ox.tv.ui.OxTheme
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.openani.mediamp.mpv.MpvMediampPlayer
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val root = File(System.getProperty("user.home"), "Library/Application Support/OXTV")
    DesktopBrowser().use { browser ->
        DesktopServices(root, browser = browser).use { services -> desktopApplication(args, browser, services) }
    }
    exitProcess(0)
}

private data class StartupState(val model: SearchViewModel, val subscription: ImportInput?)

private fun desktopApplication(args: Array<String>, browser: DesktopBrowser, services: DesktopServices) = application(exitProcessOnExit = false) {
    val windowState = rememberWindowState(width = 1050.dp, height = 720.dp)
    val fullscreen = windowState.placement == WindowPlacement.Fullscreen
    Window(
        onCloseRequest = ::exitApplication,
        title = "OXTV",
        state = windowState,
        onPreviewKeyEvent = {
            if (it.key == Key.Escape && it.type == KeyEventType.KeyUp && fullscreen) {
                windowState.placement = WindowPlacement.Floating
                true
            } else false
        },
    ) {
        LaunchedEffect(window) {
            if (System.getProperty("os.name").startsWith("Mac")) {
                window.rootPane.putClientProperty("apple.awt.windowAppearance", "NSAppearanceNameDarkAqua")
            }
        }
        val scope = rememberCoroutineScope()
        val playerLibraries = remember(scope) {
            scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { runCatching { MpvMediampPlayer.prepareLibraries() } }
        }
        var startup by remember { mutableStateOf<StartupState?>(null) }
        LaunchedEffect(services) {
            val loaded = withContext(Dispatchers.IO) {
                val saved = services.savedSubscriptions()
                val model = SearchViewModel(scope, services::import, services.history(), services::saveHistory,
                    initialPlaybackHistory = services.playbackHistory.load(),
                    savePlaybackHistory = services.playbackHistory::save,
                    initialPrivatePlayback = services.privatePlayback(),
                    savePrivatePlayback = services::savePrivatePlayback,
                    initialSearchSettings = services.searchSettings(),
                    saveSearchSettings = services::saveSearchSettings,
                    initialSubscriptions = saved,
                    saveSubscriptions = services::saveSubscriptions)
                StartupState(model, saved.active?.input)
            }
            val path = args.singleOrNull()
            if (path == null) {
                loaded.subscription?.let(loaded.model::importSubscription)
            } else {
                val local = withContext(Dispatchers.IO) { File(path).takeIf { it.isFile }?.toURI()?.toString() }
                loaded.model.openMedia(local ?: path, localFile = local != null)
            }
            startup = loaded
        }
        OxTheme {
            Surface(Modifier.fillMaxSize()) {
                val loaded = startup
                if (loaded == null) {
                    SubscriptionLoading()
                    return@Surface
                }
                val model = loaded.model
                val state by model.state.collectAsState()
                val playback = state.playback
                val playerVisible = state.openingPlayback || playback != null
                SearchScreen(state, model,
                    initialSubscriptionUrl = (loaded.subscription as? ImportInput.Url)?.url.orEmpty(),
                    loadPoster = services::poster,
                    spiderConfigContent = { url, obscured ->
                        key(url) { SpiderConfigBrowser(url, browser, visible = !obscured && !playerVisible) }
                    },
                    imageCacheSettings = {
                        val cache by services.imageCacheState.collectAsState()
                        LaunchedEffect(services) { services.refreshImageCacheSize() }
                        ImageCacheSettings(cache) { scope.launch { services.clearImageCache() } }
                    },
                    pickSubscription = {
                        selectFile(window, "选择订阅文件")?.let { model.importSubscription(ImportInput.File(it)) }
                    },
                    pickMedia = {
                        selectFile(window, "选择媒体文件")?.let { model.openMedia(it, localFile = true) }
                    })
                val closePlayer = {
                    if (fullscreen) windowState.placement = WindowPlacement.Floating
                    model.closePlayback()
                }
                if (playerVisible) {
                    LaunchedEffect(playerLibraries) { playerLibraries.start() }
                    Surface(Modifier.fillMaxSize()) {
                        if (playback == null) PendingDesktopPlayer(closePlayer)
                        else DesktopPlayer(playback, services, playerLibraries, fullscreen,
                            toggleFullscreen = {
                                windowState.placement = if (fullscreen) WindowPlacement.Floating else WindowPlacement.Fullscreen
                            },
                            close = closePlayer,
                            openingEpisode = state.openingPlayback,
                            episodeError = state.playbackError,
                            previousEpisode = { model.previousEpisode(playback) },
                            nextEpisode = { model.nextEpisode(playback) },
                            recordPlayback = { model.recordPlayback(playback, it) },
                            pickSubtitle = { selectFile(window, "选择外挂字幕") })
                    }
                }
            }
        }
    }
}

private fun selectFile(parent: Frame, title: String): String? =
    FileDialog(parent, title, FileDialog.LOAD).run {
        try {
            isVisible = true
            files.firstOrNull()?.toURI()?.toString()
        } finally {
            dispose()
        }
    }
