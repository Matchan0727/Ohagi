# Ohagi

Kotlin / Ktor / JDA 6 で構築された、身内 Discord サーバー向けの多機能ボットです。  
ボイスチャンネルでの読み上げやカレンダー連携といった日常機能に加え、**Google Gemini API / Gemini 4 Live** を活用したメンバー監視システムや VC リアルタイム AI 会話機能を備えています。

---

## 主な機能

### 基本・ユーティリティ機能
- **VC 読み上げ（TTS）**: `/join`・`/bye`・`/setspeaker` によるボイスチャンネル接続と読み上げ再生（Lavaplayer 連携）
- **RVC / UVR 音声処理**: `/rvc` による音声分離・声質変換・カバー生成（外部 RVC API 連携）
- **Google カレンダー連携**: `/calendar` による予定の表示・管理
- **SwitchBot 温湿度ステータス連携**: `POST /switchbot` Webhook を受信し、ボットのカスタムステータスに室温・湿度をリアルタイム表示
- **その他コマンド**: `/baito`、`/help`、ボット管理者向け `/mod`（`shutdown` / `eval` / `sql` / `feature` / `usage`）

### AI 活用機能
- **メンバー監視・処罰システム（Watch システム）**: `/watch`・`/voteban`・`/ticket`
  - テキスト・添付画像・URL画像・VC 音声（DAVE E2EE 復号対応）を対象に Gemini が会話文脈込みで違反判定
  - 違反度プログレスバー＆推移グラフ画像の自動生成、100% 到達時の「遺言タイム付き BAN」、再参加時のロール自動復元＆期生ロール名自動カウントアップ
  - 隠れ監視モード（BAN・ボード非表示で 100% 超過計測）、メンバー投票 BAN／違反報告投票、処刑チケット（個人・全体・AI 自動提案）、異議申し立て＆第三者再審査、違反度別自動リアクション、公開メッセージ別メンション制御
- **VC リアルタイム AI 会話（Gemini 4 Live）**: `/live`
  - `gemini-4-live` との双方向音声ストリーミングによる超低遅延なリアルタイム会話
  - 自由会話モード／呼びかけ応答モード（`Proactive Audio`）、会話中のボイス＆ペルソナ切替、クライアント側 VAD 無音カット、コンテキスト圧縮、無音自動終了、1セッション上限額キャップ、Watch VC 監視との同時稼働に対応
- **通常 AI チャット**: サーバー単位で有効化（`ai_chat`）すると、Bot へのメンション・返信で通常の会話が可能
- **API クレジット使用状況・履歴＆実請求確認**: `/mod usage`
  - 全 Gemini 呼び出し（通常 API・Live API）のモデル別／機能別トークン数と概算コストを DB に自動記録（`/mod usage summary`, `/mod usage history`）
  - Google Cloud Billing の BigQuery エクスポート連携による実請求額・適用クレジット額の照会（`/mod usage billing`）

---

## 技術スタック

- **言語 / ランタイム**: Kotlin `2.4.21` / JVM `25`
- **Web フレームワーク**: Ktor `3.6.1` (Netty)
- **Discord**: JDA `6.7.0` (Components V2 対応) / `jda-chewtils` / `jda-ktx` / `jdave` `0.1.8` (DAVE E2EE 音声) / Lavaplayer `2.2.7`
- **データベース**: Exposed v1 (`1.6.1`) + MySQL / MariaDB (`mysql-connector-j`)
- **AI SDK**: Google GenAI Java SDK (`com.google.genai:google-genai:1.79.0`)

---

## 起動方法

### 1. 前提条件
- **JDK 25**（ローカル起動時）または **Docker**
- **MySQL / MariaDB** サーバー（テーブルは起動時に `SchemaUtils.create` で自動作成されます）
- **Discord Bot トークン**（Discord Developer Portal で `PRESENCE INTENT`・`SERVER MEMBERS INTENT`・`MESSAGE CONTENT INTENT` をすべて有効化してください）
- **Gemini API 認証情報**（AI 機能を利用する場合：Google Cloud Vertex AI / Enterprise の ADC・プロジェクト情報、または Gemini Developer API キー）

### 2. 設定ファイル・環境変数の準備

`src/main/resources/application.yaml` を配置するか、同等の環境変数を設定します。

