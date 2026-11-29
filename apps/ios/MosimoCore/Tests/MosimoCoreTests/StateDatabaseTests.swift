import Foundation
import SQLite3
import XCTest
@testable import MosimoCore

/// The SQLite store and the start-up table, without the Keychain (the sealed file's contents are given directly).
/// The same cases as Android's StateDatabaseTest.
final class StateDatabaseTests: XCTestCase {
    private let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    private var file: URL { dir.appendingPathComponent("state.db") }
    private let keys = SecretKeys.generate()
    private let dataKey = Secp.randomBytes(64)
    private func db(_ key: [UInt8]? = nil, _ f: URL? = nil) -> StateDatabase { StateDatabase(file: f ?? file, dataKey: key ?? dataKey) }
    private var v2: Sealed { .v2(keys, dataKey: dataKey) }
    private func hex64(_ n: Int) -> String { String(format: "%064x", n) }

    override func tearDown() { try? FileManager.default.removeItem(at: dir) }

    private func full(_ head: String = "bafyhead") throws -> DiskState {
        var s = DiskState(keys: keys, pdsEndpoint: "https://pds.example")
        s.repository = RepositoryState(records: ["app.bsky.feed.post/3aaa": "bafyrec1", "app.bsky.feed.post/3aab": "bafyrec2"], previousCommit: head,
                                       lastRevMicros: 1_800_000_000_000_000, clockId: 7)
        s.relays = ["wss://relay.example", "ws://127.0.0.1:7447"]
        s.relayAccepted = ["wss://relay.example": [hex64(1), hex64(2)]]
        s.plcRegistered = true; s.onlineEnabled = false
        s.publicAudit = [hex64(1): "importer receipt"]
        s.blockedPubkeys = [hex64(9)]
        s.revocations = [try Attest.Revocation(id: [UInt8](repeating: 1, count: 32), issuer: [UInt8](repeating: 2, count: 32), subject: [UInt8](repeating: 3, count: 32),
                                               issuedAt: Instant.parse("2026-10-01T00:00:00Z")!, effectiveAt: Instant.parse("2026-10-02T00:00:00Z")!,
                                               pendingActivation: [UInt8](repeating: 4, count: 4), pendingSig: [UInt8](repeating: 5, count: 64))]
        s.revocationChecked = ["issuer.example": 1_800_000_000]
        return s
    }
    /// Distinctive bytes, so the raw-file check can look for them.
    private func bundle(_ n: Int, age: Int64? = 1000) -> SavedBundle {
        SavedBundle(bytes: Array(String(repeating: "bundle-payload-\(n);", count: 12).utf8), receivedAtMillis: 1_800_000_000_000, savedElapsedMillis: 5000,
                    bootTime: 3, ageMillis: age)
    }

    private func assertSame(_ expected: DiskState, _ expectedBundles: [SavedBundle], _ actual: DiskState, line: UInt = #line) {
        XCTAssertEqual(expected.keys.nostr, actual.keys.nostr, line: line)
        XCTAssertEqual(expected.repository, actual.repository, line: line)
        XCTAssertEqual(stateFields(expected), stateFields(actual), line: line)
        XCTAssertEqual(expectedBundles.count, actual.bundles.count, line: line)
        for (e, a) in zip(expectedBundles, actual.bundles) {
            XCTAssertEqual(e.bytes, a.bytes, line: line)
            XCTAssertEqual([e.receivedAtMillis, e.savedElapsedMillis, e.bootTime, e.ageMillis], [a.receivedAtMillis, a.savedElapsedMillis, a.bootTime, a.ageMillis], line: line)
        }
    }
    /// Raw rows of a table, read without the data key (blobs as Base64).
    private func raw(_ sql: String) -> [[String]] {
        var handle: OpaquePointer?, statement: OpaquePointer?
        defer { sqlite3_finalize(statement); sqlite3_close(handle) }
        guard sqlite3_open_v2(file.path, &handle, SQLITE_OPEN_READONLY, nil) == SQLITE_OK, sqlite3_prepare_v2(handle, sql, -1, &statement, nil) == SQLITE_OK else { return [] }
        var rows = [[String]]()
        while sqlite3_step(statement) == SQLITE_ROW {
            rows.append((0..<sqlite3_column_count(statement)).map { i in
                sqlite3_column_type(statement, i) == SQLITE_BLOB
                    ? Data(bytes: sqlite3_column_blob(statement, i), count: Int(sqlite3_column_bytes(statement, i))).base64EncodedString()
                    : String(cString: sqlite3_column_text(statement, i))
            })
        }
        return rows
    }
    private func exec(_ sql: String) {
        var handle: OpaquePointer?
        defer { sqlite3_close(handle) }
        XCTAssertEqual(sqlite3_open_v2(file.path, &handle, SQLITE_OPEN_READWRITE, nil), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(handle, sql, nil, nil, nil), SQLITE_OK)
    }

