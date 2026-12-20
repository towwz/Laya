package com.music.laya.connect

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * One device's Laya Connect: it listens, advertises, browses, pairs, keeps a session open to each
 * paired device in reach, and moves playback in either direction. Android and the desktop both
 * run this class, and each supplies only a [ConnectDiscovery], a [ConnectStore] and a
 * [ConnectPlayer]. The design is in `docs/CONNECT.md`.
 *
 * [start] and [stop] can be called from any thread, and every other call is safe from the UI.
 */
class ConnectNode(
    store: ConnectStore,
    private val discovery: ConnectDiscovery,
    private val player: ConnectPlayer,
    deviceName: String,
    platform: ConnectPlatform,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val preferredPort: Int = CONNECT_PREFERRED_PORT,
    /** Tests bind to loopback; the apps listen on every interface and filter by address. */
    private val bindAddress: InetAddress? = null,
    pairTimeoutMs: Long = ConnectHandshake.PAIR_TIMEOUT_MS,
    handoffTimeoutMs: Long = ConnectHandoff.DEFAULT_TIMEOUT_MS,
) {

    private val peers = ConnectPeers(store)
    val identity: ConnectIdentity = ConnectIdentity(peers.deviceId(), deviceName.ifBlank { "Laya" }, platform)

    private val _state = MutableStateFlow(ConnectState(self = identity))
    val state: StateFlow<ConnectState> = _state.asStateFlow()

    private val handshake = ConnectHandshake(identity, peers, pairTimeoutMs)
    private val handoff = ConnectHandoff(newId = { UUID.randomUUID().toString() }, timeoutMs = handoffTimeoutMs)
    private val handoffLock = Mutex()
    private val stateLock = Mutex()
    private val pairTimeout = pairTimeoutMs

    @Volatile private var scope: CoroutineScope? = null
    @Volatile private var server: ServerSocket? = null

    private val sessions = ConcurrentHashMap<String, Session>()
    private val services = ConcurrentHashMap<String, ConnectService>()
    private val instanceToId = ConcurrentHashMap<String, String>()
    private val remote = ConcurrentHashMap<String, Pair<ConnectPlayback?, Long>>()
    private val connecting: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val lastAttempt = ConcurrentHashMap<String, Long>()
    private val firstSeen = ConcurrentHashMap<String, Long>()

    private val pairingLock = Any()
    private var pendingAccept: CompletableDeferred<Boolean>? = null
    @Volatile private var outgoingPairingLink: ConnectLink? = null
    private var noticeSeq = 0L

    private inner class Session(val peer: ConnectIdentity, val link: ConnectLink, val initiatorId: String) {
        @Volatile var lastHeardMs: Long = nowMs()
        val alive: Boolean get() = !link.closed

        /** Blocking; false once the connection is gone. */
        fun send(message: ConnectMessage): Boolean = runCatching { link.send(message) }.isSuccess
    }

    // ------------------------------------------------------------------ lifecycle --

    fun start() {
        if (scope != null) return
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        newScope.launch {
            val socket = runCatching { openServer() }.getOrElse { error ->
                _state.update { it.copy(running = false, error = error.message ?: error.toString()) }
                return@launch
            }
            server = socket
            _state.update { it.copy(running = true, port = socket.localPort, error = null) }
            launch { acceptLoop(socket) }
            runCatching {
                discovery.start(identity, socket.localPort, ::onFound, ::onLost)
            }.onFailure { error ->
                _state.update { it.copy(error = "discovery: ${error.message ?: error}") }
            }
            launch { tickLoop() }
            launch { player.changes.collectLatest { delay(STATE_COALESCE_MS); broadcastState() } }
            launch {
                while (isActive) {
                    delay(STATE_HEARTBEAT_MS)
                    if (sessions.isEmpty()) continue
                    stateLock.withLock {
                        val snapshot = snapshotOrNull()
                        if (snapshot?.isPlaying == true) sendState(snapshot)
                    }
                }
            }
            publish()
        }
    }

    fun stop() {
        val old = scope ?: return
        scope = null
        runCatching { discovery.stop() }
        runCatching { server?.close() }
        server = null
        sessions.values.forEach { it.link.close(ConnectReason.DISABLED) }
        sessions.clear()
        services.clear()
        instanceToId.clear()
        firstSeen.clear()
        remote.clear()
        connecting.clear()
        outgoingPairingLink?.close()
        synchronized(pairingLock) { pendingAccept?.complete(false) }
        old.cancel()
        _state.value = ConnectState(self = identity)
    }

    private fun openServer(): ServerSocket {
        fun bind(port: Int) = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(bindAddress, port), 16)
        }
        if (preferredPort > 0) {
            try {
                return bind(preferredPort)
            } catch (_: BindException) {
                // Taken, by another Laya or anything else: any free port will do, it is advertised.
            }
        }
        return bind(0)
    }

    private suspend fun acceptLoop(socket: ServerSocket) {
        val currentScope = scope ?: return
        while (currentScope.isActive && !socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: continue
            if (!ConnectLan.isLanAddress(client.inetAddress)) {
                runCatching { client.close() }
                continue
            }
            currentScope.launch { handleIncoming(client) }
        }
    }

    private suspend fun handleIncoming(client: Socket) {
        val link = ConnectLink(client)
        try {
            adopt(handshake.asServer(link, ::askAccept))
        } catch (e: CancellationException) {
            link.close()
            throw e
        } catch (_: Exception) {
            link.close()
        }
    }

    // ------------------------------------------------------------------ discovery --

    private fun onFound(service: ConnectService) {
        if (service.id == identity.id || service.id.isBlank() || service.version != PROTOCOL_VERSION) return
        services[service.id] = service
        firstSeen.putIfAbsent(service.id, nowMs())
        instanceToId[service.instanceName] = service.id
        publish()
        maybeReconnect(service.id)
    }

    private fun onLost(instanceName: String) {
        val id = instanceToId.remove(instanceName) ?: return
        services.remove(id)
        firstSeen.remove(id)
        publish()
    }

    private fun maybeReconnect(id: String) {
        val currentScope = scope ?: return
        if (sessions[id]?.alive == true || id in connecting) return
        if (peers.find(id) == null || !services.containsKey(id)) return
        val now = nowMs()
        // Two devices that both dial at once end up with crossing connections, and one of them is
        // dropped, along with anything already sent on it. So the device with the smaller id dials
        // first, and the other waits, in case the first cannot see it.
        if (identity.id > id && now - (firstSeen[id] ?: now) < YIELD_RECONNECT_MS) return
        val last = lastAttempt[id]
        if (last != null && now - last < RECONNECT_BACKOFF_MS) return
        lastAttempt[id] = now
        currentScope.launch { connect(id, userInitiated = false) }
    }

    // ------------------------------------------------------------------ sessions --

    /** Opens (or reuses) the session to [peerId]. A person-initiated call may pair first. */
    private suspend fun connect(peerId: String, userInitiated: Boolean): Boolean {
        if (sessions[peerId]?.alive == true) return true
        val service = services[peerId] ?: return false
        if (!connecting.add(peerId)) {
            if (!userInitiated) return false
            // A background attempt is already on its way: wait for it rather than open a second.
            repeat(100) {
                delay(100)
                if (peerId !in connecting) return sessions[peerId]?.alive == true
            }
            return false
        }
        publish()
        var link: ConnectLink? = null
        try {
            val socket = withContext(Dispatchers.IO) {
                // Straight onto the LAN: the peer was found by mDNS on this network. A plain Socket() asks the
                // process's proxy selector, which on macOS sends it into the app VPN's tunnel, where the LAN is gone.
                Socket(Proxy.NO_PROXY).apply { connect(InetSocketAddress(service.host, service.port), CONNECT_TIMEOUT_MS) }
            }
            val opened = ConnectLink(socket)
            link = opened
            if (userInitiated) outgoingPairingLink = opened
            val auth = handshake.asClient(
                opened,
                allowPairing = userInitiated,
                showCode = { id, name, code -> setPairing(ConnectPairingPrompt(id, name, code, incoming = false)) },
                clearCode = { clearPairing(incoming = false) },
            )
            adopt(auth)
            return true
        } catch (e: CancellationException) {
            link?.close()
            throw e
        } catch (e: Exception) {
            link?.close()
            if (userInitiated) {
                val reason = (e as? ConnectHandshakeException)?.reason ?: ConnectReason.UNAVAILABLE
                notify(ConnectHandoff.Outcome.Failed(peerId, reason))
            }
            return false
        } finally {
            if (outgoingPairingLink === link) outgoingPairingLink = null
            connecting.remove(peerId)
            publish()
        }
    }

    private fun adopt(auth: Authenticated) {
        val currentScope = scope ?: run { auth.link.close(ConnectReason.DISABLED); return }
        val session = Session(auth.peer, auth.link, auth.initiatorId)
        synchronized(sessions) {
            // Forgotten while the handshake was finishing: the key it used is gone.
            if (peers.find(auth.peer.id) == null) {
                session.link.close(ConnectReason.AUTH)
                return
            }
            val old = sessions[auth.peer.id]
            if (old != null && old.alive) {
                // Two devices that dialled each other at once: both keep the connection the
                // device with the smaller id opened, so they settle on the same one.
                val preferred = minOf(identity.id, auth.peer.id)
                if (old.initiatorId != session.initiatorId && old.initiatorId == preferred) {
                    session.link.close(ConnectReason.REPLACED)
                    return
                }
                old.link.close(ConnectReason.REPLACED)
            }
            sessions[auth.peer.id] = session
        }
        lastAttempt.remove(auth.peer.id)
        publish()
        currentScope.launch { readLoop(session) }
        currentScope.launch {
            stateLock.withLock { session.send(ConnectMessage.State(snapshotOrNull())) }
        }
    }

    private suspend fun readLoop(session: Session) {
        try {
            while (true) {
                val message = withContext(Dispatchers.IO) { session.link.receive() } ?: continue
                session.lastHeardMs = nowMs()
                if (message is ConnectMessage.Bye) break
                handle(session, message)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Closed, timed out or tampered with: either way this session is over.
        } finally {
            session.link.close()
            onSessionEnded(session)
        }
    }

    private fun onSessionEnded(session: Session) {
        val id = session.peer.id
        val removed = synchronized(sessions) { sessions.remove(id, session) }
        if (!removed) return
        // A crossing connection may have replaced this one and already reported; keep its news.
        if (sessions[id]?.alive != true) remote.remove(id)
        publish()
        scope?.launch {
            if (sessions[id]?.alive != true) run(handoffLock.withLock { handoff.disconnected(id) }, nowMs())
        }
    }

    private suspend fun handle(session: Session, message: ConnectMessage) {
        val peer = session.peer.id
        when (message) {
            ConnectMessage.Ping -> session.send(ConnectMessage.Pong)
            ConnectMessage.Pong -> Unit
            is ConnectMessage.State -> {
                remote[peer] = message.playback to nowMs()
                publish()
            }
            is ConnectMessage.Control -> scope?.launch {
                runCatching { player.control(message.action, message.positionMs) }
            }
            is ConnectMessage.Handoff, is ConnectMessage.HandoffRequest, is ConnectMessage.HandoffResult -> {
                val receivedAt = nowMs()
                val local = if (message is ConnectMessage.HandoffRequest) snapshotOrNull() else null
                val effects = handoffLock.withLock {
                    handoff.onMessage(peer, message, receivedAt, localPlayback = { local }, canReceive = { player.refusal() })
                }
                run(effects, receivedAt)
            }
            else -> Unit // A handshake message has no place in a session; ignore it.
        }
    }

    private suspend fun run(effects: List<ConnectHandoff.Effect>, receivedAtMs: Long) {
        for (effect in effects) {
            when (effect) {
                is ConnectHandoff.Effect.Send -> withContext(Dispatchers.IO) { sessions[effect.peer]?.send(effect.message) }
                is ConnectHandoff.Effect.Apply -> scope?.launch {
                    val elapsed = nowMs() - receivedAtMs
                    val playback = effect.playback.copy(positionMs = effect.playback.positionAfter(elapsed))
                    val refusal = try {
                        player.apply(playback)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        ConnectReason.FAILED
                    }
                    run(handoffLock.withLock { handoff.applied(effect.id, refusal == null, refusal) }, nowMs())
                    if (refusal == null) broadcastState()
                }
                ConnectHandoff.Effect.PauseHere -> {
                    runCatching { player.pause() }
                    broadcastState()
                }
                is ConnectHandoff.Effect.Notify -> notify(effect.outcome)
            }
        }
        publishHandoff()
    }

    private suspend fun tickLoop() {
        var seconds = 0
        while (true) {
            delay(1_000)
            seconds++
            run(handoffLock.withLock { handoff.tick(nowMs()) }, nowMs())
            if (seconds % PING_EVERY_S == 0) {
                val now = nowMs()
                sessions.values.forEach { session ->
                    if (now - session.lastHeardMs > SILENCE_LIMIT_MS) session.link.close() else session.send(ConnectMessage.Ping)
                }
            }
            if (seconds % 3 == 0) services.keys.forEach(::maybeReconnect)
        }
    }

    private suspend fun snapshotOrNull(): ConnectPlayback? = try {
        player.snapshot()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun broadcastState() {
        if (sessions.isEmpty()) return
        // Read and sent under one lock, so that an older reading can never arrive after a newer one.
        stateLock.withLock { sendState(snapshotOrNull()) }
    }

    private suspend fun sendState(snapshot: ConnectPlayback?) {
        val message = ConnectMessage.State(snapshot)
        withContext(Dispatchers.IO) { sessions.values.forEach { it.send(message) } }
    }

    // ------------------------------------------------------------------ pairing --

    private suspend fun askAccept(peerId: String, peerName: String, code: String): String? {
        val deferred = synchronized(pairingLock) {
            if (pendingAccept != null) return ConnectReason.BUSY
            CompletableDeferred<Boolean>().also { pendingAccept = it }
        }
        setPairing(ConnectPairingPrompt(peerId, peerName, code, incoming = true))
        try {
            val accepted = withTimeoutOrNull(pairTimeout) { deferred.await() } ?: return ConnectReason.TIMEOUT
            return if (accepted) null else ConnectReason.DECLINED
        } finally {
            synchronized(pairingLock) { if (pendingAccept === deferred) pendingAccept = null }
            clearPairing(incoming = true)
        }
    }

    private fun setPairing(prompt: ConnectPairingPrompt) = _state.update { it.copy(pairing = prompt) }

    private fun clearPairing(incoming: Boolean) =
        _state.update { if (it.pairing?.incoming == incoming) it.copy(pairing = null) else it }

    /** The person at this device accepted (or declined) the pairing shown in [ConnectState.pairing]. */
    fun answerPairing(accept: Boolean) {
        synchronized(pairingLock) { pendingAccept?.complete(accept) }
    }

    /** Gives up on the pairing this device started. */
    fun cancelPairing() {
        outgoingPairingLink?.close(ConnectReason.DECLINED)
    }

    // ------------------------------------------------------------------ actions --

    /** Pair with [peerId] (if needed) and open a session, without moving any music. */
    fun pair(peerId: String) {
        scope?.launch { connect(peerId, userInitiated = true) }
    }

    /** Moves what plays here to [peerId]. Pairs first if the two have never met. */
    fun sendTo(peerId: String) {
        val currentScope = scope ?: return
        currentScope.launch {
            val blocker = runCatching { player.sendBlocker() }.getOrNull()
            if (blocker != null) {
                notify(ConnectHandoff.Outcome.Failed(peerId, blocker))
                return@launch
            }
            if (!connect(peerId, userInitiated = true)) return@launch
            val snapshot = snapshotOrNull()
            run(handoffLock.withLock { handoff.push(peerId, snapshot, nowMs()) }, nowMs())
        }
    }

    /** Takes over what [peerId] is playing. */
    fun takeFrom(peerId: String) {
        val currentScope = scope ?: return
        currentScope.launch {
            if (!connect(peerId, userInitiated = true)) return@launch
            run(handoffLock.withLock { handoff.pull(peerId, nowMs()) }, nowMs())
        }
    }

    /** "This device" in the picker: takes over from whichever paired device is playing. */
    fun bringHere() {
        val playing = _state.value.remotePlaying ?: return
        takeFrom(playing.id)
    }

    /** Remote control of a connected device. */
    fun control(peerId: String, action: ConnectAction, positionMs: Long? = null) {
        val session = sessions[peerId] ?: return
        scope?.launch { session.send(ConnectMessage.Control(action, positionMs)) }
    }

    /** Deletes this device's key for [peerId] and drops the session. */
    fun forget(peerId: String) {
        val dropped = synchronized(sessions) {
            peers.remove(peerId)
            sessions.remove(peerId)
        }
        dropped?.link?.close(ConnectReason.AUTH)
        remote.remove(peerId)
        publish()
    }

    /** Where [device]'s playback is now, extrapolated from its last report. */
    fun positionOf(device: ConnectDevice): Long =
        device.playback?.positionAfter(nowMs() - device.playbackAtMs) ?: 0L

    // ------------------------------------------------------------------ state --

    private fun notify(outcome: ConnectHandoff.Outcome) {
        val peer = when (outcome) {
            is ConnectHandoff.Outcome.Failed -> outcome.peer
            is ConnectHandoff.Outcome.MovedHere -> outcome.peer
            is ConnectHandoff.Outcome.MovedTo -> outcome.peer
        }
        val name = nameOf(peer)
        _state.update { it.copy(notice = ConnectNotice(++noticeSeq, outcome, name)) }
    }

    private fun nameOf(id: String): String =
        sessions[id]?.peer?.name ?: services[id]?.name ?: peers.find(id)?.name ?: id.take(8)

    private fun publishHandoff() {
        val peer = when (val phase = handoff.phase) {
            is ConnectHandoff.Phase.Pushing -> phase.peer
            is ConnectHandoff.Phase.Pulling -> phase.peer
            ConnectHandoff.Phase.Idle -> null
        }
        _state.update { it.copy(handoffPeer = peer) }
    }

    private fun publish() {
        val paired = peers.all().associateBy { it.id }
        val ids = LinkedHashSet<String>().apply {
            addAll(sessions.keys)
            addAll(services.keys)
            addAll(paired.keys)
        }
        val devices = ids.map { id ->
            val session = sessions[id]?.takeIf { it.alive }
            val service = services[id]
            val stored = paired[id]
            val report = remote[id]
            ConnectDevice(
                id = id,
                name = session?.peer?.name ?: service?.name ?: stored?.name ?: id.take(8),
                platform = session?.peer?.platform ?: service?.platform ?: stored?.platform ?: ConnectPlatform.OTHER,
                paired = stored != null,
                online = service != null || session != null,
                connected = session != null,
                connecting = id in connecting,
                playback = report?.first,
                playbackAtMs = report?.second ?: 0L,
            )
        }.sortedWith(compareByDescending<ConnectDevice> { it.connected }.thenByDescending { it.online }.thenBy { it.name.lowercase() })
        _state.update { it.copy(devices = devices) }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val RECONNECT_BACKOFF_MS = 10_000L
        const val YIELD_RECONNECT_MS = 8_000L
        const val PING_EVERY_S = 15
        const val SILENCE_LIMIT_MS = 45_000L
        const val STATE_COALESCE_MS = 300L
        const val STATE_HEARTBEAT_MS = 5_000L
    }
}
