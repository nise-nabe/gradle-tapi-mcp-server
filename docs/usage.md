# Usage

## Limiting registered tools

By default the server registers every tool. To shrink the `tools/list` payload, pass a comma-separated list of exact tool names and profiles:

```bash
java -jar gradle-tapi-mcp-server-0.16.0.jar --tools=minimal
```

`--tools` overrides `GRADLE_TAPI_TOOLS` when both are set. Whitespace around entries is ignored, and empty entries are ignored. Entries are unioned, so `--tools=minimal,gradle_connect` registers the minimal profile plus `gradle_connect`.

| Profile | Tools |
|---------|--------|
| `all` | Every tool. This is the default when the option and `GRADLE_TAPI_TOOLS` are both unset. |
| `minimal` | `gradle_run_tasks`, `gradle_run_tests`, `gradle_get_build_status`, `gradle_get_project_overview`, `gradle_cancel_build` |

An unknown tool or profile name, or a list that selects nothing (`--tools=,,,`), fails startup. The process exits non-zero and writes the error to stderr, including the rejected entries and the valid profile and tool names. Stdout stays reserved for MCP JSON-RPC. Resources are not filtered; they call the same payload functions as the tools they wrap.

## Token-efficient usage

Prefer this order for agent workflows such as project context ingestion:

1. `gradle_get_build_environment` for resolved Gradle/Java versions
2. `gradle_get_project_overview` for module hierarchy and task counts (or `gradle_get_gradle_build` for composite/includeBuild repositories)
3. `gradle_get_dependency_resolution` — omit `configuration` to list resolvable/consumable names, or pass a resolvable `configuration` for the resolved graph (optional `dependency` filter) without running report tasks
4. `gradle_run_tasks` with `["build"]` or `["test"]` when verification is needed

Use heavier tools only when required:

- `gradle_get_project_model` with `includeTasks=true` to list tasks
- `includeTaskDetails=true` only when descriptions are needed
- `taskGroup`, `taskNamePrefix`, or `maxTasks` to narrow large builds
- `projectPath` on overview/model/invocations to scope a subproject subtree (e.g. `:plugin`) within the connected build's `GradleProject` tree
- `buildTreePath` (Tooling API identity, e.g. `:buildSrc`) on overview/model/invocations/publications to `fetch` included builds and `buildSrc`; omit it to keep default-project `fetch(Class)`. Do not pass `projectPath` and `buildTreePath` together. Discover identity paths with `gradle_get_gradle_build`. Cap large trees with `maxDepth` / `maxChildren`. Scoped `taskSelectors` omit names shared with sibling subprojects; prefer scoped `tasks` paths for invocation targets.
- `maxDepth` / `maxChildren` on overview/model queries for large monorepos
- `gradle_get_build_invocations` with `includeTaskSelectors=true` only when selectors matter

`gradle_run_tasks` and `gradle_run_tests` omit `stdout`/`stderr` by default (`includeOutput=false`) and return `outcome`, `buildSummary`, and failure fields only—no task log noise such as `UP-TO-DATE`. Set `includeOutput=true` to include captured streams (truncated per `maxOutputChars`, default `8000`; CRLF normalized to LF).

Foreground responses include `outcome` (`SUCCESS` / `FAILED`) and `buildSummary` (parsed Gradle summary lines). Completed builds also include `failedTaskCount`, `failedTasks` (from Tooling API progress events), and `buildSummary.failureSummary` (parsed `> Task ... FAILED` / test failure lines from stdout). Set `includeProgress: true` to include the full progress object; default is omitted for token efficiency.

