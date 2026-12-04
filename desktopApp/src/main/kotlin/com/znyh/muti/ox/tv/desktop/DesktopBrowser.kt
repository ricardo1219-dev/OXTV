package com.znyh.muti.ox.tv.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.jetbrains.cef.JCefAppConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.cef.CefApp
import org.cef.CefClient
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefAppHandlerAdapter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import java.awt.Color
import java.awt.EventQueue
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class DesktopBrowser : AutoCloseable {
    private var app: CefApp? = null
    private var profile: File? = null
    private val initialized = CompletableDeferred<Unit>()
    private val terminated = CountDownLatch(1)

    private val config by lazy { runCatching { loadConfig() } }

    private fun loadConfig(): BrowserConfig {
        val cef = JCefAppConfig.getInstance()
        val packagedServer = File(System.getProperty("java.home"), "cef_server.app")
        val framework = packagedServer.resolve("Contents/Frameworks")
        val helper = framework.resolve("jcef Helper.app")
        val args = cef.appArgs.map { arg ->
            if (!packagedServer.isDirectory) arg
            else when (arg.substringBefore('=')) {
                "--framework-dir-path" -> "--framework-dir-path=${framework.resolve("Chromium Embedded Framework.framework")}"
                "--browser-subprocess-path" -> "--browser-subprocess-path=${helper.resolve("Contents/MacOS/jcef Helper")}"
                "--main-bundle-path" -> "--main-bundle-path=$helper"
                else -> arg
            }
        }.toTypedArray() + "--autoplay-policy=no-user-gesture-required"
        check(CefApp.startup(args)) { "应用内浏览器启动失败" }
        CefApp.addAppHandler(object : CefAppHandlerAdapter(args) {
            override fun stateHasChanged(state: CefApp.CefAppState) {
                if (state == CefApp.CefAppState.TERMINATED) {
                    profile?.deleteRecursively()
                    terminated.countDown()
                }
            }
        })
        val server = if (packagedServer.isDirectory) packagedServer.resolve("Contents/MacOS/cef_server") else cef.serverExe
        return BrowserConfig(cef, args, server)
    }

    private data class BrowserConfig(val options: JCefAppConfig, val args: Array<String>, val server: File?)

    fun createClient(): CefClient {
        app?.let { return it.createClient() }
        val cef = config.getOrElse { throw IllegalStateException("应用内浏览器启动失败", it) }
        val directory = Files.createTempDirectory("oxtv-browser-").toFile()
        profile = directory
        val settings = cef.options.cefSettings
        settings.cache_path = directory.absolutePath
        settings.windowless_rendering_enabled = true
        settings.background_color = settings.ColorType(0, 0, 0, 0)
        return CefApp.getInstance(cef.args, settings, cef.server).also { instance ->
            app = instance
            instance.onInitialization { state ->
                if (state == CefApp.CefAppState.INITIALIZED) initialized.complete(Unit)
            }
        }.createClient()
    }

    suspend fun awaitInitialization(): Boolean = withTimeoutOrNull(15_000) {
        initialized.await()
        true
    } ?: false

    override fun close() {
        val browser = app
        if (browser == null) {
            profile?.deleteRecursively()
            return
        }
        browser.dispose()
        // ponytail: cap the wait for native CEF. Investigate its shutdown callback if this times out.
        if (!terminated.await(3, TimeUnit.SECONDS)) profile?.deleteRecursively()
    }
}

@Composable
internal fun SpiderConfigBrowser(url: String, runtime: DesktopBrowser, visible: Boolean) {
    val background = MaterialTheme.colorScheme.background
    val browserBackground = Color(background.toArgb(), true)
    Column(Modifier.fillMaxSize().background(background)) {
        var component by remember(url) { mutableStateOf<ConfigBrowserSurface?>(null) }
        var error by remember(url) { mutableStateOf<String?>(null) }
        var loading by remember(url) { mutableStateOf(true) }
        DisposableEffect(runtime, url) {
            var client: CefClient? = null
            var disposed = false
            try {
                val initial = url.toHttpUrl()
                fun isConfigUrl(address: String?): Boolean {
                    val target = address?.toHttpUrlOrNull() ?: return false
                    return target.sameOrigin(initial) && target.encodedPath == initial.encodedPath
                }

                val surface = ConfigBrowserSurface(browserBackground, onStartError = { if (!disposed) error = it }) {
                    if (!disposed) loading = false
                }
                client = runtime.createClient()
                client.addRequestHandler(object : CefRequestHandlerAdapter() {
                    override fun onBeforeBrowse(
                        browser: CefBrowser, frame: CefFrame, request: CefRequest, gesture: Boolean, redirect: Boolean,
                    ): Boolean {
                        return frame.isMain && !isConfigUrl(request.url)
                    }
                })
                client.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
                    override fun onBeforePopup(browser: CefBrowser, frame: CefFrame, url: String, name: String): Boolean = true
                })
                client.addLoadHandler(object : CefLoadHandlerAdapter() {
                    override fun onLoadEnd(browser: CefBrowser, frame: CefFrame, status: Int) {
                        if (frame.isMain && isConfigUrl(frame.url)) EventQueue.invokeLater {
                            if (!disposed) {
                                if (status >= 400) error = "蜘蛛配置页加载失败（HTTP $status）"
                                else surface.showLoadedPage()
                            }
                        }
                    }

                    override fun onLoadError(
                        browser: CefBrowser, frame: CefFrame, code: CefLoadHandler.ErrorCode,
                        detail: String, failedUrl: String,
                    ) {
                        if (frame.isMain && isConfigUrl(failedUrl) && code != CefLoadHandler.ErrorCode.ERR_ABORTED) EventQueue.invokeLater {
                            if (!disposed) error = "蜘蛛配置页加载失败（${code.name}）"
                        }
                    }
                })
                surface.bind(client.createBrowser(url, surface.rendering, true))
                component = surface
            } catch (_: Exception) {
                error = "应用内浏览器启动失败"
            } catch (_: LinkageError) {
                error = "当前 Desktop 运行时无法加载应用内浏览器"
            }
            onDispose {
                disposed = true
                client?.dispose()
            }
        }

        val view = component
        val failure = error
        if (failure != null) {
            Text(failure, Modifier.padding(20.dp), color = MaterialTheme.colorScheme.error)
        } else {
            // Keep the browser bounds stable when loading finishes so Chromium doesn't reflow the page.
            Box(Modifier.fillMaxWidth().height(4.dp)) {
                if (loading) LinearProgressIndicator(Modifier.fillMaxSize().semantics {
                    contentDescription = "正在加载蜘蛛配置"
                })
            }
            if (visible && view != null) SwingPanel(
                // Keep the CEF session alive while a Compose popup takes precedence over the Swing panel.
                factory = { view },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}
