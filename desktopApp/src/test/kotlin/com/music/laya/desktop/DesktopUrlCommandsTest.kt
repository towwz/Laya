package com.music.laya.desktop

import com.music.laya.desktop.DesktopUrlCommands.Command
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class DesktopUrlCommandsTest {
    private fun parse(text: String) = DesktopUrlCommands.parse(URI(text))

    @Test
    fun playAndSearch() {
        assertEquals(Command.Play(null), parse("laya://play"))
        assertEquals(Command.Play("아이유 Blueming"), parse("laya://play?q=%EC%95%84%EC%9D%B4%EC%9C%A0+Blueming"))
        assertEquals(Command.Search("new jeans"), parse("laya://search?q=new%20jeans"))
        assertEquals(Command.Next, parse("laya://next"))
        assertEquals(Command.Previous, parse("LAYA://prev"))
        assertEquals(Command.Pause, parse("laya://pause"))
    }

    @Test
    fun rejectsOtherLinks() {
        assertNull(parse("https://play?q=x"))
        assertNull(parse("laya://search"))
        assertNull(parse("laya://delete?q=x"))
    }
}
