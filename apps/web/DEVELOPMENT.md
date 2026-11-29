# Webクライアントの開発・配信

## 配信設定

NixOS構成にはリポジトリの `nixos/` をimportし、`services.mosimo-web` の `enable`、`domain`、`appviewUrl` を設定します。`clientKey` は省略でき、省略時はキーを付けずに問い合わせます。HappyViewのレート制限はクライアントキー単位で全閲覧者が共有するため、キーなしの問い合わせは制限を受けません。Caddyで `index.html` と生成された公開設定を配信し、HTTPS証明書を管理します。

## 接続先の変更

URLのクエリパラメーターで接続先の変更と絞り込みができます。`appview` と `client_key` は、ページを `localhost`・`127.0.0.1`・`[::1]` から配信しているときだけ有効です。それ以外のホストでは無視し、`config.js` の設定だけを使います。細工したリンクで公開ページに別のサーバーの投稿を表示させないためです。

| パラメーター | 用途 |
|---|---|
| `appview` | 接続するAppViewのオリジン（ローカル配信時のみ） |
| `client_key` | 接続先で利用する公開クライアントキー（ローカル配信時のみ） |
| `did` | 発信者DIDによる絞り込み |
| `uri` | 投稿のatURIによる絞り込み |

接続先には[フィードAPI](../../lexicons/DEVELOPMENT.md#happyviewへの登録)を登録し、ブラウザーからアクセスできるCORS設定を確認してください。クライアントキーは秘密情報や認証の代わりにはなりません。

## テスト

リポジトリ直下で実行します。

```sh
node --test apps/web/web.test.mjs
```
