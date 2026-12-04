package com.znyh.muti.ox.tv

import com.znyh.muti.ox.tv.config.Site
import com.znyh.muti.ox.tv.config.SubscriptionParser
import com.znyh.muti.ox.tv.playback.PlaybackHistoryEntry
import com.znyh.muti.ox.tv.playback.PlaybackProgress
import com.znyh.muti.ox.tv.playback.PlaybackTracks
import com.znyh.muti.ox.tv.search.ImportInput
import com.znyh.muti.ox.tv.search.SearchSession
import com.znyh.muti.ox.tv.search.SearchViewModel
import com.znyh.muti.ox.tv.site.Title
import com.znyh.muti.ox.tv.spider.SpiderCall
import com.znyh.muti.ox.tv.spider.SpiderRuntime
import com.znyh.muti.ox.tv.spider.SpiderSourceClient
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaybackHistoryTest {
    @Test
    fun resumesWithFreshMediaAndDoesNotUpdateHistoryInPrivateMode(): Unit = runBlocking {
        val subscription = SubscriptionParser.parse("""{"sites":[{"key":"test","type":3,"api":"csp_Test"}]}""")
        val site = subscription.sites.single()
        var requests = 0
        val runtime = object : SpiderRuntime {
            override suspend fun call(site: Site, operation: SpiderCall): String = when (operation) {
                is SpiderCall.Detail -> """{"list":[{"vod_id":"film","vod_name":"电影","vod_play_from":"线路","vod_play_url":"第 1 集${'$'}episode"}]}"""
                is SpiderCall.Play -> {
                    assertEquals("线路", operation.flag)
                    assertEquals("episode", operation.id)
                    "https://example.org/video-${++requests}.mp4?signature=temporary"
                }
                else -> error("Unexpected call: $operation")
            }
        }
        var saved = emptyList<PlaybackHistoryEntry>()
        fun model() = SearchViewModel(this,
            { SearchSession(subscription, SpiderSourceClient(runtime), historyScope = "fixture") },
            initialPlaybackHistory = saved, savePlaybackHistory = { saved = it },
        )
        val progress = PlaybackProgress(45_000, 120_000, PlaybackTracks(audioId = 2, videoId = 1))

        withTimeout(3_000) {
            val first = model()
            first.importSubscription(ImportInput.Text("fixture"))
            first.state.first { it.imported }
            first.openTitle(site, Title("film", "电影", "", "", emptyList()))
            val title = checkNotNull(first.state.first { it.selection != null }.selection).title
            first.play(title.lines.single(), 0)
            val playing = checkNotNull(first.state.first { it.playback != null }.playback)
            first.recordPlayback(playing, progress)
            val entry = saved.single()
            assertEquals("电影", entry.title)
            assertEquals("第 1 集", entry.episodeName)
            assertEquals(progress, entry.progress)
            assertTrue(!entry.toString().contains("signature"))

            val reopened = model()
            reopened.importSubscription(ImportInput.Text("fixture"))
            reopened.state.first { it.imported }
            reopened.resumePlayback(entry)
            val resumed = checkNotNull(reopened.state.first { it.playback != null }.playback)
            assertEquals("https://example.org/video-2.mp4?signature=temporary", resumed.request.url)
            assertEquals(progress, resumed.resume)

            reopened.setPrivatePlayback(true)
            reopened.recordPlayback(resumed, progress.copy(positionMillis = 60_000))
            assertEquals(entry, saved.single())
            reopened.clearPlaybackHistory()
            assertTrue(saved.isEmpty())
            reopened.setPrivatePlayback(false)
            reopened.recordPlayback(resumed, progress)
            assertNull(saved.firstOrNull())
        }
    }
}