```yaml
ktor:
  application:
    modules:
      - jp.simplespace.ApplicationKt.module
  deployment:
    port: 8080

discord:
  token: "YOUR_DISCORD_BOT_TOKEN"
  owner_id: "YOUR_DISCORD_OWNER_USER_ID"

db:
  url: "jdbc:mysql://localhost:3306/ohagi"
  user: "ohagi"
  password: "YOUR_DB_PASSWORD"

rvc_api:
  base_url: "http://localhost:8000"

switchbot:
  mac_address: "YOUR_SWITCHBOT_DEVICE_MAC"

ai:
  # "enterprise" (Vertex AI / Gemini Enterprise) または "gemini_api" (AI Studio)
  provider: "enterprise"
  model: "gemini-4-hydrogen"
  gcp_project_id: "YOUR_GCP_PROJECT_ID"
  gcp_location: "global"
  # google_api_key: "YOUR_GOOGLE_API_KEY"
  tasks:
    live:
      model: "gemini-4-live"
      thinking_level: "MINIMAL"
      # location: "us-central1"

# 任意: /mod usage billing で GCP 実請求を取得する場合
billing:
  bigquery_table: "your-project.billing_dataset.gcp_billing_export_v1_XXXXXX"
  bigquery_project: "your-project"
```

#### 主な環境変数（YAML の代わりに使用可能）
| 環境変数 | 用途 |
|---|---|
| `AI_PROVIDER` | `enterprise`（既定）または `gemini_api` |
| `AI_MODEL` | 通常判定・チャット用の既定モデル（既定: `gemini-4-hydrogen`） |
| `GOOGLE_API_KEY` / `GEMINI_API_KEY` | Gemini API キー（または Enterprise Express Mode 用キー） |
| `GCP_PROJECT_ID` / `GCP_LOCATION` | Google Cloud プロジェクト ID・リージョン |
| `GOOGLE_APPLICATION_CREDENTIALS` | Vertex AI / BigQuery 用のサービスアカウント JSON パス |
| `AI_LIVE_MODEL` / `AI_LIVE_THINKING_LEVEL` / `AI_LIVE_LOCATION` | VC リアルタイム会話（`/live`）のモデル・思考量・リージョン |
| `GCP_BILLING_BQ_TABLE` / `GCP_BILLING_BQ_PROJECT` | `/mod usage billing` 用の BigQuery 課金エクスポートテーブル |

---

### 3. ローカルでの起動（Gradle）

#### 開発起動
```bash
# macOS / Linux
./gradlew run

# Windows (PowerShell)
.\gradlew.bat run
```

#### Fat JAR のビルドと実行
DAVE 音声復号（`jdave` / Foreign Function & Memory API）を利用するため、JAR 実行時は `--enable-native-access=ALL-UNNAMED` を付与してください。

```bash
# ビルド
./gradlew buildFatJar

# 実行
java --enable-native-access=ALL-UNNAMED -jar build/libs/Ohagi-all.jar
```

#### テスト実行
```bash
./gradlew test
```

---

### 4. Docker での起動（本番推奨）

`Dockerfile` は `eclipse-temurin:25-jre-noble`（Ubuntu 24.04 / glibc 2.39 + `libstdc++6` + Noto Sans CJK JP 日本語フォント）をベースにしており、`jdave` のネイティブライブラリおよび日本語画像レンダリングがそのまま動作します。

```bash
# イメージビルド
docker build -t ohagi-bot .

# コンテナ起動（環境変数や認証ファイルを必要に応じてマウント）
docker run -d \
  --name ohagi-bot \
  --restart unless-stopped \
  -p 8080:8080 \
  -e GOOGLE_APPLICATION_CREDENTIALS=/secrets/gcp-sa.json \
  -v /path/to/gcp-sa.json:/secrets/gcp-sa.json:ro \
  ohagi-bot
```

起動に成功すると、ログに以下のように出力されます：
```text
INFO  jp.simplespace.discord.OhagiBot - 正常に動作しています。
```

---

### 5. 起動後の初期設定（機能フラグの有効化）

AI 系機能・外部連携機能はデフォルトで **OFF** になっています。利用するサーバーでボット管理者が `/mod feature enable` を実行して有効化してください。

| Feature Key | 機能 |
|---|---|
| `watch_system` | メンバー監視・処罰システム（`/watch`, `/voteban`, `/ticket`） |
| `vc_live_chat` | VC リアルタイム AI 会話（`/live`） |
| `ai_chat` | メンション・返信による通常 AI チャット |
| `calendar` | カレンダー機能（`/calendar`） |
| `rvc` | RVC / UVR 音声処理（`/rvc`） |

---

## 関連ドキュメント

- [Watch システム 管理者向けガイド](docs/watch-system-admin-guide.md)
- [Watch システム 設計書](docs/watch-system-design.md)
