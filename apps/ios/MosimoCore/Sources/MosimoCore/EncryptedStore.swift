import CryptoKit
import Foundation
import SQLite3

/// A stored bundle: its bytes as first saved, plus the small values a checkpoint updates ([ageMillis] nil: age is in [bytes]).
public struct SavedBundle: Sendable {
    public let bytes: [UInt8]
    public let receivedAtMillis: Int64
    public let savedElapsedMillis: Int64?
    public let bootTime: Int64?
    public let ageMillis: Int64?
    init(bytes: [UInt8], receivedAtMillis: Int64, savedElapsedMillis: Int64?, bootTime: Int64?, ageMillis: Int64? = nil) {
        self.bytes = bytes; self.receivedAtMillis = receivedAtMillis; self.savedElapsedMillis = savedElapsedMillis
        self.bootTime = bootTime; self.ageMillis = ageMillis
    }
    /// Same boot (kernel boot time unchanged) and a monotonic clock that only moved forward: exact downtime.
    public func downtime(currentBoot: Int64?, elapsed: Int64) -> Int64? {
        guard let bootTime, bootTime == currentBoot, let saved = savedElapsedMillis, elapsed >= saved else { return nil }
        return elapsed - saved
    }
}

public struct DiskState: Sendable {
    public static let pdsRelay = PublicDownload.pdsRelay
    public static let defaultRelays = [pdsRelay, "wss://relay.damus.io", "wss://nos.lol"]
    public static let maxRelays = 8
    public static let maxBlocked = 1024
    public static let maxRevocations = 4096
    /// PDS §4.2 / §6 and DM §5: PLC genesis control events stay in the mesh; the PDS relay takes posts, deletion
    /// requests, reports and revocation notices; general relays take everything else (DMs, profiles) too.
    public static func relayWants(_ relay: String, _ event: NostrEvent) -> Bool {
        let topic = AtRepository.controlTopic(event)
        if event.kind == AtRepository.controlKind && topic != AtRepository.revocationTopic { return false }
        return relay != pdsRelay || [1, 5, 1984].contains(event.kind) || topic == AtRepository.revocationTopic
    }

    public var keys: SecretKeys
    public var repository = RepositoryState()
    public var bundles: [SavedBundle] = []
    public var relays = defaultRelays
    public var relayAccepted: [String: Set<String>] = [:]
    // Historical matching-genesis observation only; never restores current authority/PDS acceptance.
    public var plcRegistered = false
    public var pdsEndpoint = "https://pds.invalid"
    public var onlineEnabled = true
    /// Import-time importer authorization records by event ID (attest.importer §3).
    public var publicAudit: [String: String] = [:]
    /// Author Nostr public keys whose events are never stored (mesh §10); never peers or links.
    public var blockedPubkeys: [String] = []
    /// Verified revocation notices (attest.revocation §6); never rolled back.
    public var revocations: [Attest.Revocation] = []
    /// Issuer domain → last successful revocation-list fetch (epoch seconds); the UI's "失効情報の確認時点".
    public var revocationChecked: [String: Int64] = [:]

    public init(keys: SecretKeys, pdsEndpoint: String) { self.keys = keys; self.pdsEndpoint = pdsEndpoint }
}

/// What the sealed file holds: the whole state (v1, before the database), or the keys alone (v2): the three secret keys
/// plus the database's 64-byte data key (32 for row encryption, 32 for lookup tags), which exists nowhere else.
enum Sealed {
    case v1(DiskState)
    case v2(SecretKeys, dataKey: [UInt8])
}

