package com.github.catvod.crawler

import android.app.ActivityThread
import android.content.Context
import com.github.catvod.net.Net
import com.github.catvod.utils.Local
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.ByteArrayInputStream

abstract class Spider : AutoCloseable {
    @JvmField var siteKey: String = ""
    @JvmField var net: Net? = null
    @JvmField var local: Local? = null
    internal var proxyEndpoint: String? = null

    @Throws(Exception::class) open fun init(context: Context) = Unit
    @Throws(Exception::class) open fun init(context: Context, extend: String) = init(context)
    @Throws(Exception::class) open fun homeContent(filter: Boolean): String = """{"class":[]}"""
    @Throws(Exception::class) open fun homeVideoContent(): String = """{"list":[]}"""
    @Throws(Exception::class) open fun categoryContent(
        tid: String, pg: String, filter: Boolean, extend: HashMap<String, String>,
    ): String = """{"list":[]}"""
    @Throws(Exception::class) open fun detailContent(ids: List<String>): String = """{"list":[]}"""
    @Throws(Exception::class) open fun searchContent(key: String, quick: Boolean): String = searchContent(key, quick, "1")
    @Throws(Exception::class) open fun searchContent(key: String, quick: Boolean, pg: String): String = """{"list":[]}"""
    @Throws(Exception::class) open fun playerContent(flag: String, id: String, vipFlags: List<String>): String = "{}"
    @Throws(Exception::class) open fun liveContent(url: String): String = ""
    @Throws(Exception::class) open fun manualVideoCheck(): Boolean = false
    @Throws(Exception::class) open fun isVideoFormat(url: String): Boolean = false
    @Throws(Exception::class) open fun proxy(params: Map<String, String>): Array<Any> =
        arrayOf(404, "text/plain", ByteArrayInputStream(byteArrayOf()))
    @Throws(Exception::class) open fun action(action: String): String = "{}"
    open fun destroy() = Unit

    open fun proxyUrl(): String = proxyUrl(emptyMap())
    open fun proxyUrl(params: Map<String, String>): String = proxyUrl(params, true)
    open fun proxyUrl(params: Map<String, String>?, local: Boolean): String {
        val endpoint = checkNotNull(proxyEndpoint) { "当前宿主未准备蜘蛛媒体中继" }
        return endpoint.toHttpUrl().newBuilder()
            .addQueryParameter("do", "jar")
            .addQueryParameter("siteKey", siteKey)
            .apply {
                for ((key, value) in params.orEmpty()) {
                    require(key !in setOf("do", "siteKey", "token")) { "保留的蜘蛛代理参数" }
                    addQueryParameter(key, value)
                }
            }.build().toString()
    }

    override fun close() {
        net?.close()
    }

    companion object {
        @JvmStatic fun safeDns(): Dns = ActivityThread.currentApplication()?.spiderNet?.dns ?: Dns.SYSTEM
    }
}
