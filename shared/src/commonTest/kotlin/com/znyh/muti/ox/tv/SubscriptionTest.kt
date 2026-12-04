package com.znyh.muti.ox.tv

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.SiteProtocol
import com.znyh.muti.ox.tv.config.SpiderArchive
import com.znyh.muti.ox.tv.config.SubscriptionParser
import com.znyh.muti.ox.tv.site.HttpSiteClient
import com.znyh.muti.ox.tv.site.SiteHttpResponse
import com.znyh.muti.ox.tv.site.SiteResponse
import com.znyh.muti.ox.tv.spider.SpiderCall
import com.znyh.muti.ox.tv.spider.SpiderRuntime
import com.znyh.muti.ox.tv.spider.SpiderSourceClient
import com.znyh.muti.ox.tv.subtitle.Subtitle
import com.znyh.muti.ox.tv.subtitle.matchingSubtitleNames
import com.znyh.muti.ox.tv.subtitle.preferredSubtitleIndex
import kotlinx.coroutines.runBlocking
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SubscriptionTest {
    @Test
    fun spiderHomeKeepsNamedCardsWithoutVodIds(): Unit = runBlocking {
        val site = SubscriptionParser.parse("""{"sites":[{"key":"home","type":3,"api":"csp_Fixture"}]}""").sites.single()
        val payload = """{"list":[{"vod_name":"甲","vod_pic":"https://example.test/a.jpg","vod_remarks":"8.7"},
            {"vod_name":"乙"},{"vod_name":"甲"},{}]}"""
        val client = SpiderSourceClient(object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall) =
                if (operation == SpiderCall.Recommendations) "" else payload
        })

        val items = client.home(site).items
        assertEquals(listOf("甲", "乙"), items.map { it.name })
        assertEquals("https://example.test/a.jpg", items.first().posterUrl)
        assertEquals("8.7", items.first().remarks)
        assertTrue(items.all { it.id.isEmpty() })
        assertTrue(client.search(site, "甲", false, 1).items.isEmpty())
    }

    @Test
    fun keepsCatVodProxyAddressesAndTheirPlaybackHeaders() {
        val proxy = "proxy://do=custom&siteKey=fixture&id=a%2Bb"
        assertEquals(proxy, SiteResponse.playback(proxy).url)
        val response = SiteResponse.playback(
            """{"playUrl":"https://example.test/","url":["原画","$proxy"],"header":{"Cookie":"auth=fixture"}}""",
        )
        assertEquals(proxy, response.url)
        assertEquals("原画", response.qualities.single().name)
        assertEquals(mapOf("Cookie" to "auth=fixture"), response.headers)
    }

    @Test
    fun readsFongMiSubtitlesAndHonorsSelectionFlags() {
        val request = SiteResponse.playback(
            """{"url":"https://media.example/episode.mkv","subs":[
                {"url":"english.vtt","format":"text/vtt","name":"English","lang":"en"},
                {"url":"traditional.ass","lang":"zh-Hant"},
                {"url":"simplified.ssa","lang":"zh-Hans","flag":2},
                {"url":"english.vtt","name":"duplicate"},null,{"name":"missing url"}]}""",
        )
        val subs = request.subtitles
        assertEquals(3, subs.size)
        assertEquals(Subtitle("english.vtt", "English", "en", "text/vtt"), subs.first())
        assertEquals(2, preferredSubtitleIndex(subs, "zh-TW"))
        assertEquals(1, preferredSubtitleIndex(subs.map { it.copy(flag = 0) }, "zh-TW"))
        assertEquals(null, preferredSubtitleIndex(subs.map { it.copy(flag = 4) }, "en"))
    }

    @Test
    fun matchesLocalSubtitlesBeforeFallingBackToOtherNeighbors() {
        val names = listOf("other.vtt", "Demo.zh-Hans.ssa", "demo.SRT", "demo.en.ASS", "demo.txt")
        assertEquals(listOf("demo.SRT", "demo.en.ASS", "Demo.zh-Hans.ssa"), matchingSubtitleNames("Demo.mkv", names))
        assertEquals(names.filterNot { it.endsWith(".txt") }.sortedWith(String.CASE_INSENSITIVE_ORDER),
            matchingSubtitleNames("unmatched.mkv", names))
    }

    @Test
    fun resolvesPythonSourcesWithoutLoadingTheSpiderJar() {
        val subscription = SubscriptionParser.parse(
            """{"spider":"file:///unrelated.jar","sites":[
                {"key":"py","type":3,"api":"./crawl.py?sig=a%2Bb","ext":{"region":"SG"}},
                {"key":"invalid","type":3,"api":"file:///crawl.py"}
            ]}""",
            "https://example.org/subscriptions/config.json",
        )
        val site = subscription.sites.single()
        assertTrue(site.isPython)
        assertEquals("https://example.org/subscriptions/crawl.py?sig=a%2Bb", site.api)
        assertEquals("""{"region":"SG"}""", site.extension)
        assertEquals(null, site.jar)
    }

    @Test
    fun loadsCmsJsonAndLegacySitesWithoutUsingTheSpiderJar(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse(
            """{"spider":"file:///unrelated.jar","flags":["parse-me"],"sites":[
                {"key":"json","type":1,"api":"../json/index","categories":["剧集","电影"]},
                {"key":"legacy","type":2,"api":"https://example.org/legacy","playUrl":"https://parse.example/?url="},
                {"key":"invalid","type":4,"api":"file:///api.json"}
            ]}""",
            "https://example.org/config/v1/index.json",
        )
        assertEquals(listOf(SiteProtocol.CMS_JSON, SiteProtocol.LEGACY_JSON), subscription.sites.map { it.protocol })
        assertTrue(subscription.sites.all { it.jar == null })
        val (site, legacy) = subscription.sites
        assertEquals("https://example.org/config/json/index", site.api)

        var parameters = emptyMap<String, String>()
        val client = HttpSiteClient({ _, url, values, post ->
            assertFalse(post)
            parameters = values
            val response = when {
                "ids" in values -> """{"code":1,"list":[{"vod_id":7,"vod_name":"示例","vod_pic":"covers/demo.jpg"}]}"""
                "t" in values -> """{"code":1,"pagecount":4,"list":[{"vod_id":7,"vod_name":"示例"}]}"""
                else -> """{"code":1,"class":[{"type_id":1,"type_name":"电影"},{"id":2,"name":"剧集"}],
                    "pagecount":4,"list":[{"vod_id":7,"type_name":"剧集","vod_name":"示例"}]}"""
            }
            SiteHttpResponse(url, response)
        }, { error("JSON site was routed to XML") })
        val home = client.home(site)
        assertEquals(listOf("剧集", "电影"), home.categories.map { it.name })
        assertEquals(4, home.pages)
        assertEquals("https://example.org/config/json/covers/demo.jpg", home.items.single().posterUrl)
        assertEquals(mapOf("ac" to "detail", "ids" to "7"), parameters)
        client.category(site, "2", 3, mapOf("year" to "2026"))
        assertEquals(mapOf("ac" to "detail", "t" to "2", "pg" to "3", "f" to """{"year":"2026"}"""), parameters)
        client.category(legacy, "2", 1, mapOf("year" to "2026"))
        assertEquals(mapOf("ac" to "detail", "t" to "2", "pg" to "1"), parameters)
        val playback = client.playback(legacy, "parse-me", "https://media.example/watch", subscription.flags)
        assertEquals("https://parse.example/?url=https://media.example/watch", playback.url)
        assertTrue(playback.needsParsing)
        assertFalse(playback.useParseService)
    }

    @Test
    fun resolvesRemoteExtensionBeforeSearchAndUsesItForExtendedHttpCalls(): Unit = runBlocking {
        val site = SubscriptionParser.parse(
            """{"sites":[{"key":"http","type":4,"api":"https://example.org/vod",
                "ext":"https://config.example/ext.json","header":{"Referer":"https://example.org/"}}]}""",
        ).sites.single()
        val extension = "x".repeat(1001)
        var fetches = 0
        var parameters = emptyMap<String, String>()
        val client = HttpSiteClient({ requestSite, url, values, post ->
            if (url == site.extension) {
                assertEquals(null, requestSite)
                assertFalse(post)
                fetches++
                SiteHttpResponse(url, extension)
            } else {
                assertEquals(site, requestSite)
                assertTrue(post)
                assertEquals(extension, values["extend"])
                parameters = values
                SiteHttpResponse(url, if ("play" in values) {
                    """{"url":"/stream/main.m3u8","parse":0,"subs":[{"url":"captions/one.vtt"}]}"""
                } else """{"list":[]}""")
            }
        }, { error("HTTP site was routed to XML") })

        client.search(site, "仙逆", quick = true, page = 1)
        assertEquals(mapOf("wd" to "仙逆", "quick" to "true", "extend" to extension), parameters)
        client.search(site, "仙逆", quick = false, page = 2)
        assertEquals("2", parameters["pg"])
        client.home(site)
        assertEquals("true", parameters["filter"])
        client.category(site, "ct", 2, mapOf("lang" to "中文"))
        val filters = Base64.UrlSafe.decode(checkNotNull(parameters["ext"])).decodeToString()
        assertEquals("""{"lang":"中文"}""", filters)
        val playback = client.playback(site, "line", "opaque&+/1", emptyList())
        assertEquals(mapOf("play" to "opaque&+/1", "flag" to "line", "extend" to extension), parameters)
        assertEquals("https://example.org/stream/main.m3u8", playback.url)
        assertEquals("https://example.org/captions/one.vtt", playback.subtitles.single().url)
        assertEquals(site.headers, playback.headers)
        assertEquals(1, fetches)
    }

    @Test
    fun resolvesRelativeJarAndRetainsSiteConfiguration() {
        val subscription = SubscriptionParser.parse(
            """{"spider":"../runtime.jar;md5;0123456789abcdef0123456789abcdef","sites":[
                {"key":"first","name":"First","type":3,"api":"csp_Fixture","ext":{"region":"SG"},
                 "header":{"Referer":"https://media.example/"},"quickSearch":0}
            ]}""",
            "https://example.org/config/v1/index.json",
        )
        val site = subscription.sites.single()
        assertEquals("https://example.org/config/runtime.jar", site.jar?.url)
        assertEquals("0123456789abcdef0123456789abcdef", site.jar?.checksum)
        assertEquals("""{"region":"SG"}""", site.extension)
        assertEquals("https://media.example/", site.headers["Referer"])
        assertEquals(false, site.quickSearch)
    }

    @Test
    fun replacesTheRetiredNewCzHomepageAndKeepsCustomAddresses() {
        val sites = SubscriptionParser.parse("""{"sites":[
            {"key":"old","type":3,"api":"csp_NewCz","ext":"https://www.czzyvideo.com/"},
            {"key":"custom","type":3,"api":"csp_NewCz","ext":"https://example.org/"},
            {"key":"other","type":3,"api":"csp_Test","ext":"https://www.czzyvideo.com/"}
        ]}""").sites
        assertEquals(listOf("https://www.4kcz.com/", "https://example.org/", "https://www.czzyvideo.com/"),
            sites.map { it.extension })
    }

    @Test
    fun pinsOktvArchiveOnlyForTheKnownBrokenReference() {
        val base = "https://cdn.jsdelivr.net/gh/2hacc/TVBox@main/oktv.json"
        val mirror = "https://raw.kkgithub.com/2hacc/TVBox/main/jar/tvbox.txt"
        val oldChecksum = "265301f463ec681dcbba91897f20f08b"
        val config = """{"spider":"$mirror;md5;$oldChecksum","sites":[
            {"key":"豆瓣","type":3,"api":"csp_DouDou"}
        ]}"""
        assertEquals(
            SpiderArchive(
                "https://cdn.jsdelivr.net/gh/2hacc/TVBox@404e001bb06605a5e35ef8feed4d5db0b0d6bc96/jar/tvbox.txt",
                "f98827d83bb8ca104b0b1ead61a98c5b",
            ),
            SubscriptionParser.parse(config, base).sites.single().jar,
        )
        assertEquals(
            SpiderArchive(mirror, oldChecksum),
            SubscriptionParser.parse(config, "https://example.org/oktv.json").sites.single().jar,
        )
    }

    @Test
    fun refusesLocalJarReferencesFromRemoteSubscriptions() {
        assertFailsWith<IllegalArgumentException> {
            SubscriptionParser.parse(
                """{"spider":"file:///tmp/fixture.jar","sites":[{"key":"test","type":3,"api":"csp_Test"}]}""",
                "https://example.org/config.json",
            )
        }
    }

    @Test
    fun keepsEpisodeIdentifiersAndParsesPlaybackHeaders() {
        val detail = SiteResponse.catalog(
            """{"list":[{"vod_id":"opaque,1","vod_name":"Demo","vod_play_from":"line","vod_play_url":"第1集${'$'}opaque,2#第2集${'$'}https://example.org/media.mkv"}]}""",
        ).items.single()
        assertEquals("opaque,2", detail.lines.single().episodes.first().id)
        val media = SiteResponse.playback(
            """{"url":"https://example.org/main.m3u8","header":"{\"Cookie\":\"session=fixture\"}","parse":0}""",
        )
        assertEquals("session=fixture", media.headers["Cookie"])
        assertEquals("https://example.org/main.m3u8", media.url)
    }

    @Test
    fun readsStructuredSpiderEpisodes() {
        val detail = SiteResponse.catalog(
            """{"list":[{"vod_id":"movie","pic":"/poster.jpg","vodFlags":[
                {"flag":"quark","episodes":[{"name":"第一集","url":"quark:opaque${'$'}id#2"}]}
            ]}]}""",
        ).items.single()
        assertEquals("/poster.jpg", detail.posterUrl)
        val line = detail.lines.single()
        assertEquals("quark", line.flag)
        assertEquals("第一集", line.episodes.single().name)
        assertEquals("quark:opaque${'$'}id#2", line.episodes.single().id)
    }

    @Test
    fun expandsRelativeUrlsInNamedQualityPairs() {
        val media = SiteResponse.playback(
            """{"playUrl":"https://example.org/watch/","format":"application/vnd.apple.mpegurl","url":["标清","sd.m3u8","高清","hd.m3u8"]}""",
        )
        assertEquals("application/vnd.apple.mpegurl", media.format)
        assertEquals("https://example.org/watch/sd.m3u8", media.url)
        assertEquals(listOf("标清", "高清"), media.qualities.map { it.name })
        assertEquals("https://example.org/watch/hd.m3u8", media.qualities.last().url)
    }
}
