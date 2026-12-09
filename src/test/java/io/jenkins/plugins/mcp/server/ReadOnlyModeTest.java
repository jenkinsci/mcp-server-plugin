/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, Jenkins MCP Server Plugin contributors.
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

import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
public class ReadOnlyModeTest {

    @McpClientTest
    void testReadOnlyModeExposesOnlyReadOnlyTools(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        boolean previous = Endpoint.READ_ONLY;
        Endpoint.READ_ONLY = true;
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            var tools = client.listTools().tools();
            assertThat(tools).isNotEmpty();
            assertThat(tools).allSatisfy(tool -> {
                assertThat(tool.annotations()).isNotNull();
                assertThat(tool.annotations().readOnlyHint()).isTrue();
            });
            assertThat(tools)
                    .extracting(McpSchema.Tool::name)
                    .contains("whoAmI", "getJobs", "getJob", "getBuild", "getBuildLog", "getStatus")
                    .doesNotContain(
                            "triggerBuild",
                            "cancelBuild",
                            "updateBuild",
                            "rebuildBuild",
                            "replayBuild",
                            "createPipeline",
                            "scanMultibranchPipeline");
        } finally {
            Endpoint.READ_ONLY = previous;
        }
    }

    @McpClientTest
    void testReadOnlyModeAllowsReadOnlyAndRejectsMutatingToolCall(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        jenkins.createFreeStyleProject("demo-job");
        boolean previous = Endpoint.READ_ONLY;
        Endpoint.READ_ONLY = true;
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            var readResult = client.callTool(new McpSchema.CallToolRequest("whoAmI", Map.of()));
            assertThat(readResult.isError()).isFalse();

            var writeRequest = new McpSchema.CallToolRequest("triggerBuild", Map.of("jobFullName", "demo-job"));
            assertThatThrownBy(() -> client.callTool(writeRequest))
                    .isInstanceOf(McpError.class)
                    .hasMessageContaining("Unknown tool");
        } finally {
            Endpoint.READ_ONLY = previous;
        }
    }

    @Test
    void testReadOnlyModeOnStatelessTransport(JenkinsRule jenkins) throws Exception {
        boolean previous = Endpoint.READ_ONLY;
        Endpoint.READ_ONLY = true;
        try (var client = new StatelessMcpTestClient(jenkins)) {
            var tools = client.listTools().tools();
            assertThat(tools).isNotEmpty();
            assertThat(tools).allSatisfy(tool -> {
                assertThat(tool.annotations()).isNotNull();
                assertThat(tool.annotations().readOnlyHint()).isTrue();
            });
            assertThat(tools)
                    .extracting(McpSchema.Tool::name)
                    .contains("whoAmI", "getJobs")
                    .doesNotContain("triggerBuild", "cancelBuild", "createPipeline");

            var readResult = client.callTool("whoAmI", Map.of());
            assertThat(readResult.isError()).isFalse();
        } finally {
            Endpoint.READ_ONLY = previous;
        }
    }

    @Test
    void testFilterReadOnlyToolsHandlesProgrammaticTools() {
        var readOnlySpec = McpServerFeatures.SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder()
                        .name("customRead")
                        .description("Read-only programmatic tool")
                        .annotations(new McpSchema.ToolAnnotations(null, true, false, null, null, null))
                        .build())
                .callHandler((exchange, request) ->
                        McpSchema.CallToolResult.builder().build())
                .build();
        var writeSpec = McpServerFeatures.SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder()
                        .name("customWrite")
                        .description("Mutating programmatic tool")
                        .annotations(new McpSchema.ToolAnnotations(null, false, true, null, null, null))
                        .build())
                .callHandler((exchange, request) ->
                        McpSchema.CallToolResult.builder().build())
                .build();
        var unannotatedSpec = McpServerFeatures.SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder()
                        .name("customUnannotated")
                        .description("Unannotated programmatic tool")
                        .build())
                .callHandler((exchange, request) ->
                        McpSchema.CallToolResult.builder().build())
                .build();

        List<Endpoint.ToolCandidate> candidates = List.of(
                new Endpoint.ToolCandidate("customRead", 0, false, false, null, null, readOnlySpec, "customRead"),
                new Endpoint.ToolCandidate("customWrite", 0, false, false, null, null, writeSpec, "customWrite"),
                new Endpoint.ToolCandidate(
                        "customUnannotated", 0, false, false, null, null, unannotatedSpec, "customUnannotated"));

        List<Endpoint.ToolCandidate> filtered = Endpoint.filterReadOnlyTools(candidates);
        assertThat(filtered).extracting(Endpoint.ToolCandidate::name).containsExactly("customRead");
    }
}
