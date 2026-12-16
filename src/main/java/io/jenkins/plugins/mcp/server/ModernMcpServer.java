/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, Olivier Lamy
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

import hudson.security.Permission;
import io.jenkins.plugins.mcp.server.tool.ToolPermissions;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.schema.JsonSchemaValidator;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpSyncPromptRepository;
import io.modelcontextprotocol.modern.server.feature.McpSyncResource;
import io.modelcontextprotocol.modern.server.feature.McpSyncResourceRepository;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.PromptsFeature;
import io.modelcontextprotocol.modern.server.feature.PromptsPage;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ResourcesPage;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.server.McpStatelessServerFeatures;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.util.DefaultMcpUriTemplateManagerFactory;
import io.modelcontextprotocol.util.McpUriTemplateManagerFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Builds the MCP 2026-07-28 ("modern") server on top of the tools, prompts and resources we already
 * build for the stateless endpoint.
 *
 * <p>The SDK uses separate schema classes for modern requests, so each request and result is copied
 * between the two through JSON. The stateless handlers stay as they are, so caller auth, permission
 * checks and argument coercion work the same on both eras. Like on {@code /stateless}, the handlers get a
 * null exchange, even on {@code /mcp}.
 */
@Slf4j
@Restricted(NoExternalUse.class)
final class ModernMcpServer {

    // tools/list depends on who is asking, so it is never cached publicly, and with a TTL of 0 a
    // permission change shows up on the next list.
    private static final long LIST_TTL_MS = 0;
    private static final McpSchema.CacheScope LIST_CACHE_SCOPE = McpSchema.CacheScope.PRIVATE;

    private static final McpUriTemplateManagerFactory URI_TEMPLATES = new DefaultMcpUriTemplateManagerFactory();

    private ModernMcpServer() {}

    static McpServer create(
            McpJsonMapper mapper,
            JsonSchemaValidator validator,
            List<McpStatelessServerFeatures.SyncToolSpecification> tools,
            Map<String, McpStatelessServerFeatures.SyncPromptSpecification> prompts,
            Map<String, McpStatelessServerFeatures.SyncResourceSpecification> resources,
            Map<String, List<Permission>> toolPermissions,
            String serverName,
            String serverVersion,
            String instructions) {
        return McpServer.builder()
                .serverInfo(McpSchema.Implementation.builder(serverName, serverVersion)
                        .build())
                .instructions(instructions)
                .jsonMapper(mapper)
                .feature(ToolsFeature.ofSync(
                        toolRepository(mapper, tools, toolPermissions),
                        mapper,
                        validator,
                        LIST_TTL_MS,
                        LIST_CACHE_SCOPE))
                .feature(
                        PromptsFeature.ofSync(promptRepository(mapper, prompts), mapper, LIST_TTL_MS, LIST_CACHE_SCOPE))
                .feature(ResourcesFeature.ofSync(
                        resourceRepository(mapper, resources), mapper, LIST_TTL_MS, LIST_CACHE_SCOPE))
                .build();
    }

    private static McpSyncToolRepository toolRepository(
            McpJsonMapper mapper,
            List<McpStatelessServerFeatures.SyncToolSpecification> specs,
            Map<String, List<Permission>> toolPermissions) {
        // Keeps the resolved order so tools/list is deterministic, as the spec asks.
        Map<String, McpSyncTool> tools = new LinkedHashMap<>();
        for (var spec : specs) {
            var converted = convert(
                    mapper,
                    spec.tool(),
                    McpSchema.Tool.class,
                    "tool " + spec.tool().name());
            if (converted == null) {
                continue;
            }
            // Keep the original inputSchema map: LenientJsonSchemaValidator finds input schemas by identity.
            var definition = new McpSchema.Tool(
                    converted.name(),
                    converted.title(),
                    converted.description(),
                    spec.tool().inputSchema(),
                    converted.outputSchema(),
                    converted.annotations(),
                    converted.meta(),
                    converted.icons());
            var handler = spec.callHandler();
            tools.put(
                    definition.name(),
                    McpSyncTool.of(
                            definition,
                            (ctx, request) -> relay(
                                    mapper,
                                    callLegacy(() -> handler.apply(
                                            ctx.transportContext(),
                                            new io.modelcontextprotocol.spec.McpSchema.CallToolRequest(
                                                    request.name(), request.arguments(), request.meta()))),
                                    McpSchema.CallToolResult.class)));
        }
        return new McpSyncToolRepository() {
            @Override
            public ToolsPage list(McpRequestContext ctx, String cursor) {
                var auth = ToolPermissions.authenticationOf(ctx.transportContext());
                return ToolsPage.of(tools.values().stream()
                        .map(McpSyncTool::definition)
                        .filter(tool -> ToolPermissions.isVisible(tool.name(), auth, toolPermissions))
                        .toList());
            }

            @Override
            public McpSyncTool find(McpRequestContext ctx, String name) {
                // A hidden tool looks unknown, the same as on tools/list.
                var auth = ToolPermissions.authenticationOf(ctx.transportContext());
                return ToolPermissions.isVisible(name, auth, toolPermissions) ? tools.get(name) : null;
            }
        };
    }

