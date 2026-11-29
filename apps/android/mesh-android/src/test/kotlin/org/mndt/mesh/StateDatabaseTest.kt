package org.mndt.mesh

import android.database.sqlite.SQLiteDatabase
import com.fasterxml.jackson.databind.JsonNode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.mndt.core.Attest
import org.mndt.core.RepositoryState
import org.mndt.core.SecretKeys
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64

/** The SQLite store and the start-up table, without the AndroidKeyStore (the sealed file's contents are given directly). */
@RunWith(RobolectricTestRunner::class)
class StateDatabaseTest {
    @get:Rule val tmp = TemporaryFolder()
    private val file: File by lazy { File(tmp.root, "state.db") }
    private val keys = SecretKeys.generate()
    private val dataKey = ByteArray(64).also(SecureRandom()::nextBytes)
    private fun db(key: ByteArray = dataKey, f: File = file) = StateDatabase(f, key)
    private val v2 get() = Sealed.V2(keys, dataKey)
    private fun hex64(n: Int) = "%064x".format(n)

    private fun full(head: String = "bafyhead") = DiskState(keys,
        RepositoryState(mapOf("app.bsky.feed.post/3aaa" to "bafyrec1", "app.bsky.feed.post/3aab" to "bafyrec2"), head, 1_800_000_000_000_000, 7),
        relays = listOf("wss://relay.example", "ws://127.0.0.1:7447"), relayAccepted = mapOf("wss://relay.example" to setOf(hex64(1), hex64(2))),
        plcRegistered = true, pdsEndpoint = "https://pds.example", onlineEnabled = false, publicAudit = mapOf(hex64(1) to "importer receipt"),
        blockedPubkeys = listOf(hex64(9)), revocations = listOf(Attest.Revocation(ByteArray(32) { 1 }, ByteArray(32) { 2 }, ByteArray(32) { 3 },
            Instant.parse("2026-10-01T00:00:00Z"), Instant.parse("2026-10-02T00:00:00Z"), ByteArray(4) { 4 }, ByteArray(64) { 5 })),
        revocationChecked = mapOf("issuer.example" to 1_800_000_000L))
    /** Distinctive bytes, so the raw-file check can look for them. */
    private fun bundle(n: Int, age: Long? = 1000L) = SavedBundle("bundle-payload-$n;".repeat(12).toByteArray(), 1_800_000_000_000, 5000, 3, age)

    private fun assertSame(expected: DiskState, expectedBundles: List<SavedBundle>, actual: DiskState) {
        assertArrayEquals(expected.keys.nostr, actual.keys.nostr)
        assertEquals(expected.repository, actual.repository)
        assertEquals(stateFields(expected), stateFields(actual))
        assertEquals(expectedBundles.size, actual.bundles.size)
        expectedBundles.zip(actual.bundles).forEach { (e, a) ->
            assertArrayEquals(e.bytes, a.bytes)
            assertEquals(e.copy(bytes = a.bytes), a)
        }
    }
    /** Raw rows of a table, read without the data key. */
    private fun raw(sql: String): List<List<String>> = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { d ->
        d.rawQuery(sql, null).use { c -> buildList { while (c.moveToNext()) add((0 until c.columnCount).map { i -> if (c.getType(i) == 4) Base64.getEncoder().encodeToString(c.getBlob(i)) else c.getString(i) }) } }
    }

    @Test fun everyFieldAndBundleRoundTrips() {
        val bundles = listOf(bundle(1), bundle(2, age = null), bundle(3))
        db().run { assertNull(start(null)); save(full(), bundles.mapIndexed { i, b -> hex64(100 + i) to b }.toMap()) }
        assertSame(full(), bundles, db().start(v2)!!)
    }

    @Test fun theFileHoldsNoIdRecordKeyBundleBytesOrRelay() {
        db().run { start(null); save(full(), mapOf(hex64(100) to bundle(1), hex64(101) to bundle(2))) }
        val bytes = file.readBytes()
        fun absent(what: String, needle: ByteArray) =
            assertFalse("$what found in the database file", (0..bytes.size - needle.size).any { i -> needle.indices.all { bytes[i + it] == needle[it] } })
        absent("event ID", hex64(100).toByteArray())
        absent("record key", "app.bsky.feed.post/3aaa".toByteArray())
        absent("bundle bytes", "bundle-payload-1;bundle-payload-1;".toByteArray())
        absent("relay URL", "wss://relay.example".toByteArray())
        absent("locale table", "android_metadata".toByteArray())
    }

    @Test fun connectionAsksForSynchronousFullAndNoWal() {
        val db = db().apply { start(null) }
        assertEquals("2", db.pragma("synchronous")) // FULL
        // Robolectric's SQLite reports journal_mode=memory whatever is requested, so the DELETE journal itself (and real
        // fsync behaviour) can only be confirmed on a device; here it can only be shown that the journal is not WAL.
        assertNotEquals("wal", db.pragma("journal_mode").lowercase())
    }

