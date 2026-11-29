package org.mndt.mesh

import org.junit.Assert.*
import org.junit.Test
import org.mndt.core.Author
import org.mndt.core.BlockedAuthor
import org.mndt.core.MeshEngine
import org.mndt.core.SecretKeys

private val wire = ArrayDeque<() -> Unit>()
private fun pump() { var n = 0; while (wire.isNotEmpty()) { require(++n < 1_000_000) { "livelock" }; wire.removeFirst()() } }

/**
 * In-memory link joining two exchanges. Messages queue until [pump], like a real asynchronous link, and pass through
 * a [CborSequenceReader] fed in [chunk]-byte pieces, as a GATT link would deliver them.
 */
private class Wired(val chunk: Int = 20) : Link {
    override val name = "test"
    val ends = mutableMapOf<String, Pair<Exchange, Wired>>()
    val sent = mutableListOf<Msg>()
    private val readers = mutableMapOf<String, CborSequenceReader>()
    override fun start(node: String, listener: LinkListener) = Unit
    override fun stop() = Unit
    override fun send(peer: String, message: ByteArray): Boolean {
        val (remote, link) = ends[peer] ?: return false
        sent.add(Messages.decode(message))
        val back = peer.reversed()
        val reader = link.readers.getOrPut(back) { CborSequenceReader(Messages.MAX_MESSAGE_BYTES) }
        message.toList().chunked(chunk).forEach { piece ->
            wire.addLast { reader.feed(piece.toByteArray()).forEach { remote.message(link, back, it) } }
        }
        wire.addLast { remote.drained(link, back) }
        return true
    }
    override fun disconnect(peer: String) { ends.remove(peer) }
    val rejected = mutableListOf<String>()
    override fun rejected(peer: String) { rejected += peer }
}

class ExchangeTest {
    private val now = 1_800_000_000_000L
    private var clock = 1_000L
    private fun author() = Author(SecretKeys.generate(), "https://pds.invalid")

    private class Node(val engine: MeshEngine, val exchange: Exchange)
    private fun node(messageLimit: Int = Exchange.MESSAGE_LIMIT, credit: Int = Exchange.INITIAL_CREDIT,
        accepted: (org.mndt.core.StoredBundle) -> Unit = {}, forwarded: (String, String) -> Unit = { _, _ -> },
        maxOpenWants: Int = Exchange.MAX_OPEN_WANT_IDS): Node {
        val engine = MeshEngine()
        return Node(engine, Exchange(engine, { now }, { clock }, accepted = accepted, forwarded = forwarded,
            messageLimit = messageLimit, initialCredit = credit, maxOpenWants = maxOpenWants))
    }
    private fun connect(a: Node, b: Node, chunk: Int = 20): Pair<Wired, Wired> {
        val la = Wired(chunk); val lb = Wired(chunk)
        la.ends["ab"] = b.exchange to lb; lb.ends["ba"] = a.exchange to la
        a.exchange.connected(la, "ab", null); b.exchange.connected(lb, "ba", null)
        pump()
        return la to lb
    }
    private fun Node.ids() = engine.entries().map { it.event.id }.toSet()

    @Test fun aPreV1StreamIsRejectedAndReportedToTheLink() {
        val a = node(); val b = node()
        val (la, _) = connect(a, b)
        // A pre-v1 build opens with a 4-byte length prefix: the first CBOR item is the integer 0, not a message array.
        a.exchange.message(la, "ab", byteArrayOf(0x00))
        pump()
        assertEquals(listOf("ab"), la.rejected)
        assertFalse("ab" in la.ends)
    }

    @Test fun aPeerRestartingItsSessionOnTheSameLinkIsFollowedNotDropped() {
        val a = node(); val b = node()
        val (la, lb) = connect(a, b)
        // A relay node resets its session (new nonce) on the still-open link, e.g. after a subscription change.
        val event = author().createPost("再開後の投稿", now).event
        b.engine.originate(event, now, clock)
        b.exchange.disconnected(lb, "ba"); b.exchange.connected(lb, "ba", null)
        pump()
        assertTrue(la.rejected.isEmpty())
        assertTrue("ab" in la.ends)
        assertEquals(setOf(event.id), a.ids())
    }

