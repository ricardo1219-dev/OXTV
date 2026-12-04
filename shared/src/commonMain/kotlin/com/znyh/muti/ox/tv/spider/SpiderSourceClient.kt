package com.znyh.muti.ox.tv.spider

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.SiteProtocol
import com.znyh.muti.ox.tv.site.Catalog
import com.znyh.muti.ox.tv.site.HttpSiteClient
import com.znyh.muti.ox.tv.site.MediaRequest
import com.znyh.muti.ox.tv.site.SiteResponse
import com.znyh.muti.ox.tv.site.Title
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface SpiderCall {
    data object Home : SpiderCall
    data object Recommendations : SpiderCall
    data class Category(val id: String, val page: Int, val filters: Map<String, String>) : SpiderCall
    data class Search(val keyword: String, val quick: Boolean, val page: Int) : SpiderCall
    data class Detail(val ids: List<String>) : SpiderCall
    data class Play(val flag: String, val id: String, val flags: List<String>) : SpiderCall
    data class Live(val url: String) : SpiderCall
}

interface SpiderRuntime {
    suspend fun call(site: Site, operation: SpiderCall): String
}

class SpiderSourceClient(
    private val runtime: SpiderRuntime,
    private val http: HttpSiteClient? = null,
) {
    suspend fun home(site: Site): Catalog = withContext(Dispatchers.Default) {
        httpFor(site)?.let { return@withContext it.home(site) }
        val home = SiteResponse.catalog(runtime.call(site, SpiderCall.Home))
        val recommended = SiteResponse.catalog(runtime.call(site, SpiderCall.Recommendations))
        home.copy(items = recommended.items.ifEmpty { home.items }.distinctBy(Title::id))
    }

    suspend fun search(site: Site, keyword: String, quick: Boolean, page: Int): Catalog =
        httpFor(site)?.search(site, keyword, quick, page)
            ?: SiteResponse.catalog(runtime.call(site, SpiderCall.Search(keyword, quick, page)))

    suspend fun category(site: Site, id: String, page: Int, filters: Map<String, String>): Catalog =
        httpFor(site)?.category(site, id, page, filters)
            ?: SiteResponse.catalog(runtime.call(site, SpiderCall.Category(id, page, filters)))

    suspend fun detail(site: Site, id: String): Title =
        httpFor(site)?.detail(site, id)
            ?: SiteResponse.catalog(runtime.call(site, SpiderCall.Detail(listOf(id)))).items.firstOrNull()
            ?: error("站点没有返回详情")

    suspend fun playback(site: Site, flag: String, id: String, flags: List<String>): MediaRequest =
        httpFor(site)?.playback(site, flag, id, flags)
            ?: SiteResponse.playback(runtime.call(site, SpiderCall.Play(flag, id, flags)), flag, flags)

    private fun httpFor(site: Site): HttpSiteClient? =
        if (site.protocol == SiteProtocol.CATVOD) null else checkNotNull(http) { "当前平台未接入 HTTP 站点" }
}
