# Tools and resources

## Tools

Every tool below is registered unless the server is started with `--tools` or `GRADLE_TAPI_TOOLS` (profiles `all` and `minimal`). See [configuration](configuration.md#tool-registration).

| Tool | Description |
|------|-------------|
| `gradle_connect` | Connect to a project directory (keeps other projects connected). First connect may download the Gradle distribution; download progress is emitted as log notifications and MCP request cancellation aborts it |
| `gradle_connection_status` | Connection state for one project or all session-known connections (`connections[]`, `defaultProjectDirectory`; `connecting: true` while a connect/distribution download is in flight). Cache-only by default; set `refresh: true` when `runtimeStackAvailable` is false and you need `gradleVersion` / `javaHome`. Listing all connections with `refresh: true` fetches once per connected project |
| `gradle_disconnect` | Release this session's hold on one project (`projectDirectory`), the session default (omit), or every connection on the server (`all: true`, including other sessions' connections). Streamable HTTP rejects `all: true` unless started with `--allow-server-wide-disconnect`. A shared pooled connection closes when its last session releases it (`retainedByOtherSessions`); `closePending: true` means physical close is deferred until an in-flight operation finishes |
| `gradle_get_build_environment` | Gradle/Java environment including `javaVersion` and `versionInfo` (`gradle --version` text on Gradle 9.4+; lightweight) |
| `gradle_get_java_runtimes` | Daemon Java from BuildEnvironment plus detected local JDKs via `javaToolchains -q` (set `includeToolchains: false` for daemon only) |
| `gradle_get_help` | Gradle CLI help text (`gradle --help` equivalent); optional `maxChars` / `tailOutput`; requires Gradle 9.4+ |
| `gradle_get_build_cache_status` | Build cache / configuration cache settings and local cache summaries |
| `gradle_get_project_overview` | Project hierarchy and task counts only; optional `projectPath`, `buildTreePath`, `maxDepth` / `maxChildren`. Gradle 9.4+ may return `partial` + capped `failures` |
| `gradle_get_gradle_build` | GradleBuild structure (root project tree, all projects, included/editable builds); optional `maxDepth` / `maxChildren`. Gradle 9.4+ may return `partial` + capped `failures` |
| `gradle_get_project_model` | Project model; tasks omitted by default; optional `projectPath` or `buildTreePath`. Gradle 9.4+ may return `partial` + capped `failures` |
| `gradle_get_build_invocations` | Runnable tasks; selectors omitted by default; optional `projectPath` or `buildTreePath`. Gradle 9.4+ may return `partial` + capped `failures` |
| `gradle_get_project_publications` | Publications; optional `buildTreePath` for included/`buildSrc`. Gradle 9.4+ may return `partial` + capped `failures` |
| `gradle_get_dependency_resolution` | Resolved dependency graph via Tooling API `ResolutionResult` (no task run). Omit `configuration` to list resolvable/consumable names (optional `includeAttributes` / `includeOutgoingVariants`; catalog cap 200). With `configuration`: optional `projectPath`, `dependency` filter, `maxDependencies` / `maxComponents` (default 500). Project identities include `buildTreePath` when Gradle exposes it. Unknown names return `suggestedConfigurations` |
| `gradle_run_tasks` | Execute tasks; stdout/stderr truncated by default |
| `gradle_run_tests` | Execute JVM tests by class, method, pattern, or task scope; stdout/stderr truncated by default. Optional `includeTestTimings` (default false) adds capped per-method `testTimings` |
| `gradle_get_task_execution_plan` | Ordered task execution plan via dry run (no task actions run); returns `taskPlan` `{taskCount, tasks[{path}]}`. Foreground only; busy → `BUILD_ALREADY_RUNNING` + `activeBuildId` |
| `gradle_list_builds` | List recent MCP builds from memory and `.gradle/mcp-builds/` (no Tooling API required) |
| `gradle_get_build_status` | Poll status/output for a background build (`buildId` required); set `includeProgress: true` for detailed progress. Optional `includeTestTimings` (default false) adds in-memory per-method timings |
| `gradle_cancel_build` | Cancel a background build via Tooling API `CancellationToken` (`buildId` required) |
| `gradle_index_dependency_sources` | Index sources for simple-name locate (project Idea keep-set **or** any Maven GAV via `artifacts[]`, including versions not in the graph). `tokenMode`: `all` (default; includes comments/strings) or `idents`. Keep-set: Idea sources by default (optional `projectPath` to scope a Gradle project subtree), or explicit `artifacts[]` / `sourcePaths[]`. `background: true` returns `indexId` immediately; foreground auto-detaches after ~45s with `detached: true` + `indexId`. Poll with `gradle_get_dependency_sources_index_status`. The **server** looks up `artifacts[]` jars via the connected project's Gradle user home, else process `GRADLE_USER_HOME`/`~/.gradle` — do not list those directories. An optional `gradleUserHome` argument is accepted only when it resolves to the connected project's Gradle user home. Optional `downloadSources: true` fetches missing `*-sources.jar` (default Maven Central; override with `sourcesRepositories` for corporate mirrors) into `.gradle/mcp-dependency-sources/jars/`. Persists under `.gradle/mcp-dependency-sources/<tokenMode>/`; multi-member rebuilds may report `reusedMemberCount` from member-shard reuse |
| `gradle_get_dependency_sources_index_status` | Poll a background/detached dependency-sources index job (`indexId` required) |
| `gradle_search_dependency_sources` | Simple-name locate against a prior index (does not reindex). `matchMode` exact/prefix/contains; optional `caseSensitive`, `maxExpandedNames`, `limit` (default 500; `0` = empty; max int = unlimited) |
| `gradle_search_dependency_sources_multi` | Multi-name OR locate with dedup and `matchedQueries`; optional `limit` and `perQueryLimit` (`per_query_limit` alias) |
| `gradle_read_dependency_source` | Read a UTF-8 snippet from a dependency `*-sources.jar` **or** dir/file via `sourceRoot`, using `gav`/`group`+`name`+`version` and `path`. Optional `line` + `contextLines` (default 10, max 100); omit `line` to read from the start up to `maxLines` (default 200, max 2000). Cache jars resolve by coordinates; Idea directories / `sourcePaths` use indexed `sourceRoot` (or an explicit arg) |