    @Test fun storeCarryForwardReachesANodeThatNeverMetTheAuthor() {
        val a = node(); val b = node(); val c = node()
        val event = author().createPost("避難所A 開設", now).event
        a.engine.originate(event, now, clock)
        connect(a, b)
        assertEquals(1, b.engine.entries().single().hop)
        a.exchange.clear(); b.exchange.clear()           // A walks away
        clock += 60_000
        connect(b, c)                                    // B later meets C
        val carried = c.engine.entries().single()
        assertEquals(event, carried.event)
        assertEquals(2, carried.hop)
    }

    @Test fun reconciliationExchangesBothDifferencesOnly() {
        val a = node(); val b = node()
        val shared = (0 until 5).map { author().createPost("shared $it", now - it * 1000).event }
        val onlyA = (0 until 7).map { author().createPost("A $it", now - it * 1000).event }
        val onlyB = (0 until 9).map { author().createPost("B $it", now - it * 1000).event }
        (shared + onlyA).forEach { a.engine.originate(it, now, clock) }
        (shared + onlyB).forEach { b.engine.originate(it, now, clock) }
        val (la, lb) = connect(a, b)
        val all = (shared + onlyA + onlyB).map { it.id }.toSet()
        assertEquals(all, a.ids()); assertEquals(all, b.ids())
        // Nothing both sides already held was transferred.
        val begun = (la.sent + lb.sent).filterIsInstance<Msg.Begin>().map { hexOf(it.target) }.toSet()
        assertEquals((onlyA + onlyB).map { it.id }.toSet(), begun)
        assertTrue("no full listing", (la.sent + lb.sent).filterIsInstance<Msg.Inventory>().sumOf { it.ids.size } <= onlyA.size + onlyB.size)
    }

    @Test fun smallDeviceLimitsAreRespectedAndManyBundlesStillArrive() {
        // A 1,024-byte message limit and zero initial credit, as the smallest conforming peer may announce.
        val a = node(); val small = node(messageLimit = 1024, credit = 0)
        val events = (0 until 60).map { author().createPost("長い本文 $it " + "あ".repeat(600), now - it * 1000L).event }
        events.forEach { a.engine.originate(it, now, clock) }
        val (la, _) = connect(a, small, chunk = 7)
        assertEquals(events.map { it.id }.toSet(), small.ids())
        assertTrue(la.sent.all { Messages.encode(it).size <= 1024 })
        // Zero initial credit: every first fragment waited for CREDIT, so no BEGIN carried data.
        assertTrue(la.sent.filterIsInstance<Msg.Begin>().all { it.fragment == null })
    }

    @Test fun smallBundleTravelsInsideBeginAlone() {
        val a = node(); val b = node()
        a.engine.originate(author().createPost("短い", now).event, now, clock)
        val (la, _) = connect(a, b)
        val begin = la.sent.filterIsInstance<Msg.Begin>().single()
        assertEquals(begin.length, begin.fragment!!.size)
        assertTrue(la.sent.none { it is Msg.Data })
    }

    @Test fun blockedAuthorIsRefusedWithPolicyReasonAndNotRewanted() {
        val blocked = author(); val other = author()
        val a = node(); val b = node()
        b.engine.admit = { it.pubkey != blocked.nostrPubkey }
        val bad = blocked.createPost("blocked", now).event
        val good = other.createPost("good", now).event
        a.engine.originate(bad, now, clock); a.engine.originate(good, now, clock)
        val (_, lb) = connect(a, b)
        assertEquals(setOf(good.id), b.ids())
        val refusal = lb.sent.filterIsInstance<Msg.Result>().single { it.code == Messages.RESULT_REJECTED }
        assertEquals(Messages.REASON_POLICY, refusal.reason)
        a.exchange.clear(); b.exchange.clear()
        val (_, again) = connect(a, b)
        assertTrue("refused ID is not wanted again", again.sent.filterIsInstance<Msg.Want>().none { w -> w.ids.any { hexOf(it) == bad.id } })
        assertThrows(BlockedAuthor::class.java) { b.engine.originate(bad, now, clock) }
    }

