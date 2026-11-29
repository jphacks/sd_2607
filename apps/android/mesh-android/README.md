# Mosimo Android SDK（mesh-android）

既存の Android アプリに組み込み、[Mosimo プロトコル](../../../protocol/README.md)のノードとして動かすためのライブラリである。端末は Bluetooth LE と同じ LAN 上の端末を探し、署名付きの投稿を交換し、預かった投稿を次に会った端末へ渡す（store-carry-forward）。インターネットにつながったときは、預かった投稿を Nostr リレーへ搬出する。

このディレクトリと、それが依存する [`bundle-core`](../bundle-core/README.md) の二つのモジュールで SDK を構成する。

## SDK であるもの・ないもの

SDK が行うこと:

- 端末ごとの鍵（Nostr・atproto・PLC の 3 鍵）と DID を初回起動時に生成し、暗号化して保存する。
- 投稿・任意の kind の Nostr イベントへの署名と、メッシュへの発信。
- Bluetooth LE（GATT）と LAN による近隣端末の発見・交換・中継（[mesh](../../../protocol/mosimo/mesh/README.md)）。
- 前景サービス（foreground service）での常駐と、端末再起動後の再開。
- オンライン時のリレーへの搬出と、公的情報の取り込み、署名チェーン（[attest.chain](../../../protocol/mosimo/attest/chain/README.md)）の検証。
- 削除要求（[delete](../../../protocol/mosimo/delete/README.md)）・報告（[report](../../../protocol/mosimo/report/README.md)）・作者のブロックの反映。

SDK が行わないこと:

- 画面。タイムライン・投稿欄・設定画面はホストアプリが作る。SDK は状態を `StateFlow` で公開するだけである。
- 実行時の権限要求。必要な権限の一覧は返すが、ダイアログを出すのはホストアプリである（[権限](#権限とマニフェスト)）。
- 通知の表示。災害情報を通知するかどうか、どう通知するかはホストアプリが決める。SDK が出す通知は前景サービスの常駐通知だけである。
- 表示名や身元の保証。投稿者が自治体などであることは署名チェーンでしか確認できない。チェーンの検証結果は `PostView.chain` に入る。
- iOS。iOS 版は `apps/ios` にある。

## 二つのモジュール

| モジュール | 種類 | 内容 |
|---|---|---|
| `mesh-android` | Android ライブラリ（`org.mndt.mesh`） | 入口の `MeshCoordinator`、前景サービス `MeshService`、権限一覧 `MeshPermissions`、BLE（`GattLink`）・LAN（`LanLink`）・同一端末内（`LocalLink`）のリンク、交換手順（`Exchange`）、暗号化ストア（`EncryptedStore`）、リレー接続、公的情報の取得、既知の拡張の読み書き（`Extensions`・`Origin` など）。マニフェストと常駐通知の文字列・アイコンもここにある。 |
| `bundle-core` | Kotlin/JVM ライブラリ（`org.mndt.core`） | Android に依存しない部分。Nostr イベントと署名（`NostrEvent`・`Author`）、BPv7 Bundle への格納と保存・配送の方針（`MeshEngine`）、集合照合（`Negentropy`）、atproto リポジトリと PLC 操作（`AtRepository`）、署名チェーンと失効（`Attest`）、公的情報の取り込み（`PublicIngress`）、削除要求と報告（`Moderation`）、正準 CBOR。 |

`mesh-android` は `bundle-core` を `api` で依存するため、`org.mndt.core` の型（`NostrEvent` など）もそのまま使える。`bundle-core` は BPv7 の実装として、リポジトリ内の `third_party/sd_2607-dtn7-kotlin/bpv7`（Gradle 上の名前は `:dtn7-bpv7`）に依存する。

## 組み込み方

SDK は、このリポジトリから Maven の成果物としてビルドできる。公開リポジトリ（Maven Central など）にはまだ置いていない。

| 座標 | 内容 |
|---|---|
| `dev.jisaku.mosimo:mesh-android:0.4.0` | このモジュール（AAR、ソース jar 付き） |
| `dev.jisaku.mosimo:bundle-core:0.4.0` | [bundle-core](../bundle-core/README.md)（JAR） |
| `dev.jisaku.mosimo:bpv7:0.4.0` | `third_party/sd_2607-dtn7-kotlin/bpv7` の BPv7 ライブラリ（Apache-2.0。JAR に `META-INF/LICENSE-dtn7-kotlin.txt` を同梱） |

座標と版は `apps/android/build.gradle.kts` の一か所で決めている。版は 0.x であり、公開 API は今後も互換性のない形で変わる。

リポジトリの直下で次を実行すると、`apps/android/build/repo` にディレクトリ形式の Maven リポジトリができる。`~/.m2` やネットワーク上には何も置かない。

```sh
apps/android/gradlew -p apps/android publish
```

ホストアプリはこのディレクトリをリポジトリに加え、`mesh-android` だけを依存に書く。`bundle-core` と `bpv7` は POM の依存として付いてくる（`mesh-android` は `bundle-core` を、`bundle-core` は `bpv7` を `compile` スコープで宣言している）。

```kotlin
// settings.gradle.kts
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven { url = uri("/path/to/sd_2607/apps/android/build/repo") }
    }
}
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("dev.jisaku.mosimo:mesh-android:0.4.0")
}
```

このリポジトリの中のアプリは、ソースのまま三つのモジュールをプロジェクトパスで取り込むこともできる。`apps/messenger/settings.gradle.kts` が実例である。

```kotlin
// settings.gradle.kts（ホストアプリが apps/ の下にある場合）
include(":bundle-core", ":mesh-android", ":dtn7-bpv7")
project(":bundle-core").projectDir = file("../android/bundle-core")
project(":mesh-android").projectDir = file("../android/mesh-android")
project(":dtn7-bpv7").projectDir = file("../../third_party/sd_2607-dtn7-kotlin/bpv7")
```

```kotlin
// app/build.gradle.kts
dependencies {
    implementation(project(":mesh-android"))
}
```

`apps/messenger` を `-PmosimoSdkVersion=0.4.0` を付けてビルドすると、同じ三つを上のディレクトリから取る。成果物だけでアプリがビルドできることの確認に使う。

```sh
apps/android/gradlew -p apps/android publish
apps/messenger/gradlew -p apps/messenger :app:assembleDebug -PmosimoSdkVersion=0.4.0
```

`mesh-android` は `compileSdk = 36`、`minSdk = 26`（Android 8.0）、Java 17 でビルドする。

## 最小のコード

以下は `apps/messenger` と `apps/android/app` の実際の呼び出しから取った。

### 1. アプリ起動時に一度 `get()` を呼ぶ

`MeshCoordinator` はプロセスに一つだけのインスタンスで、鍵と保存済みの投稿を読み込む。メッシュを開始する時点ではなく、`Application.onCreate()` で呼ぶ。

```kotlin
class MyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        MeshCoordinator.get(this)
    }
}
```

インターネットへの搬出を使わない場合は、ここで `MeshCoordinator.get(this).setOnlineEnabled(false)` を呼ぶ（`apps/messenger` の `HanashiApp.kt`）。設定は保存され、次回以降も有効である。

### 2. 権限を求めてからメッシュを開始する

`MeshService.start(context)` が前景サービスを起動し、サービスが `MeshCoordinator.start()` を呼ぶ。権限がないまま起動すると、サービスはエラーを報告して止まる。Compose での例（`apps/messenger/.../ui/Home.kt`）:

```kotlin
val context = LocalContext.current
val permissions = remember {
    MeshPermissions.required() + if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
}
val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
    if (MeshPermissions.granted(context)) MeshService.start(context)
}
LaunchedEffect(Unit) {
    if (MeshPermissions.granted(context)) MeshService.start(context) else launcher.launch(permissions)
}
```

止めるときは `MeshService.stop(context)` を呼ぶ。利用者が止めたことは保存され、`MeshService.enabled(context)` が `false` を返す。端末の再起動後は、止められていなければ SDK の `BootReceiver` がサービスを再開する。

画面が前面にある間だけオンライン通信を許すため、Activity から前面状態を伝える（`apps/android/app/.../MainActivity.kt`）。

```kotlin
override fun onStart() { super.onStart(); MeshCoordinator.get(this).setOnlineForeground(true) }
override fun onStop() { MeshCoordinator.get(this).setOnlineForeground(false); super.onStop() }
```

### 3. 状態を観察する

`MeshCoordinator.state` は `StateFlow<MeshState>` である（`apps/messenger/.../Messenger.kt`）。

```kotlin
val mesh = MeshCoordinator.get(context)
scope.launch {
    mesh.state.collect { state ->
        // state.ready: 鍵の準備ができた / state.running: メッシュ稼働中
        // state.neighbors: 近くの端末 / state.posts: 表示用の投稿（kind 1）
        // state.events: 保存中の全イベント（他の kind を使うアプリ向け）
        // state.error: 利用者に見せるべきエラー（clearError() で消す）
    }
}
```

`MeshState` に入るのは公開情報だけで、秘密鍵は含まない。

### 4. 投稿する

```kotlin
MeshCoordinator.get(context).publish("避難所に到着しました")
```

既知の拡張は `Extensions` で作って渡す。発信地点の緯度・経度は 10⁻⁶ 度単位の整数である（[geo](../../../protocol/mosimo/geo/README.md)）。

```kotlin
mesh.publish(text, listOf(Extensions.origin(Origin(35_681_236, 139_767_125))))
```

`publish(text, extensions, deliveryExpiresAtSeconds)` の配送期限は、省略すると 24 時間後になる。本文は 2,000 バイトまでである。容量・発信頻度の制限で保存できなかった場合は `state.error` に理由が入る。

投稿（kind 1）以外のイベントは `publishEvent(kind, tags, content)` で署名・発信する。suspend 関数で、制限で拒否された場合は `null` を返す（`apps/messenger/.../Messenger.kt` が DM に使っている）。

そのほかの公開操作は `MeshCoordinator.kt` にある: `delete(eventId)`（自分の投稿の削除要求）、`report(eventId, type, comment, block)`、`block(pubkey)` / `unblock(pubkey)`、`addRelay(endpoint)` / `removeRelay(endpoint)`、`setClockConfidence(value)`、`setHideExpired(value)`、`requestPublicInformation()`、信頼する root の追加・無効化（`addRoot`・`setRootEnabled`・`removeRoot`）、`sharedSecret(peerPubkey)`（NIP-04/44 用の ECDH。鍵そのものは渡さない）。

## 権限とマニフェスト

SDK の `AndroidManifest.xml` は、マニフェストのマージでホストアプリに次を加える。

- 権限: `INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE`、`CHANGE_WIFI_STATE`、`CHANGE_WIFI_MULTICAST_STATE`、`BLUETOOTH_SCAN`（`neverForLocation`）、`BLUETOOTH_ADVERTISE`、`BLUETOOTH_CONNECT`、`POST_NOTIFICATIONS`、`FOREGROUND_SERVICE`、`FOREGROUND_SERVICE_CONNECTED_DEVICE`、`RECEIVE_BOOT_COMPLETED`。Android 11 以下（API 30 以下）向けに `BLUETOOTH`、`BLUETOOTH_ADMIN`、`ACCESS_COARSE_LOCATION`、`ACCESS_FINE_LOCATION`。
- `uses-feature android.hardware.bluetooth_le`（`required="false"`）。
- 前景サービス `org.mndt.mesh.MeshService`（`foregroundServiceType="connectedDevice"`、非公開）。
- 起動完了を受ける `org.mndt.mesh.BootReceiver`（非公開）。

ホストアプリが実行時に求める必要があるもの:

- `MeshPermissions.required()` が返す権限。Android 12 以上では `BLUETOOTH_SCAN`・`BLUETOOTH_ADVERTISE`・`BLUETOOTH_CONNECT`、Android 11 以下では `ACCESS_COARSE_LOCATION`・`ACCESS_FINE_LOCATION`。`MeshPermissions.granted(context)` がすべて許可済みかを返す。
- Android 13 以上の `POST_NOTIFICATIONS`。`MeshPermissions.required()` には含まれない。許可がなくてもメッシュは動くが、常駐通知が通知欄に出ない。

## 設定（マニフェストの meta-data）

`MeshCoordinator` は、ホストアプリの `<application>` に置いた `meta-data` を起動時に読む。

| キー | 型 | 既定 | 意味 |
|---|---|---|---|
| `mosimo.pds.endpoint` | 文字列 | `https://pds.invalid` | 投稿を受け入れる PDS（[pds](../../../protocol/mosimo/pds/README.md)）。**初回起動で鍵を作るときに保存され、その後に値を変えても既存のインストールには反映されない。** |
| `mosimo.plc.directory` | 文字列 | なし | PLC ディレクトリの URL（https）。なければ DID の登録・確認をしない。 |
| `mosimo.plc.registration.enabled` | 真偽値 | `false` | 自分と、メッシュで受け取った他端末の DID 初期操作を PLC ディレクトリへ登録してよいか。 |
| `mosimo.public.trust.asset` | 文字列 | `mosimo-public-trust.json` | 公的情報の信頼設定として読む `assets` 内のファイル名。SDK が既定のファイルを同梱している。 |
| `mosimo.test.node`・`mosimo.test.peer.node`・`mosimo.test.author.pubkey`・`mosimo.test.public.relay` | 文字列 | なし | 試験用。node ID の固定、交換相手や作者の限定、公的情報の取得先の差し替え。製品では設定しない。 |

`mosimo.pds.endpoint`・`mosimo.plc.directory`・`mosimo.plc.registration.enabled` は、新しい名前がなければ旧名の `mndt.pds.endpoint`・`mndt.plc.directory`・`mndt.plc.registration.enabled` を読む。

```xml
<application ...>
    <meta-data android:name="mosimo.pds.endpoint" android:value="https://pds.example.org" />
    <meta-data android:name="mosimo.plc.directory" android:value="https://plc.directory" />
</application>
```

リレーは meta-data ではなく実行時に設定する。初期値は `DiskState.DEFAULT_RELAYS`（`EncryptedStore.kt`）の 3 件で、`addRelay`・`removeRelay` で変えられ、結果は保存される。オンライン搬出は既定で有効であり、メッシュが稼働中か画面が前面にある間、保持している投稿をこれらのリレーへ送る。送らせたくない場合は `setOnlineEnabled(false)` を呼ぶ。

## 端末内の保存

`noBackupFilesDir`（端末のバックアップ対象外）に二つのファイルを置く。

| ファイル | 中身 | 保護 |
|---|---|---|
| `mosimo-state.aesgcm` | 3 つの秘密鍵（Nostr・atproto・PLC）と、データベース用のデータ鍵（64 バイト、インストールごとに一度作る） | AndroidKeyStore の鍵による AES-GCM。`AtomicFile` で置き換える |
| `mosimo-state.db` | 鍵以外のすべて: 保存中の投稿・イベントの Bundle（DM の暗号文を含む）と、どのイベントを保持しているか、atproto リポジトリのレコード（キーと値）と head、リレー一覧、リレーの受理記録、公的情報の取込記録、ブロックリスト、失効通知とその確認時刻、設定フラグ、Bundle ごとの時刻の値 | 値はすべてデータ鍵で暗号化する（AES-256-GCM、値ごとに新しい 96 ビットの nonce、表・列・行を AAD に含める）。イベント ID やレコードのキーで行を探す箇所は、平文の代わりにデータ鍵から作るタグ（HMAC-SHA-256）を置く |

データ鍵の半分を暗号化に、残り半分をタグに使い、データ鍵は鍵ファイルの中にしか書かない。データベースに平文で見えるのは、表と列の名前、固定の項目名、行の数、値の大きさ、Bundle の到着順だけである。開けない値は壊れたものとして扱い、空として読み飛ばさない（鍵を作り直さずに停止する）。

以前の一つの暗号化ファイルとの違いが一つある。改ざんの検出が行ごとになったため、アプリの非公開ファイルに書き込める者は、行を消したり古い行を戻したりできる。以前は状態全体を置き換えることしかできなかった。

`mosimo-state.db` は Android 標準の SQLite（`android.database.sqlite`）で、表は `fields`（小さな項目を一つずつ）・`records`・`bundles` の 3 つである。`persist()` 一回が一つのトランザクションで、リポジトリの head とそれを使った自分の投稿は一緒に保存されるか、どちらも保存されない。ロールバックジャーナル（WAL は使わない）と `synchronous=FULL` を明示し、コミットは戻る前に記憶装置へ書かれる。Bundle の行は最初の一回だけ書き、Bundle ごとの時刻の値は全件をまとめた一つの暗号化された値として保存のたびに書く。小さな項目とレコードは変わったものだけを書く。

鍵と全状態を一つの暗号化ファイルに入れていた以前の版からは、起動時に自動で移行する。データベースへの書き込みが確定してから、鍵ファイルを鍵だけの形（データ鍵を含む）に書き直す。**以前の版のアプリへ戻すことはできない**（戻すと保存状態を読めず、鍵を作り直さずに停止する）。

## 二つ目のアプリから使う

`apps/messenger`（DM アプリ）が、`apps/android/app` とは別のアプリとしてこの SDK を使っている。コードは複製せず、[組み込み方](#組み込み方)のとおりプロジェクトパスで取り込んでいる。DM の暗号化と表示名は `apps/messenger/mosimo-dm`（[dm](../../../protocol/mosimo/dm/README.md)）が担い、`publishEvent` と `sharedSecret` の上に作られている。

一台の端末で複数の Mosimo アプリが動く場合、Bluetooth と LAN の無線を使うのは一つのアプリだけである。最初に `127.0.0.1` の所定のポートを確保したアプリが無線を担い、ほかのアプリはそのアプリに端末内で接続して、通常の相手と同じように交換する（`LocalLink.kt`）。無線を担うアプリが止まると、別のアプリが引き継ぐ。この端末内の接続には相手の認証がない。

## 既知の制限

- **公開リポジトリには未公開。** このリポジトリから Maven の成果物としてビルドできる（[組み込み方](#組み込み方)）が、Maven Central などには置いておらず、成果物に署名もない。使う側は自分でビルドしたディレクトリ（またはそれを置いた自前のリポジトリ）を参照する。
- **API は安定していない。** 版は 0.4.0 で、公開 API は今後も互換性のない形で変わる。
- **パッケージ名が旧コード名のまま。** `org.mndt.mesh`・`org.mndt.core` で、通知チャンネル ID なども `mndt` を含む。
- **ストアは小さく固定。** 保持する投稿・イベントは最大 `MeshPolicy.MAX_ENTRIES` 件（現在 128 件）である。満杯のときは優先度などの方針に従って一件を追い出し、追い出せるものがなければ新しいイベントを受け入れない。保存した Bundle のバイト列は起動中ずっとメモリにも置く。保存の形は[端末内の保存](#端末内の保存)を参照。
- **電池残量による調整がない。** 電池が少なくても探索・交換の頻度は変えない。
- **常駐通知の文言とアイコンは SDK が決めている。** 文言は `res/values/strings.xml`、アイコンは `res/drawable/ic_mesh.xml` にあり、変えるための API はない。
- **最小 Android バージョンは 8.0（API 26）。**
- 権限が実行中に取り消されると、SDK はメッシュとサービスを止めて `state.error` で知らせる。権限が戻ってもその場では再開しないため、ホストアプリが `MeshService.start` を呼び直す。

## テスト

`apps/android` で実行する。初回の準備は [apps/android/DEVELOPMENT.md](../DEVELOPMENT.md) を参照。

```sh
mise run test
```

SDK の二つのモジュールと BPv7 だけを走らせる場合:

```sh
./gradlew :dtn7-bpv7:test :bundle-core:test :mesh-android:testDebugUnitTest
```

テストは `bundle-core/src/test` と `mesh-android/src/test` にあり、実機や Bluetooth は使わない。