private func b64(_ b: [UInt8]) -> Json { .string(Data(b).base64EncodedString()) }
func decodeSealed(_ plain: [UInt8]) throws -> Sealed {
    let n = try Json.parse(plain, maxDepth: 32)
    func secret(_ name: String) throws -> [UInt8] {
        guard let s = n[name]?.string, let d = Data(base64Encoded: s), d.count == 32 else { throw CoreError("Invalid key") }
        return Array(d)
    }
    let keys = try SecretKeys(nostr: secret("nostr"), atproto: secret("atproto"), plc: secret("plc"))
    switch n["v"] {
    case .int(2)?:
        guard let s = n["data"]?.string, let d = Data(base64Encoded: s), d.count == 64 else { throw CoreError("Invalid data key") }
        return .v2(keys, dataKey: Array(d))
    case .int(1)?:
        guard let records = n["records"]?.object, let bundles = n["bundles"]?.array else { throw CoreError("Invalid repository") }
        return .v1(try decodeState(n, keys: keys, records: Dictionary(try records.map { k, v in
            guard let s = v.string else { throw CoreError("Invalid record") }; return (k, s)
        }, uniquingKeysWith: { a, _ in a }), bundles: try bundles.map {
            guard let s = $0["bytes"]?.string, let d = Data(base64Encoded: s), let received = $0["received"]?.int else { throw CoreError("Invalid bundle") }
            return SavedBundle(bytes: Array(d), receivedAtMillis: received, savedElapsedMillis: $0["elapsed"]?.int, bootTime: $0["boot"]?.int)
        }))
    default: throw CoreError("Unknown state version")
    }
}

/// Every bound the loader checks, whichever store the fields came from. [n] holds the fields of [stateFields].
func decodeState(_ n: Json, keys: SecretKeys, records: [String: String], bundles: [SavedBundle]) throws -> DiskState {
    try require(records.count <= 10_000 && bundles.count <= MeshPolicy.maxEntries, "Invalid repository")
    for b in bundles {
        try require((1...MeshPolicy.maxSavedBundleBytes).contains(b.bytes.count) && (b.savedElapsedMillis ?? 0) >= 0 && (b.bootTime ?? 0) >= 0
                    && (b.ageMillis ?? 0) >= 0, "Invalid bundle")
    }
    var state = DiskState(keys: keys, pdsEndpoint: n["pdsEndpoint"]?.string ?? "https://pds.invalid")
    guard let clock = n["clockId"]?.int, (0...1023).contains(clock) else { throw CoreError("Invalid repository") }
    state.repository = RepositoryState(records: records, previousCommit: n["previous"]?.string, lastRevMicros: n["lastRev"]?.int ?? 0, clockId: Int(clock))
    state.bundles = bundles
    guard let accepted = n["accepted"]?.object, accepted.count <= 8 else { throw CoreError("Invalid accepted") }
    state.relayAccepted = Dictionary(try accepted.map { url, ids in
        guard let a = ids.array, a.count <= 128 else { throw CoreError("Invalid accepted") }
        return (url, Set(a.compactMap(\.string)))
    }, uniquingKeysWith: { a, _ in a })
    guard let relays = n["relays"]?.array, relays.count <= DiskState.maxRelays else { throw CoreError("Invalid relays") }
    state.relays = relays.compactMap(\.string)
    state.plcRegistered = n["plcRegistered"]?.bool ?? false
    state.onlineEnabled = n["onlineEnabled"]?.bool ?? true
    state.publicAudit = Dictionary((n["publicAudit"]?.object ?? []).compactMap { id, v in v.string.map { (id, $0) } }, uniquingKeysWith: { a, _ in a })
    // Pre-overhaul DID blocks are dropped: blocking is now by Nostr key (mesh §10).
    state.blockedPubkeys = try (n["blockedPubkeys"]?.array ?? []).map { v in
        guard let s = v.string, (try? unhex(s, 32)) != nil else { throw CoreError("Invalid blocked key") }
        return s
    }
    guard let revocations = (n["revocations"] ?? .array([])).array, revocations.count <= DiskState.maxRevocations else { throw CoreError("Invalid revocations") }
    state.revocations = try revocations.map { r in
        func key(_ name: String) throws -> [UInt8] {
            guard let s = r[name]?.string, s.utf8.count == 64 || s.utf8.count == 66 else { throw CoreError("Invalid revocation key") }
            return try unhex(s)
        }
        guard let issued = r["issuedAt"]?.string.flatMap(Instant.parse), let effective = r["effectiveAt"]?.string.flatMap(Instant.parse),
              let id = r["id"]?.string else { throw CoreError("Invalid revocation") }
        return try Attest.Revocation(id: try unhex(id, 32), issuer: try key("issuer"), subject: try key("subject"), issuedAt: issued, effectiveAt: effective,
                                     pendingActivation: r["pendingActivation"]?.string.flatMap { Data(base64Encoded: $0) }.map(Array.init),
                                     pendingSig: r["pendingSig"]?.string.flatMap { Data(base64Encoded: $0) }.map(Array.init))
    }
    guard let checked = (n["revocationChecked"] ?? .object([])).object, checked.count <= 64 else { throw CoreError("Invalid revocationChecked") }
    state.revocationChecked = Dictionary(try checked.map { domain, at in
        guard domain.utf8.count <= 253, let t = at.int else { throw CoreError("Invalid revocationChecked") }
        return (domain, t)
    }, uniquingKeysWith: { a, _ in a })
    return state
}

