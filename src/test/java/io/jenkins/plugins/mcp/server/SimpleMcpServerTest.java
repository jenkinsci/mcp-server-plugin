/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, Gong Yi.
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

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import hudson.ExtensionList;
import hudson.security.ACL;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.annotation.ToolParam;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.jenkins.plugins.mcp.server.tool.McpToolWrapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Map;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import tools.jackson.databind.json.JsonMapper;

@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
public class SimpleMcpServerTest {
    @McpClientTest
    void testSampleTool(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            var tools = client.listTools();
            var sayHelloTool = tools.tools().stream()
                    .filter(tool -> "sayHello".equals(tool.name()))
                    .findFirst();

            assertThat(sayHelloTool).isPresent();

            assertThat(sayHelloTool.get().meta())
                    .hasSize(2)
                    .containsEntry("version", "1.0")
                    .containsEntry("author", "Someone");

            assertThat(sayHelloTool.get().annotations()).isNotNull();
            assertThat(sayHelloTool.get().annotations().title()).isEqualTo("Beta tool");
            assertThat(sayHelloTool.get().annotations().readOnlyHint()).isTrue();
            assertThat(sayHelloTool.get().annotations().destructiveHint()).isFalse();
            assertThat(sayHelloTool.get().annotations().idempotentHint()).isTrue();
            assertThat(sayHelloTool.get().annotations().openWorldHint()).isFalse();
            assertThat(sayHelloTool.get().annotations().returnDirect()).isFalse();

            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest("sayHello", Map.of("name", "foo"));

            var response = client.callTool(request);
            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content().get(0).type()).isEqualTo("text");
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.type()).isEqualTo("text");
                DocumentContext documentContext =
                        JsonPath.using(Configuration.defaultConfiguration()).parse(textContent.text());

                var contentMap = documentContext.read("$.result", Map.class);
                assertThat(contentMap).extractingByKey("message").isEqualTo("Hello, foo!");
            });
        }
    }

    @McpClientTest
    void testMcpToolCallIntResult(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest("testInt", Map.of());

            var response = client.callTool(request);
            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content().get(0).type()).isEqualTo("text");
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.type()).isEqualTo("text");
                DocumentContext documentContext =
                        JsonPath.using(Configuration.defaultConfiguration()).parse(textContent.text());
                var result = documentContext.read("$.result", Integer.class);
                assertThat(result).isEqualTo(10);
            });
        }
    }

    @McpClientTest
    void testMcpToolCallWithException(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest("testWithError", Map.of());

            var response = client.callTool(request);
            assertThat(response.isError()).isTrue();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content().get(0).type()).isEqualTo("text");
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.type()).isEqualTo("text");
                assertThat(textContent.text()).contains("Error occurred during execution");
            });
        }
    }

    @McpClientTest
    void testUnexpectedErrorDoesNotLeakDetails(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            var response = client.callTool(new McpSchema.CallToolRequest("testWithNpe", Map.of()));
            assertThat(response.isError()).isTrue();
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, text -> {
                assertThat(text.text()).contains("internal error");
                assertThat(text.text()).doesNotContain("NullPointerException").doesNotContain("internalName");
            });
        }
    }

    @Test
    void testUnexpectedErrorDoesNotLeakDetailsStateless(JenkinsRule jenkins) throws Exception {
        try (var client = new StatelessMcpTestClient(jenkins)) {
            var response = client.callTool("testWithNpe", Map.of());
            assertThat(response.isError()).isTrue();
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, text -> {
                assertThat(text.text()).contains("internal error");
                assertThat(text.text()).doesNotContain("NullPointerException").doesNotContain("internalName");
            });
        }
    }

    @Test
    void testArgumentConversionErrorDoesNotLeakJacksonDetails(JenkinsRule jenkins) throws Exception {
        var server = ExtensionList.lookupSingleton(SampleMcpServer.class);
        var wrapper = new McpToolWrapper(
                new JsonMapper(), server, SampleMcpServer.class.getDeclaredMethod("testWithNumericArg", int.class));

        var response = wrapper.asStatelessSyncToolSpecification()
                .callHandler()
                .apply(
                        McpTransportContext.EMPTY,
                        new McpSchema.CallToolRequest("testWithNumericArg", Map.of("count", "not-a-number")));

        assertThat(response.isError()).isTrue();
        assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, text -> {
            assertThat(text.text()).contains("internal error");
            assertThat(text.text())
                    .doesNotContain("Cannot deserialize")
                    .doesNotContain("java.lang")
                    .doesNotContain("not-a-number");
        });
    }

    @Test
    void testDirectPermissionDenialStillReportsAccessDenied(JenkinsRule jenkins) throws Exception {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy());
        var server = ExtensionList.lookupSingleton(SampleMcpServer.class);
        var wrapper = new McpToolWrapper(new JsonMapper(), server, SampleMcpServer.class.getDeclaredMethod("testInt"));

        try (var ignored = ACL.as2(Jenkins.ANONYMOUS2)) {
            var response = wrapper.asStatelessSyncToolSpecification()
                    .callHandler()
                    .apply(McpTransportContext.EMPTY, new McpSchema.CallToolRequest("testInt", Map.of()));

            assertThat(response.isError()).isTrue();
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, text -> {
                assertThat(text.text()).contains("AccessDeniedException");
            });
        }
    }

    @TestExtension
    public static class SampleMcpServer implements McpServerExtension {
        @Tool(
                annotations =
                        @Tool.Annotations(
                                title = "Beta tool",
                                readOnlyHint = true,
                                destructiveHint = false,
                                idempotentHint = true,
                                openWorldHint = false,
                                returnDirect = false),
                metas = {
                    @Tool.Meta(property = "version", parameter = "1.0"),
                    @Tool.Meta(property = "author", parameter = "Someone")
                })
        public Map sayHello(@ToolParam(description = "The name to greet") String name) {
            return Map.of("message", "Hello, " + name + "!");
        }

        @Tool
        public int testInt() {
            return 10;
        }

        @Tool
        public int testWithError() {
            throw new IllegalArgumentException("Error occurred during execution");
        }

        @Tool
        public int testWithNpe() {
            throw new NullPointerException("internalName is marked non-null but is null");
        }

        @Tool
        public int testWithNumericArg(@ToolParam(description = "A number") int count) {
            return count;
        }
    }
}
