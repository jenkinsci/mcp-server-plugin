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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import hudson.model.Item;
import io.modelcontextprotocol.modern.McpHttp;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.Content;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * MCP 2026-07-28 clients on /mcp and /stateless, next to the older clients on the same endpoints.
 *
 * <p>Calls go through the SDK's 2026-07-28 client. Raw HTTP is only used for what a client hides: the error
 * body for an unknown version, and an older client's initialize on the same URL.
 */
@WithJenkins
class ModernProtocolTest {

    private static final String MODERN = "2026-07-28";
    private static final String USER = "reader";
    private static final String ADMIN = "admin";
    private static final String RESOURCE_URI = "test://readme";

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Test
    void modernClientCanDiscoverListAndCallTools(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        jenkins.createFreeStyleProject("modern-job");

        for (URI endpoint : endpoints(jenkins)) {
            McpSyncClient client = client(endpoint, USER);
            assertThat(client.discover().supportedVersions())
                    .as(endpoint.toString())
                    .contains(MODERN);

            var tools = client.tools().list();
            assertThat(tools.tools()).extracting(Tool::name).contains("getJobs", "whoAmI");
            // tools/list differs per user, so it must never be cached publicly
            assertThat(tools.cacheScope()).isEqualTo(CacheScope.PRIVATE);

            // limit is sent as a string on purpose: the lenient validator must still apply on this era.
            var getJobs = client.tool("getJobs").arguments(Map.of("limit", "3")).call();
            assertThat(getJobs.isError()).as(endpoint + " getJobs").isNotEqualTo(Boolean.TRUE);
            assertThat(text(getJobs.content())).contains("modern-job");

            // The call runs as the caller, not as anonymous or SYSTEM.
            assertThat(text(client.tool("whoAmI").call().content())).contains(USER);
        }
    }

    @Test
    void unsupportedVersionNamesTheSupportedOnes(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        for (URI endpoint : endpoints(jenkins)) {
            String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":{"
                    + "\"io.modelcontextprotocol/protocolVersion\":\"1900-01-01\","
                    + "\"io.modelcontextprotocol/clientInfo\":{\"name\":\"test\",\"version\":\"1\"},"
                    + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
            HttpResponse<String> response = send(request(endpoint, USER, body)
                    .header(McpHttp.Headers.MCP_PROTOCOL_VERSION, "1900-01-01")
                    .header(McpHttp.Headers.MCP_METHOD, "tools/list"));
            assertThat(response.statusCode()).as(endpoint.toString()).isEqualTo(400);
            assertThat(response.body()).contains("-32022", MODERN);
        }
    }

    @Test
    void toolsNeedingSystemReadAreHiddenAndRefused(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        for (URI endpoint : endpoints(jenkins)) {
            McpSyncClient reader = client(endpoint, USER);
            assertThat(toolNames(reader)).as(endpoint.toString()).doesNotContain("getSystemLog");
            // The client takes a tool's definition from tools/list to build its Mcp-Param headers, so an
            // unlisted name never leaves it. Passing a definition lets the server answer.
            var hidden = Tool.builder("getSystemLog", Map.of("type", "object")).build();
            assertThatThrownBy(() -> reader.tool(hidden).call())
                    .as(endpoint.toString())
                    .hasMessageContaining("Unknown tool");

            assertThat(toolNames(client(endpoint, ADMIN))).contains("getSystemLog");
        }
    }

    @Test
    void olderClientsStillWorkOnTheSameEndpoints(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        for (URI endpoint : endpoints(jenkins)) {
            HttpResponse<String> initialize = send(request(
                    endpoint,
                    USER,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
                            + "\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}"));
            assertThat(initialize.statusCode()).as(endpoint.toString()).isEqualTo(200);
            assertThat(initialize.body()).contains("\"protocolVersion\":\"2025-06-18\"");
        }
    }

