package org.mndt.core

import org.junit.Assert.*
import org.junit.Test

/** delete §1-3 and report §1-2. */
class ModerationTest {
    private fun key(n: Int) = ByteArray(32).also { it[31] = n.toByte() }
    private fun author(n: Int) = Author(SecretKeys(key(n), key(n + 1), key(n + 2)), "https://pds.invalid")
    private val now = 1792195200000L

    @Test fun deletionCarriesTheRemovalCommitAndTheNextPostBuildsOnIt() {
        val a = author(3)
        val first = a.createPost("残す", now)
        val target = a.createPost("消す", now + 1, first.repository)
        val del = a.createDeletion(target.event, now + 2000, target.repository)
        assertEquals(listOf("t", "e", "k", "mosimo:commit", "mosimo:base", "mosimo:rkey", "mosimo:exp"), del.event.tags.map { it[0] })
        val parsed = AtRepository.deletion(del.event)!!
        assertEquals(target.event.id, parsed.target)
        assertEquals(target.repository.previousCommit, parsed.change!!.applyFromCommit)
        assertFalse(AtRepository.restore(target.event).path in del.repository.records)
        val commit = CanonicalCbor.decode(parsed.change!!.commitBytes) as Map<*, *>
        assertEquals(CidLink(AtRepository.mstRoot(del.repository.records)), commit["data"])
        val next = a.createPost("次", now + 3000, del.repository)
        assertEquals(cid(parsed.change!!.commitBytes), next.event.tags[3][1])
        assertEquals(del.event, EventCodec.decode(EventCodec.encode(del.event)))
        assertThrows(IllegalArgumentException::class.java) { author(10).createDeletion(target.event, now, RepositoryState()) }
    }

    @Test fun postingContinuesAfterTheLastPostWasDeleted() {
        val a = author(3)
        val only = a.createPost("唯一", now)
        val del = a.createDeletion(only.event, now + 1000, only.repository)
        assertTrue(del.repository.records.isEmpty())
        val next = a.createPost("削除後", now + 2000, del.repository)
        assertEquals(cid(AtRepository.deletion(del.event)!!.change!!.commitBytes), next.event.tags[3][1])
        assertEquals(1, next.repository.records.size)
        // A commit-less repository with records is still refused.
        assertThrows(IllegalArgumentException::class.java) {
            a.createPost("不整合", now + 3000, next.repository.copy(previousCommit = null))
        }
    }

    @Test fun deletionStopsAtOnceAndReportsAtTwoDistinctReporters() {
        val a = author(3); val b = author(10); val c = author(20)
        val post = a.createPost("対象", now)
        val m = Moderation()
        m.absorb(b.signEvent(5, listOf(AtRepository.TOPIC_TAG, listOf("e", post.event.id), listOf("k", "1")), "", now))
        assertFalse("a stranger cannot delete", m.stopped(post.event))
        m.absorb(b.createReport(post.event, "spam", nowMillis = now))
        m.absorb(b.createReport(post.event, "other", nowMillis = now + 1000))
        assertFalse("one reporter counts once", m.stopped(post.event))
        val r3 = c.createReport(post.event, "illegal", "理由", now)
        assertEquals("illegal", AtRepository.report(r3)!!.type)
        m.absorb(r3)
        assertTrue(m.stopped(post.event))
        m.absorb(c.createDeletion(r3, now + 2000, RepositoryState()).event)
        assertFalse("a withdrawn report no longer counts", m.stopped(post.event))
        assertThrows(IllegalArgumentException::class.java) { a.createReport(post.event, "spam", nowMillis = now) }
        assertThrows(IllegalArgumentException::class.java) { b.createReport(post.event, "bogus", nowMillis = now) }
        m.absorb(a.createDeletion(post.event, now + 1000, post.repository).event)
        assertTrue(m.deleted(post.event))
        assertEquals(r3, EventCodec.decode(EventCodec.encode(r3)))
    }

    /** A self-signed immediate notice (attest.revocation §2) in a control event; [valid] false signs it with a wrong key. */
    private fun revocationEvent(carrier: Author, valid: Boolean = true): NostrEvent {
        val issuer = SecretKeys.generate().nostr
        val pub = secp.pubkeyCreate(issuer).copyOfRange(1, 33)
        val body = mapOf("\$type" to Attest.NOTICE, "issuer" to pub, "subject" to pub, "issuedAt" to "2026-10-01T00:00:00Z",
            "effectiveAt" to "2026-10-01T00:00:00Z", "blocks" to emptyList<Any>())
        val sig = secp.signSchnorr(sha256(CanonicalCbor.encode(body)), if (valid) issuer else SecretKeys.generate().nostr, ByteArray(32))
        return carrier.signEvent(AtRepository.CONTROL_KIND, listOf(AtRepository.TOPIC_TAG, listOf("t", AtRepository.REVOCATION_TOPIC),
            listOf(AtRepository.EXT_PREFIX + Attest.REVOCATION, B64.encode(CanonicalCbor.encode(mapOf("notice" to mapOf("body" to body, "sig" to sig)))))), "", now)
    }

    @Test fun reportsNeverStopConfirmedSendersOrRevocationNoticesButAuthorDeletionStillDoes() {
        val a = author(3); val b = author(10); val c = author(20)
        val official = a.createPost("仙台市からのお知らせ", now)
        val ordinary = a.createPost("普通の投稿", now + 1, official.repository)
        val notice = revocationEvent(author(30))
        val forged = revocationEvent(author(30), valid = false)
        val confirmed = PublicIngress.ChainView(Attest.ChainState.VERIFIED, false, Attest.RevocationState.NOT_REVOKED_AS_KNOWN,
            "仙台市", "lg:042021", listOf(Attest.ROLE_IDENTITY), null, "verified")
        var chain: PublicIngress.ChainView? = confirmed
        val m = Moderation(chain = { if (it.id == official.event.id) chain else null })
        for (target in listOf(official.event, ordinary.event, notice, forged)) {
            m.absorb(b.createReport(target, "spam", nowMillis = now)); m.absorb(c.createReport(target, "other", nowMillis = now))
            assertEquals(2, m.reporters(target.id))
        }
        assertFalse("a confirmed sender is not stopped by reports", m.stopped(official.event))
        assertFalse("a revocation notice is not stopped by reports", m.stopped(notice))
        assertTrue("an ordinary post still stops", m.stopped(ordinary.event))
        assertTrue("a notice whose signature fails is no notice", m.stopped(forged))
        // A chain no longer confirmed now (root switched off, expired, revoked, clock unknown) is not exempt.
        chain = confirmed.copy(state = Attest.ChainState.UNVERIFIABLE)
        assertTrue(m.stopped(official.event))
        chain = confirmed
        m.absorb(a.createDeletion(official.event, now + 1000, ordinary.repository).event)
        assertTrue("the author's own deletion still applies", m.stopped(official.event))
    }
}
