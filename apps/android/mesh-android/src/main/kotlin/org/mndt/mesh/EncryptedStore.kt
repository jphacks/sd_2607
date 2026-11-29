package org.mndt.mesh

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.fasterxml.jackson.databind.JsonNode
import org.mndt.core.Attest
import org.mndt.core.MeshPolicy
import org.mndt.core.RepositoryState
import org.mndt.core.SecretKeys
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A stored bundle: its bytes as first saved, plus the small columns a checkpoint updates ([ageMillis] null: age is in [bytes]). */
internal data class SavedBundle(val bytes: ByteArray, val receivedAtMillis: Long,
    val savedElapsedMillis: Long? = null, val bootCount: Int? = null, val ageMillis: Long? = null) {
    fun downtime(currentBoot: Int?, elapsed: Long): Long? =
        if (bootCount != null && bootCount == currentBoot && savedElapsedMillis != null && elapsed >= savedElapsedMillis)
            elapsed - savedElapsedMillis else null
}
internal data class DiskState(
    val keys: SecretKeys,
    val repository: RepositoryState = RepositoryState(),
    val bundles: List<SavedBundle> = emptyList(),
    val relays: List<String> = DEFAULT_RELAYS,
    val relayAccepted: Map<String, Set<String>> = emptyMap(),
    // Historical matching-genesis observation only; never restores current authority/PDS acceptance.
    val plcRegistered: Boolean = false,
    val pdsEndpoint: String = "https://pds.invalid",
    val onlineEnabled: Boolean = true,
    /** Import-time importer authorization records by event ID (attest.importer §3). */
    val publicAudit: Map<String, String> = emptyMap(),
    /** Author Nostr public keys whose events are never stored (mesh §10); never peers or links. */
    val blockedPubkeys: List<String> = emptyList(),
    /** Verified revocation notices (attest.revocation §6); never rolled back. */
    val revocations: List<Attest.Revocation> = emptyList(),
    /** Issuer domain → last successful revocation-list fetch (epoch seconds); the UI's "失効情報の確認時点". */
    val revocationChecked: Map<String, Long> = emptyMap(),
) {
    companion object {
        const val PDS_RELAY = "wss://pds.oriom.dev"
        val DEFAULT_RELAYS = listOf(PDS_RELAY, "wss://relay.damus.io", "wss://nos.lol")
        const val MAX_RELAYS = 8
        const val MAX_BLOCKED = 1024
        const val MAX_REVOCATIONS = 4096
    }
}

/** Optional field; state files written before blocking existed load as an empty list. */
internal fun readBlockedPubkeys(node: JsonNode?): List<String> = node?.let { list ->
    require(list.isArray && list.size() <= DiskState.MAX_BLOCKED)
    list.map { require(it.isTextual && it.textValue().matches(Regex("[0-9a-f]{64}"))); it.textValue() }
}.orEmpty()

private val hexKey = Regex("(0[23])?[0-9a-f]{64}")
internal fun readRevocations(node: JsonNode?): List<Attest.Revocation> = node?.let { list ->
    require(list.isArray && list.size() <= DiskState.MAX_REVOCATIONS)
    list.map { r ->
        fun key(name: String) = r.path(name).textValue().also { require(it != null && hexKey.matches(it)) }.let { s -> ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }
        val id = r.path("id").textValue().also { require(it != null && it.matches(Regex("[0-9a-f]{64}"))) }
        Attest.Revocation(ByteArray(32) { id.substring(it * 2, it * 2 + 2).toInt(16).toByte() }, key("issuer"), key("subject"),
            Instant.parse(r.path("issuedAt").textValue()), Instant.parse(r.path("effectiveAt").textValue()),
            r.path("pendingActivation").textValue()?.let { Base64.getDecoder().decode(it) },
            r.path("pendingSig").textValue()?.let { Base64.getDecoder().decode(it) })
    }
}.orEmpty()

