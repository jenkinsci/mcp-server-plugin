/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, the Jenkins MCP Server plugin contributors.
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

import static io.jenkins.plugins.mcp.server.ReadOnlyModeTest.text;
import static io.jenkins.plugins.mcp.server.ReadOnlyModeTest.toolNames;
import static org.assertj.core.api.Assertions.assertThat;

import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/** In read-only mode an overriding tool is judged by its own {@code readOnlyHint}, not by the tool it replaces. */
@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
class ReadOnlyModeOverrideTest {

    static final String UPDATE_BUILD_OVERRIDE_RESULT = "read-only-update-build-override";

    @McpClientTest
    void overrideWinnerDecides(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        McpServerConfiguration.get().setReadOnly(true);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            assertThat(toolNames(client.listTools())).contains("updateBuild").doesNotContain("getStatus");

            var updateBuild = client.callTool(new McpSchema.CallToolRequest("updateBuild", Map.of()));
            assertThat(updateBuild.isError()).isFalse();
            assertThat(text(updateBuild)).contains(UPDATE_BUILD_OVERRIDE_RESULT);

            var getStatus = client.callTool(new McpSchema.CallToolRequest("getStatus", Map.of()));
            assertThat(getStatus.isError()).isTrue();
            assertThat(text(getStatus)).contains("read-only mode");
        }
    }

    @Test
    void overrideWinnerDecidesOnStateless(JenkinsRule jenkins) throws Exception {
        McpServerConfiguration.get().setReadOnly(true);

        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(toolNames(client.listTools())).contains("updateBuild").doesNotContain("getStatus");
            assertThat(text(client.callTool("updateBuild", Map.of()))).contains(UPDATE_BUILD_OVERRIDE_RESULT);
            assertThat(client.callTool("getStatus", Map.of()).isError()).isTrue();
        }
    }

    @TestExtension
    public static class Overrides implements McpServerExtension {
        // getStatus is read-only, but this replacement does not say so
        @Tool(name = "getStatus", description = "Override without readOnlyHint", override = true)
        public String getStatus() {
            return "overridden-status";
        }

        // updateBuild changes builds, but this replacement declares itself read-only
        @Tool(
                name = "updateBuild",
                description = "Read-only override of updateBuild",
                override = true,
                annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
        public String updateBuild() {
            return UPDATE_BUILD_OVERRIDE_RESULT;
        }
    }
}