    @Test fun reportedIdsAreStillRequestedAndOnlyNonExemptOnesAreRefusedThenNotRewanted() {
        val poster = author(); val r1 = author(); val r2 = author()
        val official = poster.createPost("市からのお知らせ", now).event
        val ordinary = poster.createPost("普通の投稿", now - 1000).event
        val confirmed = org.mndt.core.PublicIngress.ChainView(org.mndt.core.Attest.ChainState.VERIFIED, false,
            org.mndt.core.Attest.RevocationState.NOT_REVOKED_AS_KNOWN, "市", null, emptyList(), null, "verified")
        // B is wired as MeshCoordinator wires it, and heard two reports on each post before either arrived.
        val moderation = org.mndt.core.Moderation(chain = { if (it.id == official.id) confirmed else null })
        listOf(official, ordinary).forEach { t -> listOf(r1, r2).forEach { moderation.absorb(it.createReport(t, "spam", nowMillis = now)) } }
        val a = node(); val b = node(); val c = node()
        b.engine.admit = { !moderation.stopped(it) }; b.engine.suppressed = { moderation.stopped(it) }
        a.engine.originate(official, now, clock); a.engine.originate(ordinary, now, clock)
        val (_, lb) = connect(a, b)
        val wanted = lb.sent.filterIsInstance<Msg.Want>().flatMap { w -> w.ids.map(::hexOf) }.toSet()
        assertEquals("both reported IDs were requested", setOf(official.id, ordinary.id), wanted)
        assertEquals(setOf(official.id), b.ids())
        assertEquals(Messages.REASON_POLICY, lb.sent.filterIsInstance<Msg.Result>().single { it.code == Messages.RESULT_REJECTED }.reason)
        a.exchange.clear(); b.exchange.clear()
        val (_, again) = connect(a, b)
        assertTrue("the refused ID is not requested again", again.sent.filterIsInstance<Msg.Want>().none { w -> w.ids.any { hexOf(it) == ordinary.id } })
        connect(b, c)
        assertEquals("B forwards the official post", setOf(official.id), c.ids())
    }

    @Test fun storedResultOnlyAfterDurableSave() {
        val order = mutableListOf<String>()
        val a = node(forwarded = { id, _ -> order += "forwarded:$id" })
        val b = node(accepted = { order += "saved:${it.event.id}" })
        val event = author().createPost("x", now).event
        a.engine.originate(event, now, clock)
        connect(a, b)
        assertEquals(listOf("saved:${event.id}", "forwarded:${event.id}"), order)
    }

    @Test fun failedDurableSaveSendsNoStoredResult() {
        val a = node(); val b = node(accepted = { error("disk full") })
        a.engine.originate(author().createPost("x", now).event, now, clock)
        val (_, lb) = connect(a, b)
        assertTrue(lb.sent.filterIsInstance<Msg.Result>().none { it.code == Messages.RESULT_STORED })
    }

    @Test fun silentPeerIsDroppedAfterHelloTimeout() {
        val a = node()
        val link = Wired()
        link.ends["x"] = node().exchange to Wired() // the peer never answers: messages are queued but never pumped
        a.exchange.connected(link, "x", null)
        wire.clear()
        assertEquals(1, a.exchange.sessions.size)
        clock += Exchange.HELLO_TIMEOUT_MS + 1
        a.exchange.dropStale()
        assertEquals(0, a.exchange.sessions.size)
    }

    @Test fun unknownMessageTypesAreIgnored() {
        val a = node(); val b = node()
        val (la, _) = connect(a, b)
        b.exchange.message(Wired(), "ba", org.mndt.core.CanonicalCbor.encode(listOf(99L, "future")))
        b.exchange.message(la.ends["ab"]!!.second, "ba", org.mndt.core.CanonicalCbor.encode(listOf(99L, "future")))
        pump()
        assertEquals(1, b.exchange.sessions.size)
    }

    @Test fun outOfRangeTimeHintsAreIgnoredAndTheSessionStaysUp() {
        fun skewsFor(peerNow: Long, confidence: Long = 2): List<Long> {
            val skews = mutableListOf<Long>()
            val a = Exchange(MeshEngine(), { now }, { clock }, onTimeHint = { _, delta, _ -> skews += delta })
            val link = Wired(); link.ends["x"] = node().exchange to Wired()
            a.connected(link, "x", null)
            val hint = mapOf("\$type" to Messages.TIME_HINT, "now" to peerNow, "confidence" to confidence)
            a.message(link, "x", Messages.encode(Msg.Hello(ByteArray(8) { 7 }, 65_536, Messages.ROUTE_GATT, 4096, 16_384, listOf(hint))))
            wire.clear()
            assertNotNull("session completed HELLO", a.sessions.values.single().peer)
            assertTrue(link.rejected.isEmpty())
            return skews
        }
        for (bad in listOf(Long.MIN_VALUE, -1L, Exchange.MAX_TIME_HINT_SECONDS + 1, Long.MAX_VALUE)) assertEquals(emptyList<Long>(), skewsFor(bad))
        // A confidence that only looks valid after truncation to Int is ignored too.
        assertEquals(emptyList<Long>(), skewsFor(now / 1000, (1L shl 32) + 2))
        assertEquals(listOf(30L), skewsFor(now / 1000 + 30))
    }

