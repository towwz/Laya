package com.music.laya.desktop

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopProblemReportTest {

    @Test
    fun `the log is cleaned of what would let someone use the listener's sessions`() {
        val log = """
            12:00:01  Stream: https://rr3---sn.googlevideo.com/videoplayback?expire=1&sig=ABC&pot=XYZ ok
            12:00:02  Zarz: refresh {"session_id":"s","session_secret":"hunter2"}
            12:00:03  Auth: Authorization: Bearer eyJhbGciOi.abc.def
            12:00:04  Cache: C:\Users\someone\.cache\laya\x.bin and C:/Users/someone/.local/state
            12:00:05  Player: track=Dynamite duration=199
        """.trimIndent()

        val out = DesktopProblemReport.redact(log, """C:\Users\someone""")

        listOf("ABC", "XYZ", "hunter2", "eyJhbGciOi", "someone").forEach {
            assertFalse(it in out, "$it should be gone:\n$out")
        }
        assertTrue("https://rr3---sn.googlevideo.com/videoplayback?…" in out)
        assertTrue("""~\.cache\laya\x.bin""" in out && "~/.local/state" in out)
        assertEquals("12:00:05  Player: track=Dynamite duration=199", out.lines().last())
    }
}
