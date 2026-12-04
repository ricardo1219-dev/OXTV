package com.znyh.muti.ox.tv.desktop

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.Subscription
import com.znyh.muti.ox.tv.network.RequestRules
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal class DesktopNetwork(subscription: Subscription? = null) {
    private val rules = RequestRules(subscription)
    private val base = OkHttpClient.Builder()
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val resolvers = rules.dnsEndpoints().mapNotNull { address ->
        address.toHttpUrlOrNull()?.takeIf(HttpUrl::isHttps)?.let {
            DnsOverHttps.Builder().client(base).url(it).build()
        }
    }
    private val configured = base.newBuilder().dns(object : Dns {
        // Keep the DNS callback and its generated accessors stable for running Compose Hot Reload sessions.
        override fun lookup(hostname: String): List<InetAddress> = lookupDesktopDns(hostname, rules, resolvers)
    }).addNetworkInterceptor { chain ->
        val request = chain.request()
        val explicit = request.tag(ExplicitCookies::class.java)?.header
        if (explicit.isNullOrBlank()) chain.proceed(request) else {
            val cookies = linkedMapOf<String, String>()
            for (header in listOf(request.header("Cookie").orEmpty(), explicit)) {
                for (cookie in header.split(';')) {
                    val part = cookie.trim()
                    if ('=' in part) cookies[part.substringBefore('=')] = part
                }
            }
            chain.proceed(request.newBuilder().header("Cookie", cookies.values.joinToString("; ")).build())
        }
    }.proxySelector(object : ProxySelector() {
        override fun select(uri: URI): List<Proxy> {
            val configured = rules.proxy(uri.host.orEmpty()).mapNotNull { value ->
                val target = runCatching { URI(value) }.getOrNull() ?: return@mapNotNull null
                val type = when (target.scheme?.lowercase()) {
                    "http" -> Proxy.Type.HTTP
                    "socks", "socks5" -> Proxy.Type.SOCKS
                    else -> return@mapNotNull null
                }
                if (target.host == null || target.port !in 1..65535) return@mapNotNull null
                Proxy(type, InetSocketAddress.createUnresolved(target.host, target.port))
            }
            return configured.ifEmpty { listOf(Proxy.NO_PROXY) }
        }

        override fun connectFailed(uri: URI, address: SocketAddress, failure: IOException) = Unit
    }).build()
    private val sessions = ConcurrentHashMap<Any, Pair<OkHttpClient, SessionCookies>>()
    val dns: Dns get() = configured.dns

    private fun session(site: Site?, scope: UUID?): Pair<OkHttpClient, SessionCookies> =
        sessions.computeIfAbsent(scope ?: site?.key.orEmpty()) {
            val cookies = SessionCookies()
            configured.newBuilder().cookieJar(cookies).build() to cookies
        }

    fun cookie(site: Site?, url: String, scope: UUID? = null): String = url.toHttpUrlOrNull()?.let {
        session(site, scope).second.loadForRequest(it).joinToString("; ") { value -> "${value.name}=${value.value}" }
    }.orEmpty()

    fun setCookie(site: Site?, url: String, cookie: String, scope: UUID? = null): Boolean {
        val address = url.toHttpUrlOrNull() ?: return false
        val value = Cookie.parse(address, cookie) ?: return false
        session(site, scope).second.saveFromResponse(address, listOf(value))
        return true
    }

    fun forgetCookies(site: Site) {
        sessions.remove(site.key)
    }

    fun forgetCookies(scope: UUID) {
        sessions.remove(scope)
    }

    fun execute(
        request: Request, site: Site? = null, timeoutMs: Int? = null, followRedirects: Boolean = true,
        streaming: Boolean = false, defaultReferer: String? = null, cookiesEnabled: Boolean = true,
        cookieScope: UUID? = null, onCall: ((Call) -> Unit)? = null,
    ): Response {
        val client = if (cookiesEnabled) session(site, cookieScope).first else configured
        var current = request
        repeat(11) { index ->
            val useSite = current.url.sameOrigin(request.url)
            val headers = rules.headers(current.url.host, site.takeIf { useSite },
                current.headers.names().associateWith { current.header(it).orEmpty() })
            val outgoing = current.newBuilder().apply {
                headers.forEach { (name, value) -> header(name, value) }
                if (useSite && defaultReferer != null && headers.keys.none { it.equals("Referer", true) }) {
                    header("Referer", defaultReferer)
                }
                val cookie = headers.entries.firstOrNull { it.key.equals("Cookie", true) }?.value
                tag(ExplicitCookies::class.java, cookie?.let(::ExplicitCookies))
            }.build()
            val call = client.newCall(outgoing)
            onCall?.invoke(call)
            val timeout = timeoutMs?.takeIf { it > 0 } ?: client.callTimeoutMillis
            // A media range can remain active well past the deadline for opening it.
            if (streaming) call.timeout().clearTimeout()
            else call.timeout().timeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            val response = call.awaitHeaders(timeout.takeIf { streaming && it > 0 })
            val next = response.header("Location")?.let(current.url::resolve)
            if (!followRedirects || response.code !in setOf(301, 302, 303, 307, 308) || next == null) return response
            response.close()
            check(index < 10) { "网络重定向次数过多" }
            require(!current.url.isHttps || next.isHttps) { "HTTPS 请求拒绝重定向至 HTTP" }
            current = current.newBuilder().url(next).apply {
                if (!current.url.sameOrigin(next)) {
                    for (name in current.headers.names()) {
                        if (!name.equals("Range", true) && !name.equals("User-Agent", true)) removeHeader(name)
                    }
                }
                if (current.method != "HEAD" && (response.code == 303 || response.code in 301..302 && current.method == "POST")) {
                    get()
                    removeHeader("Content-Type")
                    removeHeader("Content-Length")
                }
            }.build()
        }
        error("网络重定向次数过多")
    }

    private data class ExplicitCookies(val header: String)

    private fun Call.awaitHeaders(timeoutMs: Int?): Response {
        val result = CompletableFuture<Response>()
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                result.completeExceptionally(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (!result.complete(response)) response.close()
            }
        })
        return try {
            if (timeoutMs != null) result.get(timeoutMs.toLong(), TimeUnit.MILLISECONDS) else result.get()
        } catch (failure: ExecutionException) {
            throw failure.cause ?: failure
        } catch (failure: Exception) {
            if (failure !is InterruptedException && failure !is TimeoutException) throw failure
            cancel()
            if (!result.cancel(false)) runCatching { result.getNow(null)?.close() }
            if (failure is TimeoutException) {
                throw SocketTimeoutException("等待媒体响应头超时").apply { initCause(failure) }
            }
            throw failure
        }
    }

    private class SessionCookies : CookieJar {
        private val values = mutableMapOf<Triple<String, String, String>, Cookie>()

        @Synchronized
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (cookie in cookies) values[Triple(cookie.name, cookie.domain, cookie.path)] = cookie
        }

        @Synchronized
        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            values.values.removeAll { it.expiresAt <= System.currentTimeMillis() }
            return values.values.filter { it.matches(url) }
        }
    }
}

