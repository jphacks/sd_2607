import Foundation

/// Local notification of important hazard information from other senders (same rules as Android). Decisions only;
/// the app delivers them and keeps the notified ids across restarts.
public enum HazardAlerts {
    /// What a decision needs from a post. [official]: the app's `officialHazard` (chain confirmed now, ending in
    /// public-information or an authorized importer), decided from the post alone. [danger]: the text kind 「［危険］」.
    public struct Candidate: Equatable, Sendable {
        public let id: String, pubkey: String
        /// Nostr created_at, seconds.
        public let createdAt: Int64
        public let official: Bool
        public let danger: Bool
        /// An authorized re-post (importer §3): takes part in folding (public §8.1).
        public let importAuthorized: Bool
        /// The sender's chain is confirmed now (the app's 「発信者確認済み」), whatever its roles.
        public let confirmed: Bool
        /// Distinct endorsers other than the author and this device ([independentEndorsers]).
        public let endorsers: Int
        public let ext: PostExtensions
        public init(id: String, pubkey: String, createdAt: Int64, official: Bool, danger: Bool = false, importAuthorized: Bool = false,
                    confirmed: Bool = false, endorsers: Int = 0, ext: PostExtensions) {
            self.id = id; self.pubkey = pubkey; self.createdAt = createdAt; self.official = official; self.danger = danger
            self.importAuthorized = importAuthorized; self.confirmed = confirmed; self.endorsers = endorsers; self.ext = ext
        }
        var repost: RepostGroups.Post { RepostGroups.Post(id: id, createdAt: createdAt, ext: ext) }
    }

    /// Notification kinds, each with its own switch.
    public enum Genre: String, CaseIterable, Sendable {
        /// Official notices by their type-specific extension: earthquake; weather and cyclone; the rest (tsunami, volcano, none).
        case earthquake, weather, otherOfficial
        /// A user's 「［危険］」 post near here; unverified.
        case nearbyDanger
    }
    public struct Alert: Equatable, Sendable {
        public let post: Candidate
        public let genre: Genre
        /// Recorded as notified without showing (public §8.1): another post of its group was already notified (or comes
        /// first in this batch) with at least its severity.
        public var silent = false
    }

    /// Older official posts are not news: a first sync can bring a long backlog.
    public static let maxAgeSeconds: Int64 = 6 * 3600
    /// A user's danger report is about the moment.
    public static let dangerMaxAgeSeconds: Int64 = 3600
    /// A user's danger report counts when its origin, or the nearest edge of one of its area elements (0 inside), is this close to here.
    public static let dangerNearMeters: Double = 2000
    /// Endorsements (annotation, endorsement relation) from someone other than the author and this device that a danger
    /// report without a confirmed chain needs before it notifies anyone.
    /// ponytail: counts keys, so one person with several keys can endorse their own report; the upgrade path is reputation
    /// from an author's history and linked accounts.
    public static let minEndorsers = 1
    /// The largest declared area (circle radius, or a geohash cell's half-diagonal) that counts for the proximity of a report
    /// without a confirmed chain; a wider claim would reach every device in it. Its origin point counts regardless.
    public static let areaCapMeters: Double = 10_000
    /// Alerts arriving within this time of a notification's first one are folded into it (「ほかN件」).
    public static let batchMillis: Int64 = 30_000

