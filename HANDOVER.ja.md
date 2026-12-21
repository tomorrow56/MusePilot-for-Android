# MusePilot for Android — ローカル開発 引き継ぎ資料

最終更新: 2026-12-20（コミット `d3076a4`、バージョン 0.4.0 / versionCode 4 時点）

このドキュメントは、MusePilot for Android（旧称 MuseDive for Android）の開発をローカル環境で引き継ぐための資料です。

---

## 1. プロジェクト概要

[MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone)（Apache 2.0）の Android 移植版。
Meta Muse クラウド VM と Noise XX プロトコル（WebSocket 越し）で接続し、Android のユーザー補助サービス
（`AccessibilityService`）経由で画面情報の読み取りとアプリ操作を Muse に実行させるガジェットアプリ。
ESP32 / Bluetooth HID は使わず、Android 端末単体で動作する。

- リポジトリ: https://github.com/tomorrow56/MusePilot-for-Android （Public、Apache 2.0、NOTICE 同梱）
- パッケージ名: `gg.neighbor.musedive`
- minSdk 26 / targetSdk・compileSdk 35 / JVM 17 / Kotlin + Jetpack Compose
- 実機動作確認: Pixel 8a / Android 16（音声連続会話・画面操作まで確認済み）

## 2. ローカル環境構築

1. **Android Studio**（最新安定版）をインストール。JDK 17 は Android Studio 付属のものでよい。
2. SDK Manager で **Android SDK Platform 35** と **Build-Tools** をインストール。
3. リポジトリをクローンして Android Studio で開く:

   ```sh
   git clone https://github.com/tomorrow56/MusePilot-for-Android.git
   ```

4. ビルド & テスト（CLI の場合）:

   ```sh
   ./gradlew testDebugUnitTest    # 単体テスト（約 20 件）
   ./gradlew assembleDebug        # デバッグ APK → app/build/outputs/apk/debug/app-debug.apk
   ```

   ※ ローカルビルドでは `app/debug.keystore` が無いため Gradle デフォルトのデバッグ鍵で署名される
   （後述の署名の注意点を参照）。

