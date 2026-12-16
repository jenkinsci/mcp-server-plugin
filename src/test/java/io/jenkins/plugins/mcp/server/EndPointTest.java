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

import static io.jenkins.plugins.mcp.server.Endpoint.MCP_SERVER_SSE;
import static org.assertj.core.api.Assertions.assertThat;

import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.http.HttpServletResponse;
import java.net.URL;
import java.util.function.Consumer;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
public class EndPointTest {
    @McpClientTest
    void testListTools(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            client.getServerCapabilities();
            var tools = client.listTools();
            assertThat(tools.tools())
                    .extracting(McpSchema.Tool::name)
                    .containsOnly(
                            "whoAmI",
                            "getBuildLog",
                            "searchBuildLog",
                            "rebuildBuild",
                            "getReplayScripts",
                            "replayBuild",
                            "triggerBuild",
                            "updateBuild",
                            "getJobs",
                            "getBuild",
                            "getJob",
                            "getJobMetadata",
                            "getJobMetadataChanges",
                            "updateJobMetadata",
                            "revertJobMetadata",
                            "getJobScm",
                            "getBuildScm",
                            "findJobsWithScmUrl",
                            "getBuildChangeSets",
                            "getStatus",
                            "getTestResults",
                            "getFlakyFailures",
                            "getQueueItem",
                            "createPipeline",
                            "getSystemLog",
                            "getLogRecorders",
                            "cancelBuild",
                            "scanMultibranchPipeline");
        }
    }

    @McpClientTest
    void testBuiltinToolHints(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            var toolsByName = client.listTools().tools().stream()
                    .collect(java.util.stream.Collectors.toMap(McpSchema.Tool::name, tool -> tool));

            Consumer<String> assertReadOnly = name -> {
                assertThat(toolsByName).containsKey(name);
                assertThat(toolsByName.get(name).annotations()).isNotNull();
                assertThat(toolsByName.get(name).annotations().readOnlyHint()).isTrue();
                assertThat(toolsByName.get(name).annotations().destructiveHint())
                        .isFalse();
            };
            Consumer<String> assertDestructiveMutation = name -> {
                assertThat(toolsByName).containsKey(name);
                assertThat(toolsByName.get(name).annotations()).isNotNull();
                assertThat(toolsByName.get(name).annotations().readOnlyHint()).isFalse();
                assertThat(toolsByName.get(name).annotations().destructiveHint())
                        .isTrue();
            };

            for (String name : new String[] {
                "getBuild",
                "getJob",
                "getJobMetadata",
                "getJobMetadataChanges",
                "getJobs",
                "whoAmI",
                "getStatus",
                "getQueueItem",
                "getReplayScripts",
                "getBuildLog",
                "searchBuildLog",
                "getTestResults",
                "getFlakyFailures",
                "getJobScm",
                "getBuildScm",
                "getBuildChangeSets",
                "findJobsWithScmUrl"
            }) {
                assertReadOnly.accept(name);
            }

            for (String name : new String[] {
                "triggerBuild",
                "rebuildBuild",
                "replayBuild",
                "createPipeline",
                "updateJobMetadata",
                "revertJobMetadata"
            }) {
                assertDestructiveMutation.accept(name);
            }

            assertThat(toolsByName).containsKey("updateBuild");
            assertThat(toolsByName.get("updateBuild").annotations()).isNotNull();
            assertThat(toolsByName.get("updateBuild").annotations().readOnlyHint())
                    .isFalse();
            assertThat(toolsByName.get("updateBuild").annotations().destructiveHint())
                    .isTrue();
        }
    }

    @Test
    void testSSEUrlSupportGetOnly(JenkinsRule jenkins) throws Exception {
        var url = jenkins.getURL();
        var baseUrl = url.toString();
        var sseUrl = baseUrl + MCP_SERVER_SSE;
        try (JenkinsRule.WebClient webClient = jenkins.createWebClient()) {
            var request = new WebRequest(new URL(sseUrl), HttpMethod.POST);
            var response = webClient.loadWebResponse(request);
            assertThat(response.getStatusCode()).isEqualTo(HttpServletResponse.SC_METHOD_NOT_ALLOWED);
        }
    }
}
