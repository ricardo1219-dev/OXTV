package com.znyh.muti.ox.tv

import com.znyh.muti.ox.tv.config.ParseService
import com.znyh.muti.ox.tv.site.MediaRequest
import com.znyh.muti.ox.tv.site.SiteResponse
import com.znyh.muti.ox.tv.web.PlaybackResolver
import com.znyh.muti.ox.tv.web.SniffedMedia
import com.znyh.muti.ox.tv.web.WebDocument
import com.znyh.muti.ox.tv.web.isMediaResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlaybackResolverTest {
    @Test
    fun namedWebParserRunsItsScriptAndHandsOffTheObservedMediaRequest(): Unit = runBlocking {
        val request = SiteResponse.playback(
            """{"url":"https://watch.example/episode","parse":1,"playUrl":"parse:测试","click":"sitePlay()"}""",
        )
        val parser = ParseService("测试", 0, "https://parser.example/?target=", mapOf("X-Parser" to "fixture"))
        val resolver = PlaybackResolver(sniff = { page ->
            assertEquals("https://parser.example/?target=https://watch.example/episode", page.url)
            assertEquals(parser.headers, page.headers)
            assertEquals("sitePlay()", page.script)
            SniffedMedia("https://media.example/opaque", "application/vnd.apple.mpegurl",
                mapOf("Cookie" to "browser=fixture", "Referer" to page.url))
        }) { url, _, _ -> WebDocument(url, "text/html", "<html></html>") }
        val result = resolver.resolve(request, listOf(parser))
        assertEquals("https://media.example/opaque", result.url)
        assertEquals("application/vnd.apple.mpegurl", result.format)
        assertEquals("browser=fixture", result.headers["Cookie"])
        assertFalse(result.needsParsing)
    }

    @Test
    fun keepsStaticExtractionAndDoesNotForwardItsPageCredentialsAcrossOrigins(): Unit = runBlocking {
        val resolver = PlaybackResolver(sniff = { error("Static pages do not need Chromium") }) { url, _, _ ->
            WebDocument(url, "text/html", """<video src="https://cdn.example/video.mp4"></video>""")
        }
        val result = resolver.resolve(MediaRequest("https://watch.example/page", mapOf("Cookie" to "private=1"),
            needsParsing = true), emptyList())
        assertEquals("https://cdn.example/video.mp4", result.url)
        assertEquals(mapOf("Referer" to "https://watch.example/page"), result.headers)
    }

    @Test
    fun acceptsOpaqueManifestResponsesWithoutMistakingPagesOrSegmentsForVideo() {
        assertTrue(isMediaResponse("https://cdn.example/opaque", "application/dash+xml"))
        assertTrue(isMediaResponse("https://cdn.example/hls.M3U8?sig=a", "text/plain"))
        assertFalse(isMediaResponse("https://example.org/watch.html?url=https://cdn.example/v.mp4", "text/html"))
        assertFalse(isMediaResponse("https://cdn.example/playlist.m3u8", "application/json"))
        assertFalse(isMediaResponse("https://cdn.example/segment.ts", "video/mp2t"))
        assertFalse(isMediaResponse("https://cdn.example/segment.m4s", "video/mp4"))
    }
}
