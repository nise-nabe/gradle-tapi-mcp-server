# Gradle TAPI MCP — Tool Reference

## Connection

### gradle_connect

| Argument | Required | Description |
|----------|----------|-------------|
| `projectDirectory` | yes | Gradle project root |
| `gradleUserHome` | no | Server-side `GRADLE_USER_HOME` override (cache home for the daemon). Not a path for the agent to list or read |
| `gradleVersion` | no | Pin Gradle version for this connection (use after `gradle_disconnect` if the project is already connected with a different version). Then call `gradle_get_build_environment` — do not inspect `wrapper/dists` |
| `gradleInstallation` | no | Local Gradle install path |

### gradle_connection_status / gradle_disconnect

| Argument | Required | Description |
|----------|----------|-------------|
| `projectDirectory` | no | Inspect or disconnect one project. Omit to list/disconnect all. |
| `refresh` | no | When `true`, fetches `BuildEnvironment` for connected projects missing cached runtime stack. Default `false` (cache-only). Omitting `projectDirectory` with `refresh=true` fetches once per connected project. |

`gradle_connection_status` without `projectDirectory` returns `defaultProjectDirectory`, `connections[]`, and legacy flat fields for the default project. With `projectDirectory`, returns status for that project only. When `runtimeStackAvailable` is `false`, call `gradle_get_build_environment` or pass `refresh: true` to populate `gradleVersion` / `javaHome` / `javaVersion`.

`gradle_disconnect` without `projectDirectory` disconnects **all** projects. With `projectDirectory`, disconnects one project and cancels only its running builds.

`gradle_connect` keeps existing connections open. It rejects the call while a build is running for the same `projectDirectory`.

Multiple `background=true` builds may run concurrently across **different** connected projects (bounded by a server-side pool). Only one MCP build may run per `projectDirectory` at a time; a second background `gradle_run_tasks` / `gradle_run_tests` for the same project enqueues (`status: queued`, max 3 queued per project; `queueIfBusy` defaults true when `background` is true). Saturated queue returns `BUILD_QUEUE_FULL` with the same active-build fields. Foreground overlap or `queueIfBusy=false` returns `BUILD_ALREADY_RUNNING` with `activeBuildId` and related fields. When the global pool is full, new background starts also return `BUILD_ALREADY_RUNNING` with `activeBuildIds` (and full single-build fields when only one build is running).

Do not run shell `./gradlew` in parallel on the same checkout while an MCP build is active. IntelliJ Platform `:plugin:test` runs compete for the same IDE test sandbox and can appear hung for many minutes or corrupt sandbox state.

Most query/build tools accept optional `projectDirectory` (defaults to `GRADLE_PROJECT_DIR`).

Model and overview tools also accept optional `prepareTasks` (string array): Gradle tasks to run before fetching the Tooling API model (for example `:app:compileJava` to ensure sources exist). Empty or omitted means no pre-tasks. The same argument policy as `arguments` rejects tokens that retarget the project, user home, build file, settings file, or included builds. **While a build is `running` or `queued` for the same `projectDirectory`, model queries are rejected** with `BUILD_ALREADY_RUNNING` and `activeBuildId` / related fields when the occupying build is known. Non-empty `prepareTasks` execute Gradle work and can be slow—use only when needed.

On Gradle 9.3+, those model tools (except `gradle_get_help`) use Tooling API `BuildController.fetch` plus a phased `projectsLoaded` / `buildFinished` action. Partial models (`partial: true` + capped `failures[]`, `isError=false`, max 20; `failuresTruncated` when clipped) need Gradle 9.4+. Gradle 9.7 may throw after the handler already delivered that model; this server keeps the payload and records failures (`withDetailedFailure`, so failed `prepareTasks` are not silent successes). When no model is produced, the tool returns `BUILD_FAILED` with the same `failures` shape. Gradle older than 9.3 keeps all-or-nothing `getModel`. `gradle_get_gradle_build` fetches at `projectsLoaded`; overview, project model, publications, and invocations fetch at `buildFinished` (invocations fetches `GradleProject` and `BuildInvocations` in one action). Omit `buildTreePath` to keep default-project `fetch(Class)`. Pass `buildTreePath` (Tooling API identity, e.g. `:buildSrc`) to `fetch(target, Class)` for included builds and `buildSrc`. Unknown `buildTreePath` returns `INVALID_ARGUMENT` (with `failures` when present). Blank `buildTreePath` is `INVALID_ARGUMENT`. Gradle older than 9.3 rejects `buildTreePath`. Scoped `projectPath` that is missing from a partial tree returns `INVALID_ARGUMENT` and includes those `failures` when present.

## Query (read-only)

Tools that accept `projectPath` (`gradle_get_project_overview`, `gradle_get_project_model`, `gradle_get_build_invocations`) validate it in `ProjectTreeOptions.fromArgs`: malformed paths (e.g. `::plugin`, `:plugin:`) return `INVALID_ARGUMENT` before any Tooling API fetch. Unknown but syntactically valid paths (e.g. `:missing`) still require a `GradleProject` model fetch to resolve against the connected tree. `buildTreePath` uses the same identity-path syntax and is required to target included builds / `buildSrc`; do not use `projectPath` as an included-build selector. Passing both `projectPath` and `buildTreePath` returns `INVALID_ARGUMENT`.

### gradle_get_build_environment

| Argument | Required | Description |
|----------|----------|-------------|
| `projectDirectory` | no | Gradle project root (default: `GRADLE_PROJECT_DIR`) |

`projectPath` is not supported on this tool; a non-blank value returns `INVALID_ARGUMENT`.

