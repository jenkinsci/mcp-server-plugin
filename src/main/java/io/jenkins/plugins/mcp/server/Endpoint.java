/*
 *
 * The MIT License
 *
 * Copyright (c) 2025, Gong Yi.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 *
 */

package io.jenkins.plugins.mcp.server;

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import hudson.Extension;
import hudson.ExtensionComponent;
import hudson.ExtensionList;
import hudson.PluginWrapper;
import hudson.init.Terminator;
import hudson.model.UnprotectedRootAction;
import hudson.security.ACL;
import hudson.security.ACLContext;
import hudson.security.Permission;
import hudson.security.csrf.CrumbExclusion;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.authz.PermissionFilteringServerTransportProvider;
import io.jenkins.plugins.mcp.server.authz.PermissionFilteringStatelessTransport;
import io.jenkins.plugins.mcp.server.authz.ToolListFilteringHttpServletResponse;
import io.jenkins.plugins.mcp.server.tool.LenientJsonSchemaValidator;
import io.jenkins.plugins.mcp.server.tool.McpToolWrapper;
import io.jenkins.plugins.mcp.server.tool.ToolAccessPolicy;
import io.jenkins.plugins.mcp.server.tool.ToolPermissions;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.json.schema.jackson3.DefaultJsonSchemaValidator;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpTransportContextExtractor;
import io.modelcontextprotocol.server.transport.HttpServletSseServerTransportProvider;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import io.modelcontextprotocol.spec.HttpHeaders;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.ProtocolVersions;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import tools.jackson.databind.json.JsonMapper;

/**
 * MCP HTTP endpoint.
 *
 * <p>Requests are served by Stapler ({@link #doDynamic}), which runs only after every
 * {@link hudson.util.PluginServletFilter} has had a chance to run. This class deliberately does not
 * implement {@link jenkins.util.HttpServletFilter}: that extension is installed at the front of
 * {@code PluginServletFilter} and, if it handles the request, returns before authentication filters
 * registered later (OpenShift Login bearer tokens, Blue Ocean JWT, and anything added after startup)
 * can establish a user. Tool calls would then run as anonymous.
 *
 * <p>The URL is an {@link UnprotectedRootAction} so anonymous callers without {@code Overall/Read} still
 * reach the MCP layer, matching the previous filter-based behavior. Every tool invocation, including
 * programmatic {@link McpServerExtension#getSyncTools()} handlers, restores the caller captured on the
 * request and requires {@code Overall/Read}.
 */
@Restricted(NoExternalUse.class)
@Extension
@Slf4j
public class Endpoint extends CrumbExclusion implements UnprotectedRootAction {

    public static final String MCP_SERVER = "mcp-server";

    public static final String SSE_ENDPOINT = "/sse";

    public static final String MCP_SERVER_SSE = MCP_SERVER + SSE_ENDPOINT;
    public static final String STREAMABLE_ENDPOINT = "/mcp";

    public static final String MCP_SERVER_STREAMABLE = MCP_SERVER + STREAMABLE_ENDPOINT;

    public static final String STATELESS_ENDPOINT = "/stateless";

    public static final String MCP_SERVER_STATELESS = MCP_SERVER + STATELESS_ENDPOINT;

    /**
     * The endpoint path for handling client messages
     */
    private static final String MESSAGE_ENDPOINT = "/message";

    public static final String MCP_SERVER_MESSAGE = MCP_SERVER + MESSAGE_ENDPOINT;

    /**
     * The endpoint path for health checks
     */
    public static final String HEALTH_ENDPOINT = "/health";

    public static final String MCP_SERVER_HEALTH = MCP_SERVER + HEALTH_ENDPOINT;

    /**
     * The endpoint path for metrics
     */
    public static final String METRICS_ENDPOINT = "/metrics";

    public static final String MCP_SERVER_METRICS = MCP_SERVER + METRICS_ENDPOINT;
    public static final String AUTHENTICATION = Endpoint.class.getName() + ".authentication";
    public static final String HTTP_SERVLET_REQUEST = Endpoint.class.getName() + ".httpServletRequest";

    private static final String MCP_CONTEXT_KEY = Endpoint.class.getName() + ".mcpContext";

    /**
     * The interval in seconds for sending keep-alive messages to the client.
     * Default is 30 seconds, can be overridden by setting the system property.
     * Set to 0 to disable keep-alive messages.
     * It's not static final on purpose to allow dynamic configuration via script console.
     */
    private static int keepAliveInterval =
            SystemProperties.getInteger(Endpoint.class.getName() + ".keepAliveInterval", 30);