/// The small fields of [state] as JSON text by name, in the same shape the v1 file used; "marker" tags a written database.
func stateFields(_ state: DiskState) -> [String: String] {
    let fields: [(String, Json)] = [
        ("marker", .int(1)),
        ("onlineEnabled", .bool(state.onlineEnabled)), ("plcRegistered", .bool(state.plcRegistered)), ("pdsEndpoint", .string(state.pdsEndpoint)),
        ("previous", state.repository.previousCommit.map { .string($0) } ?? .null), ("lastRev", .int(state.repository.lastRevMicros)),
        ("clockId", .int(Int64(state.repository.clockId))),
        ("publicAudit", .object(state.publicAudit.sorted { $0.key < $1.key }.map { ($0.key, .string($0.value)) })),
        ("relays", .array(state.relays.map { .string($0) })),
        ("blockedPubkeys", .array(state.blockedPubkeys.map { .string($0) })),
        ("revocations", .array(state.revocations.map { r in
            var o: [(String, Json)] = [("id", .string(hex(r.id))), ("issuer", .string(hex(r.issuer))), ("subject", .string(hex(r.subject))),
                                       ("issuedAt", .string(r.issuedAt.description)), ("effectiveAt", .string(r.effectiveAt.description))]
            if let a = r.pendingActivation, let sig = r.pendingSig { o += [("pendingActivation", b64(a)), ("pendingSig", b64(sig))] }
            return .object(o)
        })),
        ("revocationChecked", .object(state.revocationChecked.sorted { $0.key < $1.key }.map { ($0.key, .int($0.value)) })),
        ("accepted", .object(state.relayAccepted.sorted { $0.key < $1.key }.map { ($0.key, .array($0.value.sorted().map { .string($0) })) })),
    ]
    return Dictionary(uniqueKeysWithValues: fields.map { ($0.0, $0.1.serialized) })
}

/// Everything but the keys, in the system SQLite with every value encrypted under [dataKey] (kept only in the sealed file):
/// AES-256-GCM per value, random 96-bit nonce, AAD naming table, column and row, so a value moved elsewhere fails to open.
/// Rows found by a secret name (bundle by event ID, record by key) are keyed by an HMAC-SHA-256 tag instead.
/// One [save] is one transaction: a repository head and the post built on it land together or not at all. A bundle row
/// is written once; the clock values of all bundles travel in one encrypted "checkpoint" field, so the number of
/// encryptions per save does not grow with the store. Not thread-safe; the coordinator's main actor only.
final class StateDatabase {
    private static let sealedOverhead = 28 // nonce 12 + tag 16
    private static let checkpoint = "checkpoint", recordsTable = "records", bundlesTable = "bundles"
    private let file: URL
    private let rowKey: SymmetricKey, tagKey: SymmetricKey
    /// Encryptions so far under [rowKey] (a random-nonce GCM key must stay far below 2^32).
    private(set) var encryptions = 0
    // Opened on first use, so constructing the store touches no disk and open failures reach the caller's start-up path.
    private var opened: OpaquePointer?
    // What the last commit (or load) left on disk, as plaintext, so a save writes only what differs.
    private var lastFields = [String: String](), lastRecords = [String: String]()