Returns `gradle.gradleVersion`, `gradle.gradleUserHome`, `gradle.versionInfo` (Gradle 9.4+; same text as `gradle --version`; omitted on older Gradle), `java.javaHome`, `java.javaVersion`, `java.jvmArguments`. Use these fields as the resolved stack snapshot. Do not list `gradleUserHome` (or `~/.gradle/caches`, `wrapper/dists`, `jdks`) to discover versions or sources — the server consults those caches internally.

### gradle_get_java_runtimes

| Argument | Default | Description |
|----------|---------|-------------|
| `includeToolchains` | `true` | Include `javaToolchains` probe results (extra Gradle work) |

`projectPath` is not supported on this tool; a non-blank value returns `INVALID_ARGUMENT`.

Returns daemon Java from the connected project (`javaHome`, `javaVersion`, `jvmArguments`) and, when `includeToolchains=true`, toolchain metadata from `javaToolchains`. Prefer `gradle_get_build_environment` for a lightweight stack snapshot; use this tool when selecting or comparing JDK installations for toolchain configuration. Do not list `~/.gradle/jdks` or `gradleUserHome` to discover JDKs.

### gradle_get_help

| Argument | Default | Description |
|----------|---------|-------------|
| `maxChars` | `8000` | Maximum rendered help characters to return |
| `tailOutput` | `true` | When truncated, keep the tail of the help text |

`projectPath` is not supported on this tool; a non-blank value returns `INVALID_ARGUMENT`.

Returns `renderedText` (equivalent to `gradle --help`), `renderedTextTruncated`, and `renderedTextTotalChars`. Truncation metadata is always included; `renderedTextTruncated` is `false` when the full text fits within `maxChars`. Requires Gradle 9.4+; returns `INVALID_ARGUMENT` when the Help model is unavailable.

### gradle_get_build_cache_status

| Argument | Default | Description |
|----------|---------|-------------|
| `includeLastMcpBuild` | `true` | Include cache-oriented stats from the last MCP task/test run |
| `includeLocalCacheDetails` | `true` | Include local build-cache / configuration-cache directory summaries |
| `includeDeclaredProperties` | `true` | Include cache-related entries from project and user `gradle.properties` |
| `probeConfigurationCache` | `false` | Run `properties -q --configuration-cache` compatibility probe |

`projectPath` is not supported on this tool; a non-blank value returns `INVALID_ARGUMENT`.

Returns:

- `summary` — effective flags (`buildCacheEnabled`, `remoteBuildCacheConfigured`, `configurationCacheRequested`, …)
- `resolvedProperties` — cache-related properties from `properties -q`
- `declaredProperties` — cache keys from project/user `gradle.properties` files
- `local` — `build-cache-*` dirs under `gradleUserHome/caches`, project `.gradle` cache dirs
- `lastMcpBuild` — parsed `taskSummaryLine` / `taskStats` from the last MCP build when available; includes `tasks` for task runs and `testClasses` for test runs
- `configurationCacheProbe` — present when `probeConfigurationCache=true`

### gradle_get_project_overview

| Argument | Default | Description |
|----------|---------|-------------|
| `projectPath` | — | Scope results to a subproject path (e.g. `:plugin`); includes its children. Resolves within the connected build's `GradleProject` tree only. |
| `buildTreePath` | — | Tooling API `buildTreePath` (e.g. `:buildSrc`, `:included`) to `fetch` that project, including included builds and `buildSrc`. Required to target those; omit to fetch the connected build's default project. Cap with `maxDepth` / `maxChildren`. |
| `maxDepth` | unlimited | Maximum project tree depth (depth 0 = scoped `projectPath` when set, else build root) |
| `maxChildren` | unlimited | Maximum child projects per node |
| `prepareTasks` | `[]` | Optional tasks to run before fetching the model |

Returns hierarchy with `taskCount` per project; no task lists. When truncated: `truncated: true`, `totalChildCount`. Gradle 9.4+: `partial: true` plus capped `failures[]` when some projects fail.

### gradle_get_gradle_build

| Argument | Default | Description |
|----------|---------|-------------|
| `maxDepth` | unlimited | Maximum project tree depth (depth 0 = build root) |
| `maxChildren` | unlimited | Maximum child projects per node |

`projectPath` and `buildTreePath` are not supported on this tool. Discover included / `buildSrc` identity paths here, then pass `buildTreePath` to `gradle_get_project_overview`, `gradle_get_project_model`, `gradle_get_build_invocations`, or `gradle_get_project_publications`. Use `projectPath` on those tools to scope a subtree within the connected build. Returns the connected `GradleBuild` model: `buildRootDir`, `rootProject` tree (`BasicGradleProject`), flat `projects`, `projectCount`, `includedBuilds`, and `editableBuilds`. No tasks. Nested composite builds reuse the same shape; already-visited builds return `{ buildRootDir, cycleReference: true }`. Fetched at `projectsLoaded`. Gradle 9.4+: `partial: true` plus capped `failures[]` when some builds fail.

### gradle_get_project_model

| Argument | Default | Description |
|----------|---------|-------------|
| `projectPath` | — | Scope results to a subproject path (e.g. `:plugin`); includes its children. Resolves within the connected build's `GradleProject` tree only. |
| `buildTreePath` | — | Tooling API `buildTreePath` (e.g. `:buildSrc`, `:included`) to `fetch` that project, including included builds and `buildSrc`. Required to target those; omit to fetch the connected build's default project. Cap with `maxDepth` / `maxChildren`. |
| `maxDepth` | unlimited | Maximum project tree depth (depth 0 = scoped `projectPath` when set, else build root) |
| `maxChildren` | unlimited | Maximum child projects per node |
| `includeTasks` | `false` | Include task arrays |
| `includeTaskDetails` | `false` | Add `description`, `displayName` per task |
| `taskGroup` | — | Filter by Gradle task group |
| `taskNamePrefix` | — | Filter by task name prefix |
| `maxTasks` | — | Global cap across the project tree after filtering (root tasks first). When capped, the root response includes `tasksTruncated` and `tasksTotalMatched` for visited nodes only (`maxDepth` / `maxChildren` omissions are not counted). |

