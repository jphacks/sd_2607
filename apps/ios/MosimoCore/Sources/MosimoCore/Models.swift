import Foundation

/// UI snapshots contain public information only, never the private author or key set.
public struct Neighbor: Identifiable, Equatable {
    public let endpoint: String, name: String, status: String
    public var id: String { endpoint }
}

public struct PostView: Identifiable, Equatable {
    public let id: String
    public let pubkey: String
    public let content: String
    public let hop: Int?
    public let relayAccepted: Bool
    public var sourceRelay: String? = nil
    public var volatile = false
    public var deliveryDeadline: DeliveryDeadline = .unknown
    public var acceptedBy: [String] = []
    public var publicAuthorization: String? = nil
    public var did: String? = nil
    /// Nostr created_at (seconds) and decoded known extensions.
    public var createdAt: Int64 = 0
    public var ext = PostExtensions()
    /// attest.chain verification of the sender, nil when the post carries no chain.
    public var chain: PublicIngress.ChainView? = nil
    /// public §8.1: the group of authorized re-posts of one event this post belongs to in this snapshot. The map and the
    /// timeline show only its representative; the detail lists every member by source.
    public var group: RepostGroups.Group? = nil
}

public extension PostView {
    /// hazard §8: the post's own chain, confirmed now against the local roots, ends in `public-information` or in an importer
    /// authorized for its (Bot, type); else a user claim. Checked from the post itself, so mesh, relay and import all agree.
    var officialHazard: Bool { chain.map { $0.confirmedNow && ($0.publicInformation || $0.importAuthorized) } == true }
    /// The post's own chain, confirmed now, ends in an importer authorized for its (Bot, type) (importer §3). Decided from
    /// the post alone, so relay, mesh and import show the same verdict; `publicAuthorization` is only the import-time record.
    var importerAuthorized: Bool { chain.map { $0.confirmedNow && $0.importAuthorized } == true }
}

/// mesh.time §2: an unverified peer clock difference, for diagnostics only.
public struct ClockSkew: Equatable {
    public let peer: String, deltaSeconds: Int64, confidence: Int
}

public struct MeshState: Equatable {
    public var ready = false, running = false
    public var did = "", publicKey = ""
    public var relays: [String] = []
    public var registration = "PLC 未登録"
    public var neighbors: [Neighbor] = []
    public var posts: [PostView] = []
    public var diagnostics: [String] = []
    public var error: String? = nil
    public var lastPublishedId: String? = nil
    public var publishAttempt: Int64 = 0
    public var clockConfidence: ClockConfidence = .unknown
    public var onlineEnabled = false, onlineActive = false
    /// Send status: default network present, relay socket in use, unsent count per relay, seconds until retry.
    public var network = false
    public var sendingRelay: String? = nil
    public var queued: [String: Int] = [:]
    public var retryInSeconds: Int64 = 0
    public var pdsConfigured = true
    public var publicBusy = false
    public var publicStatus = "公的情報: trust config 未読込"
    public var publicResults: [String] = []
    /// Author Nostr public keys hidden from this device (mesh §10).
    public var blockedPubkeys: [String] = []
    /// Display-only filter for posts past their signed delivery deadline; on by default.
    public var hideExpired = true
    /// Last time any post arrived (wall ms) and whether it came online (relay/PDS) rather than over the mesh.
    public var lastReceivedAtMillis: Int64? = nil
    public var lastReceivedOnline = false
    /// Bluetooth radio usable (powered on and authorized); false shows the 「中継が止まっています」 banner.
    public var bluetoothAllowed = true
    /// How many peers took each held event from us this run.
    public var forwardedTo: [String: Int] = [:]
    /// Trusted roots from the local config, held revocations, and the last revocation-list check per issuer domain.
    public var roots: [Attest.Root] = []
    /// Every root in the local config with where it came from (shipped, development-only test, user-added), switched on or off.
    public var trustRoots: [PublicIngress.RootEntry] = []
    public var revocationCount = 0
    public var revocationChecked: [String: Int64] = [:]
    /// Unverified peer clock hints, newest first (mesh.time).
    public var clockSkews: [ClockSkew] = []
    /// Posts reported from this device in this run.
    public var reported: Set<String> = []
}

/// One Bot DID, or one feed and its optional issuer (importer §1.1), selected for ingress, with the types selected for it
/// (BSAF `type:` values, or the feed's types such as JMA titles). [types] is nil when every type of the feed is selected.
public struct TrustSource: Identifiable {
    /// The Bot DID or the feed ID.
    public let name: String, feed: Bool, origin: String?
    public let types: [String]?
    public var id: String { "\(name)|\(origin ?? "")" }
}