5. 実機インストール:

   ```sh
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

   `adb` 経由でインストールすると Android 13〜16 の「制限付き設定」が掛からず、
   ユーザー補助をすぐ有効化できる。Chrome 等からの APK インストールだと制限付き設定の解除が必要
   （手順は README 参照）。

## 3. CI / リリース / 署名

- `.github/workflows/build-apk.yml`: `main` への push で `testDebugUnitTest` → `assembleDebug` を実行し、
  `latest-debug` prerelease（GitHub Releases）の `app-debug.apk` を自動更新する。
- **署名鍵**: CI は GitHub Secret `DEBUG_KEYSTORE_B64`（base64 化した固定デバッグ鍵）をデコードして
  `app/debug.keystore` に配置する。`app/build.gradle.kts` の signing config は
  `if (file("debug.keystore").exists())` の条件付き。
- **重要**: `app/debug.keystore` をリポジトリにコミットしてはいけない（Public リポジトリのため
  誰でも同じ署名の APK を作れてしまう）。`.gitignore` 済み。
- **重要**: ローカルビルド（Gradle デフォルト鍵）と CI ビルド（固定鍵）は署名が異なるため、
  端末ではどちらか片方に統一しないと上書きインストールできない。ローカルで同じ署名にしたい場合は
  鍵ファイルを `app/debug.keystore` として配置する（base64 デコード: `base64 -d`）。
- バージョンは `app/build.gradle.kts` の `versionCode` / `versionName` を手動で上げる。
  タグリリース（例: `v0.3.1`）は `gh release create` で手動作成してきた。

## 4. アーキテクチャ

```
app/src/main/java/gg/neighbor/musedive/
├── MuseDiveApp.kt / MainActivity.kt   … エントリポイント、Compose ナビゲーション
├── core/
│   ├── MuseNoise.kt      … Noise XX ハンドシェイク（Noise_XX_25519_AESGCM_SHA256）、
│   │                       フレーム暗号化、HTTP-over-Noise トランスポート、サービスフレーム
│   ├── MusePairing.kt    … Community Pairing v5（P-256 ECDH / HKDF-SHA256 / AES-GCM）と
│   │                       BLE チャンクフレーミング（純粋ロジック、テスト可能）
│   ├── MuseVoice.kt      … 音声メモ WAV/JSON body 生成、VoiceEndDetector
│   ├── MuseTurn.kt       … MuseTurn 相当のターン追跡（seq リプレイ抑制、task.status
│   │                       完了検知、display_text 優先の最終テキスト、ReplayScope）
│   ├── PilotPlan.kt      … ガジェットコマンド仕様（device.guide の内容）
│   └── ScreenText.kt     … AccessibilityNodeInfo → 画面テキスト変換
├── device/
│   ├── MuseBridge.kt       … Noise セッション管理、register/unpair/コマンド応答、
│   │                         音声ターン送受信（voiceTurn）、ファイルアップロード
│   ├── MuseBlePairer.kt    … BLE GATT サーバー & アドバタイザ（端末単体ペアリング）
│   └── VoiceTalkController.kt … マイク録音（16kHz）・無音検出・連続会話ループ・TTS 読み上げ
├── service/
│   ├── MuseDiveAccessibilityService.kt … タップ/スワイプ/スクロール/スクリーンショット実行
│   ├── MuseOverlayController.kt        … フローティングボタン/ステータスバナー/ポインタ描画
│   ├── MuseDiveTileService.kt          … クイック設定タイル（ユーザー補助設定へのショートカット）
│   └── MuseForegroundService.kt        … 待機中のフォアグラウンドサービス
├── session/
│   └── PilotSession.kt   … 全体のオーケストレーション（接続・コマンドディスパッチ・音声会話）
└── ui/                   … Compose 画面（Home / Setup / MuseLink 等）とテーマ
```

### データフロー（Muse からの操作指示）

1. Muse VM → Noise 越しの control チャネルに `link.invoke`（コマンド + パラメータ）
2. `MuseBridge.handleInvoke` → `PilotSession` → `PhoneController` / `MuseDiveAccessibilityService`
3. 画面テキストは `ScreenText` でシリアライズ、スクリーンショットは JPEG でファイルアップロード
4. 結果を `link.result` で返す

### データフロー（音声会話）

1. フローティングボタンタップ → `VoiceTalkController` が連続会話を開始
2. マイク録音（16kHz mono PCM）→ `VoiceEndDetector` が無音 1.2 秒 or 最大 20 秒で発話終了
3. `MuseVoiceNote.body` で WAV を base64 化した JSON を組み立て、
   `MuseBridge.voiceTurn` が `/chat/stream`（送信）+ `/chat/subscribe`（NDJSON 受信）でターン実行
4. `MuseChatTurn` が返答テキストを抽出 → `onReply` → TTS で読み上げ → 700ms 後に次の聞き取りへ

## 5. Muse プロトコルの要点

- 接続先: `wss://hatch.metaaivm.com/v1/noise?vm_id=<sessionId>`、API: `https://api.muse.ai`
- 認証情報はペアリング時に端末内へ暗号化保存（`muse-pairing.json` のインポート or 端末単体 BLE ペアリング）
- チャット API の必須ヘッダ: `x-request-id`, `x-app-id: hatch-web`, `content-type: application/json`,
  `accept: application/x-ndjson`（subscribe）/ `application/json`（stream）
- 音声メモ body: `node_id`, `message: ""`, `output_modality: "text"`, `device: "mcu-wearable"`,
  `session_id`（後述）, `items[]` に 16kHz mono PCM16 WAV（base64、`voice_note.wav`）

### サイドチャット（v0.4.0 で導入）

- 音声チャットはメインチャットではなく**固定 `session_id` のサイドチャット**に投稿する。
  `session_id` は node id の SHA-256 から決定的に生成した UUID 形式
  （`MuseBridge.sideChatSessionId`）。同じペアリングなら再インストール後も同じスレッドに集約される。
- **新規作成の流れ**（Meta 公式 Linux SDK `musegadget` の `send_and_wait` と同じ方式）:
  1. `{"session_id": ...}` で subscribe → 404 ならスレッド未作成
  2. 音声メモの送信自体がスレッドを作成するので、先にメモを送る
  3. ack 後に subscribe を開き直して返答イベントを受信
- 既存スレッドの場合: subscribe を先に開いてからメモを送る。subscribe は**履歴を再生**するが、
  ターン追跡（`core/MuseTurn.kt`）が `seq` 降順チェックと「ack で確定した自分の user メッセージ
  以降の行だけを採用する」ルーティングで過去ログを棄却する。さらに `ReplayScope` が前ターンの
  メッセージ ID を退役済みとして共有し、過去行が紛れ込んでも feed 層で落とす
  （旧実装の 1.2 秒 `muted` 窓は撤廃済み）。ターン終了は `task.status` の終端 or
  3 秒無言で判定する（旧実装の「最終返答から 4 秒」固定タイマーは撤廃済み）