Slim task shape (default): `{ name, path, group }`.

### gradle_get_build_invocations

Same task query options as `gradle_get_project_model` (including `projectPath`, `buildTreePath`, global `maxTasks`, `maxDepth` / `maxChildren`). When `maxTasks` caps the result, the response includes `tasksTruncated` and `tasksTotalMatched`. Plus:

| Argument | Default | Description |
|----------|---------|-------------|
| `includeTaskSelectors` | `false` | Include `taskSelectors` array |

Tasks are always included when this tool is called (`includeTasks` forced true internally).

When `projectPath` is set, `taskSelectors` include only selectors whose task name is unique within the scoped subtree (names shared with sibling subprojects are omitted). Tooling API selectors are often root-attached (`projectIdentifier.projectPath` is `:`); this server filters by matching selector **names** against tasks in the scoped subtree (and `taskGroup` / `taskNamePrefix` when set). Unit tests in `ModelSerializersTest` cover root-attached selectors, `maxDepth` truncation, and `taskGroup` scoping. Prefer explicit scoped `tasks` paths for precise invocation targets. `maxDepth` / `maxChildren` also limit the task names used for selector matching.

### gradle_get_project_publications

| Argument | Default | Description |
|----------|---------|-------------|
| `projectDirectory` | `GRADLE_PROJECT_DIR` | Gradle project directory to connect |
| `prepareTasks` | `[]` | Optional tasks to run before fetching the model |
| `buildTreePath` | — | Tooling API `buildTreePath` to fetch publications for included builds / `buildSrc`. Omit for the connected build's default project. |

`projectPath` is not supported on this tool.

## Execute

`arguments` are Gradle CLI options for the connected project. `INVALID_ARGUMENT` quotes the rejected token. Rejected: `-p`/`--project-dir`, `-g`/`--gradle-user-home`, `-b`/`--build-file`, `-c`/`--settings-file`, `--include-build`, `-I`/`--init-script`, `@` argument files, `mcp.*` project properties, and `gradle.user.home` set with `-D` or `--system-prop` (also `-Dgradle.user.home` in `jvmArguments`). Gradle reads `gradle.user.home`, not `org.gradle.user.home`. Accepted shapes: separate value, `=value` (including `-project-dir=/other` and `-console=plain`), attached short form (`-g/tmp/home`), single-dash long name (`-project-dir`), and double-dash short name (`--g`). Unique prefixes such as `--project-d` are not options. `--info`, `--parallel`, `--build-cache`, `--console`, `-P`, and `-x` still work. `jvmArguments` are a separate allowlist appended to the daemon JVM: `-Xmx`/`-Xms`/`-Xss`/`-Xmn`, documented `-XX` memory sizes (including `-XX:MaxMetaspaceSize`), `-XX:+HeapDumpOnOutOfMemoryError` (and the other documented OOM switches), and `-D` system properties that do not load agents. Agents (`-javaagent`, `-agentpath`, `-agentlib`), `-Xbootclasspath`, `-Xrun`, `--patch-module`, JVMCI / `CompileCommand` / `Flags` / `VMOptionsFile`, `@` argument files, and `JAVA_TOOL_OPTIONS`-style properties are rejected. Details: `docs/usage.md`.

### gradle_run_tasks

| Argument | Required | Default | Description |
|----------|----------|---------|-------------|
| `tasks` | yes | — | Task paths (e.g. `["build"]`, `[":app:test"]`) |
| `arguments` | no | `[]` | Extra Gradle CLI args. Init scripts, `@` arg files, `mcp.*` properties, and options that retarget the project, user home, build file, settings file, or included builds are rejected |
| `jvmArguments` | no | `[]` | Extra daemon JVM args. Allowlisted: `-Xmx`/`-Xms`/`-Xss`/`-Xmn`, documented `-XX` memory sizes, `-XX:+HeapDumpOnOutOfMemoryError`, and safe `-D`. Agents, `@` files, `gradle.user.home`, and `mcp.*` are rejected |
| `includeOutput` | no | `false` | Include stdout/stderr (task log). Default false returns outcome/buildSummary only |
| `maxOutputChars` | no | `8000` | Per-stream char limit when `includeOutput=true` |
| `tailOutput` | no | `true` | Keep tail when truncating |
| `includeProgress` | no | `false` | Include detailed `progress` object |
| `background` | no | `false` | Return `buildId` immediately; poll with `gradle_get_build_status` (multiple concurrent background builds allowed) |
| `queueIfBusy` | no | `true` when `background` is true, else `false` | Enqueue when the project already has a running or queued build. Requires `background=true` when set. Pass `false` to reject with `BUILD_ALREADY_RUNNING`. |

Response when `background=true`: `buildId`, `status` (`running` or `queued`), `kind`, `message`. Queued responses may include `queuePosition` and `queuedBehindBuildId`.

Foreground builds auto-detach after ~45s when the MCP client request would time out: response includes `detached: true`, `buildId`, `status: "running"`, `message`, and `hint` to poll `gradle_get_build_status`. Use `background: true` explicitly for builds expected to exceed ~30s (cold IntelliJ Platform tests, first full `build`, etc.).

Foreground responses include `outcome` (`SUCCESS` / `FAILED`), `buildSummary` (`resultLine`, `taskSummaryLine`), `failedTaskCount`, `failedTasks`, and `buildSummary.failureSummary` on failure. `stdout`/`stderr` are omitted unless `includeOutput=true` (truncated per `maxOutputChars`; CRLF normalized to LF). `progress` only when `includeProgress=true`.

### gradle_run_tests