    init(file: URL, dataKey: [UInt8]) {
        self.file = file
        rowKey = SymmetricKey(data: dataKey[0..<32]); tagKey = SymmetricKey(data: dataKey[32..<64])
    }
    deinit { sqlite3_close(opened) }

    private func seal(_ plain: [UInt8], _ aad: String) throws -> [UInt8] {
        encryptions += 1
        guard let combined = try AES.GCM.seal(plain, using: rowKey, authenticating: Data(aad.utf8)).combined else { throw CoreError("Seal failed") }
        return Array(combined)
    }
    /// A value that does not open is corruption (wrong key, damaged or moved row), never an absent value.
    private func unseal(_ sealed: [UInt8], _ aad: String) throws -> [UInt8] {
        try require(sealed.count >= Self.sealedOverhead, "Truncated row")
        return Array(try AES.GCM.open(AES.GCM.SealedBox(combined: sealed), using: rowKey, authenticating: Data(aad.utf8)))
    }
    private func tag(_ table: String, _ name: String) -> String {
        hex(Array(HMAC<SHA256>.authenticationCode(for: Data("\(table)\0\(name)".utf8), using: tagKey)))
    }

    private var journal: URL { URL(fileURLWithPath: file.path + "-journal") }

    /// Every commit must be on stable storage before [save] returns (the coordinator persists before it sends): a rollback
    /// journal, never WAL, synchronous FULL, and fullfsync, since on Apple platforms fsync alone leaves the data in the
    /// drive's cache; F_FULLFSYNC flushes it. TRUNCATE keeps the journal file between transactions, so the protection class
    /// and backup exclusion set on it below stay.
    private func open() throws -> OpaquePointer {
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        var flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE
        #if os(iOS)
        // Apple's SQLite creates its files with this class, as the sealed file has.
        flags |= SQLITE_OPEN_FILEPROTECTION_COMPLETEUNTILFIRSTUSERAUTHENTICATION
        #endif
        var handle: OpaquePointer?
        guard sqlite3_open_v2(file.path, &handle, flags, nil) == SQLITE_OK, let db = handle else {
            sqlite3_close(handle); throw CoreError("Cannot open the state database")
        }
        opened = db
        do {
            try exec("PRAGMA journal_mode=TRUNCATE"); try exec("PRAGMA synchronous=FULL"); try exec("PRAGMA fullfsync=ON")
            if try pragma("user_version") == "0" {
                try transaction {
                    // Visible: these names, row counts, value sizes and arrival order (seq). Everything else is ciphertext or a tag.
                    try exec("CREATE TABLE fields (name TEXT PRIMARY KEY, value BLOB NOT NULL)")
                    try exec("CREATE TABLE records (tag TEXT PRIMARY KEY, value BLOB NOT NULL)")
                    try exec("CREATE TABLE bundles (seq INTEGER PRIMARY KEY, tag TEXT NOT NULL UNIQUE, bytes BLOB NOT NULL CHECK (length(bytes) BETWEEN "
                             + "\(1 + Self.sealedOverhead) AND \(MeshPolicy.maxSavedBundleBytes + Self.sealedOverhead)))")
                    try exec("PRAGMA user_version=1")
                }
            }
            // A newer app's schema: downgrade is not supported, and guessing would lose data.
            try require(try pragma("user_version") == "1", "Unsupported state database version")
        } catch { sqlite3_close(db); opened = nil; throw error }
        // The open flag is Apple-specific and documented for neither file, so the attributes are also set on both.
        for url in [file, journal] where FileManager.default.fileExists(atPath: url.path) {
            #if os(iOS)
            try? FileManager.default.setAttributes([.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication], ofItemAtPath: url.path)
            #endif
            var values = URLResourceValues(); values.isExcludedFromBackup = true
            var u = url; try? u.setResourceValues(values)
        }
        return db
    }

