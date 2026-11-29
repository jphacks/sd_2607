import MosimoCore
import SwiftUI

@main
struct MosimoApp: App {
    @StateObject private var mesh: MeshCoordinator
    @StateObject private var location = LocationRepository()
    @Environment(\.scenePhase) private var phase

    /// The notification delegate must be set before launch finishes, or a tap that launched the app is lost.
    init() {
        // Created here, not in StateObject's lazy autoclosure: the notifier below observes it at once.
        let mesh = MeshCoordinator.configure(Self.meshConfig)
        _mesh = StateObject(wrappedValue: mesh)
        _ = HazardNotifier.shared
    }

    // TODO(undecided): no production PDS/PLC policy is selected; same values as the Android manifest metadata.
    private static var meshConfig: MeshConfig {
        func resource(_ name: String, _ ext: String) -> String? {
            Bundle.main.url(forResource: name, withExtension: ext).flatMap { try? String(contentsOf: $0, encoding: .utf8) }
        }
        var publicRelay = PublicDownload.pdsRelay
        #if DEBUG
        // A Debug build may point the public information at a local test relay (MOSIMO_TEST_PUBLIC_RELAY).
        if let relay = Bundle.main.object(forInfoDictionaryKey: "MosimoTestPublicRelay") as? String, !relay.isEmpty { publicRelay = relay }
        #endif
        // Debug builds alone also bundle `mosimo-public-trust-test` (project.yml).
        return MeshConfig(pdsEndpoint: "https://pds.oriom.dev", plcDirectory: URL(string: "https://plc.directory")!, allowRegistration: true,
                          trust: resource("mosimo-public-trust", "json"), testTrust: resource("mosimo-public-trust-test", "json"),
                          blockedWords: resource("blocked-words", "b64"), publicRelay: publicRelay,
                          labPostExtensions: { [connectivity(online: $0)] })
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .environmentObject(mesh)
                .environmentObject(location)
                .preferredColorScheme(.dark)
                .onChange(of: phase) { _, p in
                    mesh.setOnlineForeground(p == .active)
                    if p == .active { HazardNotifier.shared.refreshStatus() }
                }
        }
    }
}