`includeTestTimings` (default `false` on `gradle_run_tasks`, `gradle_run_tests`, `gradle_get_build_status`, and `builds/{buildId}/status?includeTestTimings=true`) adds a separate `testTimings` array. It does not change `recentEvents`, `completedTasks`, or `failedTests`. Each entry is one test attempt that has a Tooling API method name: `className`, `methodName`, `displayName`, `taskPath` when the parent chain includes a task, `result` (`success`, `failure`, or `skipped`), `startTime` and `endTime` (ISO-8601 from the operation clock), and `durationMs`. `methodName` is that descriptor (JUnit 5 includes `()` and parameterized `[n]`), not `--tests` selector syntax. A container that itself has a method name (for example a parameterized parent) is a separate entry whose `durationMs` includes its children — do not add it to those children. Sub-millisecond tests can show `durationMs` 0. Entries are ordered by start time, which is not one execution order when `maxParallelForks` > 1. Retries are separate entries. Gradle reports a test still running at cancellation as skipped, with no skip reason on the result, so that attempt is omitted; an assumption that aborts in the same window is omitted too. Skips that finished before the cancellation request, including `@Disabled` and earlier assumptions, stay. The list is capped at 100 (`testTimingsTruncated`). `testTimingsAvailability` is `recorded` when this process captured events. An empty list means no method-level finish: on `gradle_run_tasks` that includes an UP-TO-DATE or FROM-CACHE test task. `gradle_run_tests` (TestLauncher) re-executes the selected tests, so that run is not UP-TO-DATE. `incomplete` means a method finish lacked readable times. `unavailable` is a disk-only poll. Timings are not written to `events.ndjson`.

Tune captured output with `includeOutput` (default `false`), `maxOutputChars` (default `8000` when included), and `tailOutput` (default `true`).

Tool errors return structured JSON: `{ "error": { "code": "NOT_CONNECTED", "message": "..." } }`.

## Client Gradle arguments

`arguments` on `gradle_run_tasks`, `gradle_run_tests`, and the task-plan tool are extra Gradle command-line options for the connected project. The server rejects an option that retargets that project and returns `INVALID_ARGUMENT`. The message quotes the rejected token.

Accepted shapes are a separate value (`--project-dir /other`), `=value` (`--project-dir=/other` and `-project-dir=/other`), an attached short option (`-g/tmp/home`, `-g=/tmp/home`), a single dash on the full long name (`-project-dir`, `-console=plain`), and a double dash on the short name (`--g`). A single-dash token with `=` uses the full option name, so `-project-cache-dir=.gradle` is not read as `-p`. Unique prefixes such as `--project-d` are not Gradle options and are left alone. `--build-cache`, `--parallel`, `--console`, `-P`, `-Dorg.gradle.parallel`, and `-x` still work.

| Rejected | Why |
| --- | --- |
| `-p`, `--project-dir` | Changes the start directory. Gradle has no system property for this. |
| `-g`, `--gradle-user-home` | Changes the Gradle user home, so that home's `init.d` scripts run. |
| `-Dgradle.user.home`, `--system-prop=gradle.user.home=...` | Same user-home change. Also rejected in `jvmArguments`. The property Gradle reads is `gradle.user.home`, not `org.gradle.user.home`. |
| `-b`, `--build-file` | Selects another build file. Removed from Gradle 8; still honored by Gradle 7.6 and earlier. |
| `-c`, `--settings-file` | Selects another settings file. Same version note as `-b`. |
| `--include-build` | Adds another build to the composite. |
| `-I`, `--init-script` | Adds an init script. |
| `@file` | Argument file; can inject further options. |
| `mcp.*` via `-P` or `-Dorg.gradle.project.mcp.*` | Reserved for server build recording. |

`prepareTasks` is checked with the same rules. Tokens after `--` are task names, not options.

`--project-cache-dir` is accepted because it does not retarget the build: the same project,
build file, settings file, and included builds are used. Gradle writes project-local state
to the selected directory instead of `<project>/.gradle`. The value is not confined to the
project directory, so treat it as a caller-controlled write location.