At least one selection mechanism is required: `testClasses`, `testMethods`, or `includePattern`/`includePatterns` (patterns also require `tasks`). Calls with only `taskPath` / `tasks` are invalid; use `gradle_run_tasks` to run the whole suite (`hint` names the supplied task paths when present).

| Argument | Required | Default | Description |
|----------|----------|---------|-------------|
| `testClasses` | no* | `[]` | FQCN list (`withJvmTestClasses`, or `withTestsFor` `includeClasses` when scoped). `Class.method` entries with a lowercase-leading final segment (e.g. `com.example.FooTest.testBar`) normalize to `testMethods`. Wildcards (`*`, `?`) in either segment and uppercase final segments stay as class names; nested classes use JVM `$` notation (e.g. `com.example.Outer$Inner.testMethod`). Prefer `testMethods` or `includePatterns` when ambiguous. |
| `testMethods` | no* | — | Preferred API for method selection: map `{"com.example.FooTest": ["method1"]}` or array `[{"class": "...", "methods": ["..."]}]`. `className` and `testClass` are accepted at runtime as aliases for `class`. |
| `taskPath` | no | — | **Single** Test task path (`:mod:test` or a JvmTestSuite name such as `:mod:fastTest`). Requires `testClasses` or `testMethods`. Combined with `forTasks` + `withTestsFor` (Gradle 7.6+) |
| `includePattern` | no* | — | Single include pattern for `withTestsFor` TestSpec (Gradle 7.6+) |
| `includePatterns` | no* | `[]` | Include patterns for `withTestsFor` TestSpec (Gradle 7.6+). Applied to **every** path in `tasks` |
| `tasks` | no | `[]` | One or more Test task paths for `TestLauncher.forTasks()` (Gradle 7.6+). Required with patterns. Use multiple paths to batch `:test` and custom suites (e.g. `:fastTest`) in **one** MCP build |
| `arguments` | no | `[]` | Extra Gradle CLI args. Init scripts, `@` arg files, `mcp.*` properties, and options that retarget the project, user home, build file, settings file, or included builds are rejected |
| `jvmArguments` | no | `[]` | Extra daemon JVM args. Allowlisted: `-Xmx`/`-Xms`/`-Xss`/`-Xmn`, documented `-XX` memory sizes, `-XX:+HeapDumpOnOutOfMemoryError`, and safe `-D`. Agents, `@` files, `gradle.user.home`, and `mcp.*` are rejected |
| `includeOutput` | no | `false` | Include stdout/stderr (task log). Default false returns outcome/buildSummary only |
| `maxOutputChars` | no | `8000` | Per-stream char limit when `includeOutput=true` |
| `tailOutput` | no | `true` | Keep tail when truncating |
| `includeProgress` | no | `false` | Include detailed `progress` object |
| `background` | no | `false` | Return `buildId` immediately; poll with `gradle_get_build_status` |
| `queueIfBusy` | no | `true` when `background` is true, else `false` | Enqueue when the project already has a running or queued build. Requires `background=true` when set. Pass `false` to reject with `BUILD_ALREADY_RUNNING`. |

\* Provide exactly one of `testClasses`, `testMethods`, or `includePattern`/`includePatterns` (patterns also require `tasks`). Optional `taskPath` and `tasks` scope the selected tests. Unscoped `testClasses`/`testMethods` in a multi-project build infer `taskPath` when unambiguous (`taskPathInferred: true`).

#### Selector decision table

| Goal | Arguments |
|------|-----------|
| One default `:test` task, class list | `taskPath: ":mod:test"` + `testClasses` |
| One task, method map | `taskPath` + `testMethods` |
| Custom suite only (`fastTest`) | `taskPath: ":mod:fastTest"` + classes/methods, **or** `tasks: [":mod:fastTest"]` + `includePatterns` |
| Several Test tasks / suites in one build | `tasks: [":mod:test", ":mod:fastTest"]` + `includePatterns` |
| Whole Test task / suite (no class/method/pattern filter) | Use `gradle_run_tasks` with `tasks: [":mod:test"]`. Selector-less `gradle_run_tests` returns `INVALID_ARGUMENT` with `hint` |
| Multi-project unscoped classes/methods | Infers `taskPath` when unambiguous (package-suffix tokens vs subproject path segments; `taskPathInferred: true` on success). Otherwise `INVALID_ARGUMENT` with up to 20 `suggestedTaskPaths` (JVM Test task paths from the model: name `test` or `*Test`), `suggestedTaskPathsTruncated: true` when capped, and `hint` when the model is available. Use `gradle_get_project_model` with `includeTasks=true` for the full task list. |

`taskPath` and `tasks` both scope execution with `TestLauncher.forTasks()` plus `withTestsFor` class/method/pattern filters (Gradle 7.6+). If TestLauncher cannot resolve a scoped task (for example some JvmTestSuite `test` tasks), the server retries once with `BuildLauncher.forTasks` and `--tests` (same path as `gradle_run_tasks`). With patterns, each listed task gets the same `includePatterns`.

**Concurrency:** Only one MCP build may **run** per `projectDirectory`. Parallel `background: true` `gradle_run_tests` calls enqueue (`queueIfBusy` defaults true; max 3 queued; `BUILD_QUEUE_FULL` when saturated). Foreground overlap or `queueIfBusy=false` returns `BUILD_ALREADY_RUNNING` with `activeBuildId` and related fields. The single-flight gate clears as soon as the build is terminal in memory (no grace window). Foreground starts still need a terminal poll or cancel before the next foreground call. Batch multiple classes, methods, **or Test tasks** in one call via `testMethods` / `testClasses` / `tasks`+`includePatterns`. Parallel test runs are only supported across **different** `projectDirectory` values, up to the server concurrent-build limit (see Connection section).