    func testEveryFieldAndBundleRoundTrips() throws {
        let bundles = [bundle(1), bundle(2, age: nil), bundle(3)]
        let d = db()
        XCTAssertNil(try d.start(nil))
        try d.save(try full(), bundles.enumerated().map { (id: hex64(100 + $0.offset), bundle: $0.element) })
        assertSame(try full(), bundles, try XCTUnwrap(try db().start(v2)))
    }

    func testTheFileHoldsNoIdRecordKeyBundleBytesOrRelay() throws {
        let d = db()
        _ = try d.start(nil)
        try d.save(try full(), [(hex64(100), bundle(1)), (hex64(101), bundle(2))])
        let bytes = try Data(contentsOf: file)
        for (what, needle) in [("event ID", hex64(100)), ("record key", "app.bsky.feed.post/3aaa"), ("bundle bytes", "bundle-payload-1;bundle-payload-1;"),
                               ("relay URL", "wss://relay.example")] {
            XCTAssertNil(bytes.range(of: Data(needle.utf8)), "\(what) found in the database file")
        }
    }

    func testConnectionUsesARollbackJournalSynchronousFullAndFullfsync() throws {
        let d = db()
        _ = try d.start(nil)
        XCTAssertEqual(try d.pragma("journal_mode"), "truncate")
        XCTAssertEqual(try d.pragma("synchronous"), "2") // FULL
        XCTAssertEqual(try d.pragma("fullfsync"), "1")
    }

    func testAMovedCiphertextOrAnotherDataKeyFailsInsteadOfStartingEmpty() throws {
        let d = db()
        _ = try d.start(nil)
        try d.save(try full(), [(hex64(1), bundle(1)), (hex64(2), bundle(2))])
        XCTAssertThrowsError(try db(Secp.randomBytes(64)).start(v2))
        exec("UPDATE bundles SET bytes = (SELECT bytes FROM bundles WHERE seq = 1) WHERE seq = 2")
        XCTAssertThrowsError(try db().start(v2))
    }

    func testStartUpTable() throws {
        // none / none: a fresh install starts empty and has written nothing yet.
        XCTAssertNil(try db().start(nil))
        // v2 / none: keys without their database never start with an empty store.
        XCTAssertThrowsError(try db().start(v2))
        // none / present: rows of an identity whose keys are gone are discarded.
        try db().save(try full(), [(hex64(1), bundle(1))])
        let gone = db()
        XCTAssertNil(try gone.start(nil))
        XCTAssertFalse(try gone.hasMarker())
        // v1 / no marker: the v1 state runs, and the first save writes all of it with the marker.
        let v1 = try decodeSealed(try v1Plain(try full(), [bundle(1, age: nil)]))
        guard case .v1 = v1 else { return XCTFail("not v1") }
        let importing = db()
        let state = try XCTUnwrap(try importing.start(v1))
        XCTAssertFalse(try importing.hasMarker())
        assertSame(try full(), [bundle(1, age: nil)], state)
        try importing.save(state, [(hex64(1), bundle(1))])
        XCTAssertTrue(try importing.hasMarker())
        // v1 / marker: the earlier import's data key is gone with the crash, so v1 is imported again over the database.
        let again = db()
        XCTAssertEqual(try again.start(try decodeSealed(try v1Plain(try full("bafyold"), [])))?.repository.previousCommit, "bafyold")
        XCTAssertFalse(try again.hasMarker())
        try again.save(try full("bafyold"), [])
        // v2 / marker: normal start.
        XCTAssertEqual(try db().start(v2)?.repository.previousCommit, "bafyold")
    }

    func testASecondPersistLeavesStoredBundleRowsUntouched() throws {
        let d = db()
        _ = try d.start(nil)
        try d.save(try full(), [(hex64(1), bundle(1))])
        let before = raw("SELECT seq, tag, bytes FROM bundles")
        // The engine's bytes for a stored bundle may differ later; the row keeps what it was inserted with.
        let later = bundle(7)
        try d.save(try full(), [(hex64(1), SavedBundle(bytes: later.bytes, receivedAtMillis: 42, savedElapsedMillis: 5000, bootTime: 3, ageMillis: 9000)),
                                (hex64(2), bundle(2))])
        XCTAssertEqual(before.first, raw("SELECT seq, tag, bytes FROM bundles").first)
        let loaded = try XCTUnwrap(try db().start(v2)).bundles
        XCTAssertEqual(loaded[0].bytes, bundle(1).bytes)
        XCTAssertEqual([loaded[0].receivedAtMillis, loaded[0].ageMillis], [42, 9000])
        XCTAssertEqual(loaded[1].bytes, bundle(2).bytes)
    }

