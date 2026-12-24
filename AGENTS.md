## Learned User Preferences

- Prefer Japanese for technical explanations and discussion with the user.
- Write GitHub issues, pull requests, and other repository-facing GitHub text in English (titles, descriptions, comments).
- Use `com.example` for Maven group and `com.example.gradle.mcp` for Kotlin package names; do not use personal or misleading domains (e.g. `dev.nisenabe`, `org.gradle.mcp`).
- Do not commit local machine paths or personal identifiers into published files; use generic placeholders in README and examples.
- If personal info was pushed to GitHub, rewrite git history and force-push to remove it completely rather than only fixing HEAD.
- When refactoring Gradle build scripts, align with the gradle-build-script skill (Version Catalog, centralised repositories in settings, JVM Test Suites).
- Use `project-context-ingestion` for declared build constraints; reserve Gradle MCP for resolved runtime Gradle/Java, build verification, task execution, and source locate (`artifacts[]` + `downloadSources: true` for versions not in the project graph). Do not browse `gradleUserHome` / `~/.gradle` to discover versions or sources.
- When asked to commit (and push), split changes into semantic commits by meaningful concern (build / feat / test / docs); use the `semantic-commits` skill when appropriate, or `rework-commits` when rewriting existing branch history (publish with `git push --force-with-lease`).
- Prefer Kotest for list and nullable collection assertions in tests; avoid `!!` combined with `assertTrue`/`assertFalse`/`isEmpty()`.
- When splitting sources into feature subpackages, keep entry-point classes in the root `com.example.gradle.mcp` package; see `gradle-tapi-mcp-server-dev` for the canonical list and subpackage ownership.
- Read `workflow-router` first for `/thermos`, PR review comments, or issue-driven work — then only the matching on-demand skill; do not load unrelated skills in full.

## Learned Workspace Facts

- Standalone MCP server exposing Gradle Tooling API over stdio to MCP clients.
- GitHub repository: `nise-nabe/gradle-tapi-mcp-server` (public, default branch `main`).
- Stack: Kotlin 2.5.0, Java 17 toolchain, **Kotlin** MCP SDK 0.16.0 (`io.modelcontextprotocol:kotlin-sdk-server`), Gradle Tooling API 9.9.4, kotlinx.serialization（ツール結果 JSON・MCP ワイヤ）。
- Build uses `gradle/libs.versions.toml`, `dependencyResolutionManagement` with `FAIL_ON_PROJECT_REPOS`, JVM Test Suites (JUnit 5), Configuration Cache, and Isolated Projects (`org.gradle.isolated-projects=true`).
- Multi-module: `:server` MCP application plus `:dependency-sources-core` / `:dependency-sources-mcp` for dependency-sources name locate and `:resolution-model` for `ResolutionResult` tooling models; feature subpackages (`build`, `cache`, `connection`, `model`, `protocol`, `server`, `dependency`) under `com.example.gradle.mcp`; MCP tool definitions live in each feature package with shared helpers in `protocol`; shared build conventions live in the `build-logic` composite build; its settings plugin keeps the Kotlin Gradle plugin on one shared classpath.
- `gradle-wrapper.jar` is explicitly un-ignored so clones can run `./gradlew`.
- Cursor Cloud bootstraps via `.cursor/environment.json` → `.cursor/install.sh` (APM deployment, gh symlink, JDK 17/21); the Gradle MCP launcher downloads its release JAR lazily.
- Agent skill at `plugins/gradle-tapi-mcp/skills/gradle-tapi-mcp/` (install via Cursor/Codex/Copilot marketplace or `devin plugins install nise-nabe/gradle-tapi-mcp-server#plugins/gradle-tapi-mcp`, or copy to `~/.cursor/skills/` globally) documents token-efficient MCP workflows: prefer `gradle_get_project_overview`; use `gradle_get_build_cache_status` for cache settings; task lists omitted unless `includeTasks=true`; run output omitted by default (`includeOutput=false`; outcome/buildSummary only). Dependency-sources index → search → read workflow (with JSON examples) lives in `docs/dependency-sources.md`. Idea keep-set is the current project's attached sources; other versions / Kotlin / plugin GAVs use `artifacts[]` + `downloadSources: true` (do not list Gradle user home).
- Agent skill at `.apm/skills/release/` documents the GitHub release workflow: version bump PR (including marketplace / plugin `version`), JAR build, tag, Release asset upload, then `server-release.json` SHA-256.
- MCP server holds a **connection pool** keyed by canonical project path, refcounted per MCP session (`holders` in `GradleConnectionManager`); `gradle_connect` ensures a project without disconnecting others and becomes the session's default project (`SessionProjectContext`). Optional `projectDirectory` on tools resolves to the session default → session-known projects → `GRADLE_PROJECT_DIR`. `gradle_disconnect` without args releases the session default only (`all: true` closes everything when explicitly permitted; streamable HTTP rejects it by default unless `--allow-server-wide-disconnect` is set); session-scoped views (connection status, build list/status/cancel) are limited to session-known projects, which prevents accidental cross-project routing. `--allowed-project-root` (repeatable) is the server-wide project authorization boundary; without it a client can connect another project. `X-Gradle-Project-Dir` on the streamable-HTTP initialize binds a project per session.
- Startup auto-connect runs **detached** so `initialize` is never blocked by a first-time Gradle distribution download; `captureProtocolStdout()` (server package) redirects `System.out` (where the Tooling API wrapper installer writes download progress) to stderr so stdio stdout stays JSON-only. `gradle_connection_status` reports `connecting: true` while a connect/download is in flight; `gradle_connect` forwards FILE_DOWNLOAD progress as log notifications and wires request cancellation to the Tooling API `CancellationToken`.
- MCP tool errors use structured `McpException` with `McpErrorCode` (`NOT_CONNECTED`, `BUILD_ALREADY_RUNNING`, `BUILD_QUEUE_FULL`, `INVALID_ARGUMENT`, `PROJECT_NOT_FOUND`, `BUILD_FAILED`, `INTERNAL_ERROR`); `mapExceptionToErrorCode` maps legacy `IllegalStateException` messages.
- Tool registration can be limited at startup with `--tools=<list>` or `GRADLE_TAPI_TOOLS` (CLI wins; blank env is unset). Entries are exact tool names and/or profiles (`all`, `minimal` in `McpToolProfiles`); default is every tool. Unknown names and an empty selection fail startup on stderr (stdout stays JSON-RPC). Resources stay registered because they call payload functions directly.
- Long Gradle builds: set `background=true` on `gradle_run_tasks`/`gradle_run_tests`, then poll `gradle_get_build_status` (prefer plain short polls; `waitUntilComplete` is server-side only and capped—do not rely on one long wait vs MCP client timeouts); a second background run for the same project enqueues (`queueIfBusy` defaults true); call `gradle_cancel_build` to stop unneeded background runs.
- Generated Cursor MCP config (`.cursor/mcp.json`) launches `plugins/gradle-tapi-mcp/scripts/run-mcp.sh`; the launcher downloads the checksummed release JAR and defaults `GRADLE_PROJECT_DIR` to the process working directory. Global `~/.cursor/mcp.json` works for other Gradle projects using a release JAR.
- After MCP server code changes, rebuild the JAR with `./gradlew :server:jar` and restart MCP servers in Cursor.
- `main` is branch-protected; push feature branches and open PRs instead of pushing directly to `main`.