private val ipLiteral = Regex("[0-9.]+|[0-9a-fA-F]*:[0-9a-fA-F:]+")

internal fun lookupDesktopDns(
    hostname: String, rules: RequestRules, resolvers: List<Dns>, systemDns: Dns = Dns.SYSTEM,
): List<InetAddress> {
    val overrides = rules.hostAddresses(hostname).flatMap { it.split(',') }
    return overrides.ifEmpty { listOf(hostname) }.flatMap { resolveDesktopHost(it.trim(), resolvers, systemDns) }
}

private fun resolveDesktopHost(hostname: String, resolvers: List<Dns>, systemDns: Dns): List<InetAddress> {
    if (ipLiteral.matches(hostname)) return listOf(InetAddress.getByName(hostname))
    val localName = hostname.trimEnd('.').lowercase()
    if (localName == "localhost" || localName.endsWith(".localhost")) return systemDns.lookup(hostname)

    // Exclude public DNS sinkhole answers before OkHttp attempts a local connection.
    for (resolver in resolvers) {
        val addresses = try {
            resolver.lookup(hostname).withoutLocalAddresses()
        } catch (_: UnknownHostException) {
            continue
        }
        if (addresses.isNotEmpty()) return addresses
    }
    return systemDns.lookup(hostname).withoutLocalAddresses().ifEmpty {
        throw UnknownHostException("$hostname 未返回可用的 DNS 地址")
    }
}

private fun List<InetAddress>.withoutLocalAddresses(): List<InetAddress> =
    filterNot { it.isLoopbackAddress || it.isAnyLocalAddress }

internal fun HttpUrl.sameOrigin(other: HttpUrl): Boolean =
    scheme == other.scheme && host == other.host && port == other.port

internal fun java.io.InputStream.readLimited(limit: Int): ByteArray = readNBytes(limit + 1).also {
    require(it.size <= limit) { "文件超过 ${limit / 1024} KiB" }
}
