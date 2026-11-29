package org.mndt.core

import io.nodle.dtn.bpv7.*
import io.nodle.dtn.bpv7.extensions.*
import java.net.URI

/** Mesh §2.2 / §6 limits plus local storage policy (§11 defaults). */
object MeshPolicy {
    const val DESTINATION = "dtn://mosimo.jisaku.dev/~post"
    /** §6: event payload (the 7-element CBOR array) and whole encoded Bundle. */
    const val MAX_PAYLOAD_BYTES = 32_768
    const val MAX_BUNDLE_BYTES = 65_536
    // Internal snapshots may grow by at most eight bytes as the CBOR Bundle Age integer grows.
    const val MAX_SAVED_BUNDLE_BYTES = MAX_BUNDLE_BYTES + 8
    const val MAX_ENTRIES = 128
    const val MAX_HOPS = 8
    const val MAX_RESIDENCE_MILLIS = 86_400_000L
    const val PER_AUTHOR_PER_MINUTE = 12
}

data class StoredBundle(
    val event: NostrEvent,
    val bytes: ByteArray,
    val hop: Int,
    val receivedAtMillis: Long,
    val receivedElapsedMillis: Long,
) {
    val did: String? by lazy { AtRepository.did(event) }
}

class BlockedAuthor(val id: String) : IllegalArgumentException("blocked author")

enum class ClockConfidence { UNKNOWN, TRUSTED }
enum class DeliveryDeadline { UNKNOWN, WITHIN_DEADLINE, EXPIRED }

/** Call from one serialized coordinator. Links only move bytes; this is the store-carry-forward router. */
class MeshEngine(var clockConfidence: ClockConfidence = ClockConfidence.UNKNOWN) {
    private val stored = linkedMapOf<String, StoredBundle>()
    /** Event IDs already accepted by an online relay; such entries are evicted first once they stop forwarding. */
    var relayed: (String) -> Boolean = { false }
    /** Local retention policy, independent of mesh forwarding eligibility and relay priority. */
    var canEvict: (StoredBundle) -> Boolean = { true }
    /** Author block filter (mesh §10, by Nostr pubkey); refused events are never stored, so they are never advertised or forwarded either. */
    var admit: (NostrEvent) -> Boolean = { true }
    /** Held but no longer offered or forwarded: author-deleted (core §11) or revoked (attest.chain §4.2) events. */
    var suppressed: (NostrEvent) -> Boolean = { false }
    /**
     * priority §2: the effective priority (0..3) of an event, the same whichever link or relay it came from. It orders
     * sending and decides eviction and whether a full store takes a new event at all (priority §2.1, mesh §11).
     */
    var priority: (NostrEvent) -> Int = { 1 }
    /** Higher effective priority first, then newer (mesh §9). */
    private val byPriority = compareByDescending<NostrEvent> { priority(it) }.thenByDescending { it.createdAt }.thenBy { it.id }

    private val rates = mutableMapOf<String, MutableList<Long>>()
    private val sendRates = mutableMapOf<String, MutableList<Long>>()

    fun originate(event: NostrEvent, nowMillis: Long, elapsedMillis: Long): StoredBundle {
        require(event.verify()) { "invalid author signature" }
        val expiry = expiry(event)
        require(deadline(event, nowMillis) != DeliveryDeadline.EXPIRED) { "delivery deadline expired" }
        val lifetime = if (clockConfidence == ClockConfidence.TRUSTED)
            (expiry.toEpochMilli() - nowMillis).coerceIn(1, MeshPolicy.MAX_RESIDENCE_MILLIS)
        else MeshPolicy.MAX_RESIDENCE_MILLIS
        val bundle = PrimaryBlock(
            destination = URI(MeshPolicy.DESTINATION),
            // TODO(undecided): originating node EID; the author key prefix stands in for a node ID.
            source = URI("dtn://n${event.pubkey.take(32)}/post"),
            creationTimestamp = 0,
            // ponytail: 60-bit event-derived sequence; a persistent allocator if bundle-ID collisions matter.
            sequenceNumber = event.id.take(15).toLong(16),
            lifetime = lifetime,
        ).setProcV7Flags(BundleV7Flags.MustNotFragment).makeBundle()
            .addBlock(hopCountBlockData(MeshPolicy.MAX_HOPS, 0).crcType(CRCType.CRC32))
            .addBlock(ageBlock(0).crcType(CRCType.CRC32))
            .addBlock(payloadBlock(EventCodec.encode(event)).crcType(CRCType.CRC32))
        return insert(bundle.cborMarshal(), nowMillis, elapsedMillis, applyRateLimit = false)
            ?: throw IllegalArgumentException("already stored")
    }

    fun accept(bytes: ByteArray, nowMillis: Long, elapsedMillis: Long): StoredBundle? =
        insert(bytes, nowMillis, elapsedMillis, applyRateLimit = true)

