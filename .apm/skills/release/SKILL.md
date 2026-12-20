---
name: release
description: >-
  gradle-tapi-mcp-server の GitHub リリース手順。既存タグの確認、バージョン決定、
  バージョン bump PR、JAR ビルド、タグ付け、GitHub Release 作成、launcher metadata の
  SHA-256 更新まで。リリース作業や「次のバージョンは？」と聞かれたときに使う。
---

# gradle-tapi-mcp-server リリース

GitHub 上の lightweight tag `vX.Y.Z` と **Release アセット**（fat JAR）を公開する手順。
`main` はブランチ保護のため、直接 push せず PR 経由でバージョン bump する。

## 既存リリースの確認

タグ一覧や日付はコマンドで確認する（スキル内の固定表は陳腐化しやすいため、正本はリモートのタグと Release）。

```bash
git fetch origin --tags
LATEST_TAG="$(git tag -l --sort=-v:refname | head -1)"
echo "Latest tag: ${LATEST_TAG}"
git tag -l --sort=-v:refname
git log "${LATEST_TAG}"..main --oneline   # 未リリースコミット
```

Release 一覧は **cursor-github** `list_releases`（`owner`: `nise-nabe`, `repo`: `gradle-tapi-mcp-server`）で確認する。最新の非 prerelease は `get_latest_release`、タグは `list_tags`。cursor-github が使えないときだけ `gh release list --repo nise-nabe/gradle-tapi-mcp-server` にフォールバックする。

`server/build.gradle.kts` の `version` が最新タグと一致していることを確認する。一致しない場合は未リリースの変更が `main` に積まれている。

## バージョン方針（SemVer 0.x）

このリポジトリの慣習: **0.x では原則パッチ bump**（`0.2.0` → `0.2.1` → `0.2.2`）。複数の feat がまとまっているときのみ `0.(y+1).0` を検討する。

| 変更の種類 | 例 | 推奨 bump |
|-----------|-----|-----------|
| 破壊的変更・大きな API 変更 | MCP ツール削除、応答形式の破壊 | `0.(y+1).0` または将来 `1.0.0` |
| 新機能・目立つ改善 | 新 MCP ツール、進捗メタデータ | `0.y.(z+1)`（原則） |
| バグ修正・リファクタ・依存更新 | `fix:`, `refactor:`, `build(deps):` | `0.y.(z+1)` |

`main` 上の未リリースコミットを `git log vLATEST..main --oneline` で確認し、変更量に応じて次バージョンを決める。

## リリース対象ファイル

バージョン文字列（JAR名・marketplace・plugin）は **bump PR で一度に揃える**。SHA-256 だけは公開した Release アセットが必要なので、そのあと別 PR にする。

bump PR で `server-release.json` の **version だけ**先に上げない。GitHub Release がまだ無いあいだ plugin ランチャが 404 または SHA 不一致になる。

### バージョン bump PR（必須）

| ファイル | 変更内容 |
|---------|---------|
| `server/build.gradle.kts` | `version = "X.Y.Z"`（JAR `Implementation-Version` / MCP `initialize` serverInfo に反映） |
| `README.md` | JAR パス例 2 箇所（`server/build/libs/gradle-tapi-mcp-server-X.Y.Z.jar`） |
| `docs/configuration.md` | `java -jar gradle-tapi-mcp-server-X.Y.Z.jar` 例 |
| `.cursor-plugin/marketplace.json` | marketplace `metadata.version` と plugin `version` |
| `.agents/plugins/marketplace.json` | plugin `version`（このカタログに `metadata.version` は無い） |
| `.github/plugin/marketplace.json` | marketplace `metadata.version` と plugin `version` |
| `plugins/gradle-tapi-mcp/plugin.json` | plugin `version` |
| `plugins/gradle-tapi-mcp/apm.yml` | `version`（plugin.json と同期必須。ずれると `apm install` が "conflicting apm.yml fields: version" で失敗する） |
| `plugins/gradle-tapi-mcp/.cursor-plugin/plugin.json` | plugin `version` |
| `plugins/gradle-tapi-mcp/.codex-plugin/plugin.json` | plugin `version` |
| `plugins/gradle-tapi-mcp/.devin-plugin/plugin.json` | plugin `version` |
| `AGENTS.md` | JAR パス例（`server/build/libs/gradle-tapi-mcp-server-X.Y.Z.jar`） |
| `apm.lock.yaml` | plugin manifest 変更後に `apm install` で更新 |

