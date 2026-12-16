# MCP Server Plugin for Jenkins
The MCP (Model Context Protocol) Server Plugin for Jenkins implements the server-side component of the Model Context Protocol. This plugin enables Jenkins to act as an MCP server, providing context, tools, and capabilities to MCP clients, such as LLM-powered applications or IDEs.

## Features

- **MCP Server Implementation**: Implements the server-side of the Model Context Protocol.
- **Jenkins Integration**: Exposes Jenkins functionalities as MCP tools and resources.
- **Extensible Architecture**: Allows easy extension of MCP capabilities through the `McpServerExtension` interface.

## Key Components

1. **Endpoint**: The main entry point for MCP communication, handling MCP transport connections and message routing.
2. **DefaultMcpServer**: Implements `McpServerExtension`, providing default tools for interacting with Jenkins jobs and builds.
3. **McpToolWrapper**: Wraps Java methods as MCP tools, handling parameter parsing and result formatting.
4. **McpServerExtension**: Interface for extending MCP server capabilities.

## MCP SDK Version

This MCP Server is built on the MCP Java SDK 2.2.1. Each endpoint speaks these MCP versions:

| Endpoint | MCP versions |
|----------|--------------|
| `/mcp-server/mcp` (Streamable HTTP) | 2026-07-28, 2025-11-25, 2025-06-18, 2025-03-26 |
| `/mcp-server/stateless` | 2026-07-28, 2025-11-25, 2025-06-18, 2025-03-26 |
| `/mcp-server/sse` (deprecated by the spec) | 2024-11-05 |

Old and new clients share the same URL. A 2026-07-28 client sends its version in the `MCP-Protocol-Version` header on every request, and that is how the plugin tells them apart. Older clients start with `initialize` as before. Turning off `/mcp` or `/stateless` with the properties below turns off every version on that URL, 2026-07-28 included.

## Getting Started

### Configuration

The MCP Server plugin automatically sets up necessary endpoints and tools upon installation, requiring no additional configuration.

#### System properties

The following system properties can be used to configure the MCP Server plugin:

