package com.music.laya.connect

import com.music.laya.data.listentogether.PartyTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Two real nodes talking over loopback sockets: pairing, re-authentication, handoff, control. */
class ConnectNodeTest {

    private class MapStore : ConnectStore {
        val map = HashMap<String, String>()
        @Synchronized override fun get(key: String) = map[key]
        @Synchronized override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    /** An in-memory mDNS: everyone started sees everyone else. */
    private class Lan {
        private val members = CopyOnWriteArrayList<Member>()

        inner class Member : ConnectDiscovery {
            var service: ConnectService? = null
            var onFound: (ConnectService) -> Unit = {}
            var onLost: (String) -> Unit = {}

            override fun start(self: ConnectIdentity, port: Int, onFound: (ConnectService) -> Unit, onLost: (String) -> Unit): Unit = synchronized(members) {
                this.onFound = onFound
                this.onLost = onLost
                val mine = ConnectService(self.id, "${self.name}-${self.id.take(4)}", self.name, self.platform, PROTOCOL_VERSION, "127.0.0.1", port)
                service = mine
                members.forEach { other ->
                    other.service?.let(onFound)
                    other.onFound(mine)
                }
                members += this
            }

            override fun stop() {
                synchronized(members) {
                    members -= this
                    val gone = service ?: return
                    service = null
                    members.forEach { it.onLost(gone.instanceName) }
                }
            }
        }
    }

    private class FakePlayer(var current: ConnectPlayback? = null) : ConnectPlayer {
        var refuseWith: String? = null
        val controls = CopyOnWriteArrayList<ConnectAction>()
        override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        override suspend fun snapshot() = current
        override suspend fun apply(playback: ConnectPlayback): String? {
            current = playback.copy(isPlaying = true)
            changes.tryEmit(Unit)
            return null
        }
        override suspend fun pause() {
            current = current?.copy(isPlaying = false)
            changes.tryEmit(Unit)
        }
        override suspend fun control(action: ConnectAction, positionMs: Long?) {
            controls += action
            when (action) {
                ConnectAction.PAUSE -> pause()
                ConnectAction.PLAY -> current = current?.copy(isPlaying = true)
                ConnectAction.SEEK -> current = current?.copy(positionMs = positionMs ?: 0)
                else -> Unit
            }
            changes.tryEmit(Unit)
        }
        override fun refusal(): String? = refuseWith
    }

    private val lan = Lan()
    private val nodes = mutableListOf<ConnectNode>()
    private val watchers = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val tracks = listOf(
        PartyTrack("aaaaaaaaaaa", "First", "Artist", durationMs = 180_000),
        PartyTrack("bbbbbbbbbbb", "Second", "Artist", durationMs = 200_000),
    )

    private fun node(store: ConnectStore, player: FakePlayer, name: String, platform: ConnectPlatform) =
        ConnectNode(
            store = store,
            discovery = lan.Member(),
            player = player,
            deviceName = name,
            platform = platform,
            preferredPort = 0,
            bindAddress = InetAddress.getLoopbackAddress(),
            pairTimeoutMs = 5_000,
            handoffTimeoutMs = 5_000,
        ).also { nodes += it }

    /** Accepts every pairing [node] is asked for, and records the codes it showed. */
    private fun autoAccept(node: ConnectNode, codes: MutableList<String>, accept: Boolean = true) {
        watchers.launch {
            node.state.collect { state ->
                val prompt = state.pairing ?: return@collect
                if (prompt.incoming) {
                    codes += prompt.code
                    node.answerPairing(accept)
                }
            }
        }
    }

    private fun recordOutgoingCodes(node: ConnectNode, codes: MutableList<String>) {
        watchers.launch {
            node.state.collect { state -> state.pairing?.takeIf { !it.incoming }?.let { codes += it.code } }
        }
    }

    @AfterTest
    fun tearDown() {
        watchers.cancel()
        nodes.forEach { it.stop() }
    }

    private suspend fun ConnectNode.awaitDevice(id: String, predicate: (ConnectDevice) -> Boolean = { true }) =
        withTimeoutOrNull(10_000) { state.first { s -> s.devices.any { it.id == id && predicate(it) } } }
            ?: throw AssertionError("device $id never matched; last state: ${state.value}")