コミットメッセージ: `chore(release): bump version to X.Y.Z`

### GitHub Release 後の SHA PR（Cloud / plugin ランチャ）

公開アセットのハッシュが取れてから更新する:

| ファイル | 変更内容 |
|---------|---------|
| `plugins/gradle-tapi-mcp/server-release.json` | `version` と `sha256` を同時に |
| `.apm/skills/gradle-tapi-mcp/SKILL.md` | bootstrap の `release vX.Y.Z`（launcher が配る JAR に合わせる） |

SHA-256 は **GitHub Release にアップロードする JAR** から取得する。Release 作成直後に保存する（`main` が進んだあと再ビルドしない）。

```bash
VERSION=X.Y.Z
JAR="server/build/libs/gradle-tapi-mcp-server-${VERSION}.jar"
sha256sum "${JAR}" | awk '{print $1}'
```

Release 後にローカル JAR がない場合は、Release URL からダウンロードしてハッシュを取る:

```bash
curl -fsSL -o /tmp/release.jar \
  "https://github.com/nise-nabe/gradle-tapi-mcp-server/releases/download/v${VERSION}/gradle-tapi-mcp-server-${VERSION}.jar"
sha256sum /tmp/release.jar | awk '{print $1}'
```

`server-release.json` の SHA は **GitHub Release にアップロードした JAR** と同一であること。

`.apm/skills/` 配下の canonical skill または local APM dependency の `plugins/gradle-tapi-mcp/` を編集した PR では、コミット前に `apm install` を実行して `apm.lock.yaml` の hash を更新する。`apm install --frozen` は hash が古いままだと失敗する。

## 手順

### 1. 事前確認

```bash
git checkout main
git pull origin main
./gradlew --no-daemon build
```

CI と同等のゲート。失敗時はリリースを止める。

### 2. バージョン bump PR

```bash
git checkout -b cursor/release-X.Y.Z-<suffix>
# build.gradle.kts / README.md / docs/configuration.md / marketplace catalogs / plugin.json / AGENTS.md JAR パスを更新
# plugin manifests は local APM dependency のため lockfile hash も更新する
apm install
git add build.gradle.kts README.md docs/configuration.md \
  .cursor-plugin/marketplace.json \
  .agents/plugins/marketplace.json \
  .github/plugin/marketplace.json \
  plugins/gradle-tapi-mcp/plugin.json \
  plugins/gradle-tapi-mcp/.cursor-plugin/plugin.json \
  plugins/gradle-tapi-mcp/.codex-plugin/plugin.json \
  plugins/gradle-tapi-mcp/.devin-plugin/plugin.json \
  plugins/gradle-tapi-mcp/apm.yml \
  AGENTS.md apm.lock.yaml
git commit -m "chore(release): bump version to X.Y.Z"
git push -u origin cursor/release-X.Y.Z-<suffix>
```

`.agents/plugins/marketplace.json` は plugin `version` のみ（トップレベル `metadata.version` は無い）。Cursor / GitHub Copilot カタログは `metadata.version` と plugin `version` の両方を同じ `X.Y.Z` にする。

PR は **ManagePullRequest** で作成。`main` へマージする（`gh pr create` は ManagePullRequest が失敗した場合のみ。`cloud-github` スキル参照）。

### 3. マージ後 — JAR ビルドとタグ

```bash
git checkout main
git pull origin main
VERSION=X.Y.Z
./gradlew --no-daemon :server:jar
test -f "server/build/libs/gradle-tapi-mcp-server-${VERSION}.jar"

git tag "v${VERSION}"
git push origin "v${VERSION}"
```

タグは **マージ後の `main` HEAD** に付ける（`v0.2.1` の方式）。`v0.2.2` はリリースブランチ上にタグが付いていたが、`main` 上のマージコミットと分岐するため、以降は `main` HEAD を推奨。

### 4. GitHub Release 作成

Release 作成と JAR アセットのアップロードは built-in ツールの対象外なので `gh release create` を使う。`gh auth status` が成功していること（`cloud-github` スキル参照）。

```bash
VERSION=X.Y.Z
gh release create "v${VERSION}" \
  --repo nise-nabe/gradle-tapi-mcp-server \
  --title "${VERSION}" \
  --generate-notes \
  "server/build/libs/gradle-tapi-mcp-server-${VERSION}.jar"
```

Release 作成直後に SHA-256 を記録する（§ SHA PR 参照）。

