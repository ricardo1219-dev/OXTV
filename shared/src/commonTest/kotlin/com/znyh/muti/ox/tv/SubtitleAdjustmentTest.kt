package com.znyh.muti.ox.tv

import com.znyh.muti.ox.tv.subtitle.SubtitleOffsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SubtitleAdjustmentTest {
    @Test
    fun linkedChangesPreserveTheDifferenceAndRejectEitherTrackGoingOutOfRange() {
        val offsets = SubtitleOffsets(primaryMs = -200, secondaryMs = 400)
        assertEquals(SubtitleOffsets(-100, 500), offsets.adjust(-100, secondary = false, linked = true))
        assertEquals(SubtitleOffsets(-200, 300), offsets.adjust(300, secondary = true, linked = false))
        assertNull(offsets.adjust(300_000, secondary = false, linked = true))
        assertNull(offsets.adjust(Int.MAX_VALUE, secondary = true, linked = true))
    }
}