## Cursor Cloud specific instructions

Kotlin/JVM MCP server (stdio) with optional `:dependency-sources-*` modules. No web UI, Docker, or dedicated lint task.

### Agent primitives (Microsoft APM)

- Canonical skills live in `.apm/skills/`. APM generates `.agents/skills/`, `.agents/plugins/gradle-tapi-mcp/`, `.cursor/mcp.json`, `.mcp.json`, and `.github/copilot/settings.json` during environment bootstrap; these generated files are intentionally not committed. The pre-existing `.agents/plugins/marketplace.json` is a source-controlled Codex marketplace catalog, not an APM output. Devin is served by the shared `.agents/skills/` layout rather than a separate APM target.
- Edit skills only under `.apm/skills/`. Do not edit generated `.agents/skills/` copies directly. After editing, run `apm install` and commit only canonical files plus `apm.yml` / `apm.lock.yaml` changes.
- Generic workflow skills come from `nise-nabe/agent-workflows`; official Gradle skills come from path-scoped `gradle/gradle-skills` dependencies. The local `plugins/gradle-tapi-mcp` package is also an APM dependency so GitHub Copilot receives its native plugin registration. Keep server-development rules in this repository.
- APM v0.39.1 is installed by `bash .github/scripts/install-apm.sh`. Bootstrap and validation use `apm install --frozen`; audit with `apm audit --ci`. In Devin sessions, prefix those commands with `GIT_CONFIG_GLOBAL=/dev/null` if APM rejects the session's GitHub `insteadOf` rewrite.

### Bootstrap

`.cursor/environment.json` runs `.cursor/install.sh` on every Cloud Agent session:

1. Installs APM and deploys locked agent primitives, including generated `.cursor/mcp.json` and `.mcp.json`
2. Configures `gh` from `/exec-daemon/gh` (optional `GH_TOKEN` / `GITHUB_TOKEN` login)
3. Ensures **JDK 17** for `./gradlew` (toolchain in the `build-logic` convention plugins; JDK 21+ can run the MCP JAR at runtime)