- hard limit on max number of log lines to return with `io.jenkins.plugins.mcp.server.extensions.BuildLogsExtension.limit.max=10000` (default 10000)
- longest `searchBuildLog` pattern accepted with `io.jenkins.plugins.mcp.server.extensions.BuildLogsExtension.pattern.maxLength=1000` (default 1000 characters)
- how many characters one `searchBuildLog` regex may read from a single log line before the search is abandoned, with `io.jenkins.plugins.mcp.server.extensions.BuildLogsExtension.pattern.maxReadsPerLine=10000000` (default 10,000,000)
- how long one `searchBuildLog` call may scan before it stops and returns the matches found so far (flagged with `timedOut`), with `io.jenkins.plugins.mcp.server.extensions.BuildLogsExtension.search.timeoutSeconds=600` (default 600 seconds, 0 turns it off)
- disable stateless endpoint with `io.jenkins.plugins.mcp.server.Endpoint.disableMcpStateless=true` (default false)
- disable SSE endpoint with `io.jenkins.plugins.mcp.server.Endpoint.disableMcpSse=true` (default false)
- disable streamable HTTP endpoint with `io.jenkins.plugins.mcp.server.Endpoint.disableMcpStreamable=true` (default false)
- allow anonymous MCP clients to skip the CSRF crumb with `io.jenkins.plugins.mcp.server.Endpoint.allowUnauthenticatedMcp=true` (default false)
- reclaim idle Streamable HTTP sessions with `io.jenkins.plugins.mcp.server.Endpoint.sessionSweepInterval=1800` (seconds, default 1800, 0 disables)
- customize the MCP server name reported in `serverInfo` with `io.jenkins.plugins.mcp.server.Endpoint.serverName=My Jenkins` (default `Jenkins MCP Server Plugin`)
- force [read-only mode](#read-only-mode) on with `io.jenkins.plugins.mcp.server.Endpoint.readOnly=true` (default false)
- longest server `instructions` text sent to clients with `io.jenkins.plugins.mcp.server.McpServerConfiguration.maxInstructionsLength=10000` (default 10,000 characters; see [Server instructions](#server-instructions))

> [!WARNING]
> `io.jenkins.plugins.mcp.server.Endpoint.allowUnauthenticatedMcp=true` weakens CSRF protection. MCP POSTs that send an `Authorization` header are exempt from the crumb, because a page on another site cannot add that header. Anonymous and session-cookie clients are not exempt unless this property is set. With it on, those POSTs rely on the Origin check, which allows a missing `Origin` and does nothing when the Jenkins root URL is unset. Leave the property `false` on any controller that browsers or anonymous users can reach. `mvn hpi:run` sets it so a local development controller accepts an MCP client without a crumb.

#### Server instructions

Under **Manage Jenkins > System > MCP Server**, the **Instructions** field sets the `instructions` text
that the server returns in its `initialize` result. MCP clients may add it to the model's context, so it
suits site-wide guidance such as which jobs to use or when a build may be started. The same field is
available in Configuration as Code:

```yaml
unclassified:
  mcpServer:
    instructions: |
      This server controls the CI Jenkins.
      Read job and build data before you start a build.
```

When the field is empty, the `initialize` result has no `instructions` key. Text longer than
`maxInstructionsLength` is cut to that length and a warning is logged. The servers read the value when
they handle their first request, so a change takes effect after Jenkins restarts.

#### Read-only mode

Read-only mode keeps AI agents from changing Jenkins through MCP tools, even when the user behind their
API token has the permissions to do so. While it is on, MCP clients only see, and can only call, tools
whose `readOnlyHint` is `true`. Every other tool is hidden from `tools/list`, and a `tools/call` for it
is refused without running the tool: clients on protocol versions before 2026-07-28 get an error result
that says read-only mode is on, 2026-07-28 clients get an "Unknown tool" error, as for any hidden tool. Among the built-in tools, read-only mode turns off
`triggerBuild`, `cancelBuild`, `rebuildBuild`, `replayBuild`, `updateBuild`, `createPipeline` and
`scanMultibranchPipeline`.

Turn it on under **Manage Jenkins > System > MCP Server** with the **Read-only mode** checkbox, or in
Configuration as Code:

```yaml
unclassified:
  mcpServer:
    readOnly: true
```

On a locked-down controller, start Jenkins with
`-Dio.jenkins.plugins.mcp.server.Endpoint.readOnly=true`. The system property forces read-only mode on,
whatever the checkbox says, and the configuration page says so. It cannot turn read-only mode off: when
the property is not set, the checkbox decides.

How it works:

- It applies to every endpoint: Streamable HTTP, SSE and stateless, including 2026-07-28 clients.
- It applies to tools from other plugins too. A tool counts as read-only only when it declares so: a
  `@Tool` method with `annotations = @Tool.Annotations(readOnlyHint = true)`, or a programmatic tool from
  `getSyncTools()` whose `ToolAnnotations` has `readOnlyHint` set to `true`. A tool without that hint is
  treated as one that changes Jenkins.
- When a tool [overrides](#overriding-a-built-in-tool) another, the winning tool's own annotation counts.
- Permissions still apply on top: read-only mode only hides tools, it never makes extra tools available.
- It covers tools only. Prompts and resources that other plugins contribute are not filtered, since MCP
  treats reading them as free of side effects.
- Switching it takes effect on the next request, without a restart. Connected SSE and Streamable HTTP
  sessions get a `notifications/tools/list_changed`, so clients that honor it list the tools again. A
  client that ignores it keeps showing its old list until it lists the tools again; calls to hidden
  tools are refused meanwhile. Changing the system property at runtime sends no notification.

#### Search pattern cost

`searchBuildLog` runs your regular expression against every line of a build log, and some patterns
cost far more than their length suggests, because Java's regex engine backtracks.

Each match therefore gets a budget of character reads, and a search that runs past it stops with an
error instead of carrying on. The budget is generous on purpose, so you are unlikely to meet it. If
you do, simplify the pattern or search for plain text with `useRegex=false`, which has no budget.

#### Origin header validation

The MCP specification marks validating the `Origin` header of incoming requests as a `MUST`.

By default, when an `Origin` header is present it is validated against the configured Jenkins root URL
(`io.jenkins.plugins.mcp.server.Endpoint.requireOriginMatch` defaults to `true`). Requests that do not send
an `Origin` header are still allowed, so AI agents that omit it keep working
(`io.jenkins.plugins.mcp.server.Endpoint.requireOriginHeader` defaults to `false`).

- To also reject requests that omit the `Origin` header, set
  `io.jenkins.plugins.mcp.server.Endpoint.requireOriginHeader=true`.
- To disable Origin matching entirely (not recommended), set
  `io.jenkins.plugins.mcp.server.Endpoint.requireOriginMatch=false`.

### Connection Resilience

The MCP Server plugin includes several features to improve connection reliability.

The keep-alive and timeout tuning described below primarily concern the **SSE** transport (`/mcp-server/sse`), which holds a single long-lived server→client connection open and is therefore sensitive to idle timeouts in Jenkins, proxies, and load balancers. If you use **Streamable HTTP** (`/mcp-server/mcp`) with the usual request/response pattern, you are unlikely to need any of it (see [Transport Recommendation](#transport-recommendation)). The health, metrics, and graceful-shutdown features apply to all transports.

#### Keep-Alive Messages

For the **SSE** transport, the server sends periodic keep-alive pings over the open connection to detect broken connections and to stop idle timeouts (in Jenkins, proxies, or load balancers) from closing it. By default, pings are sent every 30 seconds.

You can configure this interval with the system property:
```
io.jenkins.plugins.mcp.server.Endpoint.keepAliveInterval=30
```

Set to `0` to disable keep-alive messages (not recommended for SSE).

> [!NOTE]
> A ping is only delivered when there is an open server→client stream. SSE always has one. Streamable HTTP only has one while the client keeps a long-lived GET stream open; for a plain POST request/response client there is no stream to ping, so this setting has no effect. Those clients are covered by [Idle Session Cleanup](#idle-session-cleanup) instead.

#### Idle Session Cleanup

A **Streamable HTTP** session outlives the connection it was created on, because the protocol lets a client reconnect to a session it was disconnected from. A client that disappears without sending `DELETE /mcp-server/mcp` therefore leaves its session behind, along with the socket and servlet async context behind it. Left alone, those pile up until the controller runs out of file descriptors.

The server reclaims them: a session with no open stream that has gone a full interval without a request is closed and dropped. The interval defaults to 30 minutes, so a stranded session lives for 30 to 60 minutes.

You can configure it with the system property:
```
io.jenkins.plugins.mcp.server.Endpoint.sessionSweepInterval=1800
```

Set to `0` to keep sessions until the client deletes them or Jenkins restarts. That is the old behaviour, and it leaks.

A client whose session was reclaimed gets `404` on its next request and should start a new one with `initialize`, which is what the protocol asks of it. To watch the cleanup, add a Jenkins log recorder at `DEBUG` on `io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider` and look for `Evicting idle session`, or read `streamableSessionsActive` from the [metrics endpoint](#metrics-endpoint).

#### Health Endpoint

A lightweight MCP-specific health endpoint is available for connection monitoring at:
```
<jenkins-url>/mcp-health
```

This endpoint:
- Returns MCP server status and active connection counts
- Requires no authentication for maximum accessibility
- Returns immediately without MCP protocol overhead
- Returns HTTP 200 when healthy, HTTP 503 during shutdown
- Includes `Retry-After` header during shutdown

Response format:
```json
{
  "mcpServerStatus": "ok",
  "activeConnections": 5,
  "shuttingDown": false,
  "timestamp": "2025-01-28T10:30:00Z"
}
```

`activeConnections` counts the open SSE connections plus the Streamable HTTP sessions the server is holding.

**Recommended client usage:**
- Poll the health endpoint periodically (e.g., every 10-30 seconds)
- When the endpoint returns 503 or becomes unreachable, prepare for reconnection
- Use the `Retry-After` header value when available

#### Metrics Endpoint

A metrics endpoint is available for monitoring connection statistics at:
```
<jenkins-url>/mcp-server/metrics
```

This endpoint requires authentication (standard Jenkins permissions) and provides:
```json
{
  "sseConnectionsTotal": 42,
  "sseConnectionsActive": 3,
  "streamableRequestsTotal": 150,
  "streamableSessionsActive": 4,
  "connectionErrorsTotal": 2,
  "uptimeSeconds": 3600,
  "startTime": "2025-01-28T10:00:00Z"
}
```

`streamableSessionsActive` is the number of Streamable HTTP sessions the server is currently holding. It is left out when the streamable endpoint is disabled or has not served a request yet.

#### Graceful Shutdown

When Jenkins shuts down, the health endpoint will return `503 Service Unavailable` with a brief grace period before full termination. This allows clients to detect the shutdown and prepare for reconnection.

The wait is 5 seconds by default. Change it with `-Dio.jenkins.plugins.mcp.server.HealthEndpoint.shutdownGracePeriodSeconds=<seconds>`, or set it to `0` to skip it.

#### Transport Recommendation

For better connection reliability, we recommend using **Streamable HTTP** (`/mcp-server/mcp`) instead of **SSE** (`/mcp-server/sse`). Streamable HTTP handles connection issues more gracefully and is the preferred transport for most MCP clients.

#### Production Deployment

When deploying the **SSE** transport behind a reverse proxy or in production environments, configure the timeout settings below so the long-lived connection is not dropped prematurely. Streamable HTTP users generally don't need this (see the note at the end of this section).

**Jenkins/Jetty Configuration (SSE)**

Jenkins uses Winstone (embedded Jetty) which defaults `httpKeepAliveTimeout` to 30 seconds. Since MCP keep-alive pings are also sent every 30 seconds, this creates a race condition where Jetty may close the SSE connection before the next ping arrives.

Add this argument to your Jenkins startup command:
```
--httpKeepAliveTimeout=600000
```

For Docker deployments, add to your docker-compose.yml:
```yaml
services:
  jenkins:
    image: jenkins/jenkins:lts
    command: ["--httpKeepAliveTimeout=600000"]
```

**Reverse Proxy Configuration (Nginx)**

For Nginx, extend timeouts for the MCP endpoints. This keeps SSE connections from being closed while idle:
```nginx
location ~ ^/(mcp-server|mcp-health)/ {
    proxy_pass http://jenkins;
    proxy_http_version 1.1;
    proxy_request_buffering off;
    proxy_buffering off;
    proxy_set_header Connection "";
    proxy_read_timeout 600s;
    proxy_send_timeout 600s;
}
```

> [!NOTE]
> The one timeout that can also affect **Streamable HTTP** is `proxy_read_timeout`: a single long-running tool call (for example a slow `triggerBuild`) can exceed a short default and return `504 Gateway Timeout`. Raising `proxy_read_timeout` as shown above prevents that regardless of transport. The `httpKeepAliveTimeout` race condition above is SSE-only.

#### Transport Endpoints

The MCP Server plugin provides three transport endpoints, all enabled by default:

| Transport | Endpoint | Description |
|-----------|----------|-------------|
| **SSE** | `/mcp-server/sse` + `/mcp-server/message` | Server-Sent Events transport with session management |
| **Streamable HTTP** | `/mcp-server/mcp` | Streamable HTTP transport with session management |
| **Stateless** | `/mcp-server/stateless` | Stateless HTTP transport without session management |

Each transport can be disabled independently using system properties:

```
-Dio.jenkins.plugins.mcp.server.Endpoint.disableMcpSse=true
-Dio.jenkins.plugins.mcp.server.Endpoint.disableMcpStreamable=true
-Dio.jenkins.plugins.mcp.server.Endpoint.disableMcpStateless=true
```

##### When to use Stateless transport

The stateless endpoint (`/mcp-server/stateless`) is useful for:
- Simple deployments where session management overhead is not needed
- Environments where clients make independent requests without maintaining a persistent connection
- Testing and debugging scenarios
- Clients that don't support session-based protocols

## Usage

### Connecting to the MCP Server

MCP clients can connect to the server using:
- Streamable HTTP Endpoint: `<jenkins-url>/mcp-server/mcp`
- SSE Endpoint: `<jenkins-url>/mcp-server/sse`
- Message Endpoint: `<jenkins-url>/mcp-server/message`
- Stateless Endpoint: `<jenkins-url>/mcp-server/stateless`

### Authentication and Credentials

The MCP Server Plugin requires the same credentials as the Jenkins instance it's running on. To authenticate your MCP queries:

1. **Jenkins API Token**: Generate an API token from your Jenkins user account.
2. **Basic Authentication**: Use the API token in the HTTP Basic Authentication header.

#### Generate a personal access token
To generate a personal access token:

- Sign in to Jenkins.
- Select your user icon in the upper-right corner, and then select `Security`.
- Select `Add new token`.
- Enter a name to distinguish the token, and then select `Generate`.
- Copy the token and store it in a secure location for later use.

> [!WARNING] 
> Once you leave the page, you cannot view or copy the token again.

- Select `Done` to add the token.
- Select `Save` to save your changes.

#### Encode credentials for HTTP basic authentication

Use basic HTTP authentication with the MCP agent by encoding it with the personal access token.

To encode credentials on Linux, macOS, or Windows:

Open a terminal and run the following command, replacing `<username>` and `<token>` with your actual username and the personal access token you generated in Jenkins

- Linux or macOS
```bash
echo -n "<username>:<token>" | base64
```
- Windows (PowerShell)
```powershell
[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes("<username>:<token>"))
```

if successful, the Base64-encoded credential is output, similar to the following:

```bash
dXNlcm5hbWU6dG9rZW4=
```

Store the encoded credential in a secure location for later use.

> [!NOTE] 
> Base64 encoding is not encryption.
> Anyone with access to the encoded string can decode it and obtain your credentials.
> Always protect the encoded credentials as if they are the original username and token.

### Example Client Configurations
#### Cline Configuration 
```json
{
  "mcpServers": {
    "jenkins": {
      "autoApprove": [
        
      ],
      "disabled": false,
      "timeout": 60,
      "type": "streamableHttp",
      "url": "https://jenkins-host/mcp-server/mcp",
      "headers": {
        "Authorization": "Basic <user:token base64>"
      }
    }
  }
}
```
#### Copilot Configuration

I tested GitHub Copilot Chat in VS Code with the Streamable HTTP endpoint, and it successfully called the Jenkins `getStatus` tool. The Copilot CLI and desktop app have not been tested.

```json
{
  "mcp": {
    "servers": {
      "jenkins": {
        "type": "http",
        "url": "https://jenkins-host/mcp-server/mcp",
        "headers": {
          "Authorization": "Basic <user:token base64>"
        }
      }
    }
  }
}
```

Streamable example:
```json
{
  "servers":{
    "jenkins":{
      "type":"http",
      "url":"http://jenkins-host/mcp-server/mcp",
      "requestInit":{
        "headers":{
          "Authorization":"Basic <user:token base64>"
        }
      }
    }
  }
}
```

#### Windsurf Configuration
```json
{
  "servers": {
    "jenkins": {
      "command": "npx",
      "args": [
        "mcp-remote",
        "http://jenkins-host/mcp-server/mcp",
        "--header",
        "Authorization: Bearer ${AUTH_TOKEN}"
      ],
      "env": {
        "AUTH_TOKEN": "Basic <user:token base64>"
      }
    }
  }
}
```

#### Cursor Configuration

```json
{
  "mcpServers": {
    "jenkins": {
      "type": "http",
      "url": "https://jenkins-host/mcp-server/mcp",
      "headers": {
        "Authorization": "Basic <user:token base64>"
      }
    }
  }
}
```

#### Claude
```bash
claude mcp add jenkins http://jenkins-host/mcp-server/mcp --transport http --header "Authorization: Basic <user:token base64>"
```

#### Stateless Configuration Example
For clients that prefer stateless communication without session management:
```json
{
  "servers": {
    "jenkins": {
      "type": "http",
      "url": "http://jenkins-host/mcp-server/stateless",
      "requestInit": {
        "headers": {
          "Authorization": "Basic <user:token base64>"
        }
      }
    }
  }
}
```

#### Goose
- Click *“Add custom extension”*
- Give it a meaningful name
- In the type Dropdown, select *“Streamable HTTP”*
- Enter the endpoint URL. This should be something like `http://jenkins-host/mcp-server/mcp`
- Scroll to *“Request Headers”*
- In the empty field, type `Authorization` as the name. Then in the Value field, type `“Basic <user:token base64>”`
- Click *"Add"*
- Click *“Add Extension”*

### Available Tools

The plugin provides the following built-in tools for interacting with Jenkins:

#### Job Management
- `createPipeline`: Create a new sandboxed Jenkins pipeline job (requires the Pipeline: Job and Pipeline: Groovy plugins). Required parameters: `jobName` (name or full path of the pipeline) and `pipelineScript` (Jenkins pipeline script). Parent folders must already exist. If a job with the provided name already exists, an error is returned.
- `getJob`: Get a Jenkins job by its full path.
- `getJobs`: Get a paginated list of Jenkins jobs, sorted by name.
- `scanMultibranchPipeline`: Trigger branch indexing (a scan) of a Multibranch Pipeline or Organization Folder to discover new branches and pull requests, like *Scan Multibranch Pipeline Now* in the UI (requires the Branch API plugin and the Item/Build permission on the folder). Required parameter: `jobFullName`. Returns whether a scan was scheduled, a message (for example when indexing is already queued or running), the scan URL and the queue item id.
- `triggerBuild`: Trigger a build of a job.
  This tool supports parameterized builds. You can provide parameters as a JSON object where each key is the parameter name. For example:

  ```json
  {
    "jobFullName": "my-job",
    "parameters": {
      "BRANCH": "main",
      "DEBUG_MODE": "true"
    }
  }
  ```
  Note on Parameters:
  - **Core Jenkins Parameters**: Fully supported (String, Boolean, Choice, Text, Password, Run)
  - **Plugin Parameters**: Automatically detected and handled using reflection
  - **File Parameters**: Not supported via MCP (require file uploads)
  - **Multi-select Parameters**: Supported as arrays or lists
  - **Custom Plugin Parameters**: Automatically attempted using reflection-based detection
  - **Fallback Behavior**: Unsupported parameters fall back to default values with logging
  This tool returns a queue item if the job is successfully scheduled. You can use the returned queue item ID with the `getQueueItem` tool.

- `getQueueItem`: Get information about a queued item using its ID.
- `cancelBuild`: Cancel a running build or an item in the queue.

#### Build Information
- `getBuild`: Retrieve a specific build or the last build of a Jenkins job.
- `updateBuild`: Update build display name and/or description.
- `getBuildLog`: Retrieve log lines with pagination for a specific build or the last build. Supports forward reads, end-relative reads (negative `skip`/`limit`), and cursor pagination: every response carries a `nextCursor` you can pass back as `cursor` to keep reading without re-scanning from the top. The cursor is tied to the `(job, buildNumber)` it was issued for and is rejected if used against a different build. `totalLines` is exact for end-relative reads and `-1` for forward/cursor reads (which stop as soon as they have enough lines, so the total is never computed). Reads a non-blocking snapshot, so it returns promptly even while a build is still running. If `nextCursor` is set but `hasMoreContent` is false, you've read everything written so far and the build is still going; hold onto the cursor and call again later to pick up whatever was appended in between.
- `searchBuildLog`: Search for log lines matching a pattern (string or regex) in build logs. Reads a non-blocking snapshot (returns promptly for in-progress builds) and stops scanning early once `maxMatches` is reached.
- `rebuildBuild`: Re-run a build with the same parameters and the same trigger causes (for example a GitLab or GitHub webhook cause), like the Rebuild button. The new run is credited to the MCP caller, not to the user who started the original. Pipeline jobs run their current script (for a multibranch job, the current head of the branch); to re-run the original script, use `getReplayScripts` and `replayBuild`. Optional `buildNumber`; defaults to the last build. Returns the queue item for the new build.
- `getReplayScripts`: Return the main script and loaded scripts of a replayable Pipeline build. Use this to inspect or modify script before calling `replayBuild`. Fails for non-Pipeline jobs. Optional `buildNumber`; defaults to the last build.
- `replayBuild`: Run a Pipeline build again with a modified script. Provide `mainScript` (required) and optionally `loadedScripts`. Optional `buildNumber`; defaults to the last build. Fails if the build is not replayable or replay is not allowed (e.g. permissions or sandbox).
- `getTestResults`: Retrieve test results of a specific build or the last build. Returns a compact summary by default (`summary=true`): the build number, the total/fail/skip/pass counts, how many tests were flaky, and one entry per failing test with its class name, test name, failure message (cut to 512 characters — the head of the stack trace is used when the test reported no message) and `age`, the number of consecutive builds it has been failing. Pass `summary=false` for the full junit records, which include each test's `stdout`, `stderr` and error stack trace and can run to several megabytes on a build with many failures. Pass `onlyFailingTests=true` to get those full records for the failing tests only — omitting `summary` while passing `onlyFailingTests=true` resolves `summary` to `false`, since asking for the failing tests on their own is taken as asking for their detail.
- `getFlakyFailures`: Retrieve the flaky failures of a specific build or the last build — tests that failed and then passed on a retry. Also returns a compact summary by default: the build number, how many tests were flaky and how many attempts failed, plus each test's class name, test name and the message and type of every flaky attempt. Pass `summary=false` for each attempt's stack trace, `stdout` and `stderr`.

#### SCM Integration
- `getJobScm`: Retrieve SCM configurations of a Jenkins job.
- `getBuildScm`: Retrieve SCM configurations of a specific build.
- `getBuildChangeSets`: Retrieve change log sets of a specific build.
- `findJobsWithScmUrl`: Find jobs using a specific SCM (git) repository URL

#### Management Information
- `whoAmI`: Get information about the current user.
- `getStatus`: Checks the health and readiness status of a Jenkins instance. Use this tool to assess Jenkins instance health rather than simple up/down status.
- `getSystemLog`: Read recent entries from the Jenkins system log (newest first), optionally from a named Log Recorder or filtered by a minimum level. Requires the Overall/SystemRead permission.
- `getLogRecorders`: List the names of configured Jenkins Log Recorders, for use with `getSystemLog`. Requires the Overall/SystemRead permission.



Each tool accepts specific parameters to customize its behavior. For detailed usage instructions and parameter descriptions, refer to the API documentation or use the MCP introspection capabilities.

To use these tools, connect to the MCP server endpoint and make tool calls using your MCP client implementation.
### Enhanced Parameter Support

The MCP Server Plugin now provides comprehensive support for Jenkins parameters:

#### Supported Parameter Types

- **String Parameters**: Text input with default values
- **Boolean Parameters**: True/false values with automatic type conversion
- **Choice Parameters**: Dropdown selections with validation
- **Text Parameters**: Multi-line text input
- **Password Parameters**: Secure input with Secret handling
- **Run Parameters**: Build number references
- **Plugin Parameters**: Automatically detected and handled

#### Parameter Handling Features

- **Type Conversion**: Automatic conversion between JSON types and Jenkins parameter types
- **Validation**: Choice parameters validate input against available options
- **Fallback**: Unsupported parameters gracefully fall back to defaults
- **Reflection**: Plugin parameter types automatically detected and handled
- **Logging**: Comprehensive logging for debugging parameter issues

#### Example Usage

```json
{
  "jobFullName": "my-parameterized-job",
  "parameters": {
    "BRANCH": "main",
    "DEBUG_MODE": true,
    "ENVIRONMENT": "production",
    "FEATURES": ["feature1", "feature2"],
    "NOTES": "Build triggered via MCP"
  }
}
```

### Extending MCP Capabilities

To add new MCP tools or functionalities:

1. Create a class implementing `McpServerExtension`.
2. Use `@Tool` to expose methods as MCP tools.
3. Use `@ToolParam` to define and describe tool parameters.

If you return handlers from `getSyncTools()`, `getSyncPrompts()` or `getSyncResources()`, their `McpSyncServerExchange` is null on `/mcp-server/stateless` and for 2026-07-28 clients on `/mcp-server/mcp`. Those requests have no session, so check for null before you use it.

Example:

```java
@Extension
public class MyCustomMcpExtension implements McpServerExtension {
	@Tool(description = "My custom tool")
	public String myCustomTool(@ToolParam(description = "Input parameter") String input) {
		// Tool implementation
	}
}
```

#### Constraining parameter values

For an object-shaped parameter (typically a `Map`), you can advertise a JSON Schema constraint on the
*values* while keeping the keys open, using `@ToolParam(additionalProperties = "<json>")`. The value is a
raw JSON sub-schema — a JSON object or a boolean — emitted verbatim as the parameter's `additionalProperties`:

```java
@Tool(description = "My custom tool")
public String myCustomTool(
        @ToolParam(
                description = "Extra options",
                required = false,
                additionalProperties = "{\"type\":[\"string\",\"boolean\",\"integer\",\"number\",\"array\"]}")
        Map<String, Object> options) {
    // Tool implementation
}
```

Invalid JSON, or a value that isn't a JSON object or boolean, fails fast when the tool is registered.

#### Declaring read-only tools

When an administrator turns on [read-only mode](#read-only-mode), only tools that declare that they do
not change Jenkins stay available. Mark every such tool:

```java
@Tool(
        description = "Get a job's health report",
        annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
public HealthReport getJobHealth(@ToolParam(description = "Job full name") String jobFullName) {
    // ...
}
```

A tool without `readOnlyHint = true` is treated as one that changes Jenkins and is hidden in read-only
mode. For programmatic tools from `getSyncTools()`, set `readOnlyHint` to `true` in the tool's
`McpSchema.ToolAnnotations`.

#### Restricting a tool by permission

Add `permissions` to `@Tool` to require the caller to hold a Jenkins permission. List one or more
permission ids (as returned by `Permission.getId()`, for example `hudson.model.Hudson.SystemRead`):

```java
@Tool(
        description = "Read the Jenkins system log",
        permissions = {"hudson.model.Hudson.SystemRead"})
public SystemLog readSystemLog() {
    // ...
}
```

The caller must hold **at least one** of the listed permissions. A tool that fails the check is hidden
from `tools/list` and rejected on `tools/call`. When Jenkins security is disabled, every tool is
available. Permission ids are resolved when the server starts, so a typo fails fast. For a sensitive
operation, still call `Jenkins.get().checkPermission(...)` inside the method as defence in depth.

**Overall permissions only.** The check runs against the Jenkins root, so `permissions` is for global
permissions such as `Overall/SystemRead` or `Overall/Administer`. It cannot express item-scoped
permissions like `Item.READ` on a particular folder or job — a tool has no item context. Enforce those
inside the method against the specific item (for example `job.checkPermission(Item.READ)`).

### Overriding a Built-in Tool

You can replace a built-in tool (or any tool contributed by another plugin) with your own
implementation from a separate plugin. Declare a `@Tool` with the **same name** and set
`override = true`:

```java
@Extension
public class MyBuildLogExtension implements McpServerExtension {
	@Tool(name = "getBuildLog", description = "My own getBuildLog", override = true)
	public MyResponse getBuildLog(@ToolParam(description = "Job full name") String jobFullName) {
		// Your implementation replaces the built-in getBuildLog
	}
}
```

Rules:

- Overriding is an explicit opt-in. A tool only replaces another tool of the same name when it sets
  `override = true`. This guarantees a built-in tool is never silently shadowed by an accidental name
  clash.
- If two tools share a name and **none** of them sets `override = true`, the existing (built-in) tool
  is kept and the duplicate is skipped with a warning in the logs.
- The `@Extension(ordinal = ...)` value is only used to break ties when **several** tools declare
  `override = true` for the same name: the one provided by the extension with the highest ordinal
  wins.
- Each tool name is exposed exactly once, so MCP clients always see a single `getBuildLog`.

### Result Handling

The MCP Server Plugin handles various result types with the following approach:

- **List Results**: Each element in the list is converted to a separate text content item in the response.
- **Single Objects**: The entire object is converted into a single text content item.

For serialization to text content:

- **@ExportedBean Annotation**: If the result object is annotated with `@ExportedBean` (from `org.kohsuke.stapler.export`), Jenkins' `org.kohsuke.stapler.export.Flavor.JSON` exporting mechanism is used.
- **Other Objects**: For objects without the `@ExportedBean` annotation, Jackson is used for JSON serialization.

#### Field selection with `tree` and per-tool defaults

Tools returning `@ExportedBean` objects accept an optional `tree` parameter using the
[Jenkins Remote REST API tree syntax](https://www.jenkins.io/doc/book/using/remote-access-api/#RemoteaccessAPI-Depthcontrol)
(for example `tree=name,url,lastBuild[number,result]`) to limit which fields are returned.

A tool may also declare a **default tree** (`@Tool(defaultTree = "...")`), applied only when the
caller does not pass `tree`. The built-in `getBuild`, `getJob` and `getJobs` tools use such compact
defaults: without an explicit `tree` they return the identity/status essentials rather than the full
exported model, which keeps responses small for LLM context windows. Pass your own `tree`
expression to request any other fields — an explicit `tree` always takes precedence over the
default, and passing `tree="*"` returns the full exported object (pruning disabled), bypassing the
default entirely. Tools without a declared default keep returning the full exported object.

This approach ensures flexible and efficient handling of different result types, accommodating both Jenkins-specific exported objects and standard Java objects.
This flexible approach ensures that tool results are consistently and accurately represented in the MCP response, regardless of their complexity.
### Integration with GitHub Copilot
The MCP Server Plugin seamlessly integrates with GitHub Copilot, enhancing your development experience by providing direct access to Jenkins information within your IDE. This integration allows you to interact with Jenkins jobs and builds using natural language queries.
![GitHub Copilot Integration](doc/copilot.png)

As shown in the screenshot:
1. You can ask Copilot about Jenkins jobs using natural language, e.g., "list jenkins job under root".
2. Copilot uses the MCP Server to fetch and display information about Jenkins jobs, listing the jobs under the root directory.
3. You can also request specific information, such as "get the last build status of job a", and Copilot will provide the relevant details including build number, status, and URL.

This integration streamlines your workflow by allowing you to access Jenkins information without leaving your development environment.
### Further Information
For more details on the Model Context Protocol and its Java SDK:
- [MCP Introduction](https://modelcontextprotocol.io/introduction)
- [MCP Java SDK Server Component](https://modelcontextprotocol.io/sdk/java/mcp-server)

### Contributing
Contributions to the MCP Server plugin are welcome. Please refer to the [Jenkins contribution guidelines](https://github.com/jenkinsci/.github/blob/master/CONTRIBUTING.md) for more information.
### License
This project is licensed under the MIT License - see the [LICENSE](LICENSE.md) file for details.