    /**
     * Without a monotonic downtime (reboot) the wall-clock gap counts as residence; a clock going backwards counts as zero.
     * [ageMillis] is the age saved separately ([age]) for bytes stored once; null takes the age inside [bytes]
     * (a [checkpoint] snapshot). Both give the same result for the same age.
     */
    fun restore(bytes: ByteArray, receivedAtMillis: Long, nowMillis: Long, elapsedMillis: Long,
                downtimeMillis: Long? = null, ageMillis: Long? = null): StoredBundle? {
        val bundle = parse(bytes, saved = true)
        val age = bundle.getAgeBlockData() ?: error("missing bundle age")
        require(downtimeMillis == null || downtimeMillis >= 0)
        require(ageMillis == null || ageMillis >= 0)
        // ponytail: an untrusted wall clock may under-count reboot downtime; MAX_RESIDENCE still bounds uptime.
        val downtime = downtimeMillis ?: positiveDifference(nowMillis, receivedAtMillis)
        age.age = saturatedAdd(ageMillis ?: age.age, downtime)
        // Expired entries remain available to the relay backlog, but never to mesh forwarding.
        return insert(bundle.cborMarshal(), nowMillis, elapsedMillis, applyRateLimit = false, restoring = true)
    }

    fun entries(): List<StoredBundle> = stored.values.toList()

    fun remove(predicate: (StoredBundle) -> Boolean): Boolean = stored.values.removeIf(predicate)

    /** UNKNOWN without a trusted clock or a signed deadline (online-only events may lack one). */
    fun deadline(event: NostrEvent, nowMillis: Long): DeliveryDeadline {
        val expiry = AtRepository.deliveryExpiresAt(event)
        return if (clockConfidence != ClockConfidence.TRUSTED || expiry == null) DeliveryDeadline.UNKNOWN
        else if (expiry.toEpochMilli() > nowMillis) DeliveryDeadline.WITHIN_DEADLINE else DeliveryDeadline.EXPIRED
    }

    /** Accumulated monotonic age of [entry] now; with its unchanged bytes, what [restore] needs to resume it. */
    fun age(entry: StoredBundle, elapsedMillis: Long): Long = currentAge(entry, elapsedMillis)

    /** Snapshot accumulated monotonic age without modifying the stored original or signed event. */
    fun checkpoint(entry: StoredBundle, nowMillis: Long, elapsedMillis: Long): StoredBundle {
        val bundle = parse(entry.bytes, saved = true)
        bundle.getAgeBlockData()!!.age = currentAge(entry, elapsedMillis)
        val bytes = bundle.cborMarshal().also { require(it.size <= MeshPolicy.MAX_SAVED_BUNDLE_BYTES) }
        return entry.copy(bytes = bytes, receivedAtMillis = nowMillis, receivedElapsedMillis = elapsedMillis)
    }

    /** Forwardable event IDs in send order (mesh §9: effective priority first). */
    fun inventory(nowMillis: Long, elapsedMillis: Long): List<String> =
        stored.values.filter { eligible(it, nowMillis, elapsedMillis) }.map { it.event }.sortedWith(byPriority).map { it.id }

    /** Orders requested IDs for sending; unknown IDs go last and keep their relative order. */
    fun <T> sendOrder(items: List<T>, id: (T) -> String): List<T> {
        val events = items.associateWith { stored[id(it)]?.event }
        return items.sortedWith { a, b ->
            val ea = events[a]; val eb = events[b]
            if (ea == null || eb == null) (ea == null).compareTo(eb == null) else byPriority.compare(ea, eb)
        }
    }

    /** Mesh §5.5 reconciliation set: forwardable events as `(created_at, id)` items. */
    fun candidates(nowMillis: Long, elapsedMillis: Long): List<Negentropy.Item> =
        stored.values.filter { eligible(it, nowMillis, elapsedMillis) }.map { Negentropy.Item(it.event.createdAt, unhex(it.event.id, 32)) }

    /** mesh.adv §2: SHA-256 over the sorted candidate IDs, first 3 bytes. */
    fun summary(nowMillis: Long, elapsedMillis: Long): ByteArray {
        val ids = candidates(nowMillis, elapsedMillis).map { it.id }.sortedWith { a, b -> compareUnsigned(a, b) }
        return sha256(ids.fold(ByteArray(0)) { acc, id -> acc + id }).copyOf(3)
    }