    @Test fun aMovedCiphertextOrAnotherDataKeyFailsInsteadOfStartingEmpty() {
        db().run { start(null); save(full(), linkedMapOf(hex64(1) to bundle(1), hex64(2) to bundle(2))) }
        assertThrows(Exception::class.java) { db(ByteArray(64).also(SecureRandom()::nextBytes)).start(v2) }
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("UPDATE bundles SET bytes = (SELECT bytes FROM bundles WHERE seq = 1) WHERE seq = 2")
        }
        assertThrows(Exception::class.java) { db().start(v2) }
    }

    @Test fun startUpTable() {
        // none / none: a fresh install starts empty and has written nothing yet.
        assertNull(db().start(null))
        // v2 / none: keys without their database never start with an empty store.
        assertThrows(IllegalStateException::class.java) { db().start(v2) }
        // none / present: rows of an identity whose keys are gone are discarded.
        db().save(full(), mapOf(hex64(1) to bundle(1)))
        db().run { assertNull(start(null)); assertFalse(hasMarker()) }
        // v1 / no marker: the v1 state runs, and the first save writes all of it with the marker.
        val v1 = decodeSealed(v1Plain(full(), listOf(bundle(1, age = null))))
        assertTrue(v1 is Sealed.V1)
        db().run {
            val state = start(v1)!!
            assertFalse(hasMarker())
            assertSame(full(), listOf(bundle(1, age = null)), state)
            save(state, mapOf(hex64(1) to bundle(1)))
            assertTrue(hasMarker())
        }
        // v1 / marker: the earlier import's data key is gone with the crash, so v1 is imported again over the database.
        db().run {
            assertEquals("bafyold", start(decodeSealed(v1Plain(full("bafyold"), emptyList())))!!.repository.previousCommit)
            assertFalse(hasMarker())
            save(full("bafyold"), emptyMap())
        }
        // v2 / marker: normal start.
        assertEquals("bafyold", db().start(v2)!!.repository.previousCommit)
    }

    @Test fun aSecondPersistLeavesStoredBundleRowsUntouched() {
        val db = db().apply { start(null); save(full(), mapOf(hex64(1) to bundle(1))) }
        val before = raw("SELECT seq, tag, bytes FROM bundles")
        // The engine's bytes for a stored bundle may differ later; the row keeps what it was inserted with.
        db.save(full(), linkedMapOf(hex64(1) to bundle(7).copy(receivedAtMillis = 42, ageMillis = 9000), hex64(2) to bundle(2)))
        assertEquals(before.single(), raw("SELECT seq, tag, bytes FROM bundles").first())
        val loaded = db().start(v2)!!.bundles
        assertArrayEquals(bundle(1).bytes, loaded[0].bytes)
        assertEquals(42L to 9000L, loaded[0].receivedAtMillis to loaded[0].ageMillis)
        assertArrayEquals(bundle(2).bytes, loaded[1].bytes)
    }

    @Test fun encryptionsPerPersistDoNotGrowWithTheStoredBundles() {
        fun unchangedPersistCost(n: Int): Long {
            val db = db(f = File(tmp.root, "n$n.db")).apply { start(null) }
            val bundles = (0 until n).associate { hex64(it) to bundle(it) }
            db.save(full(), bundles)
            val before = db.encryptions
            db.save(full(), bundles.mapValues { (_, b) -> b.copy(ageMillis = 2000) })
            return db.encryptions - before
        }
        assertEquals(1, unchangedPersistCost(1)) // the checkpoint only
        assertEquals(1, unchangedPersistCost(100))
    }

    @Test fun aFailedTransactionLeavesThePreviousHeadAndBundlesTogether() {
        val db = db().apply { start(null); save(full("bafyh1"), mapOf(hex64(1) to bundle(1))) }
        val next = full("bafyh2").let { it.copy(repository = it.repository.copy(records = it.repository.records + ("app.bsky.feed.post/3aac" to "bafyrec3"))) }
        // The head and records are written before the bundles; an empty bundle breaks the CHECK and rolls all of it back.
        assertThrows(Exception::class.java) { db.save(next, linkedMapOf(hex64(1) to bundle(1), hex64(2) to bundle(2).copy(bytes = ByteArray(0)))) }
        assertSame(full("bafyh1"), listOf(bundle(1)), db().start(v2)!!)
        // The same instance still writes correctly afterwards.
        db.save(next, mapOf(hex64(1) to bundle(1)))
        assertEquals(3, db().start(v2)!!.repository.records.size)
    }

    /** Today's v1 file body: the keys, the same small fields, records and bundles with their age inside the bytes. */
    private fun v1Plain(state: DiskState, bundles: List<SavedBundle>): ByteArray {
        val b64 = Base64.getEncoder()
        val node = json.createObjectNode().put("v", 1).put("nostr", b64.encodeToString(keys.nostr))
            .put("atproto", b64.encodeToString(keys.atproto)).put("plc", b64.encodeToString(keys.plc))
        stateFields(state).forEach { (name, value) -> if (name != "marker") node.set<JsonNode>(name, json.readTree(value)) }
        node.putObject("records").also { r -> state.repository.records.forEach { (k, v) -> r.put(k, v) } }
        node.putArray("bundles").also { a -> bundles.forEach {
            a.addObject().put("bytes", b64.encodeToString(it.bytes)).put("received", it.receivedAtMillis)
                .put("elapsed", it.savedElapsedMillis).put("boot", it.bootCount)
        } }
        return json.writeValueAsBytes(node)
    }
}
