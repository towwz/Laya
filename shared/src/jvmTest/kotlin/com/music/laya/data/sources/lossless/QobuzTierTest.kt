package com.music.laya.data.sources.lossless

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class QobuzTierTest {
    @Test
    fun theFileUrlNamesQobuzsTier() {
        assertEquals(16 to 44_100, LosslessProvider.Qobuz.qobuzTier("https://streaming-qobuz-std.akamaized.net/file?uid=1&eid=2&fmt=6&profile=raw"))
        assertEquals(24 to null, LosslessProvider.Qobuz.qobuzTier("https://x.example/file?eid=2&fmt=7"))
        assertEquals(24 to null, LosslessProvider.Qobuz.qobuzTier("https://x.example/file?fmt=27&eid=2"))
        assertNull(LosslessProvider.Qobuz.qobuzTier("https://x.example/file?eid=2"))
    }
}