The generated MCP configs launch `plugins/gradle-tapi-mcp/scripts/run-mcp.sh`, which downloads the checksummed release JAR lazily. Token-efficient workflows: `.agents/skills/gradle-tapi-mcp/SKILL.md` (repo summary) and `plugins/gradle-tapi-mcp/skills/gradle-tapi-mcp/` (full reference). Release workflow: `.agents/skills/release/SKILL.md`. Marketplace catalogs: `.cursor-plugin/marketplace.json` (Cursor), `.agents/plugins/marketplace.json` (Codex), `.github/plugin/marketplace.json` (GitHub Copilot). Devin has no catalog file — it installs the plugin by git-subdir (`owner/repo#plugins/gradle-tapi-mcp`) using `plugins/gradle-tapi-mcp/.devin-plugin/plugin.json`; do not add a repo-root `.devin-plugin/` meta-plugin (the root `AGENTS.md` would become an always-on rule for installers).

### Token-efficient agent workflow

| Layer | Location | Purpose |
|-------|----------|---------|
| Always-apply rules | `.cursor/rules/gradle-mcp.mdc`, `agent-workflow.mdc`, `pr-description-format.mdc`, `cloud-github.mdc` | MCP vs shell verify, checkout-first PR work, PR body format, GitHub tooling |
| Skill router | `.agents/skills/workflow-router/SKILL.md` | Pick one on-demand skill — avoid loading the wrong playbook |
| On-demand skills | `issue-to-pr`, `pr-review-response`, `thermo-nuclear-review`, `copilot-review-preflight` | Issue/PR/Thermo workflows with explicit token budgets |
| Domain skill | `.agents/skills/gradle-tapi-mcp-server-dev/SKILL.md` | Package placement, MCP tool patterns, test conventions |

**Server code changes:** verify with shell `./gradlew` (release JAR from bootstrap cannot compile the server you are editing). **Docs-only changes:** canonical verify in `gradle-mcp.mdc` (MCP `gradle_run_tasks` with `background: true` + poll, or `./gradlew build`).

### GitHub and pull requests (Cursor Cloud)

| Goal | Preferred approach |
|------|-------------------|
| Create or update a PR | Built-in **ManagePullRequest** tool (`create_pr` / `update_pr`) |
| Post PR comment or resolve thread | **ManagePullRequest** (`post_comment`, `resolve_comment`) |
| PR CI status | **ManagePullRequest** (`get_ci_status`) |
| Edit PR labels | **EditPullRequestLabels** tool |
| Read PR, issue, release, or check metadata | **cursor-github** read tools (`get_pull_request`, `list_pull_request_files`, `list_issues`, `get_issue`, `list_releases`, `list_check_runs_for_ref`, `get_job_logs`, …) |
| Verify changes locally | `./gradlew build` or canonical MCP verify in `gradle-mcp.mdc` |

Use `gh` only when no built-in tool covers the operation (for example creating an issue, merging a PR, requesting a reviewer, or creating a GitHub Release). If a built-in tool fails, `gh` is a fallback after `gh auth status` succeeds. Do not rely on bare `gh` before install completes. Set `GH_TOKEN` in Cursor Cloud Secrets when a `gh` fallback is needed and the GitHub App token lacks required scopes.

### Build, test, run

| Goal | Command |
|------|---------|
| Build JAR | `./gradlew :server:jar` → `server/build/libs/gradle-tapi-mcp-server-0.18.3.jar` |
| Unit tests | `./gradlew test` (JUnit 5; mocked Tooling API, no Gradle daemon) |
| Full verify | `./gradlew build` (compile + test + assemble) |
| Lint | Not configured; use `./gradlew build` as compile/test gate |
| Run MCP server | `GRADLE_PROJECT_DIR=/workspace java -jar server/build/libs/gradle-tapi-mcp-server-0.18.3.jar` |

Logging goes to **stderr** only; **stdout** is reserved for MCP JSON-RPC (newline-delimited JSON).

### MCP smoke test and manual Gradle verification

After `./gradlew :server:jar`, drive the server over stdio: send `initialize` → `notifications/initialized` → `tools/list` → `tools/call` for `gradle_connection_status` and `gradle_get_project_overview` with `GRADLE_PROJECT_DIR` set to a Gradle project (this repo works). Expect `connected: true`, the resolved Gradle version of the connected project (this repo: wrapper **9.9.4**), and project name `gradle-tapi-mcp-server`.

`GradleTapiMcpServerLauncherSmokeTest` runs during `./gradlew build` (jar + initialize smoke). It starts the packaged MCP server process for initialize/tools smoke coverage, but does not connect to a real Gradle project or start a Gradle daemon. Optional local benchmark: `scripts/measure_startup.py` after `./gradlew :server:jar`.

There are no automated MCP integration tests that connect to a real Gradle project or start a Gradle daemon. Other unit tests under `server/src/test/` mock the Tooling API.

### Services

Only the **MCP server process** and an implicit **Gradle daemon** (via Tooling API when connected) are involved. No database or HTTP server.