    private suspend fun ConnectNode.awaitNotice(): ConnectNotice =
        withTimeout(10_000) { state.first { it.notice != null }.notice!! }

    @Test
    fun `pair, hand off, and carry on where the phone was`() = runBlocking {
        val phonePlayer = FakePlayer(ConnectPlayback(tracks, 1, isPlaying = true, positionMs = 61_000))
        val pcPlayer = FakePlayer()
        val phoneStore = MapStore()
        val pcStore = MapStore()
        val phone = node(phoneStore, phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        val serverCodes = CopyOnWriteArrayList<String>()
        val clientCodes = CopyOnWriteArrayList<String>()
        autoAccept(pc, serverCodes)
        recordOutgoingCodes(phone, clientCodes)
        phone.start()
        pc.start()

        phone.awaitDevice(pc.identity.id) { it.online && !it.paired }
        phone.sendTo(pc.identity.id)

        val notice = phone.awaitNotice()
        assertEquals(ConnectHandoff.Outcome.MovedTo(pc.identity.id), notice.outcome)
        assertEquals("Desktop", notice.peerName)

        // The same six digits on both screens.
        assertEquals(1, serverCodes.size)
        assertEquals(serverCodes.single(), clientCodes.distinct().single())

        val received = assertNotNull(pcPlayer.current)
        assertEquals("bbbbbbbbbbb", received.track?.videoId)
        assertEquals(2, received.queue.size)
        assertTrue(received.positionMs >= 61_000, "position ${received.positionMs}")
        assertTrue(received.positionMs < 65_000, "position ${received.positionMs}")
        assertFalse(phonePlayer.current!!.isPlaying, "the phone pauses once the PC plays")

        // Each side remembers the other.
        assertNotNull(ConnectPeers(phoneStore).key(pc.identity.id))
        assertEquals(ConnectPeers(phoneStore).key(pc.identity.id), ConnectPeers(pcStore).key(phone.identity.id))

        // The phone now sees what the PC plays, for remote control.
        phone.awaitDevice(pc.identity.id) { it.connected && it.isPlaying }
        phone.control(pc.identity.id, ConnectAction.PAUSE)
        withTimeout(5_000) { while (pcPlayer.current?.isPlaying != false) kotlinx.coroutines.delay(20) }
        assertEquals(listOf(ConnectAction.PAUSE), pcPlayer.controls.toList())
    }

    @Test
    fun `paired devices reconnect without asking again and can pull`() = runBlocking {
        val phoneStore = MapStore()
        val pcStore = MapStore()
        val pcPlayer = FakePlayer(ConnectPlayback(tracks, 0, isPlaying = true, positionMs = 5_000))
        val phonePlayer = FakePlayer()
        val prompts = CopyOnWriteArrayList<String>()

        // First run: pair.
        run {
            val phone = node(phoneStore, FakePlayer(), "Pixel", ConnectPlatform.ANDROID)
            val pc = node(pcStore, FakePlayer(), "Desktop", ConnectPlatform.DESKTOP)
            autoAccept(pc, prompts)
            phone.start(); pc.start()
            phone.awaitDevice(pc.identity.id) { it.online }
            phone.pair(pc.identity.id)
            phone.awaitDevice(pc.identity.id) { it.connected && it.paired }
            pc.awaitDevice(phone.identity.id) { it.connected && it.paired }
            phone.stop(); pc.stop()
        }
        assertEquals(1, prompts.size)

        // Second run: the same identities from the same stores, and no prompt this time.
        val phone = node(phoneStore, phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        val again = CopyOnWriteArrayList<String>()
        autoAccept(pc, again, accept = false)
        phone.start(); pc.start()
        // Reconnects by itself and learns that the PC is playing.
        val device = phone.awaitDevice(pc.identity.id) { it.connected && it.isPlaying }.devices.first { it.id == pc.identity.id }
        assertEquals("aaaaaaaaaaa", device.playback?.track?.videoId)

        phone.bringHere()
        val notice = phone.awaitNotice()
        assertEquals(ConnectHandoff.Outcome.MovedHere(pc.identity.id), notice.outcome)
        assertEquals("aaaaaaaaaaa", phonePlayer.current?.track?.videoId)
        withTimeout(5_000) { while (pcPlayer.current?.isPlaying != false) kotlinx.coroutines.delay(20) }
        assertTrue(again.isEmpty(), "no pairing prompt for a known device")
    }

    @Test
    fun `a declined pairing stores nothing and moves nothing`() = runBlocking {
        val phoneStore = MapStore()
        val pcStore = MapStore()
        val phonePlayer = FakePlayer(ConnectPlayback(tracks, 0, isPlaying = true))
        val pcPlayer = FakePlayer()
        val phone = node(phoneStore, phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        autoAccept(pc, CopyOnWriteArrayList(), accept = false)
        phone.start(); pc.start()
        phone.awaitDevice(pc.identity.id) { it.online }
        phone.sendTo(pc.identity.id)

        val notice = phone.awaitNotice()
        assertEquals(ConnectHandoff.Outcome.Failed(pc.identity.id, ConnectReason.DECLINED), notice.outcome)
        assertNull(ConnectPeers(phoneStore).key(pc.identity.id))
        assertNull(ConnectPeers(pcStore).key(phone.identity.id))
        assertNull(pcPlayer.current)
        assertTrue(phonePlayer.current!!.isPlaying)
    }

    @Test
    fun `a receiver that refuses leaves the sender playing`() = runBlocking {
        val phonePlayer = FakePlayer(ConnectPlayback(tracks, 0, isPlaying = true))
        val pcPlayer = FakePlayer().apply { refuseWith = ConnectReason.IN_PARTY }
        val phone = node(MapStore(), phonePlayer, "Pixel", ConnectPlatform.ANDROID)
        val pc = node(MapStore(), pcPlayer, "Desktop", ConnectPlatform.DESKTOP)
        autoAccept(pc, CopyOnWriteArrayList())
        phone.start(); pc.start()
        phone.awaitDevice(pc.identity.id) { it.online }
        phone.sendTo(pc.identity.id)
        val outcome = phone.awaitNotice().outcome
        assertIs<ConnectHandoff.Outcome.Failed>(outcome)
        assertEquals(ConnectReason.IN_PARTY, outcome.reason)
        assertTrue(phonePlayer.current!!.isPlaying)
    }

    @Test
    fun `a forgotten device has to be accepted again`() = runBlocking {
        val phoneStore = MapStore()
        val pcStore = MapStore()
        val phone = node(phoneStore, FakePlayer(), "Pixel", ConnectPlatform.ANDROID)
        val pc = node(pcStore, FakePlayer(), "Desktop", ConnectPlatform.DESKTOP)
        val prompts = CopyOnWriteArrayList<String>()
        autoAccept(pc, prompts)
        phone.start(); pc.start()
        phone.awaitDevice(pc.identity.id) { it.online }
        phone.pair(pc.identity.id)
        phone.awaitDevice(pc.identity.id) { it.connected }
        pc.awaitDevice(phone.identity.id) { it.connected }

        pc.forget(phone.identity.id)
        assertNull(ConnectPeers(pcStore).key(phone.identity.id))
        phone.awaitDevice(pc.identity.id) { !it.connected }
        phone.pair(pc.identity.id)
        phone.awaitDevice(pc.identity.id) { it.connected }
        assertEquals(2, prompts.size)
    }

    @Test
    fun `only LAN addresses are accepted`() {
        fun lan(text: String) = ConnectLan.isLanAddress(InetAddress.getByName(text))
        listOf("127.0.0.1", "10.1.2.3", "172.16.0.9", "192.168.1.20", "100.64.1.1", "169.254.3.4", "fe80::1", "fd12::1", "::1")
            .forEach { assertTrue(lan(it), it) }
        listOf("8.8.8.8", "100.128.0.1", "172.32.0.1", "2001:4860::8888").forEach { assertFalse(lan(it), it) }
    }
}