    @Test
    void blankOrJoinedVersionHeadersStayOnTheOlderPath(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        String initialize =
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
                        + "\"capabilities\":{},\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}";
        for (URI endpoint : endpoints(jenkins)) {
            for (String header : List.of("", "2025-06-18, 2025-06-18")) {
                HttpResponse<String> response =
                        send(request(endpoint, USER, initialize).header(McpHttp.Headers.MCP_PROTOCOL_VERSION, header));
                assertThat(response.statusCode())
                        .as(endpoint + " with '" + header + "'")
                        .isEqualTo(200);
                assertThat(response.body()).contains("\"protocolVersion\":\"2025-06-18\"");
            }
        }
    }

    @Test
    void modernClientCanGetPromptsAndReadResources(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        for (URI endpoint : endpoints(jenkins)) {
            McpSyncClient client = client(endpoint, USER);

            assertThat(client.prompts().list().prompts())
                    .extracting(io.modelcontextprotocol.modern.McpSchema.Prompt::name)
                    .contains("greet");
            var prompt = client.prompt("greet").arguments(Map.of("who", "mate")).get();
            assertThat(text(prompt.messages().stream()
                            .map(io.modelcontextprotocol.modern.McpSchema.PromptMessage::content)
                            .toList()))
                    .as(endpoint.toString())
                    .contains("hello mate");

            assertThat(client.resources().list().resources())
                    .extracting(io.modelcontextprotocol.modern.McpSchema.Resource::uri)
                    .contains(RESOURCE_URI);
            var resource = client.resource(RESOURCE_URI).read();
            assertThat(resource.contents())
                    .extracting(c -> ((io.modelcontextprotocol.modern.McpSchema.TextResourceContents) c).text())
                    .contains("resource body");
            assertThat(resource.cacheScope()).isEqualTo(CacheScope.PRIVATE);
        }
    }

    /** A third-party style extension that only ships a prompt and a resource. */
    @TestExtension("modernClientCanGetPromptsAndReadResources")
    public static class PromptAndResource implements McpServerExtension {
        @Override
        public List<McpServerFeatures.SyncPromptSpecification> getSyncPrompts() {
            return List.of(new McpServerFeatures.SyncPromptSpecification(
                    new McpSchema.Prompt(
                            "greet", "Says hello", List.of(new McpSchema.PromptArgument("who", "Who to greet", true))),
                    (exchange, request) -> new McpSchema.GetPromptResult(
                            "greeting",
                            List.of(new McpSchema.PromptMessage(
                                    McpSchema.Role.USER,
                                    new McpSchema.TextContent(
                                            "hello " + request.arguments().get("who")))))));
        }

        @Override
        public List<McpServerFeatures.SyncResourceSpecification> getSyncResources() {
            return List.of(new McpServerFeatures.SyncResourceSpecification(
                    McpSchema.Resource.builder()
                            .uri(RESOURCE_URI)
                            .name("readme")
                            .mimeType("text/plain")
                            .build(),
                    (exchange, request) -> new McpSchema.ReadResourceResult(List.of(
                            new McpSchema.TextResourceContents(request.uri(), "text/plain", "resource body")))));
        }
    }

    @Test
    void modernClientWithAValidOriginIsAccepted(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        var url = jenkins.getURL();
        String origin = url.getProtocol() + "://" + url.getAuthority();
        boolean previous = Endpoint.REQUIRE_ORIGIN_HEADER;
        Endpoint.REQUIRE_ORIGIN_HEADER = true;
        try {
            for (URI endpoint : endpoints(jenkins)) {
                assertThat(toolNames(client(endpoint, USER, origin)))
                        .as(endpoint.toString())
                        .contains("whoAmI");
            }
        } finally {
            Endpoint.REQUIRE_ORIGIN_HEADER = previous;
        }
    }

