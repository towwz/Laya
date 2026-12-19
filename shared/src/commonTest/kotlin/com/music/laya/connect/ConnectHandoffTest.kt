package com.music.laya.connect

import com.music.laya.connect.ConnectHandoff.Effect
import com.music.laya.connect.ConnectHandoff.Outcome
import com.music.laya.connect.ConnectHandoff.Phase
import com.music.laya.data.listentogether.PartyTrack
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ConnectHandoffTest {

    private var ids = 0
    private fun machine() = ConnectHandoff(newId = { "h${++ids}" }, timeoutMs = 1_000)
    private val playback = ConnectPlayback(listOf(PartyTrack("v1", "One")), 0, isPlaying = true, positionMs = 30_000)

    @Test
    fun `a push pauses here only once the receiver reports success`() {
        val m = machine()
        val sent = m.push("pc", playback, nowMs = 0)
        assertEquals(listOf<Effect>(Effect.Send("pc", ConnectMessage.Handoff("h1", playback))), sent)
        assertEquals(Phase.Pushing("h1", "pc", 0), m.phase)

        val done = m.onMessage("pc", ConnectMessage.HandoffResult("h1", ok = true), 10, { null })
        assertEquals(listOf(Effect.PauseHere, Effect.Notify(Outcome.MovedTo("pc"))), done)
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun `a refused push keeps playing here`() {
        val m = machine()
        m.push("pc", playback, 0)
        val done = m.onMessage("pc", ConnectMessage.HandoffResult("h1", ok = false, reason = ConnectReason.IN_PARTY), 5, { null })
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.IN_PARTY))), done)
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun `nothing to push is reported without sending`() {
        val m = machine()
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.NOTHING_PLAYING))), m.push("pc", null, 0))
        assertEquals(Phase.Idle, m.phase)
        val empty = ConnectPlayback()
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.NOTHING_PLAYING))), m.push("pc", empty, 0))
    }

    @Test
    fun `results for another handoff or another peer are ignored`() {
        val m = machine()
        m.push("pc", playback, 0)
        assertTrue(m.onMessage("pc", ConnectMessage.HandoffResult("other", ok = true), 1, { null }).isEmpty())
        assertTrue(m.onMessage("phone", ConnectMessage.HandoffResult("h1", ok = true), 1, { null }).isEmpty())
        assertIs<Phase.Pushing>(m.phase)
    }

    @Test
    fun `an unanswered handoff times out`() {
        val m = machine()
        m.push("pc", playback, 100)
        assertTrue(m.tick(1_099).isEmpty())
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.TIMEOUT))), m.tick(1_100))
        assertEquals(Phase.Idle, m.phase)
        // A late answer after the timeout does nothing.
        assertTrue(m.onMessage("pc", ConnectMessage.HandoffResult("h1", ok = true), 2_000, { null }).isEmpty())
    }

    @Test
    fun `losing the peer fails the handoff`() {
        val m = machine()
        m.pull("pc", 0)
        assertTrue(m.disconnected("phone").isEmpty())
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.DISCONNECTED))), m.disconnected("pc"))
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun `receiving a push applies it and answers when it plays`() {
        val m = machine()
        val apply = m.onMessage("phone", ConnectMessage.Handoff("x", playback), 0, { null })
        assertEquals(listOf<Effect>(Effect.Apply("phone", "x", playback)), apply)
        assertEquals(
            listOf(
                Effect.Send("phone", ConnectMessage.HandoffResult("x", ok = true)),
                Effect.Notify(Outcome.MovedHere("phone")),
            ),
            m.applied("x", ok = true),
        )
        // Answered once.
        assertTrue(m.applied("x", ok = true).isEmpty())
    }

    @Test
    fun `a failed apply is reported to the sender`() {
        val m = machine()
        m.onMessage("phone", ConnectMessage.Handoff("x", playback), 0, { null })
        val effects = m.applied("x", ok = false, reason = ConnectReason.UNAVAILABLE)
        assertEquals(Effect.Send("phone", ConnectMessage.HandoffResult("x", ok = false, reason = ConnectReason.UNAVAILABLE)), effects[0])
    }

    @Test
    fun `a device that may not receive refuses with its reason`() {
        val m = machine()
        val effects = m.onMessage("phone", ConnectMessage.Handoff("x", playback), 0, { null }, canReceive = { ConnectReason.IN_PARTY })
        assertEquals(listOf<Effect>(Effect.Send("phone", ConnectMessage.HandoffResult("x", ok = false, reason = ConnectReason.IN_PARTY))), effects)
    }

    @Test
    fun `a push arriving mid-handoff is refused as busy`() {
        val m = machine()
        m.push("pc", playback, 0)
        val effects = m.onMessage("phone", ConnectMessage.Handoff("x", playback), 1, { null })
        assertEquals(listOf<Effect>(Effect.Send("phone", ConnectMessage.HandoffResult("x", ok = false, reason = ConnectReason.BUSY))), effects)
        assertIs<Phase.Pushing>(m.phase)
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("tv", ConnectReason.BUSY))), m.pull("tv", 2))
    }

    @Test
    fun `a pull asks, receives, applies and answers`() {
        val m = machine()
        assertEquals(listOf<Effect>(Effect.Send("pc", ConnectMessage.HandoffRequest("h1"))), m.pull("pc", 0))
        val apply = m.onMessage("pc", ConnectMessage.Handoff("h1", playback), 5, { null })
        assertEquals(listOf<Effect>(Effect.Apply("pc", "h1", playback)), apply)
        val answered = m.applied("h1", ok = true)
        assertEquals(Effect.Send("pc", ConnectMessage.HandoffResult("h1", ok = true)), answered[0])
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun `a pull from a device with nothing playing fails cleanly`() {
        val m = machine()
        m.pull("pc", 0)
        val effects = m.onMessage("pc", ConnectMessage.HandoffResult("h1", ok = false, reason = ConnectReason.NOTHING_PLAYING), 3, { null })
        assertEquals(listOf<Effect>(Effect.Notify(Outcome.Failed("pc", ConnectReason.NOTHING_PLAYING))), effects)
        assertEquals(Phase.Idle, m.phase)
    }

    @Test
    fun `answering a request sends this device's playback and waits for the result`() {
        val m = machine()
        val effects = m.onMessage("phone", ConnectMessage.HandoffRequest("r"), 7, { playback })
        assertEquals(listOf<Effect>(Effect.Send("phone", ConnectMessage.Handoff("r", playback))), effects)
        assertEquals(Phase.Pushing("r", "phone", 7), m.phase)
        val done = m.onMessage("phone", ConnectMessage.HandoffResult("r", ok = true), 9, { null })
        assertEquals(Effect.PauseHere, done[0])
    }

    @Test
    fun `a request with nothing playing here is refused`() {
        val m = machine()
        val effects = m.onMessage("phone", ConnectMessage.HandoffRequest("r"), 0, { null })
        assertEquals(
            listOf<Effect>(Effect.Send("phone", ConnectMessage.HandoffResult("r", ok = false, reason = ConnectReason.NOTHING_PLAYING))),
            effects,
        )
        assertEquals(Phase.Idle, m.phase)
    }
}
