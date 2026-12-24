# Configuration

## Transports

The server speaks **stdio** by default (subprocess per MCP client). To serve MCP over
[Streamable HTTP](https://modelcontextprotocol.io/specification/2025-11-25/basic/transports#streamable-http)
instead:

> **Warning:** Streamable HTTP is unauthenticated unless a bearer token is configured.
> Anyone who can reach an unauthenticated endpoint can call every registered tool and read
> every registered resource. By default this includes running arbitrary Gradle tasks (and
> therefore project code), cancelling builds, and reading project information. Keep the
> server on loopback unless remote access is explicitly required. For remote access,
> configure bearer authentication and terminate TLS in front of the endpoint; the embedded
> server itself speaks cleartext HTTP. `--allowed-hosts` and `--allowed-origins` are
> DNS-rebinding protections, not authentication.

```bash
java -jar gradle-tapi-mcp-server-0.18.3.jar \
  --transport=streamable-http --host=127.0.0.1 --port=8080 --path=/mcp
```

Point the client at the endpoint URL instead of launching a subprocess:

```json
{
  "mcpServers": {
    "gradle": {
      "url": "http://127.0.0.1:8080/mcp"
    }
  }
}
```

Options (`--help` for the full list): `--transport=stdio|streamable-http` (`http` is an alias),
`--host`, `--port`, `--path`, `--allowed-hosts`, `--allowed-origins`, `--bearer-token`,
`--allow-unauthenticated-remote`, `--allowed-project-root`, `--allow-server-wide-disconnect`,
`--tools`. `--bearer-token` (or the preferred
`GRADLE_TAPI_HTTP_BEARER_TOKEN` environment variable, which avoids exposing the token in the
process list) requires every HTTP request to carry `Authorization: Bearer <token>`. Tokens must
contain at least 16 printable ASCII characters without whitespace. A `--host` value that does not
resolve to a loopback address fails startup unless bearer authentication is configured or
`--allow-unauthenticated-remote` is present. The latter only acknowledges the exposure; it does not
add authentication. Because the embedded endpoint is cleartext HTTP, put remote bearer-authenticated
deployments behind TLS. DNS rebinding protection is on by default and only allows localhost
`Host`/`Origin` headers — pass `--allowed-hosts` / `--allowed-origins` when exposing the endpoint
beyond localhost. `GRADLE_PROJECT_DIR` must be set in the server process environment; `env` blocks
in client config only apply to `command` servers.

`--allowed-project-root=<path>` may be repeated. When at least one root is configured, every
transport rejects client access to projects outside those roots or their children, including
symlink escapes. When Gradle would connect to an ancestor settings build, that effective build
root must also be inside the configured roots; normally configure the Gradle build root rather
than one of its subprojects. This is a server-wide authorization boundary, not a per-token tenant ACL: every
authenticated client may use every configured root. For mutually distrusting tenants, run one
server process per tenant or use a reverse proxy that routes each identity to a dedicated server.

### Tool registration

`--tools=<list>` limits which tools are registered. `<list>` is comma-separated tool names
(`gradle_run_tests`) and/or profiles. Entries are trimmed, empty entries are ignored, and the
result is their union (`--tools=minimal,gradle_index_dependency_sources`). The same list can be
set with `GRADLE_TAPI_TOOLS`; `--tools` wins when both are set. Unset (or profile `all`) registers
every tool.

| Profile | Registered tools |
|---------|------------------|
| `all` | Every tool (default) |
| `minimal` | `gradle_run_tasks`, `gradle_run_tests`, `gradle_get_build_status`, `gradle_get_project_overview`, `gradle_cancel_build` |

Unknown names, and a list that selects no tools, exit non-zero at startup. The message is written
to stderr and lists the valid profile and tool names. Stdout stays reserved for MCP JSON-RPC.
Resources stay registered.

### Multiple projects and sessions (streamable HTTP)

One HTTP endpoint can serve many MCP sessions for different Gradle projects. Each session keeps
its own **project context**:

- The session default project is `GRADLE_PROJECT_DIR` when set, otherwise the project of the most
  recent `gradle_connect` call. Tool calls without `projectDirectory` resolve to the session
  default — never to another session's project.
- Clients that can send custom HTTP headers may set `X-Gradle-Project-Dir: <path>` on the
  `initialize` request to bind a project before the first `gradle_connect`.
- A session only sees the projects it knows (its workspace plus projects it connected):
  `gradle_connection_status` lists only them, and `gradle_list_builds`, `gradle_get_build_status`,
  and `gradle_cancel_build` are scoped to them. This prevents accidental cross-project routing.
  By itself it is not a tenant boundary because a client can make another project session-known
  with `gradle_connect`. Configure `--allowed-project-root` to bound which projects any client
  can connect, and use separate server processes for mutually distrusting tenants.
- `gradle_disconnect` without arguments releases the session default project only. `all: true`
  closes every connection on the server, including connections used by other sessions, and is
  rejected in streamable-HTTP sessions unless the server was started with
  `--allow-server-wide-disconnect`. This is a server-wide administrative operation, not
  per-session cleanup. A pooled
  connection is closed once its last session releases it — disconnecting a project shared with
  another session leaves it running (`retainedByOtherSessions: true`).
- When a session connects to a project already pooled with different `gradleUserHome` /
  `gradleVersion` / `gradleInstallation`, the existing connection is reused and the response
  reports `reusedExistingConnection: true` with a warning.

Notifications (build progress, logging) are delivered on the standalone `GET` SSE stream that
Streamable HTTP clients open; responses to tool calls are plain JSON. Clients that never open
the GET stream will not receive progress or log notifications — the tool responses themselves
are unaffected.

## Environment variables

| Variable | Description |
|----------|-------------|
| `GRADLE_PROJECT_DIR` | Default project; auto-connect on startup |
| `GRADLE_TAPI_TOOLS` | Comma-separated tool names and profiles (`all`, `minimal`) to register. `--tools` takes precedence. A blank value is unset |
| `GRADLE_TAPI_HTTP_BEARER_TOKEN` | Bearer token required on every Streamable HTTP request. `--bearer-token` takes precedence. A blank value is unset |
| `GRADLE_USER_HOME` | Optional Gradle user home |
| `GRADLE_VERSION` | Optional explicit Gradle version |
| `GRADLE_INSTALLATION` | Optional local Gradle installation |