    /**
     * How often, in seconds, idle streamable HTTP sessions are dropped. A session with no open stream that
     * has gone this long without a request is closed: that is a client that went away without sending
     * DELETE. Default is 1800 (30 minutes), same as the SDK. Set to 0 to keep sessions forever, which
     * is how the plugin used to run out of file descriptors.
     * It's not static final on purpose to allow dynamic configuration via script console.
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static int SESSION_SWEEP_INTERVAL =
            SystemProperties.getInteger(Endpoint.class.getName() + ".sessionSweepInterval", 1800);

    /**
     * Whether to require the Origin header in requests. Default is false, can be overridden by setting the system
     * property {@code io.jenkins.plugins.mcp.server.Endpoint.requireOriginHeader=true}.
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static boolean REQUIRE_ORIGIN_HEADER =
            SystemProperties.getBoolean(Endpoint.class.getName() + ".requireOriginHeader", false);

    /**
     *
     * Whether to require the Origin header to match the Jenkins root URL. Default is true, can be overridden by
     * setting the system property {@code io.jenkins.plugins.mcp.server.Endpoint.requireOriginMatch=false}.
     * The header will be validated only if present.
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static boolean REQUIRE_ORIGIN_MATCH =
            SystemProperties.getBoolean(Endpoint.class.getName() + ".requireOriginMatch", true);

    /**
     * Whether to disable the stateless MCP endpoint. Default is false (enabled).
     * The stateless endpoint is available at /mcp-server/stateless
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static boolean DISABLE_MCP_STATELESS =
            SystemProperties.getBoolean(Endpoint.class.getName() + ".disableMcpStateless", false);

    /**
     * Whether to disable the SSE MCP endpoint. Default is false (enabled).
     * The SSE endpoint is available at /mcp-server/sse
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static boolean DISABLE_MCP_SSE =
            SystemProperties.getBoolean(Endpoint.class.getName() + ".disableMcpSse", false);

    /**
     * Whether to disable the streamable HTTP MCP endpoint. Default is false (enabled).
     * The streamable endpoint is available at /mcp-server/mcp
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static boolean DISABLE_MCP_STREAMABLE =
            SystemProperties.getBoolean(Endpoint.class.getName() + ".disableMcpStreamable", false);

    /**
     * Forces read-only mode on: MCP clients only see and can only call tools whose {@code readOnlyHint}
     * is {@code true}. Default is false, in which case the "Read-only mode" setting of the MCP server
     * configuration decides. Set {@code io.jenkins.plugins.mcp.server.Endpoint.readOnly=true} to lock
     * read-only mode on regardless of that setting. See {@link McpServerConfiguration#isReadOnlyModeEnabled()}.
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static boolean READ_ONLY = SystemProperties.getBoolean(Endpoint.class.getName() + ".readOnly", false);

    // Versions that start with initialize
    private static final Set<String> LEGACY_PROTOCOL_VERSIONS = Set.of(
            ProtocolVersions.MCP_2024_11_05,
            ProtocolVersions.MCP_2025_03_26,
            ProtocolVersions.MCP_2025_06_18,
            ProtocolVersions.MCP_2025_11_25);

    /**
     * Maximum time in seconds to wait for an SSE message to be processed before
     * releasing the Jetty handler thread. The MCP Java SDK's
     * {@code HttpServletSseServerTransportProvider.doPost()} calls {@code Mono.block()}
     * without a timeout, which can permanently leak Jetty threads if the reactive
     * publisher never completes (e.g., due to unclean SSE client disconnects).
     * Set to 0 to disable the timeout (not recommended).
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static int SSE_MESSAGE_TIMEOUT_SECONDS =
            SystemProperties.getInteger(Endpoint.class.getName() + ".sseMessageTimeoutSeconds", 30);

    /**
     * Maximum number of threads dedicated to processing SSE messages. This bounds the
     * impact of hung {@code Mono.block()} calls to this pool rather than the Jetty
     * thread pool. Values below 1 are treated as 1, so the pool always has a worker.
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static int SSE_MESSAGE_MAX_THREADS =
            SystemProperties.getInteger(Endpoint.class.getName() + ".sseMessageMaxThreads", 50);

    /**
     * Whether anonymous MCP POSTs (no {@code Authorization} header) may skip the CSRF crumb.
     * Default is {@code false}. Requests that send {@code Authorization} stay exempt, because a
     * cross-site page cannot set that header. Set
     * {@code io.jenkins.plugins.mcp.server.Endpoint.allowUnauthenticatedMcp=true} only when anonymous
     * agents must call MCP without a crumb. That weakens CSRF protection: the Origin check allows a
     * missing {@code Origin}, and does nothing when the Jenkins root URL is unset.
     * {@code mvn hpi:run} sets the property so a local controller can be called without a crumb.
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static boolean ALLOW_UNAUTHENTICATED_MCP =
            SystemProperties.getBoolean(Endpoint.class.getName() + ".allowUnauthenticatedMcp", false);

    /**
     * Optional custom MCP server name returned in {@code serverInfo}.
     * Can be set via {@code io.jenkins.plugins.mcp.server.Endpoint.serverName} or updated before the first
     * MCP request initializes the transports. When unset or blank, falls back to the plugin display name.
     */
    @SuppressFBWarnings(value = "MS_SHOULD_BE_FINAL", justification = "Accessible via System Groovy Scripts")
    public static String SERVER_NAME = SystemProperties.getString(Endpoint.class.getName() + ".serverName");

    /**
     * JSON object mapper for serialization/deserialization
     */
    private final JsonMapper objectMapper = new JsonMapper();

    private ToolAccessPolicy toolAccessPolicy =
            new ToolAccessPolicy(Map.of(), Set.of(), McpServerConfiguration::isReadOnlyModeEnabled);

    /**
     * Package hosting the built-in tool extensions shipped with this plugin.
     */
    private static final String BUILTIN_EXTENSION_PACKAGE = "io.jenkins.plugins.mcp.server.extensions";

    private final ExecutorService sseMessageExecutor = createSseMessageExecutor();

    /**
     * Creates the pool that runs SSE message handlers. The cap is the pool size in both directions: with
     * an unbounded queue a smaller core size would hand every extra task to the queue instead of growing,
     * so the cap would never be reached, and a cap below the core size makes the constructor throw.
     * Threads still die after 60s idle, so a large cap costs nothing until it is needed.
     * Package-private for {@code SseMessageExecutorTest}.
     */
    static ExecutorService createSseMessageExecutor() {
        // No worker at all would queue every message forever instead of failing it.
        int poolSize = Math.max(1, SSE_MESSAGE_MAX_THREADS);
        AtomicInteger threadCount = new AtomicInteger(0);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "mcp-sse-handler-" + threadCount.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor executor =
                new ThreadPoolExecutor(poolSize, poolSize, 60L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), factory);
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

    HttpServletSseServerTransportProvider httpServletSseServerTransportProvider;
    SseSessions sseSessions;
    HttpServletStreamableServerTransportProvider httpServletStreamableServerTransportProvider;
    HttpServletStatelessServerTransport httpServletStatelessServerTransport;
    // Kept so a read-only mode switch can send notifications/tools/list_changed to their sessions.
    private volatile McpSyncServer sseServer;
    private volatile McpSyncServer streamableServer;
    // 2026-07-28 transports, one per endpoint that serves both eras
    HttpServletMcpTransport modernStreamableTransport;
    HttpServletMcpTransport modernStatelessTransport;

    /**
     * Set once {@link #init()} has finished publishing the transports. Volatile so later requests can
     * skip the monitor (double-checked locking) without an unsynchronized read of a plain flag.
     */
    private volatile boolean initialized = false;

    /** Stops the SSE keep-alive threads when Jenkins shuts down. */
    @Terminator
    @Restricted(NoExternalUse.class)
    public void stopSseKeepAlive() {
        if (sseSessions != null) {
            sseSessions.stopKeepAlive();
        }
    }

    public static String getRequestedResourcePath(HttpServletRequest httpServletRequest) {
        return httpServletRequest
                .getRequestURI()
                .substring(httpServletRequest.getContextPath().length());
    }

    static String resolveServerName(String defaultName) {
        String configured = SERVER_NAME;
        if (StringUtils.isBlank(configured)) {
            configured = SystemProperties.getString(Endpoint.class.getName() + ".serverName");
        }
        return StringUtils.isNotBlank(configured) ? configured.trim() : defaultName;
    }

