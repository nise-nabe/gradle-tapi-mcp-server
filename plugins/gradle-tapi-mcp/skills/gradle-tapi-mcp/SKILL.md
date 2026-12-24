---
name: gradle-tapi-mcp
description: >-
  Query and run Gradle builds through the gradle-tapi-mcp-server MCP tools with
  token-efficient defaults. Use when the gradle MCP server is configured, when
  verifying builds/tests via MCP, when resolving runtime Gradle/Java versions,
  or when supplementing project-context-ingestion with live Tooling API state.
---

# Gradle Tooling API MCP

Gradle プロジェクトの**実行時状態**を MCP 経由で取得・実行する。宣言（`build.gradle.kts` 等）は `project-context-ingestion` を先に使い、MCP は解決済みバージョン・ビルド成否・タスク実行・ソース locate に使う。Idea keep-set 以外のバージョン（Kotlin / plugin など）は `artifacts[]` + `downloadSources: true` で索引し、`gradleUserHome` を直接読まない。

## 前提

1. `gradle` MCP サーバーが有効であること（グローバル: `~/.cursor/mcp.json`、またはプロジェクトの `.cursor/mcp.json`）
2. JAR がビルド済みであること（`gradle-tapi-mcp-server` で `./gradlew jar`）
3. 接続前に `gradle_connection_status` で `connected: true` を確認。未接続なら `gradle_connect` または `GRADLE_PROJECT_DIR=${workspaceFolder}`