    private func db() throws -> OpaquePointer { try opened ?? open() }

    private func exec(_ sql: String) throws {
        let db = try db()
        guard sqlite3_exec(db, sql, nil, nil, nil) == SQLITE_OK else { throw CoreError("SQLite: \(String(cString: sqlite3_errmsg(db)))") }
    }

    /// Runs [sql] with text ([String]) or blob ([UInt8] array) parameters, calling [row] for each result row.
    private func run(_ sql: String, _ params: [Any] = [], row: (OpaquePointer) throws -> Void = { _ in }) throws {
        let db = try db()
        var statement: OpaquePointer?
        guard sqlite3_prepare_v2(db, sql, -1, &statement, nil) == SQLITE_OK, let s = statement else {
            throw CoreError("SQLite: \(String(cString: sqlite3_errmsg(db)))")
        }
        defer { sqlite3_finalize(s) }
        let transient = unsafeBitCast(-1, to: sqlite3_destructor_type.self)
        for (i, p) in params.enumerated() {
            let bound = (p as? String).map { sqlite3_bind_text(s, Int32(i + 1), $0, -1, transient) }
                ?? (p as! [UInt8]).withUnsafeBytes { sqlite3_bind_blob(s, Int32(i + 1), $0.baseAddress, Int32($0.count), transient) }
            guard bound == SQLITE_OK else { throw CoreError("SQLite bind failed") }
        }
        while true {
            switch sqlite3_step(s) {
            case SQLITE_DONE: return
            case SQLITE_ROW: try row(s)
            default: throw CoreError("SQLite: \(String(cString: sqlite3_errmsg(db)))")
            }
        }
    }
    private func text(_ s: OpaquePointer, _ i: Int32) -> String { sqlite3_column_text(s, i).map { String(cString: $0) } ?? "" }
    private func blob(_ s: OpaquePointer, _ i: Int32) -> [UInt8] {
        sqlite3_column_blob(s, i).map { Array(UnsafeRawBufferPointer(start: $0, count: Int(sqlite3_column_bytes(s, i)))) } ?? []
    }

    private func transaction(_ body: () throws -> Void) throws {
        try exec("BEGIN IMMEDIATE")
        do { try body(); try exec("COMMIT") } catch { if let opened { sqlite3_exec(opened, "ROLLBACK", nil, nil, nil) }; throw error }
    }

    func hasMarker() throws -> Bool {
        var found = false
        try run("SELECT 1 FROM fields WHERE name = 'marker'") { _ in found = true }
        return found
    }

    /// A connection setting such as `journal_mode` or `synchronous`, as SQLite reports it.
    func pragma(_ name: String) throws -> String {
        var value = ""
        try run("PRAGMA \(name)") { value = text($0, 0) }
        return value
    }

    /// Discards all content (a database left by a lost identity, or before a v1 import).
    func reset() throws {
        sqlite3_close(opened)
        opened = nil
        for suffix in ["", "-journal", "-wal", "-shm"] where FileManager.default.fileExists(atPath: file.path + suffix) {
            try FileManager.default.removeItem(atPath: file.path + suffix)
        }
        lastFields = [:]; lastRecords = [:]
    }