    /**
     * Exempts MCP POSTs from CSRF crumbs without serving them.
     *
     * <p>{@link hudson.security.csrf.CrumbFilter} runs before {@link hudson.util.PluginServletFilter}.
     * Returning {@code true} without calling {@code chain.doFilter} would swallow the request there, so
     * authentication filters registered later would never see it. Continuing the chain lets those filters
     * run; Stapler then dispatches to {@link #doDynamic}.
     *
     * <p>The path comes from {@link HttpServletRequest#getPathInfo()}. For POST requests {@code CrumbFilter}
     * wraps the request so that value is the canonical path (SECURITY-1774). A raw URI such as
     * {@code /mcp-server/mcp/../../script} is therefore seen as {@code /script} and keeps its crumb check.
     */
    @Override
    public boolean process(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!isCrumbExcludedRequest(request)) {
            return false;
        }
        chain.doFilter(request, response);
        return true;
    }

    /**
     * MCP POSTs that may skip the crumb: canonical paths under {@code /mcp-server/} that carry an
     * {@code Authorization} header, or any such path when {@link #ALLOW_UNAUTHENTICATED_MCP} is set.
     * GET requests are not subject to the crumb filter.
     */
    private boolean isCrumbExcludedRequest(HttpServletRequest request) {
        if (!request.getMethod().equalsIgnoreCase("POST")) {
            return false;
        }
        if (request.getHeader("Authorization") == null && !ALLOW_UNAUTHENTICATED_MCP) {
            return false;
        }
        String pathInfo = request.getPathInfo();
        return pathInfo != null && pathInfo.startsWith("/" + MCP_SERVER + "/");
    }

    /**
     * Builds the MCP transports once. The unsynchronized read of {@link #initialized} avoids taking the
     * lock on every request; the second check runs while holding the monitor.
     */
    protected void init() throws ServletException {
        if (initialized) {
            return;
        }
        synchronized (this) {
            if (initialized) {
                return;
            }
            PluginWrapper wrapper = Jenkins.get().getPluginManager().whichPlugin(Endpoint.class);
            // should not be null here in production. Only for testing purposes
            String pluginName;
            String pluginVersion;
            if (wrapper == null) {
                pluginName = "Jenkins MCP Server Plugin";
                pluginVersion = "Unknown Version";
            } else {
                pluginName = "Jenkins " + wrapper.getDisplayName();
                pluginVersion = wrapper.getVersion();
            }
            String serverName = resolveServerName(pluginName);

            McpSchema.ServerCapabilities serverCapabilities = McpSchema.ServerCapabilities.builder()
                    .tools(true)
                    .prompts(true)
                    .resources(true, true)
                    .build();
            var extensions = McpServerExtension.all();

            var resolvedTools = resolveTools(extensions.getComponents());
            this.toolAccessPolicy = buildToolAccessPolicy(resolvedTools);

            var prompts = extensions.stream()
                    .map(McpServerExtension::getSyncPrompts)
                    .flatMap(List::stream)
                    .toList();
            var resources = extensions.stream()
                    .map(McpServerExtension::getSyncResources)
                    .flatMap(List::stream)
                    .toList();

            var rootUrl = jenkins.model.JenkinsLocationConfiguration.get().getUrl();
            if (rootUrl == null) {
                rootUrl = "";
            }

            String instructions = McpServerConfiguration.get().instructionsForServer();

            // Initialize session-based transports if SSE or Streamable enabled
            if (!DISABLE_MCP_SSE || !DISABLE_MCP_STREAMABLE) {
                initSessionBased(
                        serverCapabilities,
                        resolvedTools,
                        secureSyncPrompts(prompts),
                        secureSyncResources(resources),
                        rootUrl,
                        serverName,
                        pluginVersion,
                        instructions);
            }

            // The stateless endpoint and the 2026-07-28 server share these specs.
            var statelessTools = convertToStatelessTools(resolvedTools);
            var statelessValidator = new LenientJsonSchemaValidator(
                    new DefaultJsonSchemaValidator(objectMapper),
                    statelessTools.stream()
                            .map(McpStatelessServerFeatures.SyncToolSpecification::tool)
                            .toList());
            var statelessPrompts = convertToStatelessPrompts(prompts);
            var statelessResources = convertToStatelessResources(resources);

            // Initialize stateless transport if enabled
            if (!DISABLE_MCP_STATELESS) {
                initStateless(
                        serverCapabilities,
                        statelessTools,
                        statelessValidator,
                        statelessPrompts,
                        statelessResources,
                        serverName,
                        pluginVersion,
                        instructions);
            }

            var mapper = new JacksonMcpJsonMapper(objectMapper);
            var modernServer = ModernMcpServer.create(
                    mapper,
                    statelessValidator,
                    statelessTools,
                    statelessPrompts,
                    statelessResources,
                    toolAccessPolicy,
                    serverName,
                    pluginVersion,
                    instructions);
            modernStreamableTransport = modernTransport(modernServer, mapper, STREAMABLE_ENDPOINT);
            modernStatelessTransport = modernTransport(modernServer, mapper, STATELESS_ENDPOINT);

            // Publish only after every transport exists. An earlier write would let a concurrent
            // request observe initialized == true and call a transport that is still null.
            initialized = true;
        }
    }

    /**
     * Resolves the set of tools exposed by the server, de-duplicating by tool name.
     *
     * <p>Tools come from two sources: annotation-based {@link Tool @Tool} methods and programmatic
     * {@link McpServerExtension#getSyncTools()} specifications. When several tools share the same name,
     * a single winner is selected:
     *
     * <ul>
     *   <li>If at least one candidate declares {@code @Tool(override = true)}, an override wins and
     *       replaces the others. When several overrides compete, the one from the extension with the
     *       highest {@link hudson.Extension#ordinal() ordinal} wins.
     *   <li>Otherwise the duplicate is treated as accidental: the built-in (or first declared) tool is
     *       kept and the others are skipped with a warning, so a built-in tool is never silently
     *       shadowed.
     * </ul>
     */
    List<ToolCandidate> resolveTools(List<ExtensionComponent<McpServerExtension>> components) {
        List<ToolCandidate> candidates = new ArrayList<>();
        for (var component : components) {
            double ordinal = component.ordinal();
            McpServerExtension extension = component.getInstance();
            boolean builtin = isBuiltinExtension(extension.getClass());

            for (var spec : extension.getSyncTools()) {
                String name = spec.tool().name();
                candidates.add(new ToolCandidate(
                        name,
                        ordinal,
                        false,
                        builtin,
                        extension,
                        null,
                        spec,
                        extension.getClass().getName() + " (programmatic tool '" + name + "')"));
            }

            for (Method method : extension.getClass().getMethods()) {
                Tool tool = method.getAnnotation(Tool.class);
                if (tool == null) {
                    continue;
                }
                candidates.add(new ToolCandidate(
                        McpToolWrapper.toolName(method),
                        ordinal,
                        tool.override(),
                        builtin,
                        extension,
                        method,
                        null,
                        extension.getClass().getName() + "#" + method.getName()));
            }
        }

        Map<String, List<ToolCandidate>> byName = new LinkedHashMap<>();
        for (var candidate : candidates) {
            byName.computeIfAbsent(candidate.name(), k -> new ArrayList<>()).add(candidate);
        }

        List<ToolCandidate> winners = new ArrayList<>(byName.size());
        byName.forEach((name, group) -> winners.add(selectToolWinner(name, group)));
        return winners;
    }

    /**
     * Builds the visibility rules for the resolved tools.
     *
     * <p>Each tool name maps to its {@code @Tool(permissions = ...)}. Programmatic tools have no annotation
     * and map to an empty list, so {@code tools/list} still shows them. Calling one restores the captured
     * caller and requires {@link Jenkins#READ}; see {@link #secureSyncTool}. An unknown permission id
     * fails fast at startup.
     *
     * <p>A tool stays available in read-only mode only when its effective {@code readOnlyHint} is
     * {@code true}; see {@link #isReadOnlyTool}. Only resolution winners are passed in, so an override is
     * judged by its own annotation, not by the tool it replaces.
     */
    private static ToolAccessPolicy buildToolAccessPolicy(List<ToolCandidate> resolvedTools) {
        Map<String, List<Permission>> permissions = new HashMap<>();
        Set<String> readOnlyTools = new HashSet<>();
        for (ToolCandidate candidate : resolvedTools) {
            Tool tool = candidate.method() != null ? candidate.method().getAnnotation(Tool.class) : null;
            permissions.put(candidate.name(), ToolPermissions.resolve(tool != null ? tool.permissions() : null));
            if (isReadOnlyTool(candidate)) {
                readOnlyTools.add(candidate.name());
            }
        }
        log.info(
                "MCP read-only mode is {}: {} read-only tools stay available, {} other tools are hidden while it is on",
                McpServerConfiguration.isReadOnlyModeEnabled() ? "on" : "off",
                readOnlyTools.size(),
                resolvedTools.size() - readOnlyTools.size());
        return new ToolAccessPolicy(permissions, readOnlyTools, McpServerConfiguration::isReadOnlyModeEnabled);
    }

    /**
     * Whether a tool declares that it does not change Jenkins. For a {@code @Tool} method that is
     * {@code annotations = @Tool.Annotations(readOnlyHint = true)}; for a programmatic tool, a
     * {@code readOnlyHint} of {@code true} in its {@link McpSchema.ToolAnnotations}. A tool without that
     * hint, or without a tool definition at all, is treated as one that changes Jenkins.
     */
    static boolean isReadOnlyTool(ToolCandidate candidate) {
        if (candidate.method() != null) {
            Tool tool = candidate.method().getAnnotation(Tool.class);
            return tool != null && tool.annotations().readOnlyHint();
        }
        if (candidate.spec() == null || candidate.spec().tool() == null) {
            return false;
        }
        McpSchema.ToolAnnotations annotations = candidate.spec().tool().annotations();
        return annotations != null && Boolean.TRUE.equals(annotations.readOnlyHint());
    }

    /**
     * The result of a call refused because read-only mode is on. The refusal goes through the same
     * {@link Jenkins#READ} check as a tool call, so a caller who may not use the server gets the usual
     * access-denied result and does not learn that read-only mode is on.
     */
    private static McpSchema.CallToolResult readOnlyModeRefusal(
            @CheckForNull McpTransportContext context, String toolName) {
        return McpToolWrapper.callWithCapturedAuth(
                context,
                () -> McpSchema.CallToolResult.builder()
                        .isError(true)
                        .addTextContent(
                                "Tool '" + toolName + "' is not available: the Jenkins MCP server is in read-only mode")
                        .build());
    }

    /**
     * Refuses calls to a tool that is not read-only while read-only mode is on. {@code tools/list} hides
     * such tools already, this also stops clients that call a tool by name. Read-only tools are returned
     * unchanged. The {@link McpSchema.Tool} is kept as is, because {@link LenientJsonSchemaValidator}
     * finds input schemas by identity.
     */
    McpServerFeatures.SyncToolSpecification guardReadOnly(McpServerFeatures.SyncToolSpecification spec) {
        String name = spec.tool().name();
        if (toolAccessPolicy.isReadOnlyTool(name)) {
            return spec;
        }
        ToolAccessPolicy policy = toolAccessPolicy;
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(spec.tool())
                .callHandler((exchange, request) -> policy.isBlockedByReadOnlyMode(name)
                        ? readOnlyModeRefusal(exchange == null ? null : exchange.transportContext(), name)
                        : spec.callHandler().apply(exchange, request))
                .build();
    }

    /** Same as {@link #guardReadOnly(McpServerFeatures.SyncToolSpecification)}, for stateless tools. */
    McpStatelessServerFeatures.SyncToolSpecification guardReadOnly(
            McpStatelessServerFeatures.SyncToolSpecification spec) {
        String name = spec.tool().name();
        if (toolAccessPolicy.isReadOnlyTool(name)) {
            return spec;
        }
        ToolAccessPolicy policy = toolAccessPolicy;
        return McpStatelessServerFeatures.SyncToolSpecification.builder()
                .tool(spec.tool())
                .callHandler((context, request) -> policy.isBlockedByReadOnlyMode(name)
                        ? readOnlyModeRefusal(context, name)
                        : spec.callHandler().apply(context, request))
                .build();
    }

    /**
     * Tells the connected SSE and Streamable HTTP sessions that the tool list changed, so clients that
     * honor {@code listChanged} list the tools again. Called when read-only mode is switched; 2026-07-28
     * clients need no notice, since their tool list is never cached. Does nothing before the first MCP
     * request has built the servers. Sends asynchronously, so saving the configuration never waits on a
     * slow or gone client.
     */
    static void notifyToolsListChanged() {
        ExtensionList<Endpoint> endpoints;
        try {
            endpoints = ExtensionList.lookup(Endpoint.class);
        } catch (RuntimeException e) {
            log.debug("Cannot look up the MCP endpoint to send notifications/tools/list_changed", e);
            return;
        }
        for (Endpoint endpoint : endpoints) {
            endpoint.notifySessionsToolsListChanged();
        }
    }

    private void notifySessionsToolsListChanged() {
        for (McpSyncServer server : new McpSyncServer[] {sseServer, streamableServer}) {
            if (server != null) {
                server.getAsyncServer()
                        .notifyToolsListChanged()
                        .subscribe(
                                null,
                                e -> log.debug("Failed to send notifications/tools/list_changed to MCP clients", e));
            }
        }
    }

    private ToolCandidate selectToolWinner(String name, List<ToolCandidate> candidates) {
        if (candidates.size() == 1) {
            return candidates.get(0);
        }

        List<ToolCandidate> overrides =
                candidates.stream().filter(ToolCandidate::override).toList();

        if (!overrides.isEmpty()) {
            ToolCandidate winner = overrides.stream()
                    .max(Comparator.comparingDouble(ToolCandidate::ordinal))
                    .orElseThrow();
            if (overrides.size() > 1) {
                log.warn(
                        "Multiple tools declare override=true for name '{}'; using {} (ordinal {}), ignoring: {}",
                        name,
                        winner.description(),
                        winner.ordinal(),
                        describeOthers(overrides, winner));
            }
            log.info(
                    "Tool name '{}' overridden by {}, replacing: {}",
                    name,
                    winner.description(),
                    describeOthers(candidates, winner));
            return winner;
        }

        // No explicit override: accidental name collision. Keep the built-in tool if present so it is
        // never silently shadowed; otherwise keep the first declared tool deterministically.
        ToolCandidate winner =
                candidates.stream().filter(ToolCandidate::builtin).findFirst().orElseGet(() -> candidates.get(0));
        log.warn(
                "Duplicate tool name '{}' without override; keeping {}, skipping: {}. "
                        + "Annotate the replacement with @Tool(override=true) to override it intentionally.",
                name,
                winner.description(),
                describeOthers(candidates, winner));
        return winner;
    }

    private static String describeOthers(List<ToolCandidate> all, ToolCandidate winner) {
        return all.stream()
                .filter(c -> c != winner)
                .map(ToolCandidate::description)
                .collect(Collectors.joining(", "));
    }

    /**
     * Returns {@code true} when the given extension class provides a built-in tool, i.e. it ships with
     * this plugin. Built-in tools are never silently replaced by a same-named tool from another plugin
     * unless that tool explicitly opts in with {@code @Tool(override = true)}.
     */
    private static boolean isBuiltinExtension(Class<?> extensionClass) {
        // Built-in tool extensions all live in this package; this also works in the test harness where
        // the plugin ownership below cannot be resolved.
        if (extensionClass.getName().startsWith(BUILTIN_EXTENSION_PACKAGE + ".")) {
            return true;
        }
        try {
            var pluginManager = Jenkins.get().getPluginManager();
            PluginWrapper endpointPlugin = pluginManager.whichPlugin(Endpoint.class);
            PluginWrapper extensionPlugin = pluginManager.whichPlugin(extensionClass);
            if (endpointPlugin != null && extensionPlugin != null) {
                return endpointPlugin.getShortName().equals(extensionPlugin.getShortName());
            }
        } catch (RuntimeException e) {
            log.debug("Unable to determine the owning plugin of {}", extensionClass.getName(), e);
        }
        return false;
    }

    /**
     * A single tool candidate during resolution. Exactly one of {@code method} (annotation-based tool)
     * or {@code spec} (programmatic tool) is non-null. The {@link McpToolWrapper} (which generates a
     * JSON schema in its constructor) is built lazily so losing candidates do not pay for it.
     */
    record ToolCandidate(
            String name,
            double ordinal,
            boolean override,
            boolean builtin,
            McpServerExtension extension,
            Method method,
            McpServerFeatures.SyncToolSpecification spec,
            String description) {
        McpToolWrapper newWrapper(JsonMapper objectMapper) {
            return new McpToolWrapper(objectMapper, extension, method);
        }
    }

    private void initSessionBased(
            McpSchema.ServerCapabilities serverCapabilities,
            List<ToolCandidate> resolvedTools,
            List<McpServerFeatures.SyncPromptSpecification> prompts,
            List<McpServerFeatures.SyncResourceSpecification> resources,
            String rootUrl,
            String pluginName,
            String pluginVersion,
            String instructions) {

        List<McpServerFeatures.SyncToolSpecification> allTools = resolvedTools.stream()
                .map(candidate -> candidate.method() != null
                        ? candidate.newWrapper(objectMapper).asSyncToolSpecification()
                        : secureSyncTool(candidate.spec()))
                .map(this::guardReadOnly)
                .toList();
        var sessionValidator = new LenientJsonSchemaValidator(
                new DefaultJsonSchemaValidator(objectMapper),
                allTools.stream()
                        .map(McpServerFeatures.SyncToolSpecification::tool)
                        .toList());

        httpServletSseServerTransportProvider = HttpServletSseServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(objectMapper))
                .baseUrl(rootUrl)
                .sseEndpoint(SSE_ENDPOINT)
                .messageEndpoint("/" + MCP_SERVER_MESSAGE)
                .contextExtractor(createExtractor())
                // SseSessions pings these sessions, see there
                .build();

        sseSessions = new SseSessions(httpServletSseServerTransportProvider);
        if (keepAliveInterval > 0) {
            Duration interval = Duration.ofSeconds(keepAliveInterval);
            sseSessions.startKeepAlive(interval, interval);
        }

        sseServer = io.modelcontextprotocol.server.McpServer.sync(
                        new PermissionFilteringServerTransportProvider(sseSessions, toolAccessPolicy))
                .serverInfo(pluginName, pluginVersion)
                .instructions(instructions)
                .jsonMapper(new JacksonMcpJsonMapper(objectMapper))
                .jsonSchemaValidator(sessionValidator)
                .capabilities(serverCapabilities)
                .tools(allTools)
                .prompts(prompts)
                .resources(resources)
                .build();

        httpServletStreamableServerTransportProvider = HttpServletStreamableServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(objectMapper))
                .mcpEndpoint(STREAMABLE_ENDPOINT)
                .contextExtractor(createExtractor())
                .keepAliveInterval(keepAliveInterval > 0 ? Duration.ofSeconds(keepAliveInterval) : null)
                .sessionSweepInterval(SESSION_SWEEP_INTERVAL > 0 ? Duration.ofSeconds(SESSION_SWEEP_INTERVAL) : null)
                .build();

        streamableServer = io.modelcontextprotocol.server.McpServer.sync(httpServletStreamableServerTransportProvider)
                .serverInfo(pluginName, pluginVersion)
                .instructions(instructions)
                .jsonMapper(new JacksonMcpJsonMapper(objectMapper))
                .jsonSchemaValidator(sessionValidator)
                .capabilities(serverCapabilities)
                .tools(allTools)
                .prompts(prompts)
                .resources(resources)
                .build();

        log.info(
                "MCP Server initialized with {} tools, keep-alive interval: {} seconds, idle session sweep: {} seconds",
                allTools.size(),
                keepAliveInterval,
                SESSION_SWEEP_INTERVAL);
    }

    private HttpServletMcpTransport modernTransport(
            io.modelcontextprotocol.modern.server.McpServer server, JacksonMcpJsonMapper mapper, String endpoint) {
        return HttpServletMcpTransport.builder(server)
                .jsonMapper(mapper)
                .endpoint(endpoint)
                .contextExtractor(createExtractor())
                // handleMessage already checks the Origin. The SDK default allows no origin at all.
                .httpHeaderValidator(ServerHttpHeaderValidator.NOOP)
                .keepAliveInterval(keepAliveInterval > 0 ? Duration.ofSeconds(keepAliveInterval) : null)
                .build();
    }

    private void initStateless(
            McpSchema.ServerCapabilities serverCapabilities,
            List<McpStatelessServerFeatures.SyncToolSpecification> statelessTools,
            LenientJsonSchemaValidator statelessValidator,
            Map<String, McpStatelessServerFeatures.SyncPromptSpecification> statelessPrompts,
            Map<String, McpStatelessServerFeatures.SyncResourceSpecification> statelessResources,
            String pluginName,
            String pluginVersion,
            String instructions) {

        httpServletStatelessServerTransport = HttpServletStatelessServerTransport.builder()
                .jsonMapper(new JacksonMcpJsonMapper(objectMapper))
                .messageEndpoint(STATELESS_ENDPOINT)
                .contextExtractor(createExtractor())
                .build();

        McpServer.sync(new PermissionFilteringStatelessTransport(httpServletStatelessServerTransport, toolAccessPolicy))
                .serverInfo(pluginName, pluginVersion)
                .instructions(instructions)
                .jsonMapper(new JacksonMcpJsonMapper(objectMapper))
                .jsonSchemaValidator(statelessValidator)
                .capabilities(serverCapabilities)
                .tools(statelessTools)
                .prompts(statelessPrompts)
                .resources(statelessResources)
                .build();
    }

    private List<McpStatelessServerFeatures.SyncToolSpecification> convertToStatelessTools(
            List<ToolCandidate> resolvedTools) {
        return resolvedTools.stream()
                .map(candidate -> candidate.method() != null
                        ? candidate.newWrapper(objectMapper).asStatelessSyncToolSpecification()
                        : convertToolToStateless(candidate.spec()))
                .map(this::guardReadOnly)
                .toList();
    }

    private McpStatelessServerFeatures.SyncToolSpecification convertToolToStateless(
            McpServerFeatures.SyncToolSpecification sessionTool) {
        return secureStatelessTool(sessionTool);
    }

    /**
     * Session-scoped programmatic tools skip {@link McpToolWrapper}, which is where annotation-backed
     * tools restore the captured caller and require {@link Jenkins#READ}. SSE handling runs on another
     * thread, so a handler that reads {@code Jenkins.getAuthentication2()} would otherwise see anonymous.
     */
    static McpServerFeatures.SyncToolSpecification secureSyncTool(McpServerFeatures.SyncToolSpecification spec) {
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(spec.tool())
                .callHandler((exchange, request) -> McpToolWrapper.callWithCapturedAuth(
                        exchange == null ? null : exchange.transportContext(),
                        () -> spec.callHandler()
                                .apply(
                                        exchange,
                                        LenientJsonSchemaValidator.coerceArguments(
                                                spec.tool().inputSchema(), request))))
                .build();
    }

    /**
     * Stateless programmatic tools receive the captured caller on the transport context. The original
     * handler is still invoked with a null exchange, which is the contract {@code getSyncTools()}
     * implementations already have on this transport.
     */
    static McpStatelessServerFeatures.SyncToolSpecification secureStatelessTool(
            McpServerFeatures.SyncToolSpecification sessionTool) {
        return McpStatelessServerFeatures.SyncToolSpecification.builder()
                .tool(sessionTool.tool())
                .callHandler((context, request) -> McpToolWrapper.callWithCapturedAuth(
                        context,
                        () -> sessionTool
                                .callHandler()
                                .apply(
                                        null,
                                        LenientJsonSchemaValidator.coerceArguments(
                                                sessionTool.tool().inputSchema(), request))))
                .build();
    }

    private Map<String, McpStatelessServerFeatures.SyncPromptSpecification> convertToStatelessPrompts(
            List<McpServerFeatures.SyncPromptSpecification> sessionPrompts) {
        Map<String, McpStatelessServerFeatures.SyncPromptSpecification> result = new HashMap<>();
        for (var prompt : sessionPrompts) {
            result.put(
                    prompt.prompt().name(),
                    new McpStatelessServerFeatures.SyncPromptSpecification(
                            prompt.prompt(),
                            (context, request) -> callAsCaller(
                                    context, () -> prompt.promptHandler().apply(null, request))));
        }
        return result;
    }

    private Map<String, McpStatelessServerFeatures.SyncResourceSpecification> convertToStatelessResources(
            List<McpServerFeatures.SyncResourceSpecification> sessionResources) {
        Map<String, McpStatelessServerFeatures.SyncResourceSpecification> result = new HashMap<>();
        for (var resource : sessionResources) {
            result.put(
                    resource.resource().uri(),
                    new McpStatelessServerFeatures.SyncResourceSpecification(
                            resource.resource(),
                            (context, request) -> callAsCaller(
                                    context, () -> resource.readHandler().apply(null, request))));
        }
        return result;
    }

    /**
     * Session-based transports (SSE and legacy {@code /mcp}) hand prompt handlers an exchange whose
     * transport context carries the caller, but SSE runs them on another thread. Restore the caller
     * there too; see {@link #callAsCaller}.
     */
    static List<McpServerFeatures.SyncPromptSpecification> secureSyncPrompts(
            List<McpServerFeatures.SyncPromptSpecification> prompts) {
        return prompts.stream()
                .map(prompt -> new McpServerFeatures.SyncPromptSpecification(
                        prompt.prompt(),
                        (exchange, request) -> callAsCaller(
                                exchange == null ? null : exchange.transportContext(),
                                () -> prompt.promptHandler().apply(exchange, request))))
                .toList();
    }

    /** Resource counterpart of {@link #secureSyncPrompts}. */
    static List<McpServerFeatures.SyncResourceSpecification> secureSyncResources(
            List<McpServerFeatures.SyncResourceSpecification> resources) {
        return resources.stream()
                .map(resource -> new McpServerFeatures.SyncResourceSpecification(
                        resource.resource(),
                        (exchange, request) -> callAsCaller(
                                exchange == null ? null : exchange.transportContext(),
                                () -> resource.readHandler().apply(exchange, request))))
                .toList();
    }

    /**
     * Runs a prompt or resource handler as the caller captured on the transport context and requires
     * {@link Jenkins#READ}, as tools do. Handlers can run off the request thread, so without this
     * {@code Jenkins.getAuthentication2()} is anonymous inside them. Any further permission stays the
     * handler's decision. An {@link AccessDeniedException}, from the check or from the handler, becomes
     * an {@link McpError} carrying its message instead of a generic internal error.
     */
    static <T> T callAsCaller(McpTransportContext context, Supplier<T> action) {
        Authentication caller = ToolPermissions.authenticationOf(context);
        try (ACLContext ignored = caller == null ? null : ACL.as2(caller)) {
            Jenkins.get().checkPermission(Jenkins.READ);
            return action.get();
        } catch (RuntimeException e) {
            if (!(e instanceof AccessDeniedException)
                    && !(ExceptionUtils.getRootCause(e) instanceof AccessDeniedException)) {
                throw e;
            }
            String message = ExceptionUtils.getRootCauseMessage(e);
            log.debug("Prompt or resource access denied: {}", message);
            throw McpError.builder(McpSchema.ErrorCodes.INVALID_REQUEST)
                    .message(message.isEmpty() ? "Access denied" : message)
                    .build();
        }
    }

    /**
     * Stapler entry point for {@code /mcp-server/**}. Invoked only after the servlet filter chain,
     * including every {@link hudson.util.PluginServletFilter}, has completed.
     *
     * <p>{@code @RequirePOST} cannot be used: MCP clients are not browsers, and the SSE and streamable
     * endpoints must accept GET. POST requests are exempted from crumbs by {@link #process}. Each tool
     * and the metrics endpoint check permissions themselves.
     */
    public void doDynamic(StaplerRequest2 req, StaplerResponse2 rsp) // lgtm[jenkins/csrf]
            throws IOException, ServletException {
        if (!dispatch(req, rsp)) {
            rsp.sendError(HttpServletResponse.SC_NOT_FOUND);
        }
    }

    private boolean dispatch(HttpServletRequest req, HttpServletResponse resp) throws IOException, ServletException {
        // Fast path after startup is the volatile read inside init(); the lock is taken only once.
        init();

        String requestedResource = getRequestedResourcePath(req);

        // Health is HealthEndpoint, an UnprotectedRootAction at /mcp-health.
        // Metrics checks Overall/Read itself.
        if (isMetricsRequest(req)) {
            handleMetrics(req, resp);
            return true;
        }

        if (isStatelessRequest(req)) {
            if (DISABLE_MCP_STATELESS) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND, "Stateless endpoint is disabled");
                return true;
            }
            if (isBrowserRequest(req)) {
                serveBrowserPage(resp);
            } else if (isModernRequest(req)) {
                handleMessage(req, resp, modernStatelessTransport);
            } else {
                handleStatelessMessage(req, resp);
            }
            return true;
        }

        if (isSseMessageRequest(requestedResource) && req.getMethod().equalsIgnoreCase("POST")) {
            if (DISABLE_MCP_SSE) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND, "SSE endpoint is disabled");
                return true;
            }
            handleMessage(req, resp, httpServletSseServerTransportProvider);
            return true;
        }

        if (isSseEndpointPost(req, requestedResource)) {
            resp.sendError(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
            return true;
        }

        if (isSSERequest(req)) {
            if (DISABLE_MCP_SSE) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND, "SSE endpoint is disabled");
                return true;
            }
            handleSSE(req, resp);
            return true;
        }

        if (isStreamableRequest(req)) {
            if (DISABLE_MCP_STREAMABLE) {
                resp.sendError(HttpServletResponse.SC_NOT_FOUND, "Streamable endpoint is disabled");
                return true;
            }
            if (isBrowserRequest(req)) {
                serveBrowserPage(resp);
                return true;
            }
            McpConnectionMetrics.recordStreamableRequest();
            if (isModernRequest(req)) {
                handleMessage(req, resp, modernStreamableTransport);
            } else if (req.getMethod().equalsIgnoreCase("POST")) {
                // POST responses carry tools/list as SSE frames. Filter them with the user established
                // by the filters that ran before Stapler.
                handleMessage(
                        req,
                        new ToolListFilteringHttpServletResponse(
                                resp, Jenkins.getAuthentication2(), toolAccessPolicy, objectMapper),
                        httpServletStreamableServerTransportProvider);
            } else {
                handleMessage(req, resp, httpServletStreamableServerTransportProvider);
            }
            return true;
        }

        return false;
    }

    // shortcut: we pick the era here until java-sdk #1203 (planned for 2.3.0) can serve both eras on
    // one endpoint; switch to the SDK's routing then.
    /**
     * A 2026-07-28 client sends every request as a POST with an MCP-Protocol-Version header. Older
     * clients either leave the header out (initialize), send it empty, or send a legacy version. Any
     * other version goes to the modern transport, which only knows 2026-07-28 and says so.
     */
    static boolean isModernRequest(HttpServletRequest request) {
        if (!request.getMethod().equalsIgnoreCase("POST")) {
            return false;
        }
        String version = request.getHeader(HttpHeaders.PROTOCOL_VERSION);
        if (version == null || version.isBlank()) {
            return false;
        }
        // A proxy may join a repeated header into "a, b". The first value is what the client sent.
        return !LEGACY_PROTOCOL_VERSIONS.contains(version.split(",", 2)[0].trim());
    }

    private static boolean isSseMessageRequest(String requestedResource) {
        return requestedResource.startsWith("/" + MCP_SERVER_MESSAGE);
    }

    private static boolean isSseEndpointPost(HttpServletRequest request, String requestedResource) {
        return requestedResource.startsWith("/" + MCP_SERVER_SSE)
                && request.getMethod().equalsIgnoreCase("POST");
    }

    private void serveBrowserPage(HttpServletResponse resp) throws IOException {
        resp.setStatus(HttpServletResponse.SC_BAD_REQUEST);
        resp.setContentType("text/html;charset=UTF-8");
        resp.getWriter()
                .write(
                        "<html><head><title>Model Context Protocol Endpoint</title></head>"
                                + "<body><h2>This endpoint is designed for an AI agent using the Model Context Protocol.</h2></body></html>");
        resp.getWriter().flush();
    }

    private boolean isBrowserRequest(HttpServletRequest req) {
        if (req.getMethod().equalsIgnoreCase("GET")) {
            String acceptHeader = req.getHeader("Accept");
            return acceptHeader != null && acceptHeader.contains("text/html");
        } else {
            return false;
        }
    }

    private static McpTransportContextExtractor<HttpServletRequest> createExtractor() {
        return (httpServletRequest) -> (McpTransportContext) httpServletRequest.getAttribute(MCP_CONTEXT_KEY);
    }

    private boolean validOriginHeader(HttpServletRequest request, HttpServletResponse response) {
        String originHeaderValue = request.getHeader("Origin");
        if (REQUIRE_ORIGIN_HEADER && StringUtils.isEmpty(originHeaderValue)) {
            try {
                response.sendError(HttpServletResponse.SC_FORBIDDEN, "Missing Origin header");
                return false;
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
        if (REQUIRE_ORIGIN_MATCH && !StringUtils.isEmpty(originHeaderValue)) {
            var jenkinsRootUrl =
                    jenkins.model.JenkinsLocationConfiguration.get().getUrl();
            if (StringUtils.isEmpty(jenkinsRootUrl)) {
                // If Jenkins root URL is not configured, we cannot validate the Origin header
                return true;
            }

            String o = getRootUrlFromRequest(request);
            String removeSuffix1 = "/";
            if (o.endsWith(removeSuffix1)) {
                o = o.substring(0, o.length() - removeSuffix1.length());
            }
            String removeSuffix2 = request.getContextPath();
            if (o.endsWith(removeSuffix2)) {
                o = o.substring(0, o.length() - removeSuffix2.length());
            }
            final String expectedOrigin = o;

            if (!originHeaderValue.equals(expectedOrigin)) {
                log.debug("Rejecting origin: {}; expected was from request: {}", originHeaderValue, expectedOrigin);
                try {

                    response.sendError(
                            HttpServletResponse.SC_FORBIDDEN,
                            "Unexpected request origin (check your reverse proxy settings)");
                    return false;
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            }
        }
        return true;
    }

    /**
     * Horrible copy/paste from {@link Jenkins} but this method in Jenkins is so dependent of Stapler#currentRequest
     * that it's not possible to call it from here.
     */
    private @NonNull String getRootUrlFromRequest(HttpServletRequest req) {

        StringBuilder buf = new StringBuilder();
        String scheme = getXForwardedHeader(req, "X-Forwarded-Proto", req.getScheme());
        buf.append(scheme).append("://");
        String host = getXForwardedHeader(req, "X-Forwarded-Host", req.getServerName());
        int index = host.lastIndexOf(':');
        int port = req.getServerPort();
        if (index == -1) {
            // Almost everyone else except Nginx put the host and port in separate headers
            buf.append(host);
        } else {
            if (host.startsWith("[") && host.endsWith("]")) {
                // support IPv6 address
                buf.append(host);
            } else {
                // Nginx uses the same spec as for the Host header, i.e. hostname:port
                buf.append(host, 0, index);
                if (index + 1 < host.length()) {
                    try {
                        port = Integer.parseInt(host.substring(index + 1));
                    } catch (NumberFormatException e) {
                        // ignore
                    }
                }
                // but if a user has configured Nginx with an X-Forwarded-Port, that will win out.
            }
        }
        String forwardedPort = getXForwardedHeader(req, "X-Forwarded-Port", null);
        if (forwardedPort != null) {
            try {
                port = Integer.parseInt(forwardedPort);
            } catch (NumberFormatException e) {
                // ignore
            }
        }
        if (port != ("https".equals(scheme) ? 443 : 80)) {
            buf.append(':').append(port);
        }
        buf.append(req.getContextPath()).append('/');
        return buf.toString();
    }

    private static String getXForwardedHeader(HttpServletRequest req, String header, String defaultValue) {
        String value = req.getHeader(header);
        if (value != null) {
            int index = value.indexOf(',');
            return index == -1 ? value.trim() : value.substring(0, index).trim();
        }
        return defaultValue;
    }

    @Override
    public String getIconFileName() {
        return null;
    }

    @Override
    public String getDisplayName() {
        return null;
    }

    @Override
    public String getUrlName() {
        return MCP_SERVER;
    }

    private boolean isSSERequest(HttpServletRequest request) {
        String requestedResource = getRequestedResourcePath(request);
        return requestedResource.startsWith("/" + MCP_SERVER_SSE)
                && request.getMethod().equalsIgnoreCase("GET");
    }

    private boolean isStreamableRequest(HttpServletRequest request) {
        String requestedResource = getRequestedResourcePath(request);
        return requestedResource.startsWith("/" + MCP_SERVER_STREAMABLE)
                && (request.getMethod().equalsIgnoreCase("GET")
                        || request.getMethod().equalsIgnoreCase("POST")
                        || request.getMethod().equalsIgnoreCase("DELETE"));
    }

    private boolean isStatelessRequest(HttpServletRequest request) {
        String requestedResource = getRequestedResourcePath(request);
        return requestedResource.startsWith("/" + MCP_SERVER_STATELESS)
                && (request.getMethod().equalsIgnoreCase("GET")
                        || (request.getMethod().equalsIgnoreCase("POST")));
    }

    private boolean isMetricsRequest(HttpServletRequest request) {
        String requestedResource = getRequestedResourcePath(request);
        return requestedResource.equals("/" + MCP_SERVER_METRICS)
                && request.getMethod().equalsIgnoreCase("GET");
    }

    private void handleMetrics(HttpServletRequest request, HttpServletResponse response) throws IOException {
        McpConnectionMetrics.handleMetricsRequest(response);
    }

    private void handleSSE(HttpServletRequest request, HttpServletResponse response)
            throws IOException, ServletException {
        String clientInfo = getClientInfo(request);
        log.info("SSE connection started from {}", clientInfo);
        McpConnectionMetrics.recordSseConnectionStart();
        boolean endsLater = false;
        SseSessions.Session session = null;
        try {
            httpServletSseServerTransportProvider.service(request, response);
            session = sseSessions.takeCreatedSession();
            // The transport keeps the stream open asynchronously and returns at once, so the
            // connection only ends when the async request does.
            endsLater = endWhenAsyncRequestEnds(request, clientInfo, sseSessions, session);
        } catch (IOException e) {
            log.warn("SSE connection error from {}: {}", clientInfo, e.getMessage());
            McpConnectionMetrics.recordConnectionError();
            throw e;
        } finally {
            if (session == null) {
                // The transport adds the session before it writes the endpoint event, which can throw
                session = sseSessions.takeCreatedSession();
            }
            if (!endsLater) {
                sseSessions.close(session);
                McpConnectionMetrics.recordSseConnectionEnd();
                log.info("SSE connection ended from {}", clientInfo);
            }
        }
    }

    /**
     * Ends an SSE connection when its async request completes, times out or fails: records the end and
     * closes the session, which removes it from the transport.
     *
     * @return false if the request is not async (any more), so the caller has to end the connection itself
     */
    private static boolean endWhenAsyncRequestEnds(
            HttpServletRequest request, String clientInfo, SseSessions sseSessions, SseSessions.Session session) {
        if (!request.isAsyncStarted()) {
            return false;
        }
        AtomicBoolean ended = new AtomicBoolean();
        AsyncListener listener = new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent event) {
                end();
            }

            @Override
            public void onTimeout(AsyncEvent event) {
                end();
            }

            @Override
            public void onError(AsyncEvent event) {
                end();
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
                // not restarted by the transport
            }

            private void end() {
                if (ended.compareAndSet(false, true)) {
                    sseSessions.close(session);
                    McpConnectionMetrics.recordSseConnectionEnd();
                    log.info("SSE connection ended from {}", clientInfo);
                }
            }
        };
        try {
            request.getAsyncContext().addListener(listener);
            return true;
        } catch (IllegalStateException e) {
            // The async request already ended
            return false;
        }
    }

    private void handleMessage(HttpServletRequest request, HttpServletResponse response, HttpServlet httpServlet)
            throws IOException, ServletException {
        if (!validOriginHeader(request, response)) {
            String clientInfo = getClientInfo(request);
            log.warn("MCP message rejected due to invalid origin from {}", clientInfo);
            return;
        }
        if (log.isDebugEnabled()) {
            log.debug("MCP message received from {}", getClientInfo(request));
        }
        prepareMcpContext(request);

        if (httpServlet == httpServletSseServerTransportProvider && SSE_MESSAGE_TIMEOUT_SECONDS > 0) {
            handleSseMessageWithTimeout(request, response, httpServlet);
        } else {
            httpServlet.service(request, response);
        }
    }

    /**
     * Wraps SSE message handling with a bounded timeout to prevent permanent Jetty
     * thread leaks. The MCP SDK's {@code HttpServletSseServerTransportProvider.doPost()}
     * calls {@code Mono.block()} on the servlet thread, which blocks indefinitely if
     * the reactive publisher never completes. This method offloads the blocking call
     * to a dedicated executor and waits with a timeout. On timeout, the executor
     * thread is interrupted, which causes {@code CountDownLatch.await()} inside
     * {@code Mono.block()} to throw {@code InterruptedException}, releasing the thread.
     */
    private void handleSseMessageWithTimeout(
            HttpServletRequest request, HttpServletResponse response, HttpServlet httpServlet)
            throws IOException, ServletException {

        Future<?> future = sseMessageExecutor.submit(() -> {
            try {
                httpServlet.service(request, response);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        try {
            future.get(SSE_MESSAGE_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            log.warn(
                    "MCP SSE message handling timed out after {}s for request from {}",
                    SSE_MESSAGE_TIMEOUT_SECONDS,
                    request.getRemoteAddr());
            if (!response.isCommitted()) {
                response.sendError(HttpServletResponse.SC_SERVICE_UNAVAILABLE, "MCP message handling timed out");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ServletException("Interrupted while handling MCP SSE message", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re && re.getCause() instanceof ServletException se) {
                throw se;
            }
            if (cause instanceof RuntimeException re && re.getCause() instanceof IOException ioe) {
                throw ioe;
            }
            throw new ServletException("Error handling MCP SSE message", cause);
        }
    }

    private void handleStatelessMessage(HttpServletRequest request, HttpServletResponse response)
            throws IOException, ServletException {
        if (!validOriginHeader(request, response)) {
            return;
        }
        prepareMcpContext(request);
        httpServletStatelessServerTransport.service(request, response);
    }

    private static void prepareMcpContext(HttpServletRequest request) {
        Map<String, Object> contextMap = new HashMap<>();
        contextMap.put(AUTHENTICATION, Jenkins.getAuthentication2());
        contextMap.put(HTTP_SERVLET_REQUEST, request);
        request.setAttribute(MCP_CONTEXT_KEY, McpTransportContext.create(contextMap));
    }

    /**
     * Extracts client identification information from an HTTP request for logging purposes.
     *
     * @param request the HTTP request
     * @return a string containing client IP, X-Forwarded-For header (if present), and User-Agent
     */
    private static String getClientInfo(HttpServletRequest request) {
        StringBuilder info = new StringBuilder();
        info.append("ip=").append(request.getRemoteAddr());

        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isEmpty()) {
            info.append(", forwarded-for=").append(forwardedFor);
        }

        String userAgent = request.getHeader("User-Agent");
        if (userAgent != null && !userAgent.isEmpty()) {
            // Truncate long user agents for readability
            if (userAgent.length() > 100) {
                userAgent = userAgent.substring(0, 100) + "...";
            }
            info.append(", user-agent=").append(userAgent);
        }

        return info.toString();
    }
}
