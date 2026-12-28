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

import static io.jenkins.plugins.mcp.server.junit.TestUtils.MIN_1;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import hudson.model.FreeStyleProject;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Read-only mode: only tools whose effective {@code readOnlyHint} is {@code true} are listed and callable,
 * on every transport, for built-in and programmatic tools alike. Overrides: {@link ReadOnlyModeOverrideTest}.
 */
@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
class ReadOnlyModeTest {

    static final String PROGRAMMATIC_WRITE_TOOL = "readOnlyTestProgrammaticWrite";
    static final String PROGRAMMATIC_READ_TOOL = "readOnlyTestProgrammaticRead";

    /** Built-in tools that change Jenkins, plus the programmatic test tool without annotations. */
    static final Set<String> HIDDEN_IN_READ_ONLY_MODE = Set.of(
            "triggerBuild",
            "cancelBuild",
            "rebuildBuild",
            "replayBuild",
            "updateBuild",
            "createPipeline",
            "scanMultibranchPipeline",
            PROGRAMMATIC_WRITE_TOOL);

    @McpClientTest
    void readOnlyOffChangesNothing(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        FreeStyleProject project = jenkins.createFreeStyleProject("job");

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            assertThat(toolNames(client.listTools()))
                    .containsAll(HIDDEN_IN_READ_ONLY_MODE)
                    .contains(PROGRAMMATIC_READ_TOOL, "getJob");

            var response = client.callTool(
                    new McpSchema.CallToolRequest("triggerBuild", Map.of("jobFullName", project.getFullName())));
            assertThat(response.isError()).isFalse();
            jenkins.waitUntilNoActivityUpTo(MIN_1);
            assertThat(project.getLastBuild()).isNotNull();
        }
    }

    @McpClientTest
    void writeToolsAreHiddenAndRefused(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        FreeStyleProject project = jenkins.createFreeStyleProject("job");

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Set<String> allTools = toolNames(client.listTools());
            McpServerConfiguration.get().setReadOnly(true);
            Set<String> readOnlyTools = toolNames(client.listTools());

            Set<String> hidden = new HashSet<>(allTools);
            hidden.removeAll(readOnlyTools);
            assertThat(hidden).containsExactlyInAnyOrderElementsOf(HIDDEN_IN_READ_ONLY_MODE);

            for (String tool : List.of("triggerBuild", "updateBuild", PROGRAMMATIC_WRITE_TOOL)) {
                var response = client.callTool(
                        new McpSchema.CallToolRequest(tool, Map.of("jobFullName", project.getFullName())));
                assertThat(response.isError()).as(tool).isTrue();
                assertThat(text(response)).as(tool).contains("read-only mode");
            }
            jenkins.waitUntilNoActivityUpTo(MIN_1);
            assertThat(project.getLastBuild()).isNull();
        }
    }

    @McpClientTest
    void readToolsStillWork(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        jenkins.createFreeStyleProject("visible-job");
        McpServerConfiguration.get().setReadOnly(true);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            var getJob = client.callTool(new McpSchema.CallToolRequest("getJob", Map.of("jobFullName", "visible-job")));
            assertThat(getJob.isError()).isFalse();
            assertThat(text(getJob)).contains("visible-job");

            var programmatic = client.callTool(new McpSchema.CallToolRequest(PROGRAMMATIC_READ_TOOL, Map.of()));
            assertThat(programmatic.isError()).isNotEqualTo(Boolean.TRUE);
            assertThat(text(programmatic)).contains("from-programmatic-read");
        }
    }

    @McpClientTest
    void switchingTakesEffectWithoutRestart(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            assertThat(toolNames(client.listTools())).contains("triggerBuild");

            McpServerConfiguration.get().setReadOnly(true);
            assertThat(toolNames(client.listTools())).doesNotContain("triggerBuild");

            McpServerConfiguration.get().setReadOnly(false);
            assertThat(toolNames(client.listTools())).contains("triggerBuild");
        }
    }

    @McpClientTest
    void switchingNotifiesConnectedClients(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        var changes = new LinkedBlockingQueue<Set<String>>();
        try (var client = jenkinsMcpClientBuilder
                .jenkins(jenkins)
                .toolsChangeConsumer(tools ->
                        changes.add(tools.stream().map(McpSchema.Tool::name).collect(Collectors.toSet())))
                .build()) {
            assertThat(toolNames(client.listTools())).contains("triggerBuild");

            McpServerConfiguration.get().setReadOnly(true);
            assertThat(changes.poll(30, TimeUnit.SECONDS))
                    .as("tool list after switching read-only mode on")
                    .isNotNull()
                    .doesNotContain("triggerBuild")
                    .contains("getJob");

            McpServerConfiguration.get().setReadOnly(false);
            assertThat(changes.poll(30, TimeUnit.SECONDS))
                    .as("tool list after switching read-only mode off")
                    .isNotNull()
                    .contains("triggerBuild");

            // Saving without a change sends nothing.
            McpServerConfiguration.get().setReadOnly(false);
            assertThat(changes.poll(2, TimeUnit.SECONDS)).isNull();
        }
    }

    @Test
    void statelessHidesAndRefusesWriteTools(JenkinsRule jenkins) throws Exception {
        FreeStyleProject project = jenkins.createFreeStyleProject("job");
        McpServerConfiguration.get().setReadOnly(true);

        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(toolNames(client.listTools()))
                    .doesNotContainAnyElementsOf(HIDDEN_IN_READ_ONLY_MODE)
                    .contains("getJob", "getBuild", PROGRAMMATIC_READ_TOOL);

            var response = client.callTool("triggerBuild", Map.of("jobFullName", project.getFullName()));
            assertThat(response.isError()).isTrue();
            assertThat(text(response)).contains("read-only mode");
            var programmatic = client.callTool(PROGRAMMATIC_WRITE_TOOL, Map.of());
            assertThat(programmatic.isError()).isTrue();

            assertThat(client.callTool("getJob", Map.of("jobFullName", "job")).isError())
                    .isFalse();
        }
        jenkins.waitUntilNoActivityUpTo(MIN_1);
        assertThat(project.getLastBuild()).isNull();
    }

    @Test
    void callersWithoutReadDoNotLearnAboutReadOnlyMode(JenkinsRule jenkins) throws Exception {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(
                new MockAuthorizationStrategy().grant(Jenkins.READ).everywhere().to("reader"));
        McpServerConfiguration.get().setReadOnly(true);

        String noRead = "Basic " + Base64.getEncoder().encodeToString("nobody:nobody".getBytes(StandardCharsets.UTF_8));
        try (var client = new StatelessMcpTestClient(jenkins, noRead)) {
            var response = client.callTool("triggerBuild", Map.of("jobFullName", "job"));
            assertThat(response.isError()).isTrue();
            assertThat(text(response)).doesNotContain("read-only mode");
        }

        String reader = "Basic " + Base64.getEncoder().encodeToString("reader:reader".getBytes(StandardCharsets.UTF_8));
        try (var client = new StatelessMcpTestClient(jenkins, reader)) {
            var response = client.callTool("triggerBuild", Map.of("jobFullName", "job"));
            assertThat(response.isError()).isTrue();
            assertThat(text(response)).contains("read-only mode");
        }
    }

    @Test
    void modernClientsSeeOnlyReadOnlyTools(JenkinsRule jenkins) throws Exception {
        McpServerConfiguration.get().setReadOnly(true);
        URI root = jenkins.getURL().toURI();

        for (URI endpoint :
                List.of(root.resolve(Endpoint.MCP_SERVER_STREAMABLE), root.resolve(Endpoint.MCP_SERVER_STATELESS))) {
            McpSyncClient client = McpClient.sync(
                            HttpClientMcpTransport.builder(endpoint).build())
                    .build();
            var names = client.tools().list().tools().stream()
                    .map(io.modelcontextprotocol.modern.McpSchema.Tool::name)
                    .toList();
            assertThat(names)
                    .as(endpoint.toString())
                    .doesNotContainAnyElementsOf(HIDDEN_IN_READ_ONLY_MODE)
                    .contains("getJob", "getBuild");

            // The client builds a call from the listed definition; pass one so the server gets to answer.
            var hidden = io.modelcontextprotocol.modern.McpSchema.Tool.builder("triggerBuild", Map.of("type", "object"))
                    .build();
            assertThatThrownBy(() -> client.tool(hidden).call())
                    .as(endpoint.toString())
                    .hasMessageContaining("Unknown tool");
        }
    }

    @Test
    void systemPropertyForcesReadOnlyMode(JenkinsRule jenkins) throws Exception {
        boolean previous = Endpoint.READ_ONLY;
        Endpoint.READ_ONLY = true;
        try {
            assertThat(McpServerConfiguration.get().isReadOnly()).isFalse();
            assertThat(McpServerConfiguration.isReadOnlyModeEnabled()).isTrue();
            assertThat(McpServerConfiguration.get().isReadOnlyForcedBySystemProperty())
                    .isTrue();

            try (var client = new StatelessMcpTestClient(jenkins)) {
                assertThat(toolNames(client.listTools()))
                        .doesNotContainAnyElementsOf(HIDDEN_IN_READ_ONLY_MODE)
                        .contains("getJob");
                assertThat(client.callTool("triggerBuild", Map.of("jobFullName", "nope"))
                                .isError())
                        .isTrue();
            }
        } finally {
            Endpoint.READ_ONLY = previous;
        }
        assertThat(McpServerConfiguration.isReadOnlyModeEnabled()).isFalse();
    }

    /** Adapted from jenkinsci/mcp-server-plugin#332. */
    @Test
    void isReadOnlyToolJudgesProgrammaticTools(JenkinsRule jenkins) {
        var read =
                programmaticTool("customRead", new McpSchema.ToolAnnotations(null, true, false, null, null, null), "");
        var write =
                programmaticTool("customWrite", new McpSchema.ToolAnnotations(null, false, true, null, null, null), "");
        var unannotated = programmaticTool("customUnannotated", null, "");

        assertThat(Endpoint.isReadOnlyTool(candidate("customRead", read))).isTrue();
        assertThat(Endpoint.isReadOnlyTool(candidate("customWrite", write))).isFalse();
        assertThat(Endpoint.isReadOnlyTool(candidate("customUnannotated", unannotated)))
                .isFalse();
        assertThat(Endpoint.isReadOnlyTool(candidate("noSpec", null))).isFalse();
    }

    private static Endpoint.ToolCandidate candidate(String name, McpServerFeatures.SyncToolSpecification spec) {
        return new Endpoint.ToolCandidate(name, 0, false, false, null, null, spec, name);
    }

    static Set<String> toolNames(McpSchema.ListToolsResult result) {
        Set<String> names = new HashSet<>();
        result.tools().forEach(tool -> names.add(tool.name()));
        return names;
    }

    static String text(McpSchema.CallToolResult result) {
        StringBuilder text = new StringBuilder();
        for (McpSchema.Content content : result.content()) {
            if (content instanceof McpSchema.TextContent textContent) {
                text.append(textContent.text());
            }
        }
        return text.toString();
    }

    private static McpServerFeatures.SyncToolSpecification programmaticTool(
            String name, McpSchema.ToolAnnotations annotations, String result) {
        var tool = McpSchema.Tool.builder()
                .name(name)
                .description("Programmatic tool for read-only mode tests")
                .annotations(annotations)
                .inputSchema(new McpSchema.JsonSchema("object", Map.of(), List.of(), null, null, null))
                .build();
        return McpServerFeatures.SyncToolSpecification.builder()
                .tool(tool)
                .callHandler((exchange, request) -> McpSchema.CallToolResult.builder()
                        .addTextContent(result)
                        .build())
                .build();
    }

    /** Programmatic tools, as another plugin would contribute them. */
    @TestExtension
    public static class ProgrammaticTools implements McpServerExtension {
        @Override
        public List<McpServerFeatures.SyncToolSpecification> getSyncTools() {
            return List.of(
                    // no annotations at all: treated as a tool that changes Jenkins
                    programmaticTool(PROGRAMMATIC_WRITE_TOOL, null, "from-programmatic-write"),
                    programmaticTool(
                            PROGRAMMATIC_READ_TOOL,
                            new McpSchema.ToolAnnotations(null, true, false, true, false, null),
                            "from-programmatic-read"));
        }
    }
}