- **スレッド名は指定できない**: Muse が内容から自動命名する（初回は音声メモ起因で
  「Transcribe audio file」になった）。タイトル用の API フィールドは存在しない。
- 参考実装: [facebookincubator/muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk)
  の `linux/src/musegadget/`（`link_client.py`, `service.py`, `muse_turn.py`）。
  `muse_turn.py` の `MuseTurn` は本実装より高度なターン追跡（`seq` によるリプレイ抑制、
  `task.status` 完了検知、`display_text` 優先の最終テキスト）をしており、返答まわりで
  問題が出たら参照するとよい。

### 返答フィルタの注意点（過去のバグ）

旧 `MuseChatTurn` は当初「音声メモへの直接返答（parent チェイン）だけを受け付ける」フィルタだったが、
Muse は操作中の中間メッセージに返答をチェインすることがあり、最終返答が捨てられて読み上げられない
バグがあった（`13ad8da` で parent チェックを撤廃）。現行の `MuseTurn` は「自分の user メッセージ以降
の行 + 自分か既採用返答を親に持つ行」を採る `_ReplyReader` 方式で、専用サイドチャット上のイベントは
`owns_chat` として全件受理する。返答が届かない問題が再発したら
`adb logcat -s MuseVoice` で各行（event/seq/mid/replyTo/status）を確認すること。

## 6. 実機特有の注意点

- **Android 13〜16 の「制限付き設定」**: Google Play 以外からのインストールではユーザー補助を
  有効化できない。一度拒否ダイアログを出してからアプリ情報画面下部で許可するか、
  `adb install` / `adb shell appops set gg.neighbor.musedive ACCESS_RESTRICTED_SETTINGS allow` で回避。
- **PayPay 等のユーザー補助検知**: OS レベルの `ENABLED_ACCESSIBILITY_SERVICES` チェックであり
  アプリ側からの回避は不可能。クイック設定タイル（`MuseDiveTileService`）や音量キー/
  ユーザー補助ボタンのショートカットで手動 ON/OFF する運用。
- **BLE ペアリング**: 同一端末内ループバックは不可（自分のアドバタイズを自分ではスキャンできない）。
  初回は別端末の Muse アプリ（設定 → デバイス → 開発者モード → コミュニティデバイスを許可 → `＋`）
  から `MuseGadgetXXXXXX` を選択する。ペアリング完了後は認証情報が端末に保存され単体で動く。
  Muse アプリはデバイス名プレフィックス `MuseGadget`（大文字小文字不問、ハイフン可）でフィルタする。
- 公式ベクトル: `link_pairing_v5.json`（community_app_v5）を含む単体テストあり。
  ペアリングロジックを変更したら `MusePairingTest` を必ず通すこと。

## 7. デバッグ

| 対象 | 方法 |
|---|---|
| 音声チャットの送受信 | `adb logcat -s MuseVoice`（各行のイベント解析状況が出る） |
| BLE ペアリング | `adb logcat` で `MuseBlePairer` / `MuseLink` 関連タグ |
| ユーザー補助の状態 | 設定 → ユーザー補助 → MusePilot コントローラー |

## 8. 今後の改善候補（未着手）

- フォローアップターン（`acknowledge(follow_up)`、`expect_follow_up`）の移植：
  公式 SDK では 1 ターン内で追加送信を追跡できる。現行は 1 メモ = 1 ターン固定
- `agent.status` の `activity_code` を UI バナー（「考えています…」等）に反映する
  （現状は logcat 出力のみ）
- スレッドタイトルを「MusePilot」に近づける工夫（初回メッセージにテキストを含める等。効果は未検証）
- ウェイクワード / ハンズフリー起動
- 返答読み上げの途中キャンセル（barge-in）
- リリース署名（公開配布するなら debug ではなく release 鍵へ）

## 9. 参考リンク

- 元実装: https://github.com/notef-neighbor/musedive-iphone （`docs/` にプロトコル資料あり）
- 公式 SDK: https://github.com/facebookincubator/muse-gadget-sdk
- SDK トークン発行: https://gadgets.muse.ai/settings/sdk-tokens （`mgst_...`、発行時一度だけ表示）
- デモ動画（再現目標）: https://x.com/notf/status/2133346607924179141/video/1
