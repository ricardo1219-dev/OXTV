package com.znyh.muti.ox.tv.desktop

import com.znyh.muti.ox.tv.web.SniffedMedia
import com.znyh.muti.ox.tv.web.WebPageRequest
import com.znyh.muti.ox.tv.web.isMediaResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.browser.CefRendering
import org.cef.browser.CefRequestContext
import org.cef.handler.CefCookieAccessFilter
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRenderHandlerAdapter
import org.cef.handler.CefRequestHandler.TerminationStatus
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.handler.CefResourceRequestHandlerAdapter
import org.cef.misc.BoolRef
import org.cef.misc.StringRef
import org.cef.network.CefCookie
import org.cef.network.CefRequest
import org.cef.network.CefResponse
import java.awt.Rectangle
import javax.swing.JPanel

internal suspend fun DesktopBrowser.sniffPlayback(
    page: WebPageRequest,
    sessionCookie: (String) -> String,
): SniffedMedia? = withContext(Dispatchers.Swing) {
    val client = createClient()
    val found = CompletableDeferred<SniffedMedia?>()
    var context: CefRequestContext? = null
    var browser: CefBrowser? = null
    try {
        if (!awaitInitialization()) return@withContext null
        val origin = page.url.toHttpUrl()
        val headers = page.headers.filterKeys(::isReplayHeader)
        client.addRequestHandler(object : CefRequestHandlerAdapter() {
            override fun onBeforeBrowse(
                browser: CefBrowser, frame: CefFrame, request: CefRequest, gesture: Boolean, redirect: Boolean,
            ): Boolean {
                val target = request.url.toHttpUrlOrNull() ?: return request.url != "about:blank"
                return origin.isHttps && !target.isHttps && frame.isMain
            }

            override fun onOpenURLFromTab(
                browser: CefBrowser, frame: CefFrame, targetUrl: String, userGesture: Boolean,
            ): Boolean = true

            override fun getResourceRequestHandler(
                browser: CefBrowser?, frame: CefFrame?, request: CefRequest, navigation: Boolean,
                download: Boolean, initiator: String?, disableDefaultHandling: BoolRef,
            ) = PlaybackResource(origin, headers, sessionCookie, found)

            override fun onRenderProcessTerminated(
                browser: CefBrowser, status: TerminationStatus, errorCode: Int, detail: String,
            ) {
                found.complete(null)
            }
        })
        client.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onBeforePopup(browser: CefBrowser, frame: CefFrame, url: String, name: String): Boolean = true
        })
        client.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(browser: CefBrowser, frame: CefFrame, status: Int) {
                if (status >= 400 && frame.isMain) found.complete(null)
                if (!found.isCompleted && page.script.isNotBlank() && frame.url.toHttpUrlOrNull() != null) {
                    frame.executeJavaScript(page.script, frame.url, 0)
                }
            }

            override fun onLoadError(
                browser: CefBrowser, frame: CefFrame, code: CefLoadHandler.ErrorCode, detail: String, failedUrl: String,
            ) {
                if (frame.isMain && code != CefLoadHandler.ErrorCode.ERR_ABORTED) found.complete(null)
            }
        })
        // Give the page a normal viewport without attaching a second browser surface to the player.
        val rendering = CefRendering.CefRenderingWithHandler(object : CefRenderHandlerAdapter() {
            override fun getViewRect(browser: CefBrowser) = Rectangle(0, 0, 960, 540)
        }, JPanel())
        context = CefRequestContext.createContext(null)
        browser = client.createBrowser(page.url, rendering, false, context)
        browser.createImmediately()
        withTimeoutOrNull(15_000) { found.await() }
    } finally {
        found.cancel()
        browser?.close(true)
        client.dispose()
        context?.dispose()
    }
}