    @Test
    void templatedResourcesErrorsAndBrokenSpecsBehaveLikeOnOlderClients(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        for (URI endpoint : endpoints(jenkins)) {
            McpSyncClient client = client(endpoint, USER);

            var resource = client.resource("test://job/foo").read();
            assertThat(resource.contents())
                    .as(endpoint.toString())
                    .extracting(c -> ((io.modelcontextprotocol.modern.McpSchema.TextResourceContents) c).text())
                    .containsExactly("job test://job/foo");

            assertThatThrownBy(() -> client.prompt("fail").get())
                    .as(endpoint.toString())
                    .hasMessageContaining("Unknown branch");

            // The resource that can't be converted is hidden, and everything else still works.
            assertThat(client.resources().list().resources())
                    .extracting(io.modelcontextprotocol.modern.McpSchema.Resource::uri)
                    .contains("test://job/{name}")
                    .doesNotContain("test://broken");
            assertThat(toolNames(client)).contains("whoAmI");
        }
    }

    @TestExtension("templatedResourcesErrorsAndBrokenSpecsBehaveLikeOnOlderClients")
    public static class TemplatedFailingAndBroken implements McpServerExtension {
        @Override
        public List<McpServerFeatures.SyncPromptSpecification> getSyncPrompts() {
            return List.of(new McpServerFeatures.SyncPromptSpecification(
                    new McpSchema.Prompt("fail", "Always fails", List.of()), (exchange, request) -> {
                        throw McpError.builder(McpSchema.ErrorCodes.INVALID_PARAMS)
                                .message("Unknown branch")
                                .build();
                    }));
        }

        @Override
        public List<McpServerFeatures.SyncResourceSpecification> getSyncResources() {
            return List.of(
                    new McpServerFeatures.SyncResourceSpecification(
                            McpSchema.Resource.builder()
                                    .uri("test://job/{name}")
                                    .name("job")
                                    .mimeType("text/plain")
                                    .build(),
                            (exchange, request) ->
                                    new McpSchema.ReadResourceResult(List.of(new McpSchema.TextResourceContents(
                                            request.uri(), "text/plain", "job " + request.uri())))),
                    new McpServerFeatures.SyncResourceSpecification(
                            McpSchema.Resource.builder()
                                    .uri("test://broken")
                                    .name("broken")
                                    .meta(Map.of("boom", new Unserializable()))
                                    .build(),
                            (exchange, request) -> new McpSchema.ReadResourceResult(List.of())));
        }
    }

    /** Jackson can't serialize this: its only getter throws. */
    public static class Unserializable {
        public String getValue() {
            throw new IllegalStateException("boom");
        }
    }

    private static List<URI> endpoints(JenkinsRule jenkins) throws Exception {
        URI root = jenkins.getURL().toURI();
        return List.of(root.resolve(Endpoint.MCP_SERVER_STREAMABLE), root.resolve(Endpoint.MCP_SERVER_STATELESS));
    }

    private static McpSyncClient client(URI endpoint, String user) {
        return client(endpoint, user, null);
    }

    private static McpSyncClient client(URI endpoint, String user, String origin) {
        var transport = HttpClientMcpTransport.builder(endpoint)
                .requestCustomizer(McpHttpRequestCustomizer.fromSync((request, headers, context) -> {
                    headers.set("Authorization", basicAuth(user));
                    if (origin != null) {
                        headers.set("Origin", origin);
                    }
                }))
                .build();
        return McpClient.sync(transport).build();
    }

    private static List<String> toolNames(McpSyncClient client) {
        return client.tools().list().tools().stream().map(Tool::name).toList();
    }

    private static String text(List<Content> content) {
        return String.join(
                "\n",
                content.stream()
                        .map(c -> c instanceof io.modelcontextprotocol.modern.McpSchema.TextContent t ? t.text() : "")
                        .toList());
    }

    private static HttpRequest.Builder request(URI endpoint, String user, String body) {
        return HttpRequest.newBuilder(endpoint)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", basicAuth(user));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return httpClient.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static void secure(JenkinsRule jenkins) throws Exception {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to(ADMIN)
                .grant(Jenkins.READ, Item.READ)
                .everywhere()
                .to(USER));
        jenkins.jenkins.save();
    }

    private static String basicAuth(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + user).getBytes());
    }
}