グローバル設定では `${workspaceFolder}` が開いている Gradle プロジェクトを指す。設定例は [README.md](https://github.com/nise-nabe/gradle-tapi-mcp-server/blob/main/README.md) を参照。

サーバーは既定ですべてのツールを登録する。小さいコンテキストでは起動引数 `--tools=minimal` または環境変数 `GRADLE_TAPI_TOOLS`（CLI が優先）で絞れる。`minimal` は `gradle_run_tasks` / `gradle_run_tests` / `gradle_get_build_status` / `gradle_get_project_overview` / `gradle_cancel_build`。ツール名とプロファイルは和集合（例: `minimal,gradle_connect`）。不明な名前は起動時に stderr で失敗する。リソースは絞られない。

## 複数プロジェクト

1 つの MCP プロセスで複数 Gradle プロジェクトを同時に扱える。

1. 各 repo で `gradle_connect`（他プロジェクトの接続は維持される）
2. ツール呼び出しに `projectDirectory` を指定（省略時は `GRADLE_PROJECT_DIR`）
3. `gradle_connection_status` 引数なし → `connections[]` と `defaultProjectDirectory`
4. 別プロジェクトへの同時バックグラウンドビルドは `projectDirectory` 付きで `background: true`

## ワークフロー（トークン節約順）

```
1. gradle_connection_status              # runtimeStackAvailable=true 時は gradleVersion / javaHome / javaVersion。false なら refresh=true または gradle_get_build_environment。全接続一覧 + refresh=true は接続ごとに 1 回 fetch
2. gradle_get_build_environment          # 解決済み Gradle/Java + javaVersion + versionInfo（Gradle 9.4+、軽量）
3. gradle_get_project_overview           # モジュール階層 + taskCount（軽量、projectPath / buildTreePath / maxDepth / maxChildren 可。Gradle 9.4+ は一部失敗時 partial+failures）
4. [必要時] gradle_run_tasks ["build"]   # ビルド検証
5. [必要時] gradle_run_tests [...]       # クラス / メソッド / パターン指定
```

**重いツールは必要なときだけ**

| 目的 | ツール | オプション |
|------|--------|-----------|
| タスク一覧 | `gradle_get_project_model` | `includeTasks=true` |
| タスク説明付き | 同上 | `+ includeTaskDetails=true` |
| 絞り込み | 同上 / `gradle_get_build_invocations` | `projectPath`, `buildTreePath`, `taskGroup`, `taskNamePrefix`, `maxTasks` |
| セレクタ | `gradle_get_build_invocations` | `includeTaskSelectors=true` |
| Publications | `gradle_get_project_publications` | — |
| 依存解決グラフ | `gradle_get_dependency_resolution` | `configuration` 省略で resolvable/consumable 一覧。指定時はグラフ。任意で `dependency` フィルタ、`projectPath` |

`gradle_get_project_model` と `gradle_get_build_invocations` を引数なしで連続呼び出ししない。大規模プロジェクトでは `projectPath`（例: `:plugin`）で接続ビルド内のサブツリーに絞る。included / `buildSrc` は `gradle_get_gradle_build` で `buildTreePath` を確認してから overview/model/invocations/publications に渡す。

## MCP ツール発見（トークン節約）

Cursor の `mcp_get_tools` 利用時:

1. 呼ぶ直前に `server` + `toolName` でフルスキーマ取得（サーバー ID が不明なら `pattern`）
2. **引数なし**のカタログ取得は最後の手段（トークン消費が大きい）
3. `server` のみ（全スキーマ一括）は避ける

詳細パラメータは [reference.md](reference.md)（Layer 3）。ツール `description` はサマリ（Layer 1）。

## project-context-ingestion との役割分担

| 情報 | 先に読む場所 | MCP で補う |
|------|-------------|-----------|
| 宣言バージョン（Kotlin, Boot, plugins） | `libs.versions.toml`, `build.gradle.kts` | —（制約の数字だけ。ソースは次行） |
| 任意 GAV のソース（依存に無いバージョン・Kotlin / plugin 本体含む） | — | `gradle_index_dependency_sources` の `artifacts[]` + `downloadSources: true` |
| 解決済み Gradle/Java | — | `gradle_get_build_environment` / `gradle_get_java_runtimes` |
| 別 Gradle ランタイム | — | `gradle_connect` の `gradleVersion` のあと `gradle_get_build_environment` |
| モジュール構成 | `settings.gradle.kts` | `gradle_get_project_overview` |
| 解決可能な configuration 名 | — | `gradle_get_dependency_resolution`（`configuration` 省略） |
| 解決済み依存グラフ | — | `gradle_get_dependency_resolution`（`configuration` 指定） |
| composite / includeBuild | `settings.gradle.kts` | `gradle_get_gradle_build`（構造）+ `buildTreePath` で overview |
| ビルド成否 | — | `gradle_run_tasks` |
| 全タスク探索 | 通常は不要 | `includeTasks` + フィルタ |

MCP の結果で brief を作るときは、ファイルから得た **宣言** と MCP の **実行時** を混同しない。

**`gradleUserHome` をエージェントが歩かない。** `gradle_get_build_environment` が返すパスや `~/.gradle/caches` / `wrapper/dists` / `jdks` を `ls` / Read してバージョンやソースを探さない。キャッシュ探索はサーバーが行う。ツール引数 `gradleUserHome` は接続中プロジェクトのキャッシュホームと一致する場合だけ受け付けられ、調査対象ディレクトリではない。詳細は [別バージョン・非依存のソース](#別バージョン非依存のソース)。

## ツール早見表

| ツール | 用途 |
|--------|------|
| `gradle_connect` | プロジェクトルートへ接続 |
| `gradle_connection_status` | 接続確認（キャッシュのみ。`runtimeStackAvailable=false` 時は `refresh=true` で実行時スタック取得。全接続一覧 + `refresh=true` は接続数ぶん fetch） |
| `gradle_disconnect` | 切断 |
| `gradle_get_build_environment` | Gradle/Java 実行環境（`versionInfo` は Gradle 9.4+ で `gradle --version` 相当テキスト） |
| `gradle_get_java_runtimes` | デーモン Java + `javaToolchains`（JDK 選定・toolchain 調査向け） |
| `gradle_get_help` | Gradle CLI ヘルプ（`gradle --help` 相当；Gradle 9.4+） |
| `gradle_get_build_cache_status` | Build Cache / Configuration Cache 設定とローカルキャッシュ概要 |
| `gradle_get_project_overview` | 階層 + taskCount（`projectPath` / `buildTreePath` 可。Gradle 9.4+ は一部失敗時 `partial`+`failures`） |
| `gradle_get_gradle_build` | GradleBuild 全体（composite / includeBuild 向け、`projectPath` / `buildTreePath` 不可。Gradle 9.4+ は一部失敗時 `partial`+`failures`） |
| `gradle_get_project_model` | プロジェクトモデル（タスクはデフォルト省略、`projectPath` / `buildTreePath` 可。Gradle 9.4+ は一部失敗時 `partial`+`failures`） |
| `gradle_get_build_invocations` | 実行可能タスク（セレクタはデフォルト省略、`projectPath` / `buildTreePath` 可。Gradle 9.4+ は一部失敗時 `partial`+`failures`） |
| `gradle_get_project_publications` | Publications（`buildTreePath` 可。Gradle 9.4+ は一部失敗時 `partial`+`failures`） |
| `gradle_get_dependency_resolution` | `ResolutionResult` 依存グラフ（タスクなし）。`configuration` 省略で一覧、指定時はグラフ。任意 `dependency` / `projectPath`。既定 cap 500 / 200 |
| `gradle_run_tasks` | タスク実行 |
| `gradle_run_tests` | JVM テスト実行（クラス / メソッド / パターン） |
| `gradle_list_builds` | 直近の MCP ビルド一覧（メモリ + `.gradle/mcp-builds/`、TAPI 不要） |
| `gradle_get_build_status` | バックグラウンドビルドの進捗確認 |
| `gradle_cancel_build` | バックグラウンドビルドのキャンセル（CancellationToken） |
| `gradle_index_dependency_sources` | 依存ソース索引（Idea / `artifacts[]` / `sourcePaths[]`）。`background: true` で `indexId` 即時返却、フォアグラウンドは ~45s で detach。`projectPath` で Idea モジュール絞り込み。`tokenMode=all`（既定・コメント含む）または `idents`。`downloadSources: true` で不足分を取得（既定 Maven Central、社内は `sourcesRepositories`） |
| `gradle_get_dependency_sources_index_status` | バックグラウンド / detach 索引ジョブを `indexId` でポーリング |
| `gradle_search_dependency_sources` | 依存ソース上の単純名 exact locate（要事前 index）。`limit` 省略=無制限、`0`=空 |
| `gradle_search_dependency_sources_multi` | 複数名 OR locate（dedup + `matchedQueries`）。`limit` / `perQueryLimit` 対応（`per_query_limit` エイリアス） |
| `gradle_read_dependency_source` | 検索ヒットの `gav`+`path`（任意で `line`）から UTF-8 スニペット。`contextLines` 既定 10。`line` 省略は先頭から `maxLines`（既定 200）。Idea ディレクトリ / `sourcePaths` はヒットの `sourceRoot` を利用 |

依存ソース検索: 先に `gradle_index_dependency_sources`、続けて `gradle_search_dependency_sources` または `gradle_search_dependency_sources_multi`、必要なら `gradle_read_dependency_source`。索引は `.gradle/mcp-dependency-sources/<tokenMode>/`（`manifest.json` / `formatVersion`）。mode 不一致時は暗黙 reindex しない。大規模リポジトリでは `background: true` + `gradle_get_dependency_sources_index_status`、または `projectPath` / `artifacts[]` / `sourcePaths[]`、初回は `tokenMode: idents` を優先。`artifacts[]` でローカルに無い `*-sources.jar` は `downloadSources: true` で取得（既定 Maven Central。社内ミラーは `sourcesRepositories` に Maven レイアウトの base URL のみを渡し Central は試さない。`user:token@` で Basic 認証可）。検索は単純名の exact match のみ（FQN / プレフィックス / ワイルドカード不可）。

エンドユーザー向けの正規ワークフロー（JSON 例付き）はリポジトリ [docs/dependency-sources.md](../../../../docs/dependency-sources.md)。詳細な引数は [reference.md](reference.md)。

## MCP resources（任意）

ホストが `resources/read` でスナップショットを先読みできる。URI は `gradle-tapi://{URL エンコードしたプロジェクトルート}/…`。Phase 1 は `connection/status`、`environment`、`overview`、`builds/{buildId}/status`、`builds/recent`。いずれも既存ツールと同じハンドラ（`application/json`）。**クライアントが resource をアタッチするまでエージェントはツールを使い続ける。** ツールは削除・非推奨にしない。`resources/list` は **起動時に接続済み** のプロジェクト（多くは `GRADLE_PROJECT_DIR` 自動接続）の具体 URI。後からの `gradle_connect` は list に出ない（`listChanged` オフ）。templates 経由の `resources/read` は有効。実行中 MCP ビルドがあるプロジェクトの `overview` はツールと同じく拒否（JSON-RPC `data.error.code` = `BUILD_ALREADY_RUNNING`、古いツリーは返さない）。

## 別バージョン・非依存のソース

Idea keep-set（引数なし / `projectPath` のみ）は **今のプロジェクトの Idea モデルに付いている依存ソース** だけを索引する。次の調査は Idea keep-set では足りない:

| 調べたいもの | MCP |
|--------------|-----|
| プロジェクトに無いバージョンのライブラリ / Kotlin stdlib / plugin 本体（Maven 座標があるもの） | `artifacts[]` に GAV を明示（グラフに無くてよい）+ `downloadSources: true` |
| 現在接続中の Gradle / Java | `gradle_get_build_environment` / `gradle_get_java_runtimes` |
| 別 Gradle バージョンの実行時スタック | 必要なら `gradle_disconnect` のあと `gradle_connect` で `gradleVersion` を指定し、`gradle_get_build_environment`。ソース調査のためだけにセッションの接続 Gradle を切り替えない |
| ワークスペースや手元 zip など **既知パス** の tree/jar | `sourcePaths[]`（任意で GAV ラベル） |

`artifacts[]` はプロジェクトの解決グラフに載っている必要はない。サーバーが Maven local / 接続中プロジェクトの Gradle user home（`caches/modules-2/files-2.1`）/ MCP jars cache を内部参照し、無ければ `downloadSources: true` で取る。エージェントが `gradleUserHome` 配下を列挙しない。

`sourcePaths[]` はパスが既に分かっているときだけ使う。`gradleUserHome` や `wrapper/dists` を探索してパスを発見する用途ではない。

```json
{
  "tokenMode": "idents",
  "downloadSources": true,
  "artifacts": [
    { "group": "org.jetbrains.kotlin", "name": "kotlin-stdlib", "version": "2.0.21" }
  ]
}
```

→ `gradle_index_dependency_sources`（プロジェクトが別の Kotlin でも可）。続けて `gradle_search_dependency_sources` / `gradle_read_dependency_source`。

## 実行系の出力

`gradle_run_tasks` / `gradle_run_tests` はデフォルトで `stdout` / `stderr` を返さない（`includeOutput=false`）。`outcome`・`buildSummary`・失敗情報のみ返し、`UP-TO-DATE` などのタスクログは含めない。ログが必要なときは `includeOutput=true`。

- 出力ありのとき: `stdout` / `stderr` は文字列（CRLF は LF に正規化）、`maxOutputChars` 既定 8000
- 切り詰め時: 先頭に `... [truncated N chars] ...`、フラグ `stdoutTruncated`, `stdoutTotalChars`
- フォアグラウンド応答: `outcome`（`SUCCESS`/`FAILED`）、`buildSummary`（Gradle サマリー行）
- 詳細 progress は `includeProgress=true` のときのみ（デフォルト false）
- メソッドごとの開始・終了時刻は `includeTestTimings=true` のときのみ（デフォルト false、メモリ上のみ、最大 100 件）。`recentEvents` / `failedTests` とは別配列。`methodName` は Tooling API の記述子（JUnit 5 は `()` や `[n]`）。コンテナの `durationMs` は子を含むので合算しない。キャンセル要求時に実行中で、その後 skipped になったテストは除外する。`gradle_run_tasks` の UP-TO-DATE / FROM-CACHE は `recorded` の空リスト（`gradle_run_tests` は選択テストを毎回再実行）。再試行は別エントリのまま。最終的に成功した再試行は `flakyTests` で、`testFailures` には残さない
- 末尾を残す: `tailOutput=true`（デフォルト）

失敗時は `failedTasks` / `buildSummary.failureSummary` / `problems` / `failureCategory` を先に確認する。`status: failed` + `failureCategory: GRADLE_TASK` では capped な Problems API `problems` がデフォルトで付く（`includeProblems` / `includeProgress` 不要）。`problems` の各要素は Gradle が渡せば `groupPath`（Gradle problem group 名、root 順）と `originLocations` / `contextualLocations` の `path` / `line` を含む。`problems` が空なら `includeProblems: true` で再ポーリングする。コンパイラ診断のために shell `./gradlew` へ切り替えない。タスク開始前の `failureCategory: TOOLING_CONNECTION`（デーモン起動失敗など）では、`error` が Tooling API のラッパー（`Could not execute build using connection to Gradle distribution '...'`）の後ろに例外チェーン中の最初の原因を `Cause: ...` として付けて返す。`includeOutput` の末尾は Kotlin の `Compilation error. See log for more details` しか出ないことが多く、Problems を読まないと診断できない。実行中の `liveProblems` は `includeProblems: true`。詳細ログが必要なら `includeOutput=true` を付ける。バックグラウンド実行中は `gradle_get_build_status` で再ポーリングすれば取得できる（メモリ上の実行中ビルドはライブ出力あり）。**ディスクのみのポーリング**（MCP 再起動後やメモリ evict 後）では `includeOutput=true` でも **ビルド完了まで stdout/stderr は空**（MCP が `finalizeBuild` でログを書くまで）。フォアグラウンド実行では同じ `gradle_run_*` 呼び出しに `includeOutput=true` を付けて再実行する。完了ビルドでは `includeProgress` なしでも `failedTaskCount` / `failedTasks` が返る。

## ディスク永続化と `gradle_get_build_status`

バックグラウンドビルドは `<project>/.gradle/mcp-builds/<buildId>/` に記録される（Gradle init script + MCP 終了時書き込み）。

| フィールド | memory | disk |
|-----------|--------|------|
| `statusSource` | `"memory"` | `"disk"` |
| `liveProgress` | なし | `false` |
| `progressAvailable` | なし | あり |
| `recordDirectory` | 実行中マージ時はあり | 絶対パス |

**ステータス解決**: 実行中はメモリの `status` を優先し、ディスクの `events.ndjson` からタスク進捗をマージする。メモリとディスクが食い違うとき（例: `gradle_disconnect` で MCP が `cancelled` としたが Gradle が走り続けた）は **ディスクの `gradle-result.json` を優先**。Gradle が `running` のまま MCP が終端確定し、`events.ndjson` に MCP `finishedAt` 以降のイベントが無い場合は **MCP 終端ステータス**（デーモン停止の可能性）。例外: `gradle-result.json` が `succeeded` でも Gradle 出力が `BUILD FAILED`（例: タスク完了後にビルドサービスの close が失敗し、失敗タスク 0 件）なら MCP の `failed` を採用し `error` を返す。

**永続化の正**:
- 実行中ステータス → `gradle-result.json`（init script）
- 終端 `buildSummary` → `mcp-result.json`、なければ `stdout.log` をパース
- 実行中のディスク進捗 → `events.ndjson`（タスク + テストイベント）
- Gradle 終端 `failed` の `failedTaskCount` / `failedTasks` → `events.ndjson`（MCP 終端時は `mcp-result.json`）

**`projectDirectory`**: メモリ evict 後に別プロジェクトへ接続しているとき、ディスクのみの `gradle_get_build_status` で `.gradle/mcp-builds/<buildId>/` を探すプロジェクトルート。

## 長時間ビルドの進捗確認

`build` や `test` が長いときは `background: true` を付けて起動し、返ってきた `buildId` で `gradle_get_build_status` をポーリングする。

```json
{ "tasks": ["build"], "background": true }
```

→ `gradle_run_tasks`（即座に `buildId` を返す）

```json
{ "buildId": "<id>" }
```

→ `gradle_get_build_status`（`status`, `outcome`, `buildSummary`；失敗時は `problems` / `failureKind` / `failureCategory` も；`stdout`/`stderr` は `includeOutput=true` 時のみ—ディスクのみポーリングでは完了まで空；`progress` は `includeProgress=true` 時のみ—実行中はメモリと disk の `events.ndjson` をマージ；`recordDirectory` で `.gradle/mcp-builds/<buildId>/` を参照可能；`statusSource` は常に付与）

**待ち方:** 数分かかるビルドで `waitUntilComplete: true` を長時間（例: 3 分）にしない。`waitTimeoutMs` は **サーバー側のみ**（デフォルト 30s / 上限 60s）で、MCP クライアントの transport timeout（Cursor の `-32001` など、多くは ~90s）とは別物。長い 1 回待ちは「MCP 死亡」に見えやすい。短い待ちか、待ちなしポーリングを繰り返す。タイムアウト時は `waitTimedOut` / `waitedMs` / `hint` が返り、ビルドは継続中のまま。待ちなしの status はメモリ/ディスク読み取りのみで Tooling API をブロックしない。

**フォアグラウンド自動デタッチ:** `background: false` のまま長時間かかるビルドは、MCP クライアント timeout 前（既定 ~45s）に `detached: true` と `buildId` を返し、バックグラウンド継続する。コールドな IntelliJ Platform テストや初回 `build` は **`background: true` を明示**するのが安全。

**ポーリング時のトークン節約:** `status: running` の間は `gradle_get_build_status` に `includeOutput: true` を付けない（デバッグ時以外）。ライブログは `sinceStdoutOffset` / `sinceStderrOffset`、失敗時は `testFailures` / `flakyTests` / `buildSummary` / `problems` / `failureCategory` を先に読む。再試行で成功したテストは `flakyTests` であり、ビルドは失敗にしない。`GRADLE_TASK` で `problems` が空なら `includeProblems: true` で再ポーリングし、CLI で再実行しない。

`buildId` は必須（並行ビルド時の取り違え防止）。**同一 `projectDirectory` では MCP ビルドは同時に 1 本だけ実行**される。2 本目の `background: true` は enqueue（`status: queued`、`queueIfBusy` は background 時デフォルト true）。フォアグラウンド衝突や `queueIfBusy: false` は `BUILD_ALREADY_RUNNING`（`error.activeBuildId` 等が付く場合あり）。終端ステータスになった瞬間にゲートは解放される（grace なし）。別プロジェクトへの並行ビルドはサーバー側上限まで可能。同一 checkout で MCP と shell の `./gradlew` を並行しないこと（IntelliJ Platform の `:plugin:test` は sandbox 競合でハングしやすい）。上限到達時も `BUILD_ALREADY_RUNNING` が返り、`activeBuildIds`（単一時は `activeBuildId` も）で占有ビルドを特定できる。不要になったら `gradle_cancel_build` で停止し、`gradle_get_build_status` を `running` でなくなるまでポーリングして終端ステータス（`cancelled` / `succeeded` / `failed`）を確認する。キャンセルで中断されたタスク・テストは Gradle 上は失敗扱いでも `failed` にはならず `cancelled`（`failureKind: CANCELLED`）になり、`TASK_CANCEL` / `TEST_CANCEL` イベントとして記録され失敗件数には数えない。

`buildId` を失ったときは `gradle_list_builds` で直近の MCP ビルドを探し、見つかった `buildId` で `gradle_get_build_status` をポーリングする。TAPI 接続は不要（メモリ上のビルドは常に含まれる。ディスク走査は `projectDirectory`、接続中プロジェクト、または `GRADLE_PROJECT_DIR` を使用）。`projectDirectory` を明示する場合は、接続中プロジェクトまたは `GRADLE_PROJECT_DIR` で許可境界が定義されている必要がある（未定義だと `INVALID_ARGUMENT`）。

`gradle_connect` と `gradle_get_build_cache_status`、およびモデル照会ツール（`gradle_get_project_overview` 等）は、同一 `projectDirectory` で MCP ビルド実行中は拒否される。

## テスト実行と並行性

**同一 `projectDirectory` では MCP ビルドは同時に 1 本だけ実行される。** クライアントが同一ターンで `background: true` の `gradle_run_*` を並列送信すると、2 本目以降は enqueue（`status: queued`）。`queueIfBusy` は `background: true` のときデフォルト true。フォアグラウンドの衝突、または明示的な `queueIfBusy: false` は `BUILD_ALREADY_RUNNING`（`error.activeBuildId` 等で占有ビルドを特定可能）。フォアグラウンドの次の開始は終端待ちか `gradle_cancel_build`。バックグラウンド連鎖はキューをポーリングする。

| やりたいこと | 可否 | やり方 |
|-------------|------|--------|
| 同一プロジェクトで複数テストを並列の別呼び出しで起動 | **不可** | 1 回の `gradle_run_tests` にまとめる（下記） |
| 同一プロジェクトで複数クラス／メソッドを 1 回で実行 | **可** | `testMethods` / `testClasses` / `includePatterns` |
| 複数 Test タスク（`:test` + カスタム `JvmTestSuite` `fastTest` 等）を 1 回で実行 | **可** | `tasks: [":mod:test", ":mod:fastTest"]` + `includePatterns` |
| テストスイート全体（クラス指定なし） | **可** | `gradle_run_tasks`（`gradle_run_tests` にセレクタなしは `INVALID_ARGUMENT` + `hint`） |
| マルチモジュールで `taskPath`/`tasks` なし | **条件付き** | 一意なら `taskPath` を推論（`taskPathInferred: true`）。曖昧・不一致なら `INVALID_ARGUMENT` に `suggestedTaskPaths`（最大 20 件、超過時 `suggestedTaskPathsTruncated: true`）と `hint`。全件は `gradle_get_project_model` + `includeTasks=true` |
| 別 `projectDirectory` への並列テスト | **可** | 各プロジェクトで `background: true`（サーバー上限まで） |
| 順次実行（フォアグラウンド） | **可** | 前のビルド完了を待つか `gradle_cancel_build` で停止してから次を起動 |
| 順次実行（キュー） | **可（推奨）** | `background: true` で enqueue（`queueIfBusy` は省略可。`status: queued` → ポーリング） |

`compile → test` のように別ステップを連鎖するときは、`background: true` だけで 2 本目以降が enqueue される（`queueIfBusy` は省略可。同一ターンの並列送信も吸収）。キュー深さ上限はプロジェクトあたり 3。飽和時は `BUILD_QUEUE_FULL`。フォアグラウンドのまま、または明示的な `queueIfBusy: false` では拒否。

```json
{ "tasks": ["compileKotlin"], "background": true }
```

→ `gradle_run_tasks`

```json
{ "tasks": [":plugin:test"], "background": true }
```

→ `gradle_run_tasks`（スイート全体。`gradle_run_tests` には `testClasses` / `testMethods` / `includePatterns` が必要）

複数テストを検証するときは **別 tool 呼び出しに分けず、1 回の `gradle_run_tests` にまとめる**のが正攻法。Gradle は 1 本の TestLauncher ビルド内で選択したテストを実行する。

```json
{
  "testMethods": {
    "com.example.FooTest": ["shouldWork", "shouldFail"],
    "com.example.BarTest": ["testX"]
  }
}
```

複数クラス全体を走らせる場合は `testClasses` に列挙する。パターン指定なら `includePatterns` + `tasks` を使う。

**セレクタ早見表**

| 目的 | 引数 |
|------|------|
| 1 つの Test タスク + クラス | `taskPath` + `testClasses` |
| 1 つの Test タスク + メソッド | `taskPath` + `testMethods` |
| カスタム suite（`fastTest`）のみ | `taskPath: ":mod:fastTest"` または `tasks: [":mod:fastTest"]` + `includePatterns` |
| `:test` と `fastTest` をまとめて 1 MCP ビルド | `tasks: [":mod:test", ":mod:fastTest"]` + `includePatterns` |
| スイート全体（フィルタなし） | `gradle_run_tasks` with `tasks: [":mod:test"]` |

別リポジトリを並列検証する場合のみ、各 `projectDirectory` で `gradle_connect` したうえで `background: true` の `gradle_run_tests` を並列起動する（[複数プロジェクト](#複数プロジェクト) 参照）。

## 典型的な呼び出し

**スタック確認（軽量）**

```json
{}
```

→ `gradle_get_build_environment`

**マルチモジュール把握**

```json
{}
```

→ `gradle_get_project_overview`

**Build Cache 調査（ビルド不要）**

```json
{}
```

→ `gradle_get_build_cache_status`

Configuration Cache 互換性まで試す場合:

```json
{ "probeConfigurationCache": true }
```

**ビルド検証**

```json
{ "tasks": ["build"] }
```

→ `gradle_run_tasks`

**テストスイート全体**（セレクタなし）

```json
{ "tasks": [":mod:test"] }
```

→ `gradle_run_tasks`（`gradle_run_tests` はクラス / メソッド / パターン指定用。セレクタなしは `INVALID_ARGUMENT` + `hint`）

**テストクラス指定**

```json
{ "testClasses": ["com.example.FooTest"] }
```

→ `gradle_run_tests`

**テストメソッド指定（推奨）**

```json
{ "testMethods": { "com.example.FooTest": ["shouldWork"] } }
```

→ `gradle_run_tests`

**複数クラス／メソッドを 1 回で実行（同一プロジェクトの並列別呼び出しの代わり）**

```json
{
  "testMethods": {
    "com.example.FooTest": ["shouldWork"],
    "com.example.BarTest": ["testX", "testY"]
  }
}
```

→ `gradle_run_tests`（1 本の MCP ビルド。`background: true` なら `buildId` でポーリング）

**テストメソッド指定（`testClasses` の Class.method 形式—自動正規化）**

```json
{ "testClasses": ["com.example.FooTest.shouldWork"] }
```

→ `gradle_run_tests`（内部で `testMethods` に変換）

**テストパターン指定**（`tasks` 必須）

```json
{ "tasks": [":app:test"], "includePatterns": ["com.example.*"] }
```

→ `gradle_run_tests`

**複数 Test タスク／カスタム suite を 1 回で**（`JvmTestSuite` の `fastTest` など）

```json
{
  "tasks": [":plugin-route-analysis:test", ":plugin-route-analysis:fastTest"],
  "includePatterns": ["com.example.FooTest", "com.example.FooParseTest"],
  "background": true
}
```

→ `gradle_run_tests`（1 本の MCP ビルドで両 suite）

**ビルド系タスクだけ列挙**

```json
{
  "includeTasks": true,
  "taskGroup": "build",
  "maxTasks": 20
}
```

→ `gradle_get_project_model`

## エージェント向け brief テンプレート

MCP だけでなくファイルも読んだうえで、次の形式で要約する:

```markdown
## Gradle runtime (MCP)
- Gradle: {gradleVersion} @ {gradleUserHome}
- Java: {javaVersion} @ {javaHome}
- Connected project: {projectDirectory}

## Project shape (MCP overview)
- Root: {name} ({path}), taskCount: {n}
- Children: {child paths or "none"}

## Verification
- build: {outcome} — {buildSummary.resultLine}
- notes: {truncated output summary if any}
```

## トラブルシュート

| 症状 | 対処 |
|------|------|
| `error.code: NOT_CONNECTED` | `gradle_connect` または MCP 再起動 |
| `error.code: BUILD_ALREADY_RUNNING` | フォアグラウンド衝突、`queueIfBusy: false`、モデル照会とビルドの競合、またはグローバル上限。`error.activeBuildId` で `gradle_get_build_status` に直行可能（`activeStatus` は occupying レコードの `running`/`queued`）。グローバル上限時は `activeBuildIds` 配列の場合あり。完了待ち、`gradle_cancel_build` で停止、複数テストを 1 回の `gradle_run_tests` にまとめる、または `background: true` で enqueue（[テスト実行と並行性](#テスト実行と並行性)）。shell `./gradlew` へ切り替えない |
| `error.code: BUILD_QUEUE_FULL` | 同一プロジェクトのキューが飽和（queued 上限 3）。`error.activeBuildId` 等で占有ビルドを特定可能。`gradle_cancel_build` で不要な `buildId` を止めるか、完了を待つ |
| `gradle_disconnect` で MCP が cancelled 確定 | ディスクの `gradle-result.json` を優先して再ポーリング；Gradle がまだ走っていれば `running` に戻る |
| 応答が巨大 | `includeTasks` / `includeTaskSelectors` を false のままにする |
| ファイルと Java バージョン不一致 | toolchain 宣言（ファイル）と daemon の Java（MCP）を両方記載 |
| 依存に無いバージョンを `~/.gradle` から探す | `artifacts[]` + `downloadSources: true`。Gradle/Java は `gradle_get_build_environment`。`gradleUserHome` を Read しない |

## 関連スキル

- `project-context-ingestion` — ビルドファイルから制約を抽出（MCP より先）
- `gradle-build-script` — `build.gradle.kts` / catalog の編集時
