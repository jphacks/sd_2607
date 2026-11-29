# もしもの防災 (Mosimo Bosai) iOS

SwiftUI port of the Android app (`apps/android`, 0.2.2 feature set) for iOS 17+, iPhone and iPad.

- `MosimoCore/` — the iOS SDK, a Swift package (the counterpart of `bundle-core` + `mesh-android`; how to embed it:
  [MosimoCore/README.md](MosimoCore/README.md)): the entry point `MeshCoordinator` (single main-actor owner of mesh/relay/disk
  state, created with one `MeshConfig`), `GattLink` (Core Bluetooth), `LanLink` (Network.framework Bonjour `_mosimo._tcp` + TCP),
  relay socket, and the `dev.jisaku.mosimo` protocol (`protocol/mosimo`): canonical CBOR, secp256k1 (libsecp256k1 via
  `swift-secp256k1`), NIP-01 events with the core §7.2 fixed tag order, atproto record/MST/commit, PLC DID, mesh CBOR v1 payload
  (mesh §2), BPv7 bundles, `MeshEngine`, the mesh §5 exchange messages over CBOR sequences with Negentropy reconciliation,
  `attest` chains and revocations, importer ingress (`attest.importer`), relay subscription, PLC directory, encrypted state store,
  `LocalLink` (mesh §4.6: the app holding 127.0.0.1:29584 → 26741 → 23771 runs BLE/LAN for the device; other Mosimo apps exchange with it there).
- `Mosimo/` — the reference app built only on that package: SwiftUI screens, `HazardNotifier` (local notifications), location,
  map, and its `MeshConfig` values (`MosimoApp.swift`).

## Build and test

```sh
mise run test      # MosimoCore unit tests on the Mac (Android/ESP32 fixtures read in place)
mise run generate  # Mosimo.xcodeproj from project.yml (XcodeGen; the project is not committed)
mise run build     # device build (automatic signing, team 356F93V4HL, bundle dev.jisaku.mosimo.dev)
mise run install   # build + install on every paired iPhone/iPad
```

The trust roots ship from `apps/android/mesh-android/src/main/assets/mosimo-public-trust.json` (referenced, not copied); the app
reads them from its bundle and passes them to the SDK in `MeshConfig.trust`.

### Device test loop (DEBUG builds only)

```sh
xcrun devicectl device process launch --console --terminate-existing --device <udid> dev.jisaku.mosimo.dev -- \
  -mosimo.test.relays wss://pds.oriom.dev -mosimo.test.post "テスト"
```

- `--console` streams `[mosimo]`/`[exchange]`/`[ble]`/`[lan]` diagnostics.
- Lab settings (`-mosimo.test.node`/`peer.node`/`links`/`relays`) persist across launches, so a later Android interop test
  sees no peers; the start note shows `ラボ隔離` while they apply. `-- -mosimo.test.reset 1` clears them.
- `-mosimo.test.relays` seeds the relay list of a *fresh* install (keeps test posts off public relays).
- `-mosimo.test.post` publishes one located post at launch.

## iOS-specific behaviour (vs Android)

- **BLE discovery.** iOS cannot advertise 128-bit Service Data (node ID + mesh.adv summary), which Android/ESP32 require before dialing.
  iOS therefore always dials Android/ESP32 (as central), skipping peers whose mesh.adv summary is unchanged since the last sync,
  and advertises its node id as the local name;
  two iOS devices use the normal tie-break on that name. Android → iOS dialing would need Android to read the
  local name (not changed here).
- **Background.** No foreground service: `bluetooth-central`/`bluetooth-peripheral` background modes and
  Core Bluetooth state restoration give best-effort relaying; LAN runs only in the foreground.
  Measured behaviour is in `VERIFICATION.md`.
- **Map.** MapKit with GSI pale tiles (inverted to dark with Core Image, 200 MB URL cache) instead of MapLibre.
- **Storage.** Same format as Android: `mosimo-state.aesgcm` holds only the keys and the database's data key, sealed
  (AES-256-GCM) under a Keychain key (this device only, after first unlock); `mosimo-state.db` (system SQLite) holds the rest
  with every value encrypted. Both files and the SQLite journal are excluded from backups and protected until first unlock;
  details in [MosimoCore/README.md](MosimoCore/README.md#端末内の保存).
