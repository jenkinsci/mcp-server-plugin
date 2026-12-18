/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, Austin Chang.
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import hudson.model.Item;
import hudson.model.User;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Resource and prompt handlers from {@link McpServerExtension} must run as the caller and require
 * {@link Jenkins#READ} on every transport, like programmatic tools do. The handlers get a null exchange on
 * the stateless endpoint and may run off the request thread on SSE, so {@code Jenkins.getAuthentication2()}
 * is the only reliable way for a handler to learn who is calling.
 */
@WithJenkins
class StatelessResourceAuthenticationTest {

    static final String RESOURCE_URI = "probe://whoami";
    static final String ADMIN_RESOURCE_URI = "probe://admin-only";
    static final String PROMPT_NAME = "whoami";
    /** Has Overall/Read. */
    static final String USERNAME = "alice";
    /** Has Item/Read everywhere but not Overall/Read. */
    static final String ITEM_READER = "bob";

    static final AtomicInteger invocations = new AtomicInteger();

    @BeforeEach
    void resetProbe() {
        invocations.set(0);
    }

    // SSE and legacy streamable /mcp

    @McpClientTest
    void sessionHandlersRunAsCaller(JenkinsRule jenkins, JenkinsMcpClientBuilder builder) throws Exception {
        secure(jenkins);
        try (var client = sessionClient(jenkins, builder, USERNAME)) {
            assertThat(text(client.readResource(new McpSchema.ReadResourceRequest(RESOURCE_URI))))
                    .isEqualTo(USERNAME);
            assertThat(text(client.getPrompt(new McpSchema.GetPromptRequest(PROMPT_NAME, Map.of()))))
                    .isEqualTo(USERNAME);
        }
    }

    @McpClientTest
    void sessionCallerWithoutOverallReadIsRefused(JenkinsRule jenkins, JenkinsMcpClientBuilder builder)
            throws Exception {
        secure(jenkins);
        try (var client = sessionClient(jenkins, builder, ITEM_READER)) {
            assertThatThrownBy(() -> client.readResource(new McpSchema.ReadResourceRequest(RESOURCE_URI)))
                    .hasMessageContaining("Overall/Read");
            assertThatThrownBy(() -> client.getPrompt(new McpSchema.GetPromptRequest(PROMPT_NAME, Map.of())))
                    .hasMessageContaining("Overall/Read");
            assertThat(invocations).hasValue(0);
        }
    }

    @McpClientTest
    void sessionHandlerAccessDeniedIsReported(JenkinsRule jenkins, JenkinsMcpClientBuilder builder) throws Exception {
        secure(jenkins);
        try (var client = sessionClient(jenkins, builder, USERNAME)) {
            assertThatThrownBy(() -> client.readResource(new McpSchema.ReadResourceRequest(ADMIN_RESOURCE_URI)))
                    .isInstanceOfSatisfying(
                            McpError.class,
                            e -> assertThat(e.getJsonRpcError().code()).isEqualTo(McpSchema.ErrorCodes.INVALID_REQUEST))
                    .hasMessageContaining("Overall/Administer");
        }
    }

    // Legacy /stateless

    @Test
    void resourceHandlerRunsAsCaller(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        try (var client = new StatelessMcpTestClient(jenkins, basicAuth(USERNAME))) {
            assertThat(text(client.readResource(RESOURCE_URI))).isEqualTo(USERNAME);
        }
    }

    @Test
    void promptHandlerRunsAsCaller(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        try (var client = new StatelessMcpTestClient(jenkins, basicAuth(USERNAME))) {
            assertThat(text(client.getPrompt(PROMPT_NAME, Map.of()))).isEqualTo(USERNAME);
        }
    }

    @Test
    void statelessCallerWithoutOverallReadIsRefused(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        try (var client = new StatelessMcpTestClient(jenkins, basicAuth(ITEM_READER))) {
            assertThatThrownBy(() -> client.readResource(RESOURCE_URI)).hasMessageContaining("Overall/Read");
            assertThatThrownBy(() -> client.getPrompt(PROMPT_NAME, Map.of())).hasMessageContaining("Overall/Read");
            assertThat(invocations).hasValue(0);
        }
    }

    /** Restoring the caller must not grant more: anonymous has no Overall/Read here and is refused. */
    @Test
    void statelessAnonymousIsRefused(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        // JenkinsRule's TestCrumbIssuer would reject this crumb-free anonymous POST before the handler runs.
        jenkins.jenkins.setCrumbIssuer(null);
        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThatThrownBy(() -> client.readResource(RESOURCE_URI)).hasMessageContaining("Overall/Read");
            assertThat(invocations).hasValue(0);
        }
    }

    @Test
    void statelessHandlerAccessDeniedIsReported(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        try (var client = new StatelessMcpTestClient(jenkins, basicAuth(USERNAME))) {
            assertThatThrownBy(() -> client.readResource(ADMIN_RESOURCE_URI))
                    .hasMessageStartingWith(McpSchema.ErrorCodes.INVALID_REQUEST + ": ")
                    .hasMessageContaining("Overall/Administer");
        }
    }

    // MCP 2026-07-28 on /mcp and /stateless

    @Test
    void modernHandlersRunAsCallerAndRequireOverallRead(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        URI root = jenkins.getURL().toURI();
        for (URI endpoint :
                List.of(root.resolve(Endpoint.MCP_SERVER_STREAMABLE), root.resolve(Endpoint.MCP_SERVER_STATELESS))) {
            var alice = modernClient(endpoint, USERNAME);
            var resource = alice.resource(RESOURCE_URI).read();
            assertThat(resource.contents())
                    .as(endpoint.toString())
                    .extracting(c -> ((io.modelcontextprotocol.modern.McpSchema.TextResourceContents) c).text())
                    .containsExactly(USERNAME);

            var bob = modernClient(endpoint, ITEM_READER);
            invocations.set(0);
            assertThatThrownBy(() -> bob.resource(RESOURCE_URI).read())
                    .as(endpoint.toString())
                    .hasMessageContaining("Overall/Read");
            assertThat(invocations).hasValue(0);
        }
    }

    private static McpSyncClient sessionClient(JenkinsRule jenkins, JenkinsMcpClientBuilder builder, String user) {
        return builder.jenkins(jenkins)
                .requestCustomizer((request, method, endpoint, body, context) ->
                        request.setHeader("Authorization", basicAuth(user)))
                .build();
    }

    private static io.modelcontextprotocol.modern.client.McpSyncClient modernClient(URI endpoint, String user) {
        var transport = HttpClientMcpTransport.builder(endpoint)
                .requestCustomizer(McpHttpRequestCustomizer.fromSync(
                        (request, headers, context) -> headers.set("Authorization", basicAuth(user))))
                .build();
        return McpClient.sync(transport).build();
    }

    private static String text(McpSchema.ReadResourceResult result) {
        assertThat(result.contents()).hasSize(1);
        return ((McpSchema.TextResourceContents) result.contents().get(0)).text();
    }

    private static String text(McpSchema.GetPromptResult result) {
        assertThat(result.messages()).hasSize(1);
        return ((McpSchema.TextContent) result.messages().get(0).content()).text();
    }

    private static void secure(JenkinsRule jenkins) throws Exception {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .to(USERNAME)
                .grant(Item.READ)
                .everywhere()
                .to(ITEM_READER));
        User.getById(USERNAME, true);
        User.getById(ITEM_READER, true);
    }

    private static String basicAuth(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + user).getBytes(StandardCharsets.UTF_8));
    }

    /** Reports the authentication each handler sees; the admin-only resource checks a permission itself. */
    @TestExtension
    public static class WhoAmIResourceAndPrompt implements McpServerExtension {
        @Override
        public List<McpServerFeatures.SyncResourceSpecification> getSyncResources() {
            return List.of(
                    new McpServerFeatures.SyncResourceSpecification(
                            McpSchema.Resource.builder()
                                    .uri(RESOURCE_URI)
                                    .name("whoami")
                                    .mimeType("text/plain")
                                    .build(),
                            (exchange, request) -> {
                                invocations.incrementAndGet();
                                return new McpSchema.ReadResourceResult(List.of(new McpSchema.TextResourceContents(
                                        request.uri(),
                                        "text/plain",
                                        Jenkins.getAuthentication2().getName())));
                            }),
                    new McpServerFeatures.SyncResourceSpecification(
                            McpSchema.Resource.builder()
                                    .uri(ADMIN_RESOURCE_URI)
                                    .name("admin-only")
                                    .mimeType("text/plain")
                                    .build(),
                            (exchange, request) -> {
                                Jenkins.get().checkPermission(Jenkins.ADMINISTER);
                                return new McpSchema.ReadResourceResult(List.of(
                                        new McpSchema.TextResourceContents(request.uri(), "text/plain", "secret")));
                            }));
        }

        @Override
        public List<McpServerFeatures.SyncPromptSpecification> getSyncPrompts() {
            return List.of(new McpServerFeatures.SyncPromptSpecification(
                    new McpSchema.Prompt(PROMPT_NAME, "Reports the caller", List.of()), (exchange, request) -> {
                        invocations.incrementAndGet();
                        return new McpSchema.GetPromptResult(
                                "caller",
                                List.of(new McpSchema.PromptMessage(
                                        McpSchema.Role.USER,
                                        new McpSchema.TextContent(
                                                Jenkins.getAuthentication2().getName()))));
                    }));
        }
    }
}
