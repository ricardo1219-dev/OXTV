package com.znyh.muti.ox.tv

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.SubscriptionParser
import com.znyh.muti.ox.tv.search.ImportInput
import com.znyh.muti.ox.tv.search.SavedSubscription
import com.znyh.muti.ox.tv.search.SearchService
import com.znyh.muti.ox.tv.search.SearchSession
import com.znyh.muti.ox.tv.search.SearchSettings
import com.znyh.muti.ox.tv.search.SearchViewModel
import com.znyh.muti.ox.tv.search.SpiderConfigPage
import com.znyh.muti.ox.tv.search.SubscriptionLibrary
import com.znyh.muti.ox.tv.site.Episode
import com.znyh.muti.ox.tv.site.PlayLine
import com.znyh.muti.ox.tv.site.Title
import com.znyh.muti.ox.tv.spider.SpiderCall
import com.znyh.muti.ox.tv.spider.SpiderRuntime
import com.znyh.muti.ox.tv.spider.SpiderSourceClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SearchServiceTest {
    @Test
    fun appliesSiteVisibilitySearchAndHomePreferencesForTheActiveSubscription(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse(
            """{"sites":[{"key":"one","type":3,"api":"csp_Test"},
                {"key":"two","type":3,"api":"csp_Test"},
                {"key":"hidden","type":3,"api":"csp_Test","hide":1},
                {"key":"disabled","type":3,"api":"csp_Test","searchable":0}]}""",
        )
        val runtime = object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall) = """{"list":[]}"""
        }
        val first = SavedSubscription("one", "First", SavedSubscription.Kind.Text, "first")
        val second = SavedSubscription("two", "Second", SavedSubscription.Kind.Text, "second")
        var saved = SubscriptionLibrary(listOf(first, second), first.id)
        val model = SearchViewModel(this, { source ->
            val selected = saved.entries.single { it.input == source }
            saved = saved.copy(activeId = selected.id)
            SearchSession(subscription, SpiderSourceClient(runtime), library = saved)
        }, initialSubscriptions = saved, saveSubscriptions = { saved = it })
        withTimeout(3_000) {
            model.importSubscription(first.input)
            model.state.first { it.imported }
            assertEquals(listOf("one", "two", "disabled"), model.state.value.sites.map { it.key })

            model.setDefaultSite("two")
            model.state.first { !it.savingSubscriptions && it.preferredHomeSite?.key == "two" }
            model.setSiteSearchEnabled("one", false)
            model.state.first { !it.savingSubscriptions && it.sites.first().searchable.not() }
            model.setSiteVisible("hidden", true)
            model.state.first { !it.savingSubscriptions && it.sites.any { site -> site.key == "hidden" } }

            model.search("film@one", null, false)
            assertEquals("没有符合条件的可搜索站点", model.state.value.message)
            model.selectSubscription(second)
            model.state.first { it.subscriptionLibrary.activeId == second.id }
            assertEquals("one", model.state.value.preferredHomeSite?.key)
            assertTrue(model.state.value.sites.first().searchable)
            model.selectSubscription(first)
            model.state.first { it.subscriptionLibrary.activeId == first.id }
            assertEquals("two", model.state.value.preferredHomeSite?.key)
            assertFalse(model.state.value.sites.first().searchable)
        }
    }

    @Test
    fun timesOutOnlyTheSlowSiteAndRespectsSearchConcurrency(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse(
            """{"sites":[{"key":"slow","type":3,"api":"csp_Test"},
                {"key":"fast","type":3,"api":"csp_Test"}]}""",
        )
        val released = CompletableDeferred<Unit>()
        val runtime = object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall): String {
                if (site.key == "slow") {
                    try {
                        awaitCancellation()
                    } finally {
                        released.complete(Unit)
                    }
                }
                assertTrue(released.isCompleted)
                return """{"list":[{"vod_id":"movie","vod_name":"结果"}]}"""
            }
        }
        val search = SearchService(SpiderSourceClient(runtime), SearchSettings(siteTimeoutSeconds = 1, concurrency = 1))
        val results = withTimeout(4_000) { search.search(subscription.sites, "电影").toList() }
        assertEquals(listOf("slow", "fast"), results.map { it.site.key })
        assertEquals("站点搜索超时", results.first().failure)
        assertEquals("movie", results.last().catalog?.items?.single()?.id)
    }

    @Test
    fun searchesTheLiteralHomeTitleAcrossAllSearchableSites(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse(
            """{"sites":[{"key":"first","type":3,"api":"csp_Test","searchable":1},
                {"key":"catalog","name":"片库","type":3,"api":"csp_Test","searchable":1}]}""",
        )
        val calls = mutableMapOf<String, SpiderCall>()
        val runtime = object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall): String {
                calls[site.key] = operation
                return """{"list":[]}"""
            }
        }
        val model = SearchViewModel(this, { SearchSession(subscription, SpiderSourceClient(runtime)) })
        withTimeout(2_000) {
            model.importSubscription(ImportInput.Text("fixture"))
            model.state.first { it.imported }

            val title = "电影@片库"
            model.search(title, siteKey = null, quick = false, interpretSiteSuffix = false)
            model.state.first { !it.searchBusy && it.results.size == 2 }
            assertEquals(setOf("first", "catalog"), calls.keys)
            assertEquals(setOf(SpiderCall.Search(title, false, 1)), calls.values.toSet())
        }
    }

    @Test
    fun opensTheConfigSiteFromHomeAndKeepsTheCurrentCatalog(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse(
            """{"sites":[{"key":"movies","type":3,"api":"csp_Test"},
                {"key":"config","name":"配置中心","type":3,"api":"csp_PanConfigGuard","searchable":0}]}""",
        )
        val (movies, config) = subscription.sites
        val url = "http://127.0.0.1/config"
        val runtime = object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall): String {
                assertEquals(movies, site)
                return """{"list":[{"vod_id":"movie","vod_name":"电影"},{"vod_id":"movie","vod_name":"重复条目"}]}"""
            }
        }
        val model = SearchViewModel(this, {
            SearchSession(subscription, SpiderSourceClient(runtime), spiderConfigUrls = mapOf(config.key to url))
        })
        withTimeout(2_000) {
            model.importSubscription(ImportInput.Text("fixture"))
            assertEquals(subscription.sites, model.state.first { it.imported }.sites)
            model.loadHome(movies)
            val home = model.state.first { it.home != null }
            assertEquals("电影", checkNotNull(home.home).items.single().name)

            model.loadHome(config)
            assertEquals(home.copy(spiderConfig = SpiderConfigPage(config, url)), model.state.value)
            model.loadHome(movies)
            assertEquals(home, model.state.value)
        }
    }

    @Test
    fun advancesWithinTheSelectedLineAndIgnoresStaleAndLastEpisodeEvents(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse("""{"sites":[{"key":"test","type":3,"api":"csp_Test"}]}""")
        val attempted = mutableListOf<Pair<String, String>>()
        var failNext = false
        val runtime = object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall): String = when (operation) {
                is SpiderCall.Detail -> """{"list":[{"vod_id":"movie","vod_name":"电影"}]}"""
                is SpiderCall.Play -> {
                    attempted += operation.flag to operation.id
                    if (failNext) error("测试取流失败")
                    "https://example.org/video.mp4"
                }
                else -> error("Unexpected call: $operation")
            }
        }
        val model = SearchViewModel(this, { SearchSession(subscription, SpiderSourceClient(runtime)) })
        val line = PlayLine("quark", listOf(Episode("第一集", "1"), Episode("第二集", "2")))
        withTimeout(2_000) {
            model.importSubscription(ImportInput.Text("fixture"))
            model.state.first { it.imported }
            model.detail(subscription.sites.single(), Title("movie", "电影", "", "", listOf(line)))
            model.state.first { it.selection != null }
            model.play(line, 0)
            val first = checkNotNull(model.state.first { it.playback != null }.playback)
            assertFalse(first.episode!!.hasPrevious)
            assertTrue(first.episode.hasNext)

            failNext = true
            model.nextEpisode(first)
            val failed = model.state.first { it.playbackError != null }
            assertEquals(first, failed.playback)
            assertFalse(failed.openingPlayback)
            failNext = false

            model.nextEpisode(first)
            model.nextEpisode(first)
            val second = checkNotNull(model.state.first { it.playback?.episode?.current?.id == "2" }.playback)
            assertFalse(second.episode!!.hasNext)
            assertTrue(second.episode.hasPrevious)
            model.nextEpisode(first)
            model.nextEpisode(second)
            assertFalse(model.state.value.openingPlayback)

            model.previousEpisode(second)
            model.state.first { it.playback?.episode?.current?.id == "1" }
            assertEquals(listOf("quark" to "1", "quark" to "2", "quark" to "2", "quark" to "1"), attempted)
        }
    }

    @Test
    fun opensPlayerAndCanReturnBeforeSpiderResolvesPlayback(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse("""{"sites":[{"key":"test","type":3,"api":"csp_Test"}]}""")
        val resolving = CompletableDeferred<Unit>()
        val resolved = CompletableDeferred<String>()
        val finished = CompletableDeferred<Unit>()
        val runtime = object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall): String = when (operation) {
                is SpiderCall.Detail -> """{"list":[{"vod_id":"movie","vod_name":"电影"}]}"""
                is SpiderCall.Play -> {
                    resolving.complete(Unit)
                    try {
                        resolved.await()
                    } finally {
                        finished.complete(Unit)
                    }
                }
                else -> error("Unexpected call: $operation")
            }
        }
        val model = SearchViewModel(this, { SearchSession(subscription, SpiderSourceClient(runtime)) })
        val episode = Episode("第 1 集", "ep1")
        val line = PlayLine("test", listOf(episode))
        withTimeout(2_000) {
            model.importSubscription(ImportInput.Text("fixture"))
            model.state.first { it.imported }
            model.detail(subscription.sites.single(), Title("movie", "电影", "", "", listOf(line)))
            model.state.first { it.selection != null }

            model.play(line, 0)
            assertTrue(model.state.value.openingPlayback)
            resolving.await()
            assertNull(model.state.value.playback)
            model.closePlayback()
            finished.await()
            resolved.complete("https://example.org/video.mp4")
            assertFalse(model.state.value.openingPlayback)
            assertNull(model.state.value.playback)

            model.play(line, 0)
            val ready = model.state.first { it.playback != null }
            assertEquals("https://example.org/video.mp4", ready.playback?.request?.url)
            assertFalse(ready.openingPlayback)
        }
    }

    @Test
    fun emitsFastSitesBeforeSlowSitesAndKeepsFailuresLocal(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse(
            """{"spider":"https://example.org/fixture.jar","sites":[
                {"key":"slow","type":3,"api":"csp_Test"},
                {"key":"fast","type":3,"api":"csp_Test"},
                {"key":"bad","type":3,"api":"csp_Test"}
            ]}""",
        )
        val runtime = object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall): String {
                assertEquals(SpiderCall.Search("测试", false, 1), operation)
                if (site.key == "slow") delay(75)
                if (site.key == "bad") error("fixture failure")
                return """{"list":[{"vod_id":"42","vod_name":"结果"}]}"""
            }
        }
        val replies = SearchService(SpiderSourceClient(runtime)).search(subscription.sites, "测试").toList()
        assertEquals("slow", replies.last().site.key)
        assertEquals("42", replies.first { it.site.key == "fast" }.catalog?.items?.single()?.id)
        assertNotNull(replies.first { it.site.key == "bad" }.failure)
    }
}