    private static McpSyncPromptRepository promptRepository(
            McpJsonMapper mapper, Map<String, McpStatelessServerFeatures.SyncPromptSpecification> specs) {
        Map<String, McpSyncPrompt> prompts = new LinkedHashMap<>();
        specs.forEach((name, spec) -> {
            var definition = convert(mapper, spec.prompt(), McpSchema.Prompt.class, "prompt " + name);
            if (definition == null) {
                return;
            }
            var handler = spec.promptHandler();
            prompts.put(
                    name,
                    McpSyncPrompt.of(
                            definition,
                            (ctx, request) -> relay(
                                    mapper,
                                    callLegacy(() -> handler.apply(
                                            ctx.transportContext(),
                                            new io.modelcontextprotocol.spec.McpSchema.GetPromptRequest(
                                                    request.name(),
                                                    request.arguments() == null
                                                            ? null
                                                            : new HashMap<>(request.arguments()),
                                                    request.meta()))),
                                    McpSchema.GetPromptResult.class)));
        });
        List<McpSchema.Prompt> definitions =
                prompts.values().stream().map(McpSyncPrompt::definition).toList();
        return new McpSyncPromptRepository() {
            @Override
            public PromptsPage list(McpRequestContext ctx, String cursor) {
                return PromptsPage.of(definitions);
            }

            @Override
            public McpSyncPrompt find(McpRequestContext ctx, String name) {
                return prompts.get(name);
            }
        };
    }

    private static McpSyncResourceRepository resourceRepository(
            McpJsonMapper mapper, Map<String, McpStatelessServerFeatures.SyncResourceSpecification> specs) {
        List<McpSchema.Resource> definitions = new ArrayList<>();
        Map<String, McpSyncResource> resources = new LinkedHashMap<>();
        specs.forEach((uri, spec) -> {
            var definition = convert(mapper, spec.resource(), McpSchema.Resource.class, "resource " + uri);
            if (definition == null) {
                return;
            }
            definitions.add(definition);
            var handler = spec.readHandler();
            resources.put(
                    uri,
                    McpSyncResource.of((ctx, request) -> relay(
                            mapper,
                            callLegacy(() -> handler.apply(
                                    ctx.transportContext(),
                                    new io.modelcontextprotocol.spec.McpSchema.ReadResourceRequest(
                                            request.uri(), request.meta()))),
                            McpSchema.ReadResourceResult.class)));
        });
        return new McpSyncResourceRepository() {
            @Override
            public ResourcesPage list(McpRequestContext ctx, String cursor) {
                return ResourcesPage.of(definitions);
            }

            @Override
            public McpSyncResource find(McpRequestContext ctx, String uri) {
                var exact = resources.get(uri);
                if (exact != null) {
                    return exact;
                }
                // Same as the older servers: a URI like jenkins://job/{name} also matches as a template.
                return resources.entrySet().stream()
                        .filter(e -> URI_TEMPLATES.create(e.getKey()).matches(uri))
                        .map(Map.Entry::getValue)
                        .findFirst()
                        .orElse(null);
            }
        };
    }

    /** Converts a definition for the modern server. Returns null, and logs why, when it can't. */
    private static <T> T convert(McpJsonMapper mapper, Object definition, Class<T> type, String what) {
        try {
            return mapper.convertValue(definition, type);
        } catch (RuntimeException e) {
            // One broken third-party definition must not take every endpoint down with it.
            log.warn("Hiding {} from MCP 2026-07-28 clients: its definition can't be converted", what, e);
            return null;
        }
    }

    /** Runs a legacy handler and hands its McpError code, message and data on to the modern client. */
    private static <R> R callLegacy(Supplier<R> call) {
        try {
            return call.get();
        } catch (McpError e) {
            var error = e.getJsonRpcError();
            if (error == null || error.code() == null) {
                throw e;
            }
            throw new McpException(error.code(), error.message(), error.data());
        }
    }

    /** Copies a stateless-era result into its modern twin and wraps it as the response. */
    private static <O, T extends O> McpSyncResponse<O> relay(
            McpJsonMapper mapper, Object legacyResult, Class<T> modernType) {
        return McpSyncResponse.result(mapper.convertValue(legacyResult, modernType));
    }
}