    func load(_ keys: SecretKeys) throws -> DiskState {
        try require(try hasMarker(), "State database has no content")
        var fields = [String: String]()
        try run("SELECT name, value FROM fields") { s in
            let name = text(s, 0)
            fields[name] = String(decoding: try unseal(blob(s, 1), "fields|value|\(name)"), as: UTF8.self)
        }
        var records = [String: String]()
        try run("SELECT tag, value FROM records") { s in
            let tag = text(s, 0)
            let pair = try Json.parse(try unseal(blob(s, 1), "records|value|\(tag)"))
            guard let key = pair[0]?.string, let value = pair[1]?.string, self.tag(Self.recordsTable, key) == tag else {
                throw CoreError("Record row does not match its tag")
            }
            records[key] = value
        }
        let clocks = try Json.parse(fields[Self.checkpoint] ?? { throw CoreError("No checkpoint") }())
        var bundles = [SavedBundle]()
        try run("SELECT tag, bytes FROM bundles ORDER BY seq") { s in
            let tag = text(s, 0)
            guard let clock = clocks[tag]?.array, clock.count == 4 else { throw CoreError("Bundle without checkpoint") }
            func int(_ i: Int) throws -> Int64? {
                if clock[i] == .null { return nil }
                guard let n = clock[i].int else { throw CoreError("Invalid checkpoint") }
                return n
            }
            guard let received = try int(0) else { throw CoreError("Invalid checkpoint") }
            bundles.append(SavedBundle(bytes: try unseal(blob(s, 1), "bundles|bytes|\(tag)"), receivedAtMillis: received, savedElapsedMillis: try int(1),
                                       bootTime: try int(2), ageMillis: try int(3)))
        }
        let node = Json.object(try fields.filter { $0.key != Self.checkpoint }.sorted { $0.key < $1.key }.map { ($0.key, try Json.parse($0.value)) })
        let state = try decodeState(node, keys: keys, records: records, bundles: bundles)
        lastFields = fields; lastRecords = records
        return state
    }

    /// [bundles] by event ID in store order; rows already present stay untouched. Encryptions: one checkpoint, plus one per
    /// changed field, changed record and new bundle.
    func save(_ state: DiskState, _ bundles: [(id: String, bundle: SavedBundle)]) throws {
        let tags = bundles.map { tag(Self.bundlesTable, $0.id) }
        // ponytail: the checkpoint grows with the entry count (a few kB at 128); a much larger cap (phase 2) needs another scheme.
        let checkpoint = Json.object(zip(tags, bundles).map { t, b in
            (t, .array([.int(b.bundle.receivedAtMillis), b.bundle.savedElapsedMillis.map { .int($0) } ?? .null, b.bundle.bootTime.map { .int($0) } ?? .null,
                        b.bundle.ageMillis.map { .int($0) } ?? .null]))
        }).serialized
        var fields = stateFields(state)
        fields[Self.checkpoint] = checkpoint
        let records = state.repository.records
        try transaction {
            for (name, value) in fields where lastFields[name] != value {
                try run("INSERT OR REPLACE INTO fields (name, value) VALUES (?, ?)", [name, try seal(Array(value.utf8), "fields|value|\(name)")])
            }
            // The same dictionary as last time means no record changed (most persists): == returns at once for shared storage.
            if records != lastRecords {
                for key in lastRecords.keys where records[key] == nil { try run("DELETE FROM records WHERE tag = ?", [tag(Self.recordsTable, key)]) }
                for (key, value) in records where lastRecords[key] != value {
                    let t = tag(Self.recordsTable, key)
                    try run("INSERT OR REPLACE INTO records (tag, value) VALUES (?, ?)",
                            [t, try seal(Array(Json.array([.string(key), .string(value)]).serialized.utf8), "records|value|\(t)")])
                }
            }
            var stored = Set<String>()
            try run("SELECT tag FROM bundles") { stored.insert(text($0, 0)) }
            for t in stored.subtracting(tags) { try run("DELETE FROM bundles WHERE tag = ?", [t]) }
            for (t, b) in zip(tags, bundles) where !stored.contains(t) {
                try run("INSERT INTO bundles (tag, bytes) VALUES (?, ?)", [t, try seal(b.bundle.bytes, "bundles|bytes|\(t)")])
            }
        }
        lastFields = fields; lastRecords = records
    }

    /// The start-up table: the state to run with, nil for a fresh identity. Keys live only in the sealed file; the database
    /// marker is written in the same transaction as the first content, so a missing marker means nothing was committed.
    func start(_ sealed: Sealed?) throws -> DiskState? {
        switch sealed {
        // Fresh install, or rows of an identity whose keys are gone: they can never be used again.
        case nil: try reset(); return nil
        // Even with a marker: an earlier import's data key lived only in memory and died before the keys-only rewrite. The
        // v1 file stays untouched and authoritative until that rewrite, and nothing is sent in between, so import it again.
        case .v1(let state)?: try reset(); return state
        // Keys without their database is corruption, never a silent empty store.
        case let .v2(keys, _)?: try require(try hasMarker(), "State database missing"); return try load(keys)
        }
    }
}

