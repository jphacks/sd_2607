# Mosimo iOS SDK（MosimoCore）

既存の iOS アプリに組み込み、[Mosimo プロトコル](../../../protocol/README.md)のノードとして動かすための Swift パッケージである。端末は Bluetooth LE と同じ LAN 上の端末を探し、署名付きの投稿を交換し、預かった投稿を次に会った端末へ渡す（store-carry-forward）。インターネットにつながったときは、預かった投稿を Nostr リレーへ搬出する。

このディレクトリの一つのパッケージで SDK を構成する。参照アプリ「もしもの防災」（`apps/ios/Mosimo`）は、このパッケージと自前の画面だけでできている。Android 版は [`apps/android/mesh-android`](../../android/mesh-android/README.md) である。

## SDK であるもの・ないもの

SDK が行うこと:

- 端末ごとの鍵（Nostr・atproto・PLC の 3 鍵）と DID を初回起動時に生成し、暗号化して保存する。
- 投稿への署名と、メッシュへの発信。
- Bluetooth LE（GATT）と LAN による近隣端末の発見・交換・中継（[mesh](../../../protocol/mosimo/mesh/README.md)）。
- Core Bluetooth の状態復元によるバックグラウンドでの中継の再開（[既知の制限](#既知の制限)）。
- オンライン時のリレーへの搬出と、公的情報の取り込み、署名チェーン（[attest.chain](../../../protocol/mosimo/attest/chain/README.md)）の検証。
- 削除要求（[delete](../../../protocol/mosimo/delete/README.md)）・報告（[report](../../../protocol/mosimo/report/README.md)）・作者のブロックの反映。

SDK が行わないこと:

- 画面。タイムライン・投稿欄・地図・設定画面はホストアプリが作る。SDK は状態を `@Published` の `MeshState` で公開するだけである。
- 実行時の権限要求のうち、位置情報と通知。Bluetooth の許可ダイアログは、SDK が無線を開始したときに OS が出す。
- 位置情報の取得。投稿に位置を付けるかどうか、どの位置を付けるかはホストアプリが決め、拡張として渡す。
- 通知の表示。災害情報を通知するかどうか、どう通知するかはホストアプリが決める。判定の規則（`HazardAlerts`）は SDK にあり、参照アプリの `HazardNotifier` が `state` を観察して使っている。
- 表示名や身元の保証。投稿者が自治体などであることは署名チェーンでしか確認できない。チェーンの検証結果は `PostView.chain` に入る。
- 投稿（kind 1）以外の任意の kind の発信。Android 版の `publishEvent`・`sharedSecret` に当たる API は、iOS 版にはまだない。

## 中身

| 型 | 内容 |
|---|---|
| `MeshCoordinator` | 入口。プロセスに一つだけで、メッシュ・リレー・保存の状態を main actor 上で持つ。 |
| `MeshConfig` | ホストアプリが起動時に一度だけ渡す設定（[設定](#設定)）。 |
| `MeshState`・`PostView`・`Neighbor` | 画面向けの状態。公開情報だけで、秘密鍵は含まない。 |
| `Extensions`・`Origin` など | 既知の拡張の読み書き（[geo](../../../protocol/mosimo/geo/README.md) の発信地点など）。 |
| `HazardAlerts` | 災害情報を通知するかどうかの判定（通知そのものはホストアプリ）。 |
| 内部 | BLE（`GattLink`）・LAN（`LanLink`）・同一端末内（`LocalLink`）のリンク、交換手順（`Exchange`）、BPv7 Bundle への格納と保存・配送の方針（`MeshEngine`）、集合照合（`Negentropy`）、Nostr イベントと署名、atproto リポジトリと PLC 操作、署名チェーンと失効、公的情報の取り込み、削除要求と報告、正準 CBOR、暗号化ストア、リレー接続。 |

依存は [swift-secp256k1](https://github.com/21-DOT-DEV/swift-secp256k1)（0.24.0 に固定）だけである。

## 組み込み方

Swift Package Registry や Git の URL では公開していない（リポジトリの直下に `Package.swift` がないため）。ホストアプリからローカルのパスで取り込む。

- Xcode: File > Add Package Dependencies… > Add Local… で `apps/ios/MosimoCore` を選び、ライブラリ `MosimoCore` をアプリのターゲットに加える。
- XcodeGen: 参照アプリの `apps/ios/project.yml` と同じく `packages` にパスで書く。

```yaml
packages:
  MosimoCore:
    path: MosimoCore
targets:
  MyApp:
    dependencies:
      - package: MosimoCore
```

対応 OS は iOS 17 以上である（Mac でのテスト用に macOS 14 以上でもビルドできる）。

## 最小のコード

以下は参照アプリの `MosimoApp.swift`（`configure`）、`RootView.swift`（`start`）、`MapScreen.swift`（`publish`）の呼び出しから取った。このままコンパイルできることを確認してある。

```swift
import MosimoCore
import SwiftUI

@main
struct MyApp: App {
    @StateObject private var mesh: MeshCoordinator

    init() {
        // 起動のたびに一度だけ作る（Core Bluetooth によるバックグラウンド再起動でも init は呼ばれる）。
        let mesh = MeshCoordinator.configure(MeshConfig(pdsEndpoint: "https://pds.example.org", plcDirectory: URL(string: "https://plc.directory")!,
                                                        allowRegistration: false, trust: nil))
        _mesh = StateObject(wrappedValue: mesh)
    }

    var body: some Scene {
        WindowGroup { ContentView().environmentObject(mesh) }
    }
}

struct ContentView: View {
    @EnvironmentObject private var mesh: MeshCoordinator
    @Environment(\.scenePhase) private var phase

    var body: some View {
        VStack {
            Text(mesh.state.running ? "近くの端末 \(mesh.state.neighbors.count) 台" : "停止中")
            Button("投稿") {
                mesh.publish("避難所に到着しました", extensions: [Extensions.origin(Origin(lat: 35_681_236, lon: 139_767_125))])
            }
        }
        // 初回は Bluetooth の許可ダイアログが出る。利用者が止めていなければ毎回再開する。
        .task { if mesh.relayEnabled { mesh.start() } }
        .onChange(of: phase) { _, p in mesh.setOnlineForeground(p == .active) }
    }
}
```

- `configure` は `StateObject` の初期値の中ではなく、`init` の中で直接呼ぶ。`StateObject(wrappedValue:)` の初期値は遅れて評価されるため、`init` の中で `MeshCoordinator.shared` を読むものがあると、まだ作られていない。
- Bluetooth が許可済みで、利用者がメッシュを止めていなければ、`configure` の時点で SDK が自分で `start()` する。画面を出さないバックグラウンド再起動でも中継を続けるためである。
- `state` は `MeshState` で、`ready`（鍵の準備ができた）、`running`（メッシュ稼働中）、`neighbors`（近くの端末）、`posts`（表示用の投稿）、`error`（利用者に見せるべきエラー。`clearError()` で消す）などを持つ。秒単位で作り直されるので、変化だけを見たい場合は `$state` に `removeDuplicates` を掛ける（参照アプリの `HazardNotifier.swift`）。
- `publish(text, extensions:, deliveryExpiresAtSeconds:)` の配送期限は、省略すると 24 時間後になる。本文は 2,000 バイトまでである。容量・発信頻度の制限で保存できなかった場合は `state.error` に理由が入る。発信地点の緯度・経度は 10⁻⁶ 度単位の整数である。

そのほかの公開操作は `MeshCoordinator.swift` にある: `stop()`、`relayEnabled`（利用者のオン・オフ。保存される）、`delete(eventId)`（自分の投稿の削除要求）、`report(eventId, type:, comment:, block:)`、`block(pubkey)` / `unblock(pubkey)`、`addRelay(endpoint)` / `removeRelay(endpoint)`、`setOnlineEnabled(_)`、`setClockConfidence(_)`、`setHideExpired(_)`、`requestPublicInformation()`、信頼する root の追加・無効化（`addRoot`・`setRootEnabled`・`removeRoot`）と取り込み対象の一覧（`trustSources()`）。

## Info.plist・バックグラウンドモード・entitlements

ホストアプリの Info.plist に次が必要である（参照アプリは `apps/ios/project.yml` の `info.properties` で設定している）。

| キー | 値 | 理由 |
|---|---|---|
| `NSBluetoothAlwaysUsageDescription` | 利用目的の文 | BLE での探索・交換。ないと Core Bluetooth を使った時点でアプリが終了させられる。 |
| `NSLocalNetworkUsageDescription` | 利用目的の文 | LAN での探索・交換。 |
| `NSBonjourServices` | `["_mosimo._tcp"]` | LAN の端末の発見（Bonjour）。 |
| `UIBackgroundModes` | `["bluetooth-central", "bluetooth-peripheral"]` | バックグラウンドでの BLE 中継と、Core Bluetooth の状態復元による再起動。 |
| `NSAppTransportSecurity` › `NSAllowsArbitraryLoads` | `true`（任意） | 避難所などの `ws://` リレーを使う場合だけ。 |

entitlements は特に要らない。鍵は既定のキーチェーン（アプリ自身のアクセスグループ、この端末のみ、初回のロック解除後に読める）に置く。位置情報と通知の許可は SDK ではなく、それを使うホストアプリが求める。

## 設定

`MeshCoordinator.configure(_:)` に渡す `MeshConfig` が設定のすべてである。参照アプリの値は `apps/ios/Mosimo/MosimoApp.swift` にある。

| 項目 | 型 | 既定 | 意味 |
|---|---|---|---|
| `pdsEndpoint` | `String` | なし | 投稿を受け入れる PDS（[pds](../../../protocol/mosimo/pds/README.md)）。**初回起動で鍵を作るときに保存され、その後に値を変えても既存のインストールには反映されない。** |
| `plcDirectory` | `URL` | なし | DID を確認する PLC ディレクトリ。 |
| `allowRegistration` | `Bool` | なし | 自分と、メッシュで受け取った他端末の DID 初期操作を PLC ディレクトリへ登録してよいか。 |
| `trust` | `String?` | なし | 公的情報の信頼設定（JSON、[attest](../../../protocol/mosimo/attest/README.md) §3）。`nil` なら公的情報を取り込まない。参照アプリは Android と同じ `apps/android/mesh-android/src/main/assets/mosimo-public-trust.json` を同梱して渡している。 |
| `testTrust` | `String?` | `nil` | 開発ビルドだけで `trust` に足す試験用の信頼設定。製品では渡さない。 |
| `blockedWords` | `String?` | `nil` | 投稿と表示を止める語の一覧（Base64）。 |
| `publicRelay` | `String` | `PublicDownload.pdsRelay` | 公的情報の取得先。 |
| `labPostExtensions` | `(Bool) -> [[String: Cbor]]` | 空 | DEBUG ビルドの `-mosimo.test.post` で発信する試験投稿に、ホストアプリが足す拡張（引数はネットワークの有無）。 |

リレーは設定ではなく実行時に変える。初期値は `DiskState.defaultRelays`（`EncryptedStore.swift`）の 3 件で、`addRelay`・`removeRelay` で変えられ、結果は保存される。オンライン搬出は既定で有効であり、メッシュが稼働中か画面が前面にある間、保持している投稿をこれらのリレーへ送る。送らせたくない場合は `setOnlineEnabled(false)` を呼ぶ。

DEBUG ビルドでは起動引数で試験用の設定（`-mosimo.test.node`・`peer.node`・`links`・`relays`・`post`・`reset`）を与えられる。使い方は [apps/ios/README.md](../README.md#device-test-loop-debug-builds-only) にある。

## 端末内の保存

Application Support に二つのファイルを置く。どちらもバックアップの対象外で、ファイル保護クラスは「初回のロック解除まで保護」（`completeUntilFirstUserAuthentication`。バックグラウンドの再起動でも読めるようにするため）である。

| ファイル | 中身 | 保護 |
|---|---|---|
| `mosimo-state.aesgcm` | 3 つの秘密鍵（Nostr・atproto・PLC）と、データベース用のデータ鍵（64 バイト、インストールごとに一度作る） | キーチェーンの鍵（この端末のみ、初回のロック解除後に読める）による AES-GCM。原子的に置き換える |
| `mosimo-state.db` | 鍵以外のすべて: 保存中の投稿・イベントの Bundle（DM の暗号文を含む）と、どのイベントを保持しているか、atproto リポジトリのレコード（キーと値）と head、リレー一覧、リレーの受理記録、公的情報の取込記録、ブロックリスト、失効通知とその確認時刻、設定フラグ、Bundle ごとの時刻の値 | 値はすべてデータ鍵で暗号化する（AES-256-GCM、値ごとに新しい 96 ビットの nonce、表・列・行を AAD に含める）。イベント ID やレコードのキーで行を探す箇所は、平文の代わりにデータ鍵から作るタグ（HMAC-SHA-256）を置く |

データ鍵の半分を暗号化に、残り半分をタグに使い、データ鍵は鍵ファイルの中にしか書かない。データベースに平文で見えるのは、表と列の名前、固定の項目名、行の数、値の大きさ、Bundle の到着順だけである。開けない値は壊れたものとして扱い、空として読み飛ばさない（鍵を作り直さずに停止する）。

以前の一つの暗号化ファイルとの違いが一つある。改ざんの検出が行ごとになったため、アプリのコンテナに書き込める者は、行を消したり古い行を戻したりできる。以前は状態全体を置き換えることしかできなかった。

`mosimo-state.db` は iOS 標準の SQLite（`SQLite3`）で、表は `fields`（小さな項目を一つずつ）・`records`・`bundles` の 3 つである。`persist()` 一回が一つのトランザクションで、リポジトリの head とそれを使った自分の投稿は一緒に保存されるか、どちらも保存されない。ロールバックジャーナル（`TRUNCATE`。WAL は使わない）と `synchronous=FULL`、`fullfsync=ON` を明示し、コミットは戻る前に記憶装置へ書かれる（Apple の `fsync` はデータをドライブのキャッシュに渡すだけなので、`F_FULLFSYNC` でキャッシュまで書かせる）。ジャーナルファイル（`mosimo-state.db-journal`）は消さずに残し、同じ保護クラスとバックアップ対象外の設定を付ける。Bundle の行は最初の一回だけ書き、Bundle ごとの時刻の値は全件をまとめた一つの暗号化された値として保存のたびに書く。小さな項目とレコードは変わったものだけを書く。

鍵と全状態を一つの暗号化ファイルに入れていた以前の版からは、起動時に自動で移行する。データベースへの書き込みが確定してから、鍵ファイルを鍵だけの形（データ鍵を含む）に書き直す。**以前の版のアプリへ戻すことはできない**（戻すと保存状態を読めず、鍵を作り直さずに停止する）。

## 一台に複数の Mosimo アプリ

一台の端末で複数の Mosimo アプリが動く場合、Bluetooth と LAN の無線を使うのは一つのアプリだけである。最初に `127.0.0.1` の所定のポート（29584 → 26741 → 23771）を確保したアプリが無線を担い、ほかのアプリはそのアプリに端末内で接続して、通常の相手と同じように交換する（`LocalLink.swift`）。この端末内の接続には相手の認証がない。

## 既知の制限

- **API は安定していない。** 版番号がなく、公開 API は今後も互換性のない形で変わる。
- **iOS 17 以上。**
- **バックグラウンドは OS 次第。** 常駐サービスはなく、`bluetooth-central`・`bluetooth-peripheral` のバックグラウンドモードと Core Bluetooth の状態復元で、OS がアプリを生かしている間だけ中継する。実測（[VERIFICATION.md](../VERIFICATION.md)）: 前面の iPad が、バックグラウンドの iPhone に BLE で投稿を届けられた。利用者がアプリを強制終了した後や長く停止された後は保証されない。LAN はバックグラウンドでは止まる。画面ロックのまま数時間、低電力モードは未測定。
- **Android からは iOS に接続しない。** iOS は 128 ビットの Service Data を広告できないため、iOS 側がいつも Android・ESP32 に接続しにいく。
- **リモートの取り込み手段がない。** ローカルのパスで取り込む必要がある。
- **ストアは小さく固定。** 保持する投稿・イベントは最大 `MeshPolicy.maxEntries` 件（現在 128 件）である。保存した Bundle のバイト列は起動中ずっとメモリにも置く。保存の形は[端末内の保存](#端末内の保存)を参照。鍵のキーチェーン項目名とファイル名は固定である。
- **PDS のリレーと既定のリレーはコードに固定。** `DiskState.pdsRelay`（`wss://pds.oriom.dev`）と `DiskState.defaultRelays` は `MeshConfig` では変えられない。
- **プロセスに一つ。** `MeshCoordinator.configure` は最初の呼び出しだけが効き、その後の設定変更はできない。
- `MeshCoordinator` は公開プロトコル `LinkListener` に適合しているため、そのメソッド（`onConnected` など）も言語の規則で公開になっているが、ホストアプリから呼ぶものではない。

## テスト

`apps/ios` で実行する。Mac 上でパッケージのユニットテストが走る（実機・シミュレーターは不要）。

```sh
mise run test
```