    /** A session whose peer only answers what the test sends: HELLO done, peer nonce zero so we are side 1 and start no reconciliation. */
    private fun rawSession(x: Exchange): Pair<Wired, Session> {
        val link = Wired(); link.ends["x"] = node().exchange to Wired()
        x.connected(link, "x", null)
        x.message(link, "x", Messages.encode(Msg.Hello(ByteArray(8), 65_536, Messages.ROUTE_GATT, 4096, 16_384, emptyList())))
        wire.clear()
        return link to x.sessions.values.single()
    }
    private fun Exchange.offer(link: Wired, ids: List<ByteArray>) { message(link, "x", Messages.encode(Msg.Inventory(ids))); wire.clear() }
    private fun randomIds(n: Int) = List(n) { kotlin.random.Random.nextBytes(32) }
    private fun Session.open() = requests.values.sumOf { it.size }

    @Test fun openWantsStopAtTheCapAndTheSessionKeepsWorking() {
        val engine = MeshEngine()
        val held = author().createPost("持っている", now).event.also { engine.originate(it, now, clock) }
        val x = Exchange(engine, { now }, { clock }, maxOpenWants = 3)
        val (link, s) = rawSession(x)
        x.offer(link, randomIds(5) + bytesOf(held.id))
        assertEquals("exactly the cap is open", 3, s.open())
        assertEquals("peerHas records only what we hold", setOf(held.id), s.peerHas)
        assertEquals(1, x.sessions.size)
        x.offer(link, randomIds(2))
        assertEquals("nothing over the cap is wanted later either", 3, s.open())
        // End to end: a peer holding more than the cap still delivers within the cap, and the session stays up.
        val events = (0 until 5).map { author().createPost("cap $it", now - it * 1000L).event }
        val receiver = node(maxOpenWants = 3); val sender = node()
        events.forEach { sender.engine.originate(it, now, clock) }
        connect(receiver, sender)
        assertTrue("transfers completed", receiver.ids().size >= 3)
        assertEquals(1, receiver.exchange.sessions.size)
        // The rest waits for the next reconciliation.
        receiver.exchange.clear(); sender.exchange.clear()
        connect(receiver, sender)
        assertEquals(events.map { it.id }.toSet(), receiver.ids())
    }

    @Test fun aPeerThatFillsTheCapAndNeverDeliversIsDropped() {
        val x = Exchange(MeshEngine(), { now }, { clock }, maxOpenWants = 3)
        val (link, s) = rawSession(x)
        x.offer(link, randomIds(5))
        assertEquals(3, s.open())
        clock += Exchange.TRANSFER_TIMEOUT_MS / 2
        // More offers keep the link busy but are no progress: nothing is wanted and the clock is not reset.
        x.offer(link, randomIds(5))
        x.dropStale(); wire.clear()
        assertEquals(1, x.sessions.size)
        clock += Exchange.TRANSFER_TIMEOUT_MS / 2 + 1
        x.dropStale(); wire.clear()
        assertTrue(x.sessions.isEmpty())
    }

    @Test fun aRepeatedWantQueuesAnIdOnceAndClosesTheDuplicateRequest() {
        val a = node()
        val events = (0 until Exchange.MAX_OUTSTANDING + 2).map { author().createPost("q $it", now - it * 1000L).event }
        events.forEach { a.engine.originate(it, now, clock) }
        val (link, s) = rawSession(a.exchange)
        a.exchange.message(link, "x", Messages.encode(Msg.Want(1, events.map { bytesOf(it.id) }))); wire.clear()
        // MAX_OUTSTANDING transfers await RESULT; the other two wait in the queue.
        val queued = s.queue.map { it.first }
        assertEquals(2, queued.size)
        a.exchange.message(link, "x", Messages.encode(Msg.Want(2, queued.map(::bytesOf)))); wire.clear()
        assertEquals(queued, s.queue.map { it.first })
        val closed = link.sent.filterIsInstance<Msg.Result>().filter { (it.target as? Msg.Target.Event)?.requestId == 2L }
        assertEquals(queued.toSet(), closed.map { hexOf((it.target as Msg.Target.Event).id) }.toSet())
        assertTrue(closed.all { it.code == Messages.RESULT_UNAVAILABLE && it.reason == Messages.REASON_NONE })
    }

    private fun bytesOf(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun hexOf(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 255) }
}
