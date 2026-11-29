# bundle-core

Mosimo Android SDK のうち、Android に依存しない部分をまとめた Kotlin/JVM ライブラリである（パッケージ `org.mndt.core`）。単独では端末間の通信を行わない。アプリに組み込むときは [mesh-android](../mesh-android/README.md) を使う。`mesh-android` がこのモジュールを `api` で依存するため、ホストアプリが直接依存を書く必要はない。Maven の成果物（`dev.jisaku.mosimo:bundle-core:0.4.0`）として使う場合は `mesh-android` の POM から付いてくる。ソースのままプロジェクトパスで取り込む場合は、`settings.gradle.kts` にこのモジュールも含める（[組み込み方](../mesh-android/README.md#組み込み方)）。

含むもの:

- Nostr イベントの表現・署名・検証（`NostrEvent`・`Author`・`EventCodec`）
- BPv7 Bundle への格納と、保存・配送の方針（`MeshEngine`・`MeshPolicy`）。BPv7 は `third_party/sd_2607-dtn7-kotlin/bpv7`（`:dtn7-bpv7`）を使う
- 集合照合（`Negentropy`）
- atproto リポジトリと PLC 操作（`AtRepository`）
- 署名チェーンと失効（`Attest`）、公的情報の取り込み（`PublicIngress`）
- 削除要求と報告（`Moderation`）
- 正準 CBOR（`CanonicalCbor`）

テストは `apps/android` で `./gradlew :bundle-core:test` を実行する。
