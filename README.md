# LeafEdit

Android 専用の、軽いテキスト／Markdown エディタです。

Markdown は Obsidian の Live Preview のように、記号を隠して整形した状態のまま編集できます
（カーソルのある行だけ記号が見えます）。保管庫やプラグインのような仕組みはなく、
ファイルを 1 つ開いて編集して保存するだけのアプリです。

- リリース APK は約 90 KB、ランタイムの依存ライブラリなし（AndroidX も不使用）
- 権限は一切要求しません（ファイルの読み書きは Android 標準のファイル選択画面経由）
- Android 8.0（API 26）以上

## 機能

**ファイル**

- 新規テキスト／新規 Markdown、開く、保存、名前を付けて保存
- 最近使ったファイル（30 件まで）
- ほかのアプリから「このアプリで開く」に対応（`text/*`、`.md` `.markdown` `.txt` `.log`、JSON・XML・YAML・TOML など）
- 文字コードの自動判定と変換（UTF-8／UTF-16／Shift_JIS／EUC-JP／Windows-1252、BOM の保持）
- 改行コード（LF／CRLF／CR）の保持と変換
- 未保存の内容はアプリを閉じても下書きとして残り、次回起動時に復元
- 自動保存（任意、アプリを離れたときに保存）

**Markdown（Live Preview）**

- 見出し、太字、斜体、打ち消し線、`==ハイライト==`、インラインコード、コードブロック
- 箇条書き、番号付きリスト、タスクリスト（チェックボックスはタップで切り替え）
- 引用（入れ子対応）、コールアウト、水平線、リンク、`[[ウィキリンク]]`、`#タグ`、脚注、フロントマター
- リスト・引用の自動継続（Enter）、Tab／Shift+Tab でインデント
- 3 つの表示モード：Live Preview／ソースモード／閲覧モード
- 書式バー（見出し、太字、斜体、リスト、チェックボックス、引用、コード、リンクなど）

**エディタ**

- 元に戻す／やり直す、検索と置換
- 右端で折り返す、等幅フォント、文字サイズ（ピンチ、Ctrl+ホイールでも変更可）
- ライト／ダーク／システムに従う

**キーボードショートカット**

| キー | 動作 |
| --- | --- |
| Ctrl+S／Ctrl+Shift+S | 保存／名前を付けて保存 |
| Ctrl+O／Ctrl+N／Ctrl+Shift+N | 開く／新規テキスト／新規 Markdown |
| Ctrl+F／Ctrl+H | 検索／置換 |
| Ctrl+Z／Ctrl+Y | 元に戻す／やり直す |
| Ctrl+B／Ctrl+I／Ctrl+K | 太字／斜体／リンク |
| Ctrl+E | 閲覧モードの切り替え |
| Ctrl+`+`／Ctrl+`-` | 文字サイズ |

## 既知の制限

- 表は整形せず、等幅フォントでそのまま表示します。
- 画像の埋め込み表示、数式、コードブロックの構文ハイライトはありません。
- 開けるファイルは 16 MB までです。

## ビルド

JDK 17 以上と Android SDK（Platform 37、Build-Tools 37）が必要です。

```sh
./gradlew :app:assembleRelease     # app/build/outputs/apk/release/app-release.apk
./gradlew :app:testDebugUnitTest   # ユニットテスト（Robolectric）
./gradlew :app:lintDebug
```

`keystore.properties` がない場合、リリースビルドはデバッグ鍵で署名されます（サイドロード用）。

## Google Play で公開する場合

1. 自分の署名鍵を作り、リポジトリ直下に `keystore.properties` を置きます（コミットされません）。

   ```properties
   storeFile=release.jks
   storePassword=...
   keyAlias=...
   keyPassword=...
   ```

2. `./gradlew :app:bundleRelease` で `app/build/outputs/bundle/release/app-release.aab` を作ります。
3. ストア掲載情報には、スマートフォンに加えて大画面（折りたたみ・タブレット）のスクリーンショットも用意します。

### 折りたたみ・大画面への対応

- 画面の向きを固定せず、どのウィンドウサイズでも全面を使用（レターボックスなし、`resizeableActivity`）
- 回転・折りたたみ／展開・ウィンドウサイズ変更でも Activity を作り直さず、
  本文・カーソル・スクロール位置・元に戻す履歴を維持
- マルチウィンドウ、デスクトップウィンドウ、外付けキーボード・マウスに対応
- 広い画面では本文を読みやすい幅（最大 760dp）で中央に配置
- edge-to-edge 表示、ディスプレイカットアウト、予測型「戻る」ジェスチャーに対応
- targetSdk 37

## ライセンス

MIT License（[LICENSE](LICENSE)）