private val STATE_AAD = "dev.jisaku.mosimo.state.v1".toByteArray()
/** AAD before the dev.jisaku.mosimo rename: such state still opens, and the next save re-seals it under [STATE_AAD]. */
private val LEGACY_STATE_AAD = "dev.oriom.mosimo.state.v1".toByteArray()

/** Opens `1 ‖ nonce(12) ‖ ciphertext‖tag`; only a tag mismatch under the current AAD retries the legacy one. */
internal fun openState(key: SecretKey, encrypted: ByteArray): ByteArray {
    fun open(aad: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted.copyOfRange(1, 13)))
        updateAAD(aad)
        doFinal(encrypted, 13, encrypted.size - 13)
    }
    return try { open(STATE_AAD) } catch (_: BadPaddingException) { open(LEGACY_STATE_AAD) }
}

/**
 * What the sealed file holds: the whole state (v1, before the database), or the keys alone (v2): the three secret keys
 * plus the database's 64-byte data key (32 for row encryption, 32 for lookup tags), which exists nowhere else.
 */
internal sealed interface Sealed {
    class V1(val state: DiskState) : Sealed
    class V2(val keys: SecretKeys, val dataKey: ByteArray) : Sealed
}

private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it.toInt() and 255) }
private val base64 = Base64.getEncoder()

internal fun decodeSealed(plain: ByteArray): Sealed {
    val node = json.readTree(plain)
    require(node.isObject)
    fun secret(name: String) = Base64.getDecoder().decode(node.path(name).textValue()).also { require(it.size == 32) }
    val keys = SecretKeys(secret("nostr"), secret("atproto"), secret("plc"))
    return when (node.path("v").asInt()) {
        2 -> Sealed.V2(keys, Base64.getDecoder().decode(node.path("data").textValue()).also { require(it.size == 64) })
        1 -> {
            val recordsNode = node.path("records")
            require(recordsNode.isObject)
            val bundles = node.path("bundles")
            require(bundles.isArray)
            Sealed.V1(decodeState(node, keys, recordsNode.properties().associate { require(it.value.isTextual); it.key to it.value.textValue() },
                bundles.map { b ->
                    fun opt(name: String) = b[name]?.takeUnless { it.isNull }?.also { require(it.isIntegralNumber && it.canConvertToLong()) }?.longValue()
                    require(b.path("received").isIntegralNumber)
                    SavedBundle(Base64.getDecoder().decode(b.path("bytes").textValue()), b["received"].longValue(), opt("elapsed"),
                        opt("boot")?.also { require(it <= Int.MAX_VALUE) }?.toInt())
                }))
        }
        else -> error("Unknown state version")
    }
}

internal fun encodeSealedKeys(keys: SecretKeys, dataKey: ByteArray): ByteArray = json.writeValueAsBytes(json.createObjectNode().put("v", 2)
    .put("nostr", base64.encodeToString(keys.nostr)).put("atproto", base64.encodeToString(keys.atproto)).put("plc", base64.encodeToString(keys.plc))
    .put("data", base64.encodeToString(dataKey)))