Same foreground/background response shape as `gradle_run_tasks`. When `testClasses` entries were normalized to `testMethods`, the initial tool response may include `selectionNormalized: true` (not present on `gradle_get_build_status` polls).

### gradle_list_builds

| Argument | Required | Default | Description |
|----------|----------|---------|-------------|
| `projectDirectory` | no | connected project, then `GRADLE_PROJECT_DIR` | Project root for scanning `.gradle/mcp-builds/`. When provided explicitly, must stay within the connected project or `GRADLE_PROJECT_DIR` workspace boundary; otherwise `INVALID_ARGUMENT`. |
| `limit` | no | `20` | Maximum builds to return (max `100`), most recent first |

Does not require an active Tooling API connection. Returns `builds` (array of summaries), `projectDirectory` used for disk scan when resolved, `totalAvailable`, and `truncated`. Each build always includes `buildId`, `status`, `tasks`, `testClasses`, and `recordSource`. Optional per-build fields omitted when absent: `kind`, `projectDirectory`, `startedAt`, `finishedAt`, `outcome` (e.g. running builds omit `outcome`; Gradle-only disk records may omit `kind`).

### gradle_cancel_build

| Argument | Required | Description |
|----------|----------|-------------|
| `buildId` | yes | Build ID from a background run |

Cancels the Gradle daemon build via Tooling API `CancellationToken`. Returns immediately with cancellation requested; poll `gradle_get_build_status` until `status` is no longer `running`, then inspect the terminal status. No-op when the build already finished.

### gradle_get_build_status

| Argument | Required | Default | Description |
|----------|----------|---------|-------------|
| `buildId` | yes | — | Build ID from a background run |
| `projectDirectory` | no | connected project | Project root for disk-only lookup when the in-memory record was evicted and the connected project differs |
| `includeProgress` | no | `false` | Include detailed `progress` object |
| `includeProblems` | no | `false` | Live Problems API as `liveProblems` while running. Terminal `failed` + `GRADLE_TASK` already includes capped `problems` when emitted (no flag needed). Problem entries include `groupPath` (Gradle problem group names, root first) plus `originLocations` / `contextualLocations` with `path` and `line` when provided. Re-poll with `true` if terminal `problems` is missing — do not re-run via CLI for compiler output. `includeOutput` tails often miss Kotlin `Compilation error. See log for more details` |
| `includeOutput` | no | `false` | Include stdout/stderr for running/completed builds. **Avoid `true` while `status` is `running`** unless debugging—prefer `sinceStdoutOffset` / `sinceStderrOffset` for incremental output, or read `testFailures` / `buildSummary` / `problems` on terminal failure |
| `maxOutputChars` | no | `8000` | Per-stream char limit when `includeOutput=true` |
| `tailOutput` | no | `true` | Keep tail when truncating |
| `sinceStdoutOffset` | no | — | With `includeOutput=true`, return `stdoutDelta` from this char offset (plus `stdoutOffset` for the next poll) instead of repeating the full tail |
| `sinceStderrOffset` | no | — | Same as `sinceStdoutOffset` for stderr |
| `waitUntilComplete` | no | `false` | Server-side wait until terminal status or `waitTimeoutMs` (independent of MCP client transport timeout) |
| `waitTimeoutMs` | no | `30000` | Max **server-side** wait when `waitUntilComplete=true` (capped at `60000`) |
| `pollIntervalMs` | no | `2000` | Server-side poll interval while waiting |

**Client vs server timeout:** `waitTimeoutMs` applies only inside this server. MCP hosts (e.g. Cursor) may kill the tool call earlier with a transport timeout such as `-32001` (often ~90s). For multi-minute builds, prefer `background: true` at start or rely on foreground auto-detach (~45s) which returns `buildId` + `detached: true`; then poll without `includeOutput` until terminal. Prefer plain polls (`waitUntilComplete` false/omitted) or short waits; treat `waitTimedOut` as “still running, poll again”, not server death. Without wait, status reads memory and/or `.gradle/mcp-builds/` only—no Tooling API call.

Returns `status` (`queued`, `running`, `succeeded`, `failed`, `cancelled`, or `not_found`), timestamps, `outcome`, and `buildSummary`. Always includes `statusSource` (`memory` or `disk`). Disk-backed responses also include `liveProgress` (`false`), `progressAvailable`, and `recordDirectory`. While memory reports `running`, memory status wins and disk `events.ndjson` task events are merged into `progress`; `recordDirectory` is included when disk artifacts exist. When memory is terminal or absent and memory and disk disagree, Gradle on-disk status wins while Gradle is still active; stale Gradle `running` (MCP terminal, no post-finalize events in `events.ndjson`) falls back to MCP. Completed builds include `failedTaskCount`, `failedTasks`, and `buildSummary.failureSummary` without `includeProgress` when available (in-memory, MCP-terminal disk, or Gradle-terminal failed with `events.ndjson`). Failed test runs also include `testFailures` (structured `className`, `methodName`, `exceptionType`, `failureType` (`assertion` or `framework`), `message`, `sourceFile`, `line`; includes class/suite-level framework failures without a `methodName`) and `failedTestCount` without `includeOutput` or `includeTestDetails`. `failedTestCount` matches that list; both are the same capped tracked total (at most 10). Container finishes with no exception (test class, Gradle Test Executor, Gradle Test Run) are omitted. A test that fails and then passes on retry is `flakyTests` / `flakyTestCount` instead, and does not fail the build: status follows the Gradle test task, not TestLauncher's post-build `Test failed.` check. `testTimings` still has one entry per attempt. If that check prints `BUILD FAILED` after the task succeeded, `buildSummary.resultLine` is omitted. Terminal failures include `failureKind` and `failureCategory` (`TEST`, `GRADLE_TASK`, `TOOLING_CONNECTION`, `CANCELLED`). Failed `GRADLE_TASK` includes a capped `problems` array by default when the Problems API emitted them; re-poll with `includeProblems: true` if missing, and do not re-run via CLI for compiler output (`includeOutput` tails often miss Kotlin `Compilation error. See log for more details`). Persisted in `mcp-result.json` under `.gradle/mcp-builds/<buildId>/`. `stdout`/`stderr` are included only when `includeOutput=true`. When `sinceStdoutOffset` / `sinceStderrOffset` are set, responses use `stdoutDelta` / `stderrDelta` and `stdoutOffset` / `stderrOffset` so agents do not re-read prior log prefixes. When `waitUntilComplete=true` and the build is still running when `waitTimeoutMs` elapses, the response includes `waitTimedOut: true`, `waitedMs`, and `hint` (poll again; do not treat as MCP failure). While running, live output requires an in-memory record; disk-only polls return streams only after MCP finalizes logs at build end. `progress` only when `includeProgress=true`; with an in-memory record, includes `CONFIG_*` events from the live `ProgressListener` (task, test, and project-configuration) merged with disk `events.ndjson` task/test events plus capped lists. Disk-only polls read `events.ndjson` (task and test events only—not project-configuration, which the init script does not write).

