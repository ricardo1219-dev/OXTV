package com.znyh.muti.ox.tv.search

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.site.Catalog
import com.znyh.muti.ox.tv.spider.SpiderSourceClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

data class SiteSearchResult(val site: Site, val catalog: Catalog? = null, val failure: String? = null)

data class SearchSettings(val siteTimeoutSeconds: Int = 10, val concurrency: Int = 6) {
    init {
        require(siteTimeoutSeconds > 0)
        require(concurrency > 0)
    }
}

class SearchService(private val client: SpiderSourceClient, private val settings: SearchSettings = SearchSettings()) {
    fun search(sites: List<Site>, keyword: String, quick: Boolean = false, page: Int = 1): Flow<SiteSearchResult> =
        channelFlow {
            val eligible = sites.filter { it.searchable && (!quick || it.quickSearch) }
            val queue = Channel<Site>(eligible.size)
            for (site in eligible) queue.trySend(site).getOrThrow()
            queue.close()
            repeat(minOf(settings.concurrency, eligible.size)) {
                launch {
                    for (site in queue) {
                        val result = try {
                            val catalog = withTimeout(settings.siteTimeoutSeconds * 1_000L) {
                                client.search(site, keyword, quick, page)
                            }
                            SiteSearchResult(site, catalog)
                        } catch (_: TimeoutCancellationException) {
                            ensureActive()
                            SiteSearchResult(site, failure = "站点搜索超时")
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            SiteSearchResult(site, failure = failure.message ?: "站点搜索失败")
                        }
                        send(result)
                    }
                }
            }
        }
}
