package com.znyh.muti.ox.tv.desktop

import com.znyh.muti.ox.tv.playback.AdvancedPlaybackSettings
import com.znyh.muti.ox.tv.playback.AudioPreset
import com.znyh.muti.ox.tv.playback.PictureSize
import com.znyh.muti.ox.tv.playback.VideoOutput
import com.znyh.muti.ox.tv.playback.VideoPreset
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopPlaybackSettingsTest {
    @Test
    fun nativeHdrUsesSdrOptionsUntilAnEdrSurfaceIsAvailable() {
        assertEquals(
            AdvancedPlaybackSettings(videoOutput = VideoOutput.Sdr).mpvOptions(),
            AdvancedPlaybackSettings(videoOutput = VideoOutput.NativeHdr).mpvOptions(),
        )
    }

    @Test
    fun appliesFongMiPresetGainsWithHeadroomAndOnlyFiltersPcm() {
        val settings = AdvancedPlaybackSettings(audioGains = AudioPreset.Bass.gains, video = VideoPreset.Cinema.tuning)
        val pcm = settings.mpvOptions()
        assertContains(pcm.getValue("af"), "volume=volume=-6.0dB")
        assertContains(pcm.getValue("af"), "equalizer=f=32:t=o:w=1:g=6.0")
        assertContains(pcm.getValue("af"), "equalizer=f=16000:t=o:w=1:g=-0.4")
        assertEquals("-3", pcm["brightness"])
        assertEquals("", pcm["audio-spdif"])
        val passthrough = settings.copy(passthrough = true).mpvOptions()
        assertEquals("", passthrough["af"])
        assertContains(passthrough.getValue("audio-spdif"), "ac3")
    }

    @Test
    fun changingScaleAndRestoringDefaultsResetsBothMpvProperties() {
        val original = AdvancedPlaybackSettings().mpvOptions()
        val stretched = AdvancedPlaybackSettings(pictureSize = PictureSize.Fill).mpvOptions()
        val cropped = AdvancedPlaybackSettings(pictureSize = PictureSize.Crop).mpvOptions()
        assertEquals("no", stretched["keepaspect"])
        assertEquals("yes", cropped["keepaspect"])
        assertEquals("1", cropped["panscan"])
        assertEquals("yes", original["keepaspect"])
        assertEquals("0", original["panscan"])
        assertFalse(original.containsKey("vo"))
        assertTrue(original.getValue("af").isEmpty())
    }
}