/** Every bound the loader checks, whichever store the fields came from. [node] holds the fields of [stateFields]. */
internal fun decodeState(node: JsonNode, keys: SecretKeys, records: Map<String, String>, bundles: List<SavedBundle>): DiskState {
    require(records.size <= 10_000 && bundles.size <= MeshPolicy.MAX_ENTRIES)
    bundles.forEach { b ->
        require(b.bytes.size in 1..MeshPolicy.MAX_SAVED_BUNDLE_BYTES && (b.savedElapsedMillis ?: 0) >= 0 && (b.bootCount ?: 0) >= 0 && (b.ageMillis ?: 0) >= 0)
    }
    val accepted = node.path("accepted")
    require(accepted.isObject && accepted.size() <= 8)
    val acks = accepted.properties().associate { entry ->
        require(entry.value.isArray && entry.value.size() <= 128)
        entry.key to entry.value.map { require(it.isTextual && it.textValue().matches(Regex("[0-9a-f]{64}"))); it.textValue() }.toSet()
    }
    val relays = node.path("relays")
    require(relays.isArray && relays.size() <= DiskState.MAX_RELAYS)
    val clock = node.path("clockId")
    require(clock.isIntegralNumber && clock.intValue() in 0..1023)
    val checked = node["revocationChecked"]?.let { c ->
        require(c.isObject && c.size() <= 64)
        c.properties().associate { (domain, at) -> require(domain.length <= 253 && at.isIntegralNumber); domain to at.longValue() }
    }.orEmpty()
    return DiskState(keys, RepositoryState(records, node["previous"]?.takeUnless { it.isNull }?.textValue(),
        node.path("lastRev").longValue(), clock.intValue()), bundles, relays.map { it.textValue() }, acks,
        node.path("plcRegistered").asBoolean(false), node.path("pdsEndpoint").asText("https://pds.invalid"),
        node.path("onlineEnabled").asBoolean(true),
        publicAudit = node["publicAudit"]?.let { audit ->
            require(audit.isObject && audit.size() <= 128)
            audit.properties().associate { (id, value) ->
                require(id.matches(Regex("[0-9a-f]{64}")) && value.isTextual && value.textValue().length <= 4096)
                id to value.textValue()
            }
        }.orEmpty(), blockedPubkeys = readBlockedPubkeys(node["blockedPubkeys"]),
        revocations = readRevocations(node["revocations"]), revocationChecked = checked)
}

/** The small fields of [state] as JSON text by name, in the same shape the v1 file used; "marker" tags a written database. */
internal fun stateFields(state: DiskState): Map<String, String> {
    val node = json.createObjectNode().put("marker", 1)
        .put("onlineEnabled", state.onlineEnabled).put("plcRegistered", state.plcRegistered).put("pdsEndpoint", state.pdsEndpoint)
        .put("previous", state.repository.previousCommit).put("lastRev", state.repository.lastRevMicros)
        .put("clockId", state.repository.clockId)
    node.putObject("publicAudit").also { a -> state.publicAudit.forEach { (id, value) -> a.put(id, value) } }
    node.putArray("relays").also { a -> state.relays.forEach(a::add) }
    node.putArray("blockedPubkeys").also { a -> state.blockedPubkeys.forEach(a::add) }
    node.putArray("revocations").also { a -> state.revocations.forEach { r ->
        a.addObject().put("id", hex(r.id)).put("issuer", hex(r.issuer)).put("subject", hex(r.subject))
            .put("issuedAt", r.issuedAt.toString()).put("effectiveAt", r.effectiveAt.toString()).also { o ->
                if (r.needsSubkey) o.put("pendingActivation", base64.encodeToString(r.pendingActivation)).put("pendingSig", base64.encodeToString(r.pendingSig))
            }
    } }
    node.putObject("revocationChecked").also { c -> state.revocationChecked.forEach { (domain, at) -> c.put(domain, at) } }
    node.putObject("accepted").also { a -> state.relayAccepted.forEach { (url, ids) -> a.putArray(url).also { list -> ids.forEach(list::add) } } }
    return node.properties().associate { (name, value) -> name to json.writeValueAsString(value) }
}

/**
 * Everything but the keys, in platform SQLite with every value encrypted under [dataKey] (kept only in the sealed file):
 * AES-256-GCM per value, random 96-bit nonce, AAD naming table, column and row, so a value moved elsewhere fails to open.
 * Rows found by a secret name (bundle by event ID, record by key) are keyed by an HMAC-SHA-256 tag instead.
 * One [save] is one transaction: a repository head and the post built on it land together or not at all. A bundle row
 * is written once; the clock values of all bundles travel in one encrypted "checkpoint" field, so the number of
 * encryptions per save does not grow with the store. Not thread-safe; the coordinator's actor only.
 */
