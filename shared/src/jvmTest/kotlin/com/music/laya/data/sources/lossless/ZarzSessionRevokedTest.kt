package com.music.laya.data.sources.lossless

import com.music.laya.platform.HttpRequest
import com.music.laya.platform.HttpResponse
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonObject
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A session another copy of Laya renewed is dead on the broker but still "valid" by its stored end: the broker
 * answers its renewal 401/403 and its calls a bare 403. It has to be dropped and verified again, not kept.
 */
class ZarzSessionRevokedTest {
    private val store = mutableMapOf<String, String?>()
    private val requests = mutableListOf<String>()

    @BeforeTest
    fun setUp() {
        LosslessStore.read = { store[it] }
        LosslessStore.write = { key, value -> store[key] = value }
        store["zarz_session_t"] = """{"install_id":"i","session_id":"s","session_secret":"k","expires_at":"2999-01-01T00:00:00Z"}"""
    }

    @AfterTest
    fun tearDown() {
        LosslessStore.read = { null }
        LosslessStore.write = { _, _ -> }
    }

    private fun response(code: Int, body: String) = HttpResponse(code, emptyMap(), body.encodeToByteArray(), "")

    /** A broker answering each path from [answers], in order, the last answer repeating. */
    private fun session(vararg answers: Pair<String, Pair<Int, String>>): ZarzSession {
        val queue = answers.toMutableList()
        return ZarzSession("t@1", transport = { request: HttpRequest ->
            val path = request.url.removePrefix(ZarzSession.BASE)
            requests += "${request.method} $path"
            val index = queue.indexOfFirst { path.startsWith(it.first) }
            val (code, body) = if (index >= 0 && queue.count { it.first == queue[index].first } > 1) {
                queue.removeAt(index).second
            } else {
                queue[index].second
            }
            response(code, body)
        }) { "test" }
    }

    @Test
    fun aRenewalRefusedAsForbiddenLosesTheSession() = runBlocking {
        val session = session("/session/refresh" to (403 to """{"error":"Forbidden"}"""))
        val losses = mutableListOf<Unit>()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { session.lost.collect { losses += it } }

        session.renewEarly()
        yield()

        assertFalse(session.verified.value)
        assertTrue(session.expired.value)
        assertEquals(1, losses.size)
        watcher.cancel()
    }

    @Test
    fun aForbiddenCallOnARetiredSessionAsksForVerification() {
        val session = session(
            "/tickets" to (403 to """{"error":"Forbidden"}"""),
            "/session/refresh" to (401 to """{"code":"SESSION_INVALID"}"""),
        )
        assertFailsWith<VerificationRequired> { runBlocking { session.post("/tickets", JsonObject(emptyMap())) } }
        assertTrue(session.expired.value)
        assertFalse(session.verified.value)
    }

    @Test
    fun aForbiddenCallOnALiveSessionIsTriedOnceMoreAfterRenewing() {
        val session = session(
            "/tickets" to (403 to """{"error":"Forbidden"}"""),
            "/tickets" to (200 to """{"ok":true}"""),
            "/session/refresh" to (200 to """{"session_id":"s2","session_secret":"k2","expires_at":"2999-01-02T00:00:00Z"}"""),
        )
        val answer = runBlocking { session.post("/tickets", JsonObject(emptyMap())) }
        assertEquals("true", answer["ok"].toString())
        assertTrue(session.verified.value)
        assertEquals(listOf("POST /tickets", "POST /session/refresh", "POST /tickets"), requests)
    }

    @Test
    fun aForbiddenCallThatStaysForbiddenAfterRenewingKeepsTheSession() {
        val session = session(
            "/tickets" to (403 to """{"error":"Forbidden"}"""),
            "/session/refresh" to (200 to """{"session_id":"s2","session_secret":"k2","expires_at":"2999-01-02T00:00:00Z"}"""),
        )
        assertFailsWith<ZarzException> { runBlocking { session.post("/tickets", JsonObject(emptyMap())) } }
        assertTrue(session.verified.value)
        assertFalse(session.expired.value)
    }

    @Test
    fun aBusyBrokerSaysHowLongToWaitAndKeepsTheSession() {
        val session = session("/dl/tid" to (429 to """{"error":"Server busy, retry shortly"}"""))
        val busy = assertFailsWith<ZarzException> { runBlocking { session.post("/dl/tid", JsonObject(emptyMap())) } }
        assertEquals(ZarzSession.BUSY_RETRY_MS, busy.retryAfterMs)
        assertTrue(session.verified.value)
    }

    @Test
    fun anyOtherFailureNamesNoWait() {
        val session = session("/dl/tid" to (500 to """{"error":"Internal"}"""))
        val failed = assertFailsWith<ZarzException> { runBlocking { session.post("/dl/tid", JsonObject(emptyMap())) } }
        assertEquals(null, failed.retryAfterMs)
    }
}
