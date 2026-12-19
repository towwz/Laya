package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertTrue

class DesktopBackgroundMemoryTest {

    /**
     * The renderer is swapped through skiko internals found by reflection. A skiko upgrade that renames them
     * only turns the release off (and logs it) at runtime; this says so at build time instead.
     */
    @Test
    fun `skiko still has what releasing the window renderer needs`() {
        val (disposable, steppable) = DesktopBackgroundMemory.skikoSupport()
        assertTrue(disposable, "SkiaLayer.redrawerManager / RedrawerManager / Redrawer no longer match")
        assertTrue(steppable, "skiko's frame clock origin (RedrawerKt.initialTime) is gone")
    }
}