    /** Each retry derives a fresh send view; it never increments the stored hop count. */
    fun forward(id: String, nowMillis: Long, elapsedMillis: Long): ByteArray? {
        val entry = stored[id] ?: return null
        if (!eligible(entry, nowMillis, elapsedMillis)) return null
        val sent = sendRates.getOrPut(entry.event.pubkey) { mutableListOf() }
        sent.removeAll { elapsedMillis - it >= 60_000 || elapsedMillis < it }
        if (sent.size >= 36) return null
        sent.add(elapsedMillis)
        val bundle = parse(entry.bytes, saved = true)
        bundle.canonicalBlocks.removeAll { it.blockType == BlockType.PreviousNodeBlock.code }
        bundle.getHopCountBlockData()!!.count++
        bundle.getAgeBlockData()!!.age = currentAge(entry, elapsedMillis)
        return bundle.cborMarshal().takeIf { it.size <= MeshPolicy.MAX_BUNDLE_BYTES }
    }

    private fun insert(
        bytes: ByteArray,
        nowMillis: Long,
        elapsedMillis: Long,
        applyRateLimit: Boolean,
        restoring: Boolean = false,
    ): StoredBundle? {
        val bundle = parse(bytes, saved = restoring)
        // Library checkValid() uses wall clock and rejects expired bundles. Offline restore
        // needs those for the relay queue, so validate structure separately here.
        bundle.checkValidPrimaryBlock()
        bundle.canonicalBlocks.forEach { bundle.checkValidCanonicalBlock(it) }
        require(bundle.primaryBlock.hasCRC()) { "primary CRC required" }
        require(!bundle.primaryBlock.isFragment() && !bundle.isAdminRecord()) { "unsupported bundle category" }
        require(bundle.canonicalBlocks.count { it.blockType == 1 } == 1) { "one payload required" }
        require(bundle.canonicalBlocks.last().blockType == 1) { "payload must be last" }
        require(bundle.canonicalBlocks.map { it.blockNumber }.distinct().size == bundle.canonicalBlocks.size) { "duplicate block numbers" }
        for (type in listOf(6, 7, 10)) {
            require(bundle.canonicalBlocks.count { it.blockType == type } <= 1) { "duplicate extension" }
        }
        require(bundle.canonicalBlocks.none { it.blockType == 11 || it.blockType == 12 }) { "BPSec not supported by this profile" }
        val hop = bundle.getHopCountBlockData() ?: error("missing hop count")
        val age = bundle.getAgeBlockData() ?: error("missing age")
        val payload = bundle.getPayloadBlockData().buffer
        require(payload.size <= MeshPolicy.MAX_PAYLOAD_BYTES) { "payload size limit" }
        val event = EventCodec.decode(payload)
        require(event.verify()) { "invalid author signature" }
        expiry(event)
        require(bundle.primaryBlock.destination.toString() == MeshPolicy.DESTINATION) { "unknown mesh destination" }
        require(hop.limit in 1..255 && hop.count in 0..minOf(hop.limit, MeshPolicy.MAX_HOPS)) { "hop limit exceeded" }
        require(bundle.primaryBlock.lifetime in 1..MeshPolicy.MAX_RESIDENCE_MILLIS) { "lifetime exceeds local policy" }
        if (!restoring) {
            require(age.age < bundle.primaryBlock.lifetime) { "bundle lifetime expired" }
            require(creationTimeEligible(bundle, nowMillis)) { "bundle expired" }
        }
        // A past signed deadline only stops forwarding (eligible); the event is still kept for gateway export.
        val knownTypes = setOf(1, 6, 7, 10)
        val unknown = bundle.canonicalBlocks.filter { it.blockType !in knownTypes }
        require(unknown.none { it.procV7flags and 0x04 != 0L }) { "unknown block requires bundle deletion" }
        bundle.canonicalBlocks.removeAll { it.blockType !in knownTypes && it.procV7flags and 0x10 != 0L }
        if (stored.containsKey(event.id)) return null
        if (!admit(event)) throw BlockedAuthor(event.id)
        val victim = if (stored.size >= MeshPolicy.MAX_ENTRIES)
            requireNotNull(victim(event, nowMillis, elapsedMillis)) { "storage capacity reached: all entries protected or of higher priority" }
        else null
        if (applyRateLimit) {
            rates.values.forEach { samples -> samples.removeAll { elapsedMillis - it >= 60_000 || elapsedMillis < it } }
            rates.entries.removeAll { it.value.isEmpty() }
            val samples = rates.getOrPut(event.pubkey) { mutableListOf() }
            require(samples.size < MeshPolicy.PER_AUTHOR_PER_MINUTE) { "author rate limit" }
            samples.add(elapsedMillis)
        }
        val entry = StoredBundle(event, bundle.cborMarshal(), hop.count, nowMillis, elapsedMillis)
        if (victim != null) stored.remove(victim)
        stored[event.id] = entry

        return entry
    }