#### includeProgress / includeProblems / includeDownloads / includeTestDetails / includeTestTimings

| Flag | Default | Effect |
|------|---------|--------|
| `includeProgress` | `false` | `progress.completedTasks`, `progress.recentEvents` (live Tooling API or disk `events.ndjson`) |
| `includeProblems` | `false` | Live Gradle Problems API as `liveProblems` while running. Failed `GRADLE_TASK` status includes a **capped** `problems` array by default (merged failure-result + live events). Problem entries include `groupPath` (Gradle problem group names, root first) plus `originLocations` / `contextualLocations` with `path` and `line` when Gradle provides them. Re-poll with this flag if terminal `problems` is missing. Do not re-run via CLI for compiler output; `includeOutput` tails often miss Kotlin `Compilation error. See log for more details`. |
| `includeDownloads` | `false` | `activeDownloadCount`, `recentDownloads` (requires in-memory live record) |
| `includeTestDetails` | `false` | Terminal `failedTests`; with `includeProgress=true`, adds `progress.recentEvents[].test` on `TEST_*` events. Disk polls restore `failedTests` from `events.ndjson` (`className`, `methodName`, `failureMessage`, `failureType`; older logs without `failureType` derive it from `exceptionType`; `sourcePath`/`sourceLine` need live Tooling API) |
| `includeTestTimings` | `false` | Separate `testTimings` array (does not change `recentEvents`, `completedTasks`, or `failedTests`). One entry per attempt with a Tooling API method name: `className`, `methodName` (JUnit 5 descriptor, including `()` and parameterized `[n]`, not `--tests` selector syntax), `displayName`, `taskPath` when known, `result` (`success`/`failure`/`skipped`), `startTime`, `endTime` (operation clock), `durationMs` (sub-millisecond tests may be 0). A container with its own method name (parameterized parent) is a separate entry whose `durationMs` includes children — do not sum them. Ordered by start time (not a single order under parallel forks). Retries are not deduped. A test still running when cancellation is requested and then reported skipped is omitted (no skip reason on the result; an assumption that aborts in that window is omitted too). Earlier skips, including `@Disabled`, stay. Capped at 100 with `testTimingsTruncated`. `testTimingsAvailability`: `recorded` (empty list means no method finish; on `gradle_run_tasks` that includes UP-TO-DATE and FROM-CACHE test tasks; `gradle_run_tests` re-executes the selection and is not UP-TO-DATE), `incomplete` (a method finish had no readable times), `unavailable` (disk-only; not persisted to `events.ndjson`) |

## Dependency resolution

### gradle_get_dependency_resolution

Fetches a configuration's `ResolutionResult` via a custom Tooling model (init-script plugin + BuildAction), or a configuration catalog when `configuration` is omitted. Does **not** run `dependencies` / `dependencyInsight` / `outgoingVariants` tasks; still configures the project. Graph mode resolves the selected configuration (not artifact downloads).

| Argument | Required | Description |
|----------|----------|-------------|
| `configuration` | no | Resolvable configuration name (`runtimeClasspath`, `compileClasspath`, …). **Omit to list** resolvable and consumable names (declarable-only configs such as `implementation` are omitted) |
| `projectPath` | no | Subproject path (default root `:`) |
| `dependency` | no | Graph mode: case-insensitive substring filter on requested/selected (dependencyInsight-like) |
| `maxDependencies` | no | Graph mode: cap on edges (default 500) |
| `maxComponents` | no | Graph mode: cap on components (default 500) |
| `includeAttributes` | no | List mode: include configuration attributes (default false) |
| `includeOutgoingVariants` | no | List mode: include outgoing variants and artifact coordinates, no local file paths (default false) |
| `maxConfigurations` | no | List mode: cap on catalog entries (default 200) |
| `prepareTasks` | no | Optional tasks before the model action |

**List mode** (omit `configuration`): returns `configurations[]` (`name`, `canBeResolved`, `canBeConsumed`, optional `description` / `attributes` / `outgoingVariants`), `configurationCount`, and `configurationsTruncated`.

**Graph mode** (`configuration` set): returns `root`, `components[]`, `dependencies[]` (with `selectionReason`), truncation flags, and totals. Unknown or non-resolvable names return `INVALID_ARGUMENT` with `suggestedConfigurations` (resolvable names, capped) and `hint` to omit `configuration`.

## Dependency sources

Canonical end-user workflow (index → search → read, `tokenMode`, keep-set tips, JSON examples): repository `docs/dependency-sources.md`.

### gradle_index_dependency_sources