internal class StateDatabase(private val file: File, dataKey: ByteArray) {
    private val rowKey = SecretKeySpec(dataKey, 0, 32, "AES")
    private val tagKey = SecretKeySpec(dataKey, 32, 32, "HmacSHA256")
    private val random = SecureRandom()
    /** Encryptions so far under [rowKey] (a random-nonce GCM key must stay far below 2^32). */
    internal var encryptions = 0L
        private set
    // Opened on first use, so constructing the store touches no disk and open failures reach the caller's start-up path.
    private var opened: SQLiteDatabase? = null
    private val db: SQLiteDatabase get() = opened ?: open().also { opened = it }
    // What the last commit (or load) left on disk, as plaintext, so a save writes only what differs.
    private var lastFields = emptyMap<String, String>()
    private var lastRecords = emptyMap<String, String>()

    private fun seal(plain: ByteArray, aad: String): ByteArray {
        encryptions++
        val nonce = ByteArray(12).also(random::nextBytes)
        return nonce + Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, rowKey, GCMParameterSpec(128, nonce)); updateAAD(aad.toByteArray()); doFinal(plain)
        }
    }
    /** A value that does not open is corruption (wrong key, damaged or moved row), never an absent value. */
    private fun unseal(sealed: ByteArray, aad: String): ByteArray {
        require(sealed.size >= 28) { "Truncated row" }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, rowKey, GCMParameterSpec(128, sealed, 0, 12)); updateAAD(aad.toByteArray()); doFinal(sealed, 12, sealed.size - 12)
        }
    }
    private fun tag(table: String, name: String): String =
        hex(Mac.getInstance("HmacSHA256").run { init(tagKey); doFinal("$table\u0000$name".toByteArray()) })

    /**
     * Every commit must be on stable storage before [save] returns (the coordinator persists before it sends): a rollback
     * journal, never WAL, with synchronous FULL, set explicitly because the platform defaults vary by vendor and version.
     */
    private fun open(): SQLiteDatabase = (if (Build.VERSION.SDK_INT >= 28)
        // NO_LOCALIZED_COLLATORS: otherwise Android adds an android_metadata table holding the device locale in plain text.
        SQLiteDatabase.openDatabase(file, SQLiteDatabase.OpenParams.Builder().addOpenFlags(OPEN_FLAGS)
            .setJournalMode("DELETE").setSynchronousMode("FULL").build())
    // API 26/27 predate compatibility WAL, so the journal is already a rollback journal; only the sync default is overridden.
    else SQLiteDatabase.openDatabase(file.path, null, OPEN_FLAGS).apply { execSQL("PRAGMA synchronous=FULL") }).apply {
        if (version == 0) transaction(this) {
            // Visible: these names, row counts, value sizes and arrival order (seq). Everything else is ciphertext or a tag.
            execSQL("CREATE TABLE fields (name TEXT PRIMARY KEY, value BLOB NOT NULL)")
            execSQL("CREATE TABLE records (tag TEXT PRIMARY KEY, value BLOB NOT NULL)")
            execSQL("CREATE TABLE bundles (seq INTEGER PRIMARY KEY, tag TEXT NOT NULL UNIQUE, " +
                "bytes BLOB NOT NULL CHECK (length(bytes) BETWEEN ${1 + SEALED_OVERHEAD} AND ${MeshPolicy.MAX_SAVED_BUNDLE_BYTES + SEALED_OVERHEAD}))")
            version = 1
        }
        // A newer app's schema: downgrade is not supported, and guessing would lose data.
        check(version == 1) { "Unsupported state database version $version" }
    }

    fun hasMarker(): Boolean = db.rawQuery("SELECT 1 FROM fields WHERE name = 'marker'", null).use { it.moveToFirst() }

    /** A connection setting such as `journal_mode` or `synchronous`, as SQLite reports it. */
    internal fun pragma(name: String): String = db.rawQuery("PRAGMA $name", null).use { it.moveToFirst(); it.getString(0) }

    /** Discards all content (a database left by a lost identity, or before a v1 import). */
    fun reset() {
        opened?.close()
        opened = null
        SQLiteDatabase.deleteDatabase(file)
        lastFields = emptyMap(); lastRecords = emptyMap()
    }

    fun load(keys: SecretKeys): DiskState {
        check(hasMarker()) { "State database has no content" }
        val fields = db.rawQuery("SELECT name, value FROM fields", null).use { c ->
            buildMap { while (c.moveToNext()) { val name = c.getString(0); put(name, String(unseal(c.getBlob(1), "fields|value|$name"))) } }
        }
        val records = db.rawQuery("SELECT tag, value FROM records", null).use { c ->
            buildMap {
                while (c.moveToNext()) {
                    val tag = c.getString(0)
                    val pair = json.readTree(unseal(c.getBlob(1), "records|value|$tag"))
                    val key = pair.path(0).textValue(); val value = pair.path(1).textValue()
                    require(key != null && value != null && tag(RECORDS, key) == tag) { "Record row does not match its tag" }
                    put(key, value)
                }
            }
        }
        val clocks = json.readTree(fields[CHECKPOINT] ?: error("No checkpoint"))
        val bundles = db.rawQuery("SELECT tag, bytes FROM bundles ORDER BY seq", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    val tag = c.getString(0)
                    val clock = clocks.path(tag).also { require(it.isArray && it.size() == 4) { "Bundle without checkpoint" } }
                    fun long(i: Int) = clock[i].takeUnless { it.isNull }?.also { require(it.isIntegralNumber && it.canConvertToLong()) }?.longValue()
                    add(SavedBundle(unseal(c.getBlob(1), "bundles|bytes|$tag"), long(0) ?: error("received"), long(1),
                        long(2)?.also { require(it <= Int.MAX_VALUE) }?.toInt(), long(3)))
                }
            }
        }
        val node = json.createObjectNode().also { n -> fields.forEach { (name, value) -> if (name != CHECKPOINT) n.set<JsonNode>(name, json.readTree(value)) } }
        return decodeState(node, keys, records, bundles).also { lastFields = fields; lastRecords = records }
    }

    /**
     * [bundles] by event ID in store order; rows already present stay untouched. Encryptions: one checkpoint, plus one per
     * changed field, changed record and new bundle.
     */
    fun save(state: DiskState, bundles: Map<String, SavedBundle>) {
        val tags = bundles.keys.associateWith { tag(BUNDLES, it) }
        // ponytail: the checkpoint grows with the entry count (a few kB at 128); a much larger cap (phase 2) needs another scheme.
        val checkpoint = json.writeValueAsString(json.createObjectNode().also { o ->
            bundles.forEach { (id, b) -> o.putArray(tags.getValue(id)).add(b.receivedAtMillis).add(b.savedElapsedMillis).add(b.bootCount).add(b.ageMillis) }
        })
        val fields = stateFields(state) + (CHECKPOINT to checkpoint)
        val records = state.repository.records
        transaction(db) {
            fields.forEach { (name, value) ->
                if (lastFields[name] != value) insertWithOnConflict("fields", null, ContentValues().apply {
                    put("name", name); put("value", seal(value.toByteArray(), "fields|value|$name"))
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            // The same map as last time means no record changed (most persists): skip the walk over up to 10,000 entries.
            if (records !== lastRecords) {
                (lastRecords.keys - records.keys).forEach { delete("records", "tag = ?", arrayOf(tag(RECORDS, it))) }
                records.forEach { (key, value) ->
                    if (lastRecords[key] != value) tag(RECORDS, key).let { t ->
                        insertWithOnConflict("records", null, ContentValues().apply {
                            put("tag", t); put("value", seal(json.writeValueAsBytes(listOf(key, value)), "records|value|$t"))
                        }, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
            }
            val stored = rawQuery("SELECT tag FROM bundles", null).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
            (stored - tags.values.toSet()).forEach { delete("bundles", "tag = ?", arrayOf(it)) }
            bundles.forEach { (id, b) ->
                val t = tags.getValue(id)
                if (t !in stored) insertOrThrow("bundles", null, ContentValues().apply { put("tag", t); put("bytes", seal(b.bytes, "bundles|bytes|$t")) })
            }
        }
        lastFields = fields; lastRecords = records
    }

    private inline fun transaction(db: SQLiteDatabase, block: SQLiteDatabase.() -> Unit) {
        db.beginTransaction()
        try { db.block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    private companion object {
        const val SEALED_OVERHEAD = 28 // nonce 12 + tag 16
        const val OPEN_FLAGS = SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
        const val CHECKPOINT = "checkpoint"
        const val RECORDS = "records"
        const val BUNDLES = "bundles"
    }
}

/**
 * The start-up table: the state to run with, null for a fresh identity. Keys live only in the sealed file; the database
 * marker is written in the same transaction as the first content, so a missing marker means nothing was committed.
 */
internal fun StateDatabase.start(sealed: Sealed?): DiskState? = when (sealed) {
    // Fresh install, or rows of an identity whose keys are gone: they can never be used again.
    null -> { reset(); null }
    // Even with a marker: an earlier import's data key lived only in memory and died before the keys-only rewrite. The
    // v1 file stays untouched and authoritative until that rewrite, and nothing is sent in between, so import it again.
    is Sealed.V1 -> { reset(); sealed.state }
    // Keys without their database is corruption, never a silent empty store.
    is Sealed.V2 -> { check(hasMarker()) { "State database missing" }; load(sealed.keys) }
}

/** Keys sealed under the AndroidKeyStore (AtomicFile, keys only from v2) plus [StateDatabase] for everything else. */
internal class EncryptedStore(context: Context) {
    // Lazy: constructing the store does no I/O; the first load() inside the coordinator's start-up try does.
    private val file by lazy { AtomicFile(File(context.noBackupFilesDir, "mosimo-state.aesgcm")) }
    private val databaseFile by lazy { File(context.noBackupFilesDir, "mosimo-state.db") }
    private var database: StateDatabase? = null
    private var dataKey: ByteArray? = null
    /** The sealed file still lacks its final v2 keys-only form; written only after the database has committed. */
    private var sealedPending = true
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        // A missing key with existing state is corruption, never a silent identity reset.
        check(!file.baseFile.exists()) { "Encryption key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build())
        }.generateKey()
    }
    fun load(): DiskState? {
        val sealed = if (!file.baseFile.exists() && !File(file.baseFile.path + ".bak").exists()) null else {
            val encrypted = file.openRead().use { input ->
                input.readBounded(MAX_DISK_BYTES).also { require(it.size in 29..MAX_DISK_BYTES) }
            }
            require(encrypted[0] == 1.toByte())
            val plain = openState(key(), encrypted)
            try { decodeSealed(plain) } finally { plain.fill(0) }
        }
        // A fresh install or a v1 import gets a new data key; it reaches disk only in the keys-only rewrite after the first commit.
        val key = (sealed as? Sealed.V2)?.dataKey ?: ByteArray(64).also(SecureRandom()::nextBytes)
        val db = StateDatabase(databaseFile, key).also { database = it; dataKey = key }
        sealedPending = sealed !is Sealed.V2
        return db.start(sealed)
    }
    fun save(state: DiskState, bundles: Map<String, SavedBundle>) {
        checkNotNull(database) { "load() first" }.save(state, bundles)
        if (sealedPending) seal(state.keys)
    }
    private fun seal(keys: SecretKeys) {
        val plain = encodeSealedKeys(keys, checkNotNull(dataKey))
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(STATE_AAD)
        val encrypted = try { byteArrayOf(1) + cipher.iv + cipher.doFinal(plain) } finally { plain.fill(0) }
        val output = file.startWrite()
        try { output.write(encrypted); file.finishWrite(output) }
        catch (e: Exception) { file.failWrite(output); throw e }
        sealedPending = false
    }
    companion object {
        private const val MAX_DISK_BYTES = 16_000_000
        private const val ALIAS = "mosimo-state-v1"
    }
}