These names are the environment and execution options in the [Gradle command-line interface](https://docs.gradle.org/9.9.4/userguide/command_line_interface.html). `gradle.user.home` is the system property in [Build Environment](https://docs.gradle.org/9.9.4/userguide/build_environment.html). Tooling API `ConfigurableLauncher` arguments can override the project directory and Gradle user home configured on the connector ([Javadoc](https://docs.gradle.org/9.9.4/javadoc/org/gradle/tooling/ConfigurableLauncher.html)).

## Daemon JVM arguments

`jvmArguments` on `gradle_run_tasks`, `gradle_run_tests`, and `gradle_get_task_execution_plan` are appended to the Gradle daemon JVM. [ConfigurableLauncher.addJvmArguments](https://docs.gradle.org/9.9.4/javadoc/org/gradle/tooling/ConfigurableLauncher.html) keeps the daemon's existing JVM arguments and appends this list. A different list starts another daemon. The default is an empty list.

The server allowlists the list. A client must not be able to run code in the daemon JVM. Any other token, a blank argument, or an argument that contains a control character is `INVALID_ARGUMENT`, and the message quotes that token. Allowlisted spellings are case-sensitive, matching the [`java` launcher](https://docs.oracle.com/en/java/javase/21/docs/specs/man/java.html) (`-Xmx`, not `-XMX`). Rejected agent options and `JAVA_TOOL_OPTIONS`-style names are matched without regard to case, so a wrapper cannot smuggle them by changing letters.

| Allowed | Why |
| --- | --- |
| `-Xmx<size>`, `-Xms<size>`, `-Xss<size>`, `-Xmn<size>` | Heap and stack sizes. `<size>` is a decimal integer with an optional `k`, `m`, `g`, or `t` suffix (any letter case), the same size form as the `java` launcher's `-Xmx` / `-Xms` / `-Xss`. |
| `-XX:MaxMetaspaceSize=<size>`, `-XX:MetaspaceSize=<size>`, `-XX:MaxDirectMemorySize=<size>`, `-XX:MaxHeapSize=<size>`, `-XX:InitialHeapSize=<size>`, `-XX:MinHeapSize=<size>`, `-XX:ThreadStackSize=<size>`, `-XX:NewSize=<size>`, `-XX:MaxNewSize=<size>`, `-XX:CompressedClassSpaceSize=<size>`, `-XX:ReservedCodeCacheSize=<size>`, `-XX:InitialCodeCacheSize=<size>` | Memory sizes only. No other `-XX` name is accepted. |
| `-XX:+HeapDumpOnOutOfMemoryError`, `-XX:+ExitOnOutOfMemoryError`, `-XX:+CrashOnOutOfMemoryError`, and the `-XX:-` form that turns each one off | Out-of-memory behavior that does not run a command or read a file. The heap dump uses the JVM's default path. |
| `-D<name>=<value>` and `-D<name>` | Ordinary system properties, for example `-Dfile.encoding=UTF-8`, `-Djava.awt.headless=true`, or `-Dorg.gradle.parallel=true`. `-D=name=value` is rejected; that spelling is Gradle's, not the `java` launcher's. |

| Rejected | Why |
| --- | --- |
| `-javaagent`, `-agentpath`, `-agentlib` | Load a Java or native agent into the daemon (`java` launcher). |
| `-Xbootclasspath`, `-Xbootclasspath/a`, `-Xbootclasspath/p` | Replace or extend the bootstrap classpath. |
| `-Xrun` | Legacy agent interface, including `-Xrunjdwp`. |
| `--patch-module` | Replace or augment classes inside a module. |
| `-XX:+EnableJVMCI` and any other `-XX` option whose name contains `JVMCI`, `-XX:CompileCommand`, `-XX:CompileCommandFile`, `-XX:Flags`, `-XX:VMOptionsFile` | Load compiler code or read VM options from a file. |
| `-XX:OnError`, `-XX:OnOutOfMemoryError` | Run a command. |
| `-XX:+EnableDynamicAgentLoading`, `-XX:+StartAttachListener` | Allow an agent to attach to the daemon. |
| `@file` | `java` launcher argument file. It can hide the options above. |
| `-Dgradle.user.home` | Changes the Gradle user home (also rejected as a Gradle argument). |
| `-Dorg.gradle.project.mcp.*` | Reserved for server build recording. |
| `-DJAVA_TOOL_OPTIONS`, `-D_JAVA_OPTIONS`, `-DJDK_JAVA_OPTIONS`, `-DJAVA_OPTIONS`, `-DIBM_JAVA_OPTIONS` | The launcher reads these names from the environment and would apply another argument list. Any letter case is rejected. |
| `-Dorg.gradle.jvmargs`, `-Dkotlin.daemon.jvmargs`, `-Dkotlin.daemon.jvm.options`, `-Dkotlin.daemon.jvm.*` | Another component's JVM argument list. |
| `-Dorg.gradle.java.home`, `-Dorg.gradle.java.installations.*` | Selects a different JVM binary. |
| `-Djava.system.class.loader`, `-Djava.security.manager`, `-Djava.security.policy`, `-Djava.security.properties`, `-Djava.security.auth.login.config`, `-Djava.protocol.handler.pkgs`, `-Djava.rmi.server.codebase`, `-Djava.ext.dirs`, `-Djava.library.path`, `-Dsun.boot.library.path`, `-Dsun.boot.class.path`, `-Djdk.attach.allowAttachSelf`, `-Djavax.management.builder.initial`, `-Dcom.sun.management.jmxremote*`, `-Dcom.sun.management.config.file`, and any property whose name contains `trustURLCodebase` | Load a class or native library, or open a remote management channel. These names are matched without regard to case. |
| A `-D` value that embeds any rejected option | Stops a property from carrying an agent flag, `@file`, or `JAVA_TOOL_OPTIONS=...` into another parser. Whitespace, commas, and semicolons separate embedded tokens. |

GC selectors (`-XX:+UseG1GC` and the other collector switches), `--add-opens`, `--add-exports`, `--add-modules`, `-XX:HeapDumpPath`, `-Xlog`, and `--enable-preview` are not in the allowlist. Put those in the build's `org.gradle.jvmargs` (`gradle.properties`). This server does not rewrite that file; the daemon still starts with it, and `jvmArguments` only adds the allowlisted extras.

Build task failures are **not** tool errors: `gradle_run_tasks` / `gradle_run_tests` return `status: "failed"` / `outcome: "FAILED"` in the success payload (`isError=false`). Reserve `BUILD_FAILED` for tooling failures (for example `javaToolchains` probe errors on `gradle_get_java_runtimes`, or a model query that produced no model).

Model queries (`gradle_get_project_overview`, `gradle_get_gradle_build`, `gradle_get_project_model`, `gradle_get_build_invocations`, `gradle_get_project_publications`) use Tooling API `fetch` on Gradle 9.3+. Omit `buildTreePath` for default-project `fetch(Class)`. Pass `buildTreePath` to `fetch` a specific included build or `buildSrc` project. Gradle 9.4+ can return a partial model when some projects fail (`partial: true` and capped `failures[]`, `isError=false`). Gradle 9.7 may still throw after that payload is delivered; this server keeps the model and surfaces failures (including `prepareTasks` failures, via `withDetailedFailure`). When no model is produced, the tool returns `BUILD_FAILED` with the same `failures` shape. Gradle older than 9.3 keeps all-or-nothing `getModel` and rejects `buildTreePath`. `gradle_get_help` and `gradle_get_build_environment` are unchanged.

## Multiple projects

One MCP server process can hold **multiple Gradle project connections** at once.

1. `gradle_connect` with each project root (does not disconnect other projects)
2. Pass optional `projectDirectory` on query/build tools. When omitted, the server uses the default connected project, then `GRADLE_PROJECT_DIR` when set and connected, or the sole connected project when the workspace env is unset or not connected. With **multiple** connections and no usable workspace default, `projectDirectory` is **required**.
3. `gradle_connection_status` without arguments returns `connections[]` plus legacy flat fields for the default project
4. `gradle_disconnect` with `projectDirectory` closes one project; omit to close all
5. Background builds are scoped per project; only one MCP build may run per `projectDirectory` at a time (concurrent builds across different projects share the global pool limit). Do not run shell `./gradlew` in parallel on the same checkout while an MCP build is active—especially IntelliJ Platform `:plugin:test`, which competes for the same test sandbox and can hang or corrupt state.

Example:

```json
{ "projectDirectory": "/path/to/other-repo", "tasks": ["build"], "background": true }
```

## Long-running builds

For slow `build` or `test` runs, pass `background: true` to `gradle_run_tasks` or `gradle_run_tests`. The tool returns immediately with a `buildId`. Only one MCP build may run per `projectDirectory` at a time; a second `background: true` run enqueues (`status: queued`, max 3 queued per project; `queueIfBusy` defaults true when `background` is true). Pass `queueIfBusy: false` to reject with `BUILD_ALREADY_RUNNING` instead. Concurrent builds across different projects are allowed up to a server-side limit. Do not run shell `./gradlew` on the same checkout while an MCP build is active (IntelliJ Platform `:plugin:test` sandboxes are especially sensitive). Call `gradle_cancel_build` with that `buildId` to stop an unneeded background run. Poll `gradle_get_build_status` with that `buildId` (required) to read:

- `status`: `queued`, `running`, `succeeded`, `failed`, or `cancelled`
- `statusSource`: `memory` (in-process record) or `disk` (`.gradle/mcp-builds/<buildId>/`)
- `outcome` and `buildSummary` when the build has finished
- `progress` (only when `includeProgress: true`): capped task lists and recent events; running polls merge in-memory progress with disk `events.ndjson` when available
- `problems` on terminal `failed` + `failureCategory: GRADLE_TASK` when the Problems API emitted them (capped; no `includeProblems` needed). Entries include `groupPath` (Gradle problem group names, root first) plus `originLocations` / `contextualLocations` with `path` and `line` when Gradle provides them. Set `includeProblems: true` for `liveProblems` while running, or to re-poll if terminal `problems` is missing. Do not re-run the task via CLI just to read compiler output.
- `recordDirectory`: path to `.gradle/mcp-builds/<buildId>/` (included during running polls when disk artifacts exist)
- `stdout`/`stderr` only when `includeOutput: true` — live partial output while running only when the MCP server still holds the in-memory record; disk-only polls return streams after MCP finalizes logs at build end. Tails often miss Kotlin compiler diagnostics (`Compilation error. See log for more details`); prefer `problems` on `GRADLE_TASK` failure
- optional `projectDirectory` when the in-memory record was evicted and the connected project differs (disk-only lookup)
- `sinceStdoutOffset` / `sinceStderrOffset` with `includeOutput: true` for incremental `stdoutDelta` / `stderrDelta` polling (avoids re-reading prior log prefixes)
- `waitUntilComplete: true` with optional `waitTimeoutMs` (default `30000`, max `60000`) / `pollIntervalMs` for a **short server-side** wait. This wait is independent of the MCP client/host request timeout: do not rely on one long wait for multi-minute builds. Prefer plain polls (`waitUntilComplete` omitted/false) or short waits; on timeout the response includes `waitTimedOut`, `waitedMs`, and a `hint` to poll again. Non-wait status polls read memory/disk only and never block on the Tooling API.

Build records persist under `.gradle/mcp-builds/<buildId>/`. Terminal status prefers `gradle-result.json` (Gradle init script) over stale MCP memory. Exception: when `gradle-result.json` says `succeeded` but Gradle's own output reports `BUILD FAILED` (for example a build service fails on close after all tasks completed, so no task is recorded as failed), the MCP `failed` result wins and the status payload carries its `error`. When Gradle still reports `running` but MCP already finalized (e.g. disconnect) and `events.ndjson` shows no activity after MCP's `finishedAt`, MCP's terminal status is used instead (daemon likely dead). Terminal `buildSummary` follows the winning terminal authority: when Gradle's `gradle-result.json` is terminal, parse the fullest available stdout (`stdout.log` and any richer in-memory capture); stale `mcp-result.json` summaries are ignored. When MCP finalized the build, use `mcp-result.json`, then parsed `stdout.log` as fallback. Gradle-terminal failed builds include `failedTaskCount` / `failedTasks` from `events.ndjson` when present. Failed test runs also expose structured `testFailures` (class, method, exception, failure type, source line — including class/suite-level framework failures without a method name) and `failedTestCount` without enabling full stdout. Those two count the same final failures: a test that fails and then passes on retry is not one of them. Container events whose only message is `failed` (test class, Gradle Test Executor, Gradle Test Run) are omitted. The passed retry is `flakyTests` / `flakyTestCount` (the failed attempt's class, method, message, and failure type). `testTimings` still lists every attempt. Overall `status` follows the Gradle test task, so TestLauncher's post-build `Test failed.` exception does not fail a run whose retries passed and whose tasks succeeded. When that exception prints `BUILD FAILED` on stderr after the task succeeded, `buildSummary.resultLine` is omitted so it does not contradict `status: succeeded`. Terminal failures also include `failureKind` / `failureCategory` (`TEST`, `GRADLE_TASK`, `TOOLING_CONNECTION`, `CANCELLED`) for agent branching. When a `TOOLING_CONNECTION` failure happens before any task starts (e.g. the daemon JVM cannot start), `error` keeps the Tooling API wrapper (`Could not execute build using connection to Gradle distribution '...'`) and appends the first underlying cause from the exception chain as `Cause: ...`. A build stopped by `gradle_cancel_build` or `gradle_disconnect` ends as `cancelled` (`failureKind: CANCELLED`) even when Gradle reports the interrupted task as failed (e.g. `Build cancelled while executing task`); those tasks and tests are recorded as `TASK_CANCEL` / `TEST_CANCEL` events and are not counted in `failedTaskCount`, `failedTests`, or `testFailures`.

The single-flight gate (one MCP build per `projectDirectory`) releases as soon as the build reaches a terminal status in memory—there is no grace window. Foreground starts still need a terminal poll or cancel before the next foreground call. Parallel `background: true` calls for the same project enqueue (`status: queued`, max 3; `BUILD_QUEUE_FULL` when saturated). Foreground overlap or `queueIfBusy: false` returns `BUILD_ALREADY_RUNNING` with `activeBuildId`, `activeKind`, `activeStatus`, and task/test selection fields when the occupying build is known (`activeStatus` may be `queued`). Global pool saturation returns `activeBuildIds` when multiple builds are running.

### `gradle_run_tests` selectors

| Goal | Use |
|------|-----|
| One Test task + class list | `taskPath` + `testClasses` |
| One Test task + method map | `taskPath` + `testMethods` |
| Custom `JvmTestSuite` (e.g. `fastTest`) | Same as above with `taskPath: ":mod:fastTest"`, or `tasks: [":mod:fastTest"]` + `includePatterns` |
| Several Test tasks in **one** MCP build | `tasks: [":mod:test", ":mod:fastTest"]` + `includePatterns` |
| Whole Test task / suite (no class filter) | `gradle_run_tasks` with `tasks: [":mod:test"]` — not selector-less `gradle_run_tests` |
| Multi-project without scoping | Infers `taskPath` when unambiguous (`taskPathInferred: true`); else `INVALID_ARGUMENT` with `suggestedTaskPaths` (capped) and `hint` |

Exactly one of `testClasses`, `testMethods`, or `includePattern(s)` is required. Patterns require `tasks`. `gradle_run_tests` with only `taskPath` / `tasks` returns `INVALID_ARGUMENT` plus a `hint` to call `gradle_run_tasks` for the whole suite.

## Agent workflows

Key defaults for MCP clients and agents (full detail in `plugins/gradle-tapi-mcp/skills/gradle-tapi-mcp/SKILL.md` and `plugins/gradle-tapi-mcp/skills/gradle-tapi-mcp/reference.md`):

- **Long builds:** pass `background: true` for runs that may exceed ~30s. Foreground `gradle_run_tasks` / `gradle_run_tests` auto-detach after ~45s with `detached: true` and a `buildId` to poll.
- **Status polling:** call `gradle_get_build_status` without `includeOutput` while `status` is `running`. Use `sinceStdoutOffset` / `sinceStderrOffset` for live logs. On terminal failure, read `testFailures` / `flakyTests` / `buildSummary` / `problems` / `failureCategory`. A passed retry stays `succeeded` and is listed in `flakyTests`. On `status: failed` + `failureCategory: GRADLE_TASK`, use capped `problems` (included by default when emitted). Re-poll with `includeProblems: true` if `problems` is missing; do not re-run the task via CLI for compiler output. `includeOutput` tails often miss Kotlin compiler diagnostics (`Compilation error. See log for more details`).
- **Multi-project tests:** `gradle_run_tests` infers `taskPath` for unscoped `testClasses` / `testMethods` when a unique JVM Test task matches (package-suffix tokens vs subproject path segments); success sets `taskPathInferred: true`. When ambiguous or unmatched, the error is `INVALID_ARGUMENT` with up to 20 `suggestedTaskPaths` (`suggestedTaskPathsTruncated: true` when capped) plus a `hint`; use `gradle_get_project_model` with `includeTasks=true` for the full task list.

When the MCP client supplies a progress token, the server may also emit MCP progress/logging notifications during the run.

## Disconnect during a build

`gradle_disconnect` is non-blocking: the server cancels running builds for the disconnected project(s) via the Tooling API `CancellationToken` and marks them `cancelled`. The project is logically disconnected immediately; if another Tooling API operation is still draining, physical connection close is deferred and the response includes `closePending: true`. If the Gradle daemon keeps running briefly, on-disk `gradle-result.json` may still report `running` or `succeeded`; `gradle_get_build_status` prefers the disk record when it disagrees with the in-memory snapshot. Completed build records remain available via `gradle_get_build_status` (from memory or `.gradle/mcp-builds/`) while retained. The disconnect response includes a `warning` field when a build was active.

`gradle_connect` registers an additional project connection without closing others. It rejects the call while a build is still running for the same `projectDirectory`.
