package org.mndt.core

/**
 * Node-side bookkeeping for deletion requests (`dev.jisaku.mosimo.delete`) and reports (`dev.jisaku.mosimo.report`).
 * A target stops being shown and forwarded once its author asked for deletion, or once [threshold] distinct
 * reporters reported it, unless it is [exempt] from reports. The requests themselves are ordinary events and keep
 * travelling. [chain] is the node's attest.chain verdict for an event (null without a chain). Not thread-safe.
 */
class Moderation(val threshold: Int = 2, private val chain: (NostrEvent) -> PublicIngress.ChainView? = { null }) {
    /** Target event ID → pubkeys that asked for its deletion (applied only when the target's author asked). */
    private val deletions = LinkedHashMap<String, MutableSet<String>>()
    /** Target event ID → report event ID → reporter pubkey. */
    private val reports = LinkedHashMap<String, MutableMap<String, String>>()
    /** Reports withdrawn by their own author (delete §5), as report ID + reporter. */
    private val withdrawn = hashSetOf<String>()
    /** Control event ID → whether it is a valid revocation notice. */
    private val notices = LinkedHashMap<String, Boolean>()

    /** Records a deletion request or report; returns the target it concerns, null for other events. */
    fun absorb(event: NostrEvent): String? {
        AtRepository.deletion(event)?.let { d ->
            deletions.getOrPut(d.target) { mutableSetOf() } += event.pubkey
            if (d.kind == 1984) withdrawn += d.target + event.pubkey
            trim()
            return d.target
        }
        val r = AtRepository.report(event)?.takeIf { it.author != event.pubkey } ?: return null
        reports.getOrPut(r.target) { mutableMapOf() }[event.id] = event.pubkey
        trim()
        return r.target
    }

    /** The target's author asked for its deletion. */
    fun deleted(event: NostrEvent): Boolean = deletions[event.id]?.contains(event.pubkey) == true

    /** Distinct reporters of [id] (the target's author never counts; withdrawn reports do not count). */
    fun reporters(id: String, author: String? = null): Int =
        reports[id].orEmpty().filter { (report, reporter) -> report + reporter !in withdrawn }.values.toSet().minus(setOfNotNull(author)).size

    /**
     * Shown and forwarded no more: deleted by its author, or reported by at least [threshold] reporters and not [exempt].
     * Nothing here keeps a reported ID from being requested: an official post must not be suppressible before it
     * arrives, so the node fetches it and decides here; a non-exempt one is then refused like a blocked author's.
     */
    fun stopped(event: NostrEvent): Boolean = deleted(event) || reporters(event.id, event.pubkey) >= threshold && !exempt(event)

    /**
     * report §2 lets a node change the threshold for particular targets. Reports never stop a key-revocation notice
     * (attest.revocation §5, with valid inner signatures) or an event whose chain to an enabled root is confirmed now
     * (what the app shows as a confirmed sender): two throwaway keys must not silence either. Author deletion still applies.
     */
    fun exempt(event: NostrEvent): Boolean = revocationNotice(event) || chain(event)?.confirmedNow == true

    /** Signature checks depend on the event alone, so the verdict is memoized; [stopped] runs on every UI refresh. */
    private fun revocationNotice(event: NostrEvent): Boolean = event.kind == AtRepository.CONTROL_KIND &&
        notices.getOrPut(event.id) { runCatching { Attest.revocationOf(event) }.getOrNull() != null }.also { trim() }

    private fun trim() {
        while (deletions.size > MAX_TARGETS) deletions.remove(deletions.keys.first())
        while (reports.size > MAX_TARGETS) reports.remove(reports.keys.first())
        while (notices.size > MAX_TARGETS) notices.remove(notices.keys.first())
    }

    companion object {
        val REPORT_TYPES = setOf("nudity", "malware", "profanity", "illegal", "spam", "impersonation", "other")
        const val MAX_TARGETS = 4096
    }
}