### Tool annotations

Every tool declares MCP `annotations` (`readOnlyHint`, `destructiveHint`, `idempotentHint`, `openWorldHint`) so clients can gate permissions and approval modes:

- **Read-only, local** (`readOnlyHint: true`, `openWorldHint: false`): `gradle_connection_status`, `gradle_get_build_status`, `gradle_list_builds`, `gradle_get_dependency_sources_index_status`, `gradle_search_dependency_sources`, `gradle_search_dependency_sources_multi`
- **Read-only, may run Gradle or download artifacts** (`readOnlyHint: true`, `openWorldHint: true`): `gradle_get_build_environment`, `gradle_read_dependency_source`
- **State-changing, additive** (`readOnlyHint: false`, `destructiveHint: false`): `gradle_disconnect`, `gradle_cancel_build` (local); `gradle_connect`, `gradle_index_dependency_sources` (`openWorldHint: true`, may download)
- **Build execution** (`readOnlyHint: false`, `destructiveHint: true`): `gradle_run_tasks`, `gradle_run_tests`, `gradle_get_task_execution_plan`, and every tool that can run Gradle tasks — model queries with `prepareTasks` (`gradle_get_project_overview`, `gradle_get_gradle_build`, `gradle_get_project_model`, `gradle_get_build_invocations`, `gradle_get_project_publications`, `gradle_get_help`, `gradle_get_dependency_resolution`), `gradle_get_java_runtimes` (`javaToolchains`), and `gradle_get_build_cache_status` (`properties` task / configuration-cache probe)

### `gradle_run_tests` parameters

Selectors (pick one style; they can be combined where noted):