private class PlaybackResource(
    private val origin: HttpUrl,
    private val headers: Map<String, String>,
    private val sessionCookie: (String) -> String,
    private val found: CompletableDeferred<SniffedMedia?>,
) : CefResourceRequestHandlerAdapter(), CefCookieAccessFilter {
    private val cookies = linkedMapOf<String, String>()

    override fun getCookieAccessFilter(browser: CefBrowser?, frame: CefFrame?, request: CefRequest) = this

    override fun canSendCookie(browser: CefBrowser?, frame: CefFrame?, request: CefRequest, cookie: CefCookie): Boolean {
        cookies[cookie.name] = cookie.value
        return true
    }

    override fun canSaveCookie(
        browser: CefBrowser?, frame: CefFrame?, request: CefRequest, response: CefResponse, cookie: CefCookie,
    ): Boolean = true

    override fun onBeforeResourceLoad(browser: CefBrowser?, frame: CefFrame?, request: CefRequest): Boolean {
        val address = request.url.toHttpUrlOrNull() ?: return false
        val outgoing = linkedMapOf<String, String>()
        request.getHeaderMap(outgoing)
        if (origin.sameOrigin(address)) {
            for ((name, value) in headers) {
                if (name.equals("Cookie", true) || name.equals("Referer", true)) continue
                if (name.equals("User-Agent", true)) outgoing.keys.removeIf { it.equals(name, true) }
                if (outgoing.keys.none { it.equals(name, true) }) outgoing[name] = value
            }
            val cookie = combineCookies(sessionCookie(request.url), headers.header("Cookie"), outgoing.header("Cookie"))
            if (cookie.isNotEmpty()) {
                outgoing.keys.removeIf { it.equals("Cookie", true) }
                outgoing["Cookie"] = cookie
            }
            val referrer = headers.header("Referer")
            if (request.referrerURL.isNullOrEmpty() && referrer?.toHttpUrlOrNull() != null) {
                request.setReferrer(referrer, request.referrerPolicy)
            }
        } else {
            // Chromium may carry custom request headers across a redirect.
            outgoing.entries.removeIf { (name, value) ->
                !name.equals("User-Agent", true) && headers.header(name) == value
            }
        }
        request.setHeaderMap(outgoing)
        return false
    }

    override fun onResourceRedirect(
        browser: CefBrowser?, frame: CefFrame?, request: CefRequest, response: CefResponse, newUrl: StringRef,
    ) {
        cookies.clear()
    }

    override fun onResourceResponse(
        browser: CefBrowser?, frame: CefFrame?, request: CefRequest, response: CefResponse,
    ): Boolean {
        val url = request.url
        val type = response.mimeType.orEmpty().ifBlank { response.getHeaderByName("Content-Type").orEmpty() }
        if (!found.isCompleted && request.method == "GET" && response.status in setOf(200, 206) &&
            url.toHttpUrlOrNull() != null && isMediaResponse(url, type)) {
            val sent = linkedMapOf<String, String>()
            request.getHeaderMap(sent)
            sent.keys.removeIf { !isReplayHeader(it) || it.equals("Cookie", true) }
            val browserCookie = cookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
            val cookie = combineCookies(request.getHeaderByName("Cookie"), browserCookie)
            if (cookie.isNotEmpty()) sent["Cookie"] = cookie
            val referrer = request.referrerURL
            if (referrer?.toHttpUrlOrNull() != null && sent.header("Referer").isNullOrEmpty()) sent["Referer"] = referrer
            found.complete(SniffedMedia(url, type, sent))
        }
        return false
    }
}

private val excludedHeaders = setOf("host", "connection", "proxy-authorization", "proxy-connection", "content-length",
    "transfer-encoding", "upgrade", "te", "trailer", "accept-encoding", "range", "if-range",
    "if-modified-since", "if-none-match")

private fun isReplayHeader(name: String): Boolean = name.lowercase().let { it !in excludedHeaders && !it.startsWith("sec-") }

private fun Map<String, String>.header(name: String): String? = entries.firstOrNull { it.key.equals(name, true) }?.value

private fun combineCookies(vararg headers: String?): String = buildMap {
    for (header in headers) {
        for (cookie in header.orEmpty().split(';')) {
            val part = cookie.trim()
            if ('=' in part) put(part.substringBefore('='), part)
        }
    }
}.values.joinToString("; ")
