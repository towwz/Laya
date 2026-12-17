package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertEquals

class DesktopLruMapTest {
    @Test
    fun theEntryLeastRecentlyReadGoesFirst() {
        val map = lruMap<String, Int>(2)
        map["a"] = 1
        map["b"] = 2
        map["a"]
        map["c"] = 3
        assertEquals(setOf("a", "c"), map.keys.toSet())
    }
}