/// Keys sealed under the Keychain key (atomic file, keys only from v2) plus [StateDatabase] for everything else.
/// Sealed format as Android: version byte 1, 12-byte nonce, AES-256-GCM ciphertext‖tag, AAD `dev.jisaku.mosimo.state.v1`.
public final class EncryptedStore {
    static let maxDiskBytes = 16_000_000
    private let file: URL
    private let key: () throws -> SymmetricKey
    private let aad = Data("dev.jisaku.mosimo.state.v1".utf8)
    /// AAD before the dev.jisaku.mosimo rename: such state still opens, and the next save re-seals it under [aad].
    private let legacyAad = Data("dev.oriom.mosimo.state.v1".utf8)
    private var database: StateDatabase?
    private var dataKey: [UInt8]?
    /// The sealed file still lacks its final v2 keys-only form; written only after the database has committed.
    private var sealedPending = true

    /// [key] must return the same key every time; a missing key with existing state is corruption, never a silent reset.
    /// The database lives next to [file] (`mosimo-state.aesgcm` → `mosimo-state.db`); nothing is opened before [load].
    public init(file: URL, key: @escaping () throws -> SymmetricKey) { self.file = file; self.key = key }

    public var exists: Bool { FileManager.default.fileExists(atPath: file.path) }

    public func load() throws -> DiskState? {
        var sealed: Sealed?
        if exists {
            let encrypted = try Data(contentsOf: file)
            try require((29...Self.maxDiskBytes).contains(encrypted.count) && encrypted.first == 1, "Corrupt state")
            let box = try AES.GCM.SealedBox(combined: encrypted.dropFirst()), k = try key()
            var plain: Data
            do { plain = try AES.GCM.open(box, using: k, authenticating: aad) }
            catch CryptoKitError.authenticationFailure { plain = try AES.GCM.open(box, using: k, authenticating: legacyAad) }
            defer { plain.resetBytes(in: 0..<plain.count) }
            sealed = try decodeSealed(Array(plain))
        }
        // A fresh install or a v1 import gets a new data key; it reaches disk only in the keys-only rewrite after the first commit.
        let key: [UInt8]
        if case let .v2(_, k)? = sealed { key = k; sealedPending = false } else { key = Secp.randomBytes(64); sealedPending = true }
        let db = StateDatabase(file: file.deletingPathExtension().appendingPathExtension("db"), dataKey: key)
        database = db; dataKey = key
        return try db.start(sealed)
    }

    /// [bundles] by event ID in store order. The database commits first; only then, once, the sealed file becomes keys-only.
    public func save(_ state: DiskState, _ bundles: [(id: String, bundle: SavedBundle)]) throws {
        guard let database else { throw CoreError("load() first") }
        try database.save(state, bundles)
        if sealedPending { try seal(state.keys) }
    }

    private func seal(_ keys: SecretKeys) throws {
        guard let dataKey else { throw CoreError("load() first") }
        let node = Json.object([("v", .int(2)), ("nostr", b64(keys.nostr)), ("atproto", b64(keys.atproto)), ("plc", b64(keys.plc)), ("data", b64(dataKey))])
        var plain = Data(node.serialized.utf8)
        defer { plain.resetBytes(in: 0..<plain.count) }
        guard let sealed = try AES.GCM.seal(plain, using: key(), authenticating: aad).combined else { throw CoreError("Seal failed") }
        let encrypted = Data([1]) + sealed
        try require(encrypted.count <= Self.maxDiskBytes)
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        #if os(iOS)
        try encrypted.write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        #else
        try encrypted.write(to: file, options: .atomic)
        #endif
        var values = URLResourceValues(); values.isExcludedFromBackup = true
        var url = file
        try? url.setResourceValues(values)
        sealedPending = false
    }
}