    /// The posts of [posts] to notify now, official Extreme first, other official, then danger reports; newest first within.
    /// All: not ours ([me]), not in [notified], not replaced by a newer post of its series (jma §5.3).
    /// Silent (public §8.1): an authorized re-post whose group already has a notified post at least as severe; posts of one
    /// group due together are taken in representative order, so only the first of them (or a more severe one) is shown.
    /// Official (genres A–C): `Actual`, no all-clear, at most [maxAgeSeconds] old; then, with [here] inside its area,
    /// `Extreme`/`Severe`/`Moderate`; outside, never; with no area, [here] unknown or the containment unknown (geo §4.2),
    /// `Extreme` only.
    /// Danger (genre D): not official, at most [dangerMaxAgeSeconds] old, [here] known and [near] it. Without a confirmed chain
    /// it also needs [minEndorsers] endorsers, and only areas up to [areaCapMeters] count; it notifies once they arrive.
    public static func due(_ posts: [Candidate], me: String?, here: GeoPoint?, nowSeconds: Int64, notified: Set<String>) -> [Alert] {
        let fresh = posts.compactMap { p -> Alert? in
            guard !notified.contains(p.id), p.pubkey != me else { return nil }
            if p.official, let h = p.ext.hazard {
                guard h.status == "Actual", !h.allClear, p.createdAt >= nowSeconds - maxAgeSeconds else { return nil }
                switch here.flatMap({ contains(p.ext.areas, $0) }) {
                case true?: guard ["Extreme", "Severe", "Moderate"].contains(h.severity) else { return nil }
                case false?: return nil
                case nil: guard h.severity == "Extreme" else { return nil }
                }
                return Alert(post: p, genre: genre(h))
            }
            guard !p.official, p.danger, p.createdAt >= nowSeconds - dangerMaxAgeSeconds, let here, p.confirmed || p.endorsers >= minEndorsers,
                  near(p.ext, here, anyArea: p.confirmed) else { return nil }
            return Alert(post: p, genre: .nearbyDanger)
        }
        guard !fresh.isEmpty else { return [] }
        // The replacement looks at every official post, already notified or not, as the map does.
        let replaced = JmaDisplay.superseded(posts.compactMap { p in p.official ? p.ext.jma.map { (p.id, $0) } : nil })
        let reposts = posts.filter { $0.importAuthorized }.map(\.repost)
        var groupOf = [String: Int](), severities = [Int: [Int]]()
        for (i, g) in RepostGroups.groups(reposts).enumerated() { for id in g.members { groupOf[id] = i } }
        for p in posts where notified.contains(p.id) { if let g = groupOf[p.id] { severities[g, default: []].append(RepostGroups.severity(p.ext.hazard?.severity)) } }
        var silent = Set<String>()
        let kept = fresh.filter { !replaced.contains($0.post.id) }
        for x in RepostGroups.representativeOrder(kept.map(\.post.repost)) {
            guard let g = groupOf[x.id] else { continue }
            let s = RepostGroups.severity(x.ext.hazard?.severity)
            if severities[g, default: []].contains(where: { $0 >= s }) { silent.insert(x.id) } else { severities[g, default: []].append(s) }
        }
        func rank(_ a: Alert) -> Int { a.genre == .nearbyDanger ? 2 : a.post.ext.hazard?.severity == "Extreme" ? 0 : 1 }
        return kept.map { a in var a = a; a.silent = silent.contains(a.post.id); return a }.sorted { a, b in
            rank(a) != rank(b) ? rank(a) < rank(b) : a.post.createdAt > b.post.createdAt
        }
    }

    public enum Permission: Sendable { case granted, refused, unknown }
    /// Which [alerts] to show and which to record as notified. A switched-off genre, or a refused permission, records
    /// without showing, so a later opt-in does not ring for all of them at once; while the permission is still unknown,
    /// alerts of switched-on genres are left for later. A silent alert is recorded and never shown.
    public static func split(_ alerts: [Alert], on: Set<Genre>, permission: Permission) -> (show: [Alert], record: [Alert]) {
        let show = permission == .granted ? alerts.filter { on.contains($0.genre) && !$0.silent } : []
        return (show, alerts.filter { $0.silent || !on.contains($0.genre) || permission != .unknown })
    }

    static func genre(_ h: Hazard) -> Genre {
        switch h.kind {
        case .earthquake?: return .earthquake
        case .weather?, .cyclone?: return .weather
        case .tsunami?, .volcano?, nil: return .otherOfficial
        }
    }

    /// Within [dangerNearMeters] of [here]: the origin, or the nearest edge of an area element (0 inside), as on Android.
    /// Unless [anyArea], only elements up to [areaCapMeters] count.
    static func near(_ ext: PostExtensions, _ here: GeoPoint, anyArea: Bool = true) -> Bool {
        if let o = ext.origin, distanceMeters(GeoPoint(lat: Double(o.lat) / 1e6, lng: Double(o.lon) / 1e6), here) <= dangerNearMeters { return true }
        return regionsDistanceMeters(anyArea ? ext.regions : ext.regions.filter(small), here).map { $0 <= dangerNearMeters } ?? false
    }