    func testEncryptionsPerPersistDoNotGrowWithTheStoredBundles() throws {
        func unchangedPersistCost(_ n: Int) throws -> Int {
            let d = db(nil, dir.appendingPathComponent("n\(n).db"))
            _ = try d.start(nil)
            let bundles = (0..<n).map { (id: hex64($0), bundle: bundle($0)) }
            try d.save(try full(), bundles)
            let before = d.encryptions
            try d.save(try full(), bundles.map { ($0.id, SavedBundle(bytes: $0.bundle.bytes, receivedAtMillis: $0.bundle.receivedAtMillis, savedElapsedMillis: 5000,
                                                                     bootTime: 3, ageMillis: 2000)) })
            return d.encryptions - before
        }
        XCTAssertEqual(try unchangedPersistCost(1), 1) // the checkpoint only
        XCTAssertEqual(try unchangedPersistCost(100), 1)
    }

    func testAFailedTransactionLeavesThePreviousHeadAndBundlesTogether() throws {
        let d = db()
        _ = try d.start(nil)
        try d.save(try full("bafyh1"), [(hex64(1), bundle(1))])
        var next = try full("bafyh2")
        next.repository.records["app.bsky.feed.post/3aac"] = "bafyrec3"
        // The head and records are written before the bundles; an empty bundle breaks the CHECK and rolls all of it back.
        XCTAssertThrowsError(try d.save(next, [(hex64(1), bundle(1)), (hex64(2), SavedBundle(bytes: [], receivedAtMillis: 0, savedElapsedMillis: nil, bootTime: nil))]))
        assertSame(try full("bafyh1"), [bundle(1)], try XCTUnwrap(try db().start(v2)))
        // The same instance still writes correctly afterwards.
        try d.save(next, [(hex64(1), bundle(1))])
        XCTAssertEqual(try db().start(v2)?.repository.records.count, 3)
    }

    /// Android's ClockPolicyTest: unchanged bytes plus the separately saved age restore exactly like a checkpoint snapshot.
    func testOriginalBytesWithSavedAgeRestoreExactlyLikeACheckpoint() throws {
        let now: Int64 = 1_792_195_200_000
        let author = try Author(keys: SecretKeys(nostr: key(3), atproto: key(4), plc: key(5)), pdsEndpoint: "https://pds.invalid")
        let original = try MeshEngine().originate(try author.createPost("年齢", nowMillis: now).event, nowMillis: now, elapsedMillis: 0)
        let first = MeshEngine()
        let entry = try XCTUnwrap(try first.accept(original.bytes, nowMillis: now, elapsedMillis: 100))
        let snapshot = try XCTUnwrap(try MeshEngine().restore(try first.checkpoint(entry, nowMillis: now, elapsedMillis: 2100).bytes, receivedAtMillis: now,
                                                              nowMillis: now, elapsedMillis: 5100, downtimeMillis: 3000))
        let separate = try XCTUnwrap(try MeshEngine().restore(entry.bytes, receivedAtMillis: now, nowMillis: now, elapsedMillis: 5100, downtimeMillis: 3000,
                                                              ageMillis: try first.age(entry, elapsedMillis: 2100)))
        XCTAssertEqual(snapshot.bytes, separate.bytes)
        XCTAssertEqual([snapshot.receivedAtMillis, snapshot.receivedElapsedMillis, Int64(snapshot.hop)],
                       [separate.receivedAtMillis, separate.receivedElapsedMillis, Int64(separate.hop)])
        XCTAssertEqual(try MosimoCore.Bundle.unmarshal(separate.bytes).age, 5000)
    }

    /// Today's v1 file body: the keys, the same small fields, records and bundles with their age inside the bytes.
    private func v1Plain(_ state: DiskState, _ bundles: [SavedBundle]) throws -> [UInt8] {
        func b64(_ b: [UInt8]) -> Json { .string(Data(b).base64EncodedString()) }
        var o: [(String, Json)] = [("v", .int(1)), ("nostr", b64(keys.nostr)), ("atproto", b64(keys.atproto)), ("plc", b64(keys.plc))]
        for (name, value) in stateFields(state).sorted(by: { $0.key < $1.key }) where name != "marker" { o.append((name, try Json.parse(value))) }
        o.append(("records", .object(state.repository.records.sorted { $0.key < $1.key }.map { ($0.key, .string($0.value)) })))
        o.append(("bundles", .array(bundles.map {
            .object([("bytes", b64($0.bytes)), ("received", .int($0.receivedAtMillis)), ("elapsed", $0.savedElapsedMillis.map { .int($0) } ?? .null),
                     ("boot", $0.bootTime.map { .int($0) } ?? .null)])
        })))
        return Array(Json.object(o).serialized.utf8)
    }
}
