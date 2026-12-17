# MuseDive for Android

[English](README.md) · [必要なもの](#必要なもの) · [セットアップ](#android-でのセットアップ) · [muse-pairing.json の取得と設定](#muse-pairingjson-の取得と設定) · [提供コマンド一覧](#提供コマンド一覧muse-ガジェットコマンド)

[MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone) の Android 版です。

Android 端末を Muse ガジェット（`Noise_XX_25519_AESGCM_SHA256` WebSocket）として Muse VM へ直接接続し、Muse エージェントから Android の画面読み取り・タップ・スワイプ・日本語／絵文字入力・アプリ起動を実行できます。

iPhone 版と異なり **ESP32 基板や外付け Bluetooth HID は不要** です。Android 標準の `AccessibilityService` を使って、端末単体で操作と画面取得が完結します。

---

## 主な機能

- **Muse ガジェット Noise XX プロトコル（`MuseBridge` / `MuseNoise`）**
  - `wss://hatch.metaaivm.com/v1/noise` への `Noise_XX_25519_AESGCM_SHA256` ハンドシェイクと protobuf フレーム通信
  - VM 自動検出（`/fetch_vms`）、トークン自動更新（`/device_token/refresh`）、スクリーンショット JPEG の VM アップロード（`/fs/upload` → `gadget-data/android-screen.jpg`）
  - ペアリング情報は `EncryptedSharedPreferences` に暗号化保存
- **Android `AccessibilityService` による単体操作**
  - UI ツリーからのテキスト・論理 dp 座標抽出
  - Android 11（API 30）以上の公式 API によるスクリーンショット取得
  - タップ・ダブルタップ・長押し・スワイプ・戻る・ホーム・アプリ起動
  - `ACTION_SET_TEXT`（失敗時はクリップボード経由の貼り付け）による日本語・英語・絵文字入力
  - 複数ステップ手順 `ADVPILOT 1` のローカル実行
- **Instrument スタイルの Jetpack Compose UI**
  - `musedive-iphone/docs/DESIGN.md` 準拠のライト／ダークテーマ
  - 日本語／英語ローカライズ（`values-ja` / `values`）
  - セットアップチェックリスト、Muse 連携 JSON インポート、診断、クリックテスト、手順テスト（`ADVPILOT 1`）

---

## 必要なもの

- **Android 端末**（Android 8.0 / API 26 以上。スクリーンショット取得には Android 11 / API 30 以上が必要）
- **Muse アカウント ＆ SDK トークン**（[gadgets.muse.ai](https://gadgets.muse.ai/settings/sdk-tokens) で `mgst_...` を発行）
- **初回ペアリング用の PC**（`muse-pairing.json` を 1 回だけ生成するために使用。運用時は不要）

---

## ビルドとテスト

```sh
./gradlew testDebugUnitTest
./gradlew assembleDebug
```

デバッグ APK は `app/build/outputs/apk/debug/app-debug.apk` に生成されます。

---

## Android でのセットアップ

1. APK を Android 端末にインストールします（`adb install app/build/outputs/apk/debug/app-debug.apk`、または端末上で APK を直接開いてインストール）。
2. **MuseDive** を開き、**「はじめの設定」** の 3 項目を順番に設定します：
   - **01（ユーザー補助）**: Android の設定 → ユーザー補助 → **MuseDive Controller** をオンにする
   - **02（通知）**: Android 13 以上の場合、フォアグラウンドサービス用の通知を許可する
   - **03（Muse とつなぐ）**: 下の手順で `muse-pairing.json` を取り込む
3. ホーム画面に戻り、**「準備して待機する」** をタップします。「指示を待っています」になれば、Muse から Android を操作できます。

---

## `muse-pairing.json` の取得と設定

`muse-pairing.json` は、Muse アプリと 1 回だけ BLE ペアリングして取得する認証情報（ノード ID とトークン）の JSON ファイルです。

### 1. `muse-pairing.json` を作成する（初回のみ）

1. [gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens) で SDK トークン（`mgst_...`）を発行します。
2. 次のいずれかの方法で Muse アプリと 1 回だけペアリングし、ペアリング JSON を取得します：
   - **Mac を使う場合（`musedive-iphone` のスクリプト）**:
     ```sh
     bash Scripts/muse-pair.sh --token-file /path/to/sdk-token --out Config/muse-pairing.json
     ```
     実行中に Muse アプリで **Settings → Devices → Developer mode → Allow community devices → `+` → `MG-mac`** を選ぶと、`Config/muse-pairing.json` が生成されます。
   - **Linux / Raspberry Pi などを使う場合**:
     Meta 公式の [Muse Gadget SDK](https://github.com/facebookincubator/muse-gadget-sdk) でペアリングを実行すると保存されるペアリング JSON を使えます。

`muse-pairing.json` に必要な項目は次のとおりです（`node_id`・`access_token`・`refresh_token` の 3 つが必須、それ以外は省略可）：

```json
{
  "node_id": "xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
  "access_token": "eyJ...",
  "refresh_token": "eyJ...",
  "username": "your-name",
  "api_url_v2": "https://api.muse.ai",
  "noise_host": "hatch.metaaivm.com",
  "preferred_vm_id": ""
}
```

### 2. Android の MuseDive に取り込む（2 通りの方法）

#### 方法 A: アプリ画面から貼り付ける（一番簡単）

1. MuseDive で **はじめの設定 → Muse とつなぐ**（または **くわしく → Muse とつなぐ**）を開きます。
2. `muse-pairing.json` の中身（`{ ... }` 全体）をテキスト欄に貼り付けます。
3. **「JSON を取り込む」** をタップします。

取り込みに成功すると暗号化保存され、すぐに Muse VM へ接続できるようになります。

#### 方法 B: PC から `adb` で流し込む（デバッグビルド向け）

端末で長い JSON をコピペしたくない場合は、USB 接続した PC からアプリのキャッシュ領域へ流し込めます（非 root 端末でも `run-as` で書き込めます）：

```sh
adb shell "run-as gg.neighbor.musedive sh -c 'cat > cache/muse-pairing.json'" < muse-pairing.json
adb shell am force-stop gg.neighbor.musedive
adb shell am start -n gg.neighbor.musedive/.MainActivity
```

アプリを起動すると `cacheDir/muse-pairing.json` が自動で `EncryptedSharedPreferences` へ取り込まれ、キャッシュ上の平文ファイルは即座に削除されます。

---

## 提供コマンド一覧（Muse ガジェットコマンド）

| コマンド | 役割 |
|---|---|
| `phone.screen` | 画面の論理 dp サイズ、UI ツリーのテキスト＋座標、JPEG スクリーンショット（＋VM へのアップロード）を返す |
| `camera.capture` | Muse Gadget SDK 互換形式（`jpeg-base64`）で画面 JPEG を返す |
| `phone.tap` | 論理座標 `(x, y)` または画面ラベルをタップ（ダブルタップ・長押し対応） |
| `phone.type` | テキスト入力（任意で先に入力欄をタップ、`enter=true` 指定可。日本語・絵文字対応） |
| `phone.key` | `enter` / `backspace` などのキー送信 |
| `phone.swipe` | 方向指定（`up`/`down`/`left`/`right`）または座標指定のスワイプ／スクロール |
| `phone.open` | パッケージ名またはアプリ名で Android アプリを起動 |
| `phone.home` / `phone.back` | ホーム画面へ戻る／1 画面戻る |
| `phone.run` | 複数ステップの `ADVPILOT 1` プランを実行 |
| `device.health` / `device.guide` | 接続・ユーザー補助の状態確認／AI 向け操作ガイド返却 |

---

## 安全とセキュリティ

- **待機中は Muse エージェントがいつでも Android を操作できます。** 使い終わったら MuseDive を開いて **「止める」** を押してください。
- **画面上のテキストが AI への指示として解釈されるリスク（プロンプトインジェクション）** があります。重要な送信・決済・削除操作の前に画面を確認してください。
- **`muse-pairing.json` にはアクセストークンが含まれます。** Git にコミットしたり第三者に共有したりしないでください。

---

## ライセンス

Apache License 2.0。[MuseDive for iPhone](https://github.com/notef-neighbor/musedive-iphone) および Meta の [Muse Gadget SDK](https://github.com/facebookincubator/muse-gadget-sdk) の一部を Android (Kotlin) 向けに移植しています。