- `testClasses` — fully qualified JVM test class names. Entries in `Class.method` form (e.g. `com.example.FooTest.testBar`) are normalized into `testMethods`; plain class names and `Class.method` entries cannot be mixed in one call.
- `testMethods` — map `{FQCN: [methods]}` or array `[{class, methods}]`. `className` and `testClass` are accepted as aliases for `class`.
- `taskPath` — a single Test task path such as `:mod:test` or `:mod:fastTest`. Requires `testClasses` or `testMethods`.
- `tasks` — Test task paths run via `TestLauncher.forTasks()` (Gradle 7.6+). Without any selector, use `gradle_run_tasks` instead.
- `includePattern` / `includePatterns` — test include patterns (Gradle 7.6+). `includePattern` is a single pattern and requires `tasks`; `includePatterns` applies to every path in `tasks`.

Execution options match `gradle_run_tasks`: `background` returns a `buildId` immediately, `queueIfBusy` enqueues when another build is active (defaults to `background`), and `arguments` / `jvmArguments` pass extra args to the build. Arguments that retarget the project directory, Gradle user home, build file, settings file, or included builds are rejected (`INVALID_ARGUMENT`); `--project-cache-dir` is accepted and only relocates project-local Gradle state. `jvmArguments` are allowlisted (heap and stack sizes, documented `-XX` memory sizes, `-XX:+HeapDumpOnOutOfMemoryError`, and safe `-D`); agent options, `@` argument files, `gradle.user.home`, and `mcp.*` are rejected. See `docs/usage.md`. In multi-project builds the server infers `taskPath` when unambiguous; otherwise the error payload lists `suggestedTaskPaths`. A test that fails and then passes on retry is reported under `flakyTests`.

`maxFailureMessageChars` (also on `gradle_run_tasks` and `gradle_get_build_status`) caps the length of failure messages in `testFailures`, `flakyTests`, `failedTests`, and `recentEvents[].test` entries; cut text is marked with `messageTruncated` / `failureMessageTruncated`. Omit it for no cap (default).

## Resources

MCP **resources** are optional host context. They wrap the same handlers as the tools above (`application/json`). **Do not treat them as a replacement for tools** — agents should keep calling tools until the MCP client actually attaches resources. This server does not remove or deprecate any tool.

URI scheme: `gradle-tapi://{url-encoded-absolute-project-root}/…`

| URI | Wraps | Notes |
|-----|--------|-------|
| `…/connection/status` | `gradle_connection_status` | `?refresh=true` live-fetches `BuildEnvironment` when the cache is empty |
| `…/environment` | `gradle_get_build_environment` | Resolved Gradle/Java, not Version Catalog files |
| `…/overview` | `gradle_get_project_overview` | Optional `?projectPath=` or `?buildTreePath=` |
| `…/builds/{buildId}/status` | `gradle_get_build_status` | Default omits stdout and progress (same as the tool). `?includeTestTimings=true` adds in-memory per-method timings |
| `…/builds/recent` | `gradle_list_builds` | Memory + `.gradle/mcp-builds/`; no Tooling API |

`resources/templates/list` always advertises those five templates. `resources/list` lists concrete URIs for the projects the session knows (its workspace plus projects it connected; typically `GRADLE_PROJECT_DIR` auto-connect), except `builds/{buildId}/status`, which stays template-only until a `buildId` is known. Later `gradle_connect` / `gradle_disconnect` do not change that list (`listChanged` is off). `resources/read` still works for any encoded project root that matches a template. Subscribe is not enabled.

While an MCP build is active for a project, the **overview** resource **rejects** the read. The JSON-RPC error uses implementation-defined code `-32003` for domain conflicts (`BUILD_ALREADY_RUNNING`, `BUILD_QUEUE_FULL`), `-32602` for `INVALID_ARGUMENT`, `-32002` for `NOT_CONNECTED`/`PROJECT_NOT_FOUND`, and `-32603` for everything else; `data.error` matches the tool payload (`code`, `message`, `activeBuildId` and related fields). It does not return a stale tree. Connection status, environment, build status, and recent builds follow the corresponding tools.