    /**
     * mesh §11: non-forwardable and relay-accepted → non-forwardable → lowest effective priority (oldest received among
     * equals). With only forwardable entries left, an incoming event below all of them is refused instead.
     */
    // ponytail: no per-author fairness; the per-author accept rate is the only flood brake.
    private fun victim(incoming: NostrEvent, nowMillis: Long, elapsedMillis: Long): String? {
        val candidates = stored.values.filter { canEvict(it) }
        val dead = candidates.filterNot { eligible(it, nowMillis, elapsedMillis) }
        (dead.firstOrNull { relayed(it.event.id) } ?: dead.firstOrNull())?.let { return it.event.id }
        val lowest = candidates.minByOrNull { priority(it.event) } ?: return null
        return lowest.event.id.takeIf { priority(lowest.event) <= priority(incoming) }
    }

    private fun eligible(entry: StoredBundle, nowMillis: Long, elapsedMillis: Long): Boolean {
        val bundle = parse(entry.bytes, saved = true)
        val hop = bundle.getHopCountBlockData()!!
        return !suppressed(entry.event) && deadline(entry.event, nowMillis) != DeliveryDeadline.EXPIRED &&
            hop.count < minOf(hop.limit, MeshPolicy.MAX_HOPS) &&
            currentAge(entry, elapsedMillis) < bundle.primaryBlock.lifetime &&
            creationTimeEligible(bundle, nowMillis)
    }

    private fun creationTimeEligible(bundle: Bundle, nowMillis: Long): Boolean =
        clockConfidence != ClockConfidence.TRUSTED || bundle.primaryBlock.creationTimestamp == 0L ||
            !bundle.isExpired(dtnTimeFromUnixMsec(nowMillis))

    private fun currentAge(entry: StoredBundle, elapsedMillis: Long): Long =
        if (elapsedMillis < entry.receivedElapsedMillis) Long.MAX_VALUE else
            saturatedAdd(parse(entry.bytes, saved = true).getAgeBlockData()!!.age, positiveDifference(elapsedMillis, entry.receivedElapsedMillis))

    private fun expiry(event: NostrEvent) = AtRepository.deliveryExpiresAt(event) ?: error("signed delivery deadline required")

    private fun parse(bytes: ByteArray, saved: Boolean = false): Bundle {
        require(bytes.size in 1..if (saved) MeshPolicy.MAX_SAVED_BUNDLE_BYTES else MeshPolicy.MAX_BUNDLE_BYTES) { "bundle size limit" }
        BoundedCbor.check(bytes)
        return cborUnmarshalBundle(bytes)
    }
}

private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
    for (i in 0 until minOf(a.size, b.size)) { val c = (a[i].toInt() and 255).compareTo(b[i].toInt() and 255); if (c != 0) return c }
    return a.size.compareTo(b.size)
}

private fun positiveDifference(now: Long, then: Long): Long =
    if (now <= then) 0 else if (then < 0 && now > Long.MAX_VALUE + then) Long.MAX_VALUE else now - then

private fun saturatedAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

/** Shape preflight before a third-party parser can allocate a claimed byte-string length. */
internal object BoundedCbor {
    fun check(bytes: ByteArray) {
        var at = 0
        var items = 0
        fun argument(ai: Int): Long {
            if (ai < 24) return ai.toLong()
            val width = when (ai) { 24 -> 1; 25 -> 2; 26 -> 4; 27 -> 8; else -> error("invalid CBOR argument") }
            require(at + width <= bytes.size) { "truncated CBOR" }
            var value = 0L
            repeat(width) {
                val next = bytes[at++].toLong() and 255
                require(value <= (Long.MAX_VALUE - next) / 256) { "CBOR integer overflow" }
                value = value * 256 + next
            }
            return value
        }
        fun read(depth: Int) {
            require(depth <= 16 && ++items <= 4096 && at < bytes.size) { "CBOR resource limit" }
            val head = bytes[at++].toInt() and 255
            val major = head ushr 5
            val ai = head and 31
            if (ai == 31) {
                require(major == 4 || major == 5) { "unsupported indefinite CBOR" }
                var count = 0
                while (at < bytes.size && (bytes[at].toInt() and 255) != 255) { read(depth + 1); count++ }
                require(at < bytes.size && (major != 5 || count % 2 == 0)) { "truncated CBOR container" }
                at++
                return
            }
            val count = argument(ai)
            when (major) {
                0, 1 -> Unit
                2, 3 -> {
                    require(count <= bytes.size - at) { "truncated CBOR string" }
                    at += count.toInt()
                }
                4, 5 -> {
                    require(count <= 4096) { "CBOR container limit" }
                    repeat(count.toInt() * if (major == 5) 2 else 1) { read(depth + 1) }
                }
                6 -> error("CBOR tags are not part of the BPv7 envelope")
                7 -> require(ai in 20..22) { "unsupported CBOR simple value" }
            }
        }
        read(0)
        require(at == bytes.size) { "trailing CBOR data" }
    }
}