| Argument | Required | Description |
|----------|----------|-------------|
| `tokenMode` | no | `all` (default) or `idents` (prefer on large first-time indexes) |
| `projectPath` | no | Idea keep-set only: scope to a Gradle project subtree (e.g. `:worker`) |
| `artifacts[]` | no | Explicit GAVs; skips Idea keep-set. May be versions not in the current project graph |
| `sourcePaths[]` | no | Local trees/jars with optional GAV labels; must stay inside the project directory or the Gradle user home. Use only when the path is already known (workspace or a zip you have). Do not discover paths by listing Gradle user home |
| `downloadSources` | no | If true with `artifacts[]`, fetch missing `*-sources.jar` into `.gradle/mcp-dependency-sources/jars/` (default false) |
| `sourcesRepositories` | no | Maven-layout base URL(s) for `downloadSources`. Default: Maven Central. Corporate/air-gapped: pass only the internal mirror (Central is not appended). Optional `user:token@` → HTTP Basic auth |
| `gradleUserHome` | no | Server-side cache home for `artifacts[]` jar lookup. Must resolve to the connected project's Gradle user home; do not browse this directory |
| `forceReindex` | no | Rebuild even on fingerprint hit |
| `background` | no | Return `indexId` immediately; poll `gradle_get_dependency_sources_index_status` |

Index cache: `<project>/.gradle/mcp-dependency-sources/<tokenMode>/` (`manifest.json`); multi-member rebuilds reuse unchanged content-addressed member shards under `<tokenMode>.members/` and report `reusedMemberCount` (`forceReindex` bypasses reuse). With `artifacts[]`, missing jars can be fetched via `downloadSources: true` (Maven Central by default, or `sourcesRepositories` for corporate mirrors). On large monorepos prefer `background: true`, `projectPath`, `artifacts[]` / `sourcePaths[]`, and/or `tokenMode: idents` over an unscoped foreground Idea keep-set. Foreground Idea indexing auto-detaches after ~45s (`detached: true` + `indexId`).

Configuration-scoped indexing: omit `configuration` on `gradle_get_dependency_resolution` to list resolvable names, then call again with `configuration` (optional `projectPath`) and pass resolved GAVs as `artifacts[]`.

`artifacts[]` is not limited to the project's current graph. To inspect another version (or a Maven-coordinate Kotlin/plugin artifact the Idea keep-set does not attach), pass that GAV and `downloadSources: true`. The server looks up Maven local / the connected Gradle user home modules cache / the MCP jars cache — agents must not `ls` those directories. Idea keep-set (omit `artifacts[]` / `sourcePaths[]`) only indexes sources already attached on the current Idea model.

### gradle_get_dependency_sources_index_status

| Argument | Required | Description |
|----------|----------|-------------|
| `indexId` | yes | From `gradle_index_dependency_sources` (`background` or detached) |

Returns `status` (`queued` / `running` / `succeeded` / `failed`), `phase`, `elapsedMs`, and on success the same index stats as a foreground completion (`docCount`, `fingerprint`, …). On failure includes `error`. A newly started background job may briefly report `queued` before the executor flips it to `running`.

### gradle_search_dependency_sources / gradle_search_dependency_sources_multi

Simple-name locate against a prior index (`tokenMode` must match; no silent reindex). Single search supports `matchMode`: `exact` (default), `prefix`, or `contains`; `caseSensitive` defaults true. Prefix/contains expand dictionary names up to `maxExpandedNames` (default 100), return `expandedNameCount` / `expandedNamesTruncated`, tag per-hit `matchedQueries`, and set `hitsTruncated` when expansion is incomplete. Not FQN or wildcard. Multi search remains exact per query. Optional `limit` (default cap 500) / `perQueryLimit` (`per_query_limit` alias; omit = unlimited): `0` = empty; `Int.MAX_VALUE` = unlimited.

### gradle_read_dependency_source

| Argument | Required | Description |
|----------|----------|-------------|
| `path` | yes | Path inside sources jar/tree (from a search hit) |
| `gav` | one of | `group:name:version` |
| `group`+`name`+`version` | one of | Alternative to `gav` |
| `line` | no | 1-based anchor; must be within the file |
| `contextLines` | no | Window around `line` (default 10) |
| `maxLines` | no | Cap when `line` omitted (default 200) |
| `sourceRoot` | no | Explicit jar/zip/dir/file inside the project directory or Gradle user home. Optional when search hit / `source-roots.tsv` provides it, or a `*-sources.jar` exists in Maven local / Gradle caches. Pass when neither index nor cache can resolve the root |
| `tokenMode` | no | Which index side-car to consult (`all`/`idents`; omit tries `all` then `idents`) |
| `gradleUserHome` | no | Server-side cache home for jar lookup; must resolve to the connected project's Gradle user home. Not a path to browse |

Returns `snippet`, `startLine`, `endLine`, `lineCount`, `truncated`, and resolved `sourceRoot`.

Search hits may include `sourceRoot` from the index side-car `source-roots.tsv` (written at index time). Hits omit `sourceRoot` when multiple roots contain the same path. `gradle_read_dependency_source` uses that path when `sourceRoot` is omitted (before falling back to cache jar lookup); if the path is ambiguous across indexed roots, read fails and requires an explicit `sourceRoot` (no silent jar fallback). An explicit `sourceRoot` must stay inside the project directory or the Gradle user home and requires a resolved project. `contextLines` max 100; `maxLines` max 2000. Oversized lines/snippets are truncated (`MAX_LINE_CHARS` / `MAX_SNIPPET_CHARS`) and `truncated=true`.

## MCP resources (optional host context)

Resources wrap the same handlers as the tools in this reference. Agents keep using `tools/call` until the host attaches resources. Tools are unchanged.

Scheme: `gradle-tapi://{url-encoded-absolute-project-root}/…` (`mimeType`: `application/json`).