    /// Meters from [p] to the nearest edge of an area union, 0 inside; nil when no element is readable. A geohash cell is measured
    /// to its nearest point by clamping (fine for the small cells and short distances this is used for).
    static func regionsDistanceMeters(_ regions: [Region], _ p: GeoPoint) -> Double? {
        regions.compactMap { r -> Double? in
            switch r {
            case let .geohash(h):
                return geohashBounds(h).map { b in distanceMeters(GeoPoint(lat: min(max(p.lat, b.0), b.2), lng: min(max(p.lng, b.1), b.3)), p) }
            case let .circle(lat, lon, radius):
                return max(distanceMeters(GeoPoint(lat: Double(lat) / 1e6, lng: Double(lon) / 1e6), p) - Double(radius) / 1000, 0)
            }
        }.min()
    }

    /// A circle of radius at most [areaCapMeters], or a geohash cell whose half-diagonal is at most that.
    static func small(_ region: Region) -> Bool {
        switch region {
        case let .circle(_, _, r): return Double(r) / 1000 <= areaCapMeters
        case let .geohash(h): return geohashBounds(h).map { distanceMeters(GeoPoint(lat: $0.0, lng: $0.1), GeoPoint(lat: $0.2, lng: $0.3)) / 2 <= areaCapMeters } ?? false
        }
    }

    /// Distinct endorsers (DID, else key) among a post's endorsement annotations, leaving out its author (by key or DID) and
    /// this device ([me], a Nostr key).
    public static func independentEndorsers(_ endorsements: [(pubkey: String, did: String?)], author: String, authorDid: String?, me: String?) -> Int {
        Set(endorsements.filter { $0.pubkey != author && $0.pubkey != me && ($0.did == nil || $0.did != authorDid) }.map { $0.did ?? $0.pubkey }).count
    }

    /// geo §4.2 over the union of [areas]: true inside a readable element; false only when every element was read and none
    /// contains [p]; nil (unknown) otherwise, including a post with no area.
    public static func contains(_ areas: [Area], _ p: GeoPoint) -> Bool? {
        let regions = areas.flatMap(\.regions)
        if regions.contains(where: { contains($0, p) }) { return true }
        return regions.isEmpty || areas.contains { !$0.complete } ? nil : false
    }

    public static func contains(_ region: Region, _ p: GeoPoint) -> Bool {
        switch region {
        case let .circle(lat, lon, r):
            return distanceMeters(GeoPoint(lat: Double(lat) / 1e6, lng: Double(lon) / 1e6), p) <= Double(r) / 1000
        case let .geohash(h):
            guard let (s, w, n, e) = geohashBounds(h) else { return false }
            return (s...n).contains(p.lat) && (w...e).contains(p.lng)
        }
    }

    /// Great-circle distance on the mean Earth radius.
    static func distanceMeters(_ a: GeoPoint, _ b: GeoPoint) -> Double {
        let rad = Double.pi / 180
        let dLat = (b.lat - a.lat) * rad, dLng = (b.lng - a.lng) * rad
        let h = pow(sin(dLat / 2), 2) + cos(a.lat * rad) * cos(b.lat * rad) * pow(sin(dLng / 2), 2)
        return 2 * 6_371_008.8 * asin(min(1, sqrt(h)))
    }

    /// One shown notification and the alerts folded into it.
    public struct Batch: Equatable, Sendable {
        /// Notification identifier: re-adding it replaces the shown notification.
        public let id: String
        public let startedAtMillis: Int64
        /// The post the notification names and opens.
        public let primary: String
        public let count: Int
        public var others: Int { count - 1 }
    }

    /// Folds [ids] (non-empty, in `due` order) into [current] while it is under [batchMillis] old, else starts a new one.
    public static func fold(_ current: Batch?, _ ids: [String], nowMillis: Int64) -> Batch {
        if let c = current, nowMillis - c.startedAtMillis < batchMillis {
            return Batch(id: c.id, startedAtMillis: c.startedAtMillis, primary: c.primary, count: c.count + ids.count)
        }
        return Batch(id: ids[0], startedAtMillis: nowMillis, primary: ids[0], count: ids.count)
    }

    /// Notified ids (to created_at) still young enough to come up again; older ones can never be due ([maxAgeSeconds] is the longest).
    public static func prune(_ notified: [String: Int64], nowSeconds: Int64) -> [String: Int64] {
        notified.filter { $0.value >= nowSeconds - maxAgeSeconds }
    }

    /// The first [lines] non-blank lines of [text], trimmed.
    public static func excerpt(_ text: String, lines: Int = 3) -> String {
        text.split(whereSeparator: \.isNewline).map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
            .prefix(lines).joined(separator: "\n")
    }
}