Release 本文のテンプレ（`--notes` で上書きする場合）:

```markdown
## Assets

* `gradle-tapi-mcp-server-X.Y.Z.jar` — fat JAR for `java -jar` MCP launch

**Full Changelog**: https://github.com/nise-nabe/gradle-tapi-mcp-server/compare/vPREVIOUS...vX.Y.Z
```

`--generate-notes` はマージ PR 一覧を自動生成する。手動で追記する場合は `--notes-file` を使う。

### 5. launcher metadata の SHA 更新

Release アセット公開後、別 PR で `plugins/gradle-tapi-mcp/server-release.json` の **version と SHA-256 を同時に** 更新する。marketplace / plugin の `version` は bump PR で済んでいるので、ここでは触らない。マージ後、次回 MCP launcher 起動時から新 JAR がダウンロードされる。

```bash
git checkout -b cursor/cloud-bootstrap-X.Y.Z-<suffix>
# server-release.json に Release アセットの SHA-256 を書く
# .apm/skills/gradle-tapi-mcp/SKILL.md の release vX.Y.Z を合わせる
# canonical skill を編集したので lockfile hash も更新する
apm install
git add plugins/gradle-tapi-mcp/server-release.json \
  .apm/skills/gradle-tapi-mcp/SKILL.md apm.lock.yaml
git commit -m "chore(cloud): update launcher metadata for release vX.Y.Z"
```

### 6. リリース検証

```bash
# ダウンロード URL（launcher と同じ）
curl -fsSL -o /tmp/test.jar \
  "https://github.com/nise-nabe/gradle-tapi-mcp-server/releases/download/v${VERSION}/gradle-tapi-mcp-server-${VERSION}.jar"
sha256sum /tmp/test.jar

# 起動スモーク（任意）— AGENTS.md の E2E 手順参照
timeout 5 env GRADLE_PROJECT_DIR=/workspace java -jar /tmp/test.jar </dev/null || true
```

## チェックリスト

- [ ] `main` で `./gradlew build` 成功
- [ ] `server/build.gradle.kts` / `README.md` / `docs/configuration.md` / marketplace catalogs / plugin.json のバージョン一致
- [ ] plugin 関連ファイルまたは canonical skill を変更した PR で `apm.lock.yaml` を更新済み
- [ ] bump PR が `main` にマージ済み
- [ ] `git checkout main && git pull` のあと `./gradlew --no-daemon :server:jar` で fat JAR 生成
- [ ] `vX.Y.Z` タグを `main` HEAD に push
- [ ] GitHub Release に JAR アセットあり
- [ ] Release JAR の SHA-256 を記録済み
- [ ] （launcher 向け）`server-release.json` の version + SHA-256 を Release 後 PR で更新

## 関連スキル

| スキル | 用途 |
|--------|------|
| `cloud-github` | PR 作成（ManagePullRequest）、読み取りは cursor-github、`gh` は built-in でできない操作のフォールバック |
| `gradle-tapi-mcp` | ビルド検証（`gradle_run_tasks ["build"]`） |
| `loop-on-ci` | bump PR の CI 待ち |

## よくある問題

| 症状 | 対処 |
|------|------|
| `main` へ直接 push 拒否 | バージョン bump は必ず PR |
| `gh: command not found` | `/exec-daemon/gh` または `.cursor/install.sh` 再実行 |
| Release に古い JAR | bump マージ後に `git pull origin main` したか。タグ・Release **前**に `./gradlew --no-daemon :server:jar` したか。`server/build.gradle.kts` の `version` と JAR ファイル名が一致するか |
| `server-release.json` SHA 不一致 | Release アセット（または Release 直後に保存した JAR）の `sha256sum` を使う。SHA PR 用に再ビルドした JAR と混同しない |
| smoke test が `require(jars.size == 1)` で失敗 | `server/build/libs` に旧バージョンの JAR が残存（`./gradlew :server:jar` は上書きせず別名で残る）。古い `gradle-tapi-mcp-server-*.jar` を削除して再実行 |
| bump で marketplace を忘れた | Cursor / GitHub Copilot は `metadata.version` と plugin `version` の両方。Codex は plugin `version` のみ。SHA PR で埋めない（リリース bump に含める） |
| タグが `main` とずれる | `git checkout main && git pull` 後にタグ付け。ずれたら削除して再作成（`git push origin :refs/tags/vX.Y.Z` → 再 tag） |