| URI template | Tool | Query |
|--------------|------|-------|
| `…/connection/status` | `gradle_connection_status` | `refresh=true` live-fetches `BuildEnvironment` when uncached |
| `…/environment` | `gradle_get_build_environment` | — |
| `…/overview` | `gradle_get_project_overview` | optional `projectPath`, `buildTreePath`, `maxDepth`, `maxChildren` |
| `…/builds/{buildId}/status` | `gradle_get_build_status` | default omits stdout/progress; optional `includeOutput` / `includeProgress` |
| `…/builds/recent` | `gradle_list_builds` | optional `limit` |

`resources/templates/list` always lists the five templates. `resources/list` lists concrete URIs for projects connected at **server startup** (typically `GRADLE_PROJECT_DIR` auto-connect); build status stays template-only. Later `gradle_connect` / `gradle_disconnect` do not update that list (`listChanged` is off). `resources/read` still matches the templates for any encoded project root. Subscribe is off.

**ProjectLifecycleGuard:** overview **rejects** while an MCP build is active for that project (same as the tool). The JSON-RPC error uses code `-32003` for domain conflicts and `data.error` includes `code` (`BUILD_ALREADY_RUNNING`), `message`, and `activeBuildId` / related fields. No stale snapshot. Other Phase 1 resources follow their tools.

## Limiting registered tools

The server registers every tool unless started with `--tools=<list>` or `GRADLE_TAPI_TOOLS=<list>` (`--tools` wins). `<list>` is comma-separated exact tool names and/or profiles, trimmed and unioned (`minimal,gradle_index_dependency_sources`). Empty entries are ignored.

| Profile | Tools |
|---------|--------|
| `all` | Every tool (default when both are unset) |
| `minimal` | `gradle_run_tasks`, `gradle_run_tests`, `gradle_get_build_status`, `gradle_get_project_overview`, `gradle_cancel_build` |

Unknown names and an empty selection exit non-zero at startup. The error goes to stderr and lists the valid profile and tool names. Stdout stays MCP JSON-RPC only. Resources are unchanged.

## MCP tool discovery (token-efficient)

`tools/list` returns every **registered** tool name, description, and `inputSchema` (the full catalog unless `--tools` / `GRADLE_TAPI_TOOLS` narrowed it). For Cursor agents, prefer lazy discovery:

1. Prefer `server` + `toolName` for tools you will call, or `pattern` when the server id is unknown
2. Use **no arguments** (full catalog) only as a last resort — it is token-heavy
3. Avoid `mcp_get_tools` with `server` only unless you need every schema at once

Detailed parameter semantics live in this reference (Layer 3). Tool `description` fields are summaries (Layer 1).

## Errors

### Tool errors vs build outcomes

- **Tool errors** (`isError=true`): structured `{ "error": { "code", "message", ... } }` for preflight failures (`NOT_CONNECTED`, `BUILD_ALREADY_RUNNING`, `INVALID_ARGUMENT`, …). `BUILD_ALREADY_RUNNING` and `BUILD_QUEUE_FULL` include `activeBuildId`, `activeKind`, `activeStatus`, and task/test fields (`activeTasks`, `activeTestClasses`, …) when the occupying build is known. `activeStatus` reflects the occupying record (`running` or `queued`), not the error code name. Global pool saturation returns `activeBuildIds` when multiple builds are running. Multi-project `gradle_run_tests` without `taskPath`/`tasks` infers `taskPath` when unambiguous (`taskPathInferred: true`); otherwise returns `INVALID_ARGUMENT` with up to 20 `suggestedTaskPaths`, optional `suggestedTaskPathsTruncated: true`, and `hint` when the Gradle project model is available. `gradle_run_tests` without `testClasses` / `testMethods` / `includePattern(s)` returns `INVALID_ARGUMENT` with `hint` to call `gradle_run_tasks` for the whole suite.
- **Build outcomes** (`isError=false`): `gradle_run_tasks` / `gradle_run_tests` foreground responses and `gradle_get_build_status` terminal polls return `status: "failed"` / `outcome: "FAILED"` with `buildSummary`—not `error.code: BUILD_FAILED`. On `failureCategory: GRADLE_TASK`, read capped `problems` (default when emitted) instead of shelling out for compiler output.
- **`BUILD_FAILED`**: reserved for tooling/setup failures where Gradle could not be invoked meaningfully (for example `gradle_get_java_runtimes` when `javaToolchains` probing fails, or a model query that produced no model). Partial model success is **not** `BUILD_FAILED`: those tools return `partial: true` + `failures[]` with `isError=false`.

Failed tool calls return JSON:

```json
{
  "error": {
    "code": "NOT_CONNECTED",
    "message": "..."
  }
}
```

Codes: `NOT_CONNECTED`, `BUILD_ALREADY_RUNNING` (active/queued build for the same `projectDirectory`, or max concurrent background builds reached), `BUILD_QUEUE_FULL` (per-project queue saturated), `INVALID_ARGUMENT`, `PROJECT_NOT_FOUND`, `BUILD_FAILED`, `INTERNAL_ERROR`. `BUILD_ALREADY_RUNNING` / `BUILD_QUEUE_FULL` add `activeBuildId`, `activeKind`, `activeStatus`, and task/test fields when known; global pool saturation may return `activeBuildIds` (array) instead of a single `activeBuildId`.

## Environment variables (server startup)

| Variable | Effect |
|----------|--------|
| `GRADLE_PROJECT_DIR` | Auto-connect on start |
| `GRADLE_TAPI_TOOLS` | Comma-separated tool names and profiles to register (`all`, `minimal`). `--tools` takes precedence. A blank value is unset |
| `GRADLE_USER_HOME` | Default user home |
| `GRADLE_VERSION` | Default Gradle version |
| `GRADLE_INSTALLATION` | Default local install |
