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

package io.jenkins.plugins.mcp.server.extensions;

import static org.assertj.core.api.Assertions.assertThat;

import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Base64;
import java.util.Map;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@ExtendWith(TestCrumbIssuerMcpExtension.class)
@WithJenkins
public class ArtifactExtensionTest {

    @McpClientTest
    void testListArtifacts(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifacts");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'scan.log', text: 'hello world'\n"
                        + "  archiveArtifacts artifacts: '**/scan.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "listArtifacts", Map.of("jobFullName", project.getFullName(), "buildNumber", 1));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content().get(0).type()).isEqualTo("text");
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("Data retrieved successfully.");
                assertThat(textContent.text()).contains("scan.log");
                assertThat(textContent.text()).contains("/artifact/");
            });
        }
    }

    @McpClientTest
    void testListArtifactsNone(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-no-artifacts");
        project.setDefinition(new CpsFlowDefinition("node { echo 'nothing to archive' }", true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "listArtifacts", Map.of("jobFullName", project.getFullName(), "buildNumber", 1));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            assertThat(response.content())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            textContent -> assertThat(textContent.text())
                                    .contains("Search completed, but no results were found"));
        }
    }

    @McpClientTest
    void testListArtifactsMissingBuild(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-missing-build");
        project.setDefinition(new CpsFlowDefinition("node { echo 'hi' }", true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // Ask for a build number that does not exist.
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "listArtifacts", Map.of("jobFullName", project.getFullName(), "buildNumber", 999));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            assertThat(response.content())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            textContent -> assertThat(textContent.text())
                                    .contains("Search completed, but no results were found"));
        }
    }

    @McpClientTest
    void testGetArtifactContent(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-content");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'scan.log', text: 'hello world'\n"
                        + "  archiveArtifacts artifacts: '**/scan.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of("jobFullName", project.getFullName(), "buildNumber", 1, "artifactPath", "scan.log"));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("Data retrieved successfully.");
                assertThat(textContent.text()).contains("hello world");
                assertThat(textContent.text()).contains("\"encoding\":\"utf8\"");
                assertThat(textContent.text()).doesNotContain("\"truncated\":true");
            });
        }
    }

    @McpClientTest
    void testGetArtifactContentTruncated(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-truncate");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'big.log', text: 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'\n"
                        + "  archiveArtifacts artifacts: '**/big.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of(
                            "jobFullName",
                            project.getFullName(),
                            "buildNumber",
                            1,
                            "artifactPath",
                            "big.log",
                            "maxBytes",
                            5));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("\"truncated\":true");
                // Only 5 bytes of the 30-byte payload should be present.
                assertThat(textContent.text()).contains("\"content\":\"aaaaa\"");
            });
        }
    }

    @McpClientTest
    void testGetArtifactContentBinary(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-binary");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  sh 'printf \"\\\\377\\\\376\\\\000\" > blob.bin'\n"
                        + "  archiveArtifacts artifacts: '**/blob.bin', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of("jobFullName", project.getFullName(), "buildNumber", 1, "artifactPath", "blob.bin"));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            String expected = Base64.getEncoder().encodeToString(new byte[] {(byte) 0xFF, (byte) 0xFE, 0x00});
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("\"encoding\":\"base64\"");
                assertThat(textContent.text()).contains("\"content\":\"" + expected + "\"");
            });
        }
    }

    @McpClientTest
    void testGetArtifactContentNotFound(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-notfound");
        project.setDefinition(new CpsFlowDefinition("node { echo 'no artifacts' }", true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of(
                            "jobFullName",
                            project.getFullName(),
                            "buildNumber",
                            1,
                            "artifactPath",
                            "does-not-exist.log"));

            var response = client.callTool(request);

            assertThat(response.isError()).isTrue();
            assertThat(response.content())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            textContent -> assertThat(textContent.text()).contains("Artifact not found"));
        }
    }

    @McpClientTest
    void testGetArtifactContentMissingBuild(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-missing-build");
        project.setDefinition(new CpsFlowDefinition("node { echo 'hi' }", true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // Ask for a build number that does not exist.
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of("jobFullName", project.getFullName(), "buildNumber", 999, "artifactPath", "scan.log"));

            var response = client.callTool(request);

            assertThat(response.isError()).isTrue();
            assertThat(response.content())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            textContent -> assertThat(textContent.text()).contains("Build not found"));
        }
    }

    @McpClientTest
    void testGetArtifactContentLastBuild(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-last-build");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'scan.log', text: 'second build'\n"
                        + "  archiveArtifacts artifacts: '**/scan.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // No buildNumber: must resolve to the last build (#2).
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent", Map.of("jobFullName", project.getFullName(), "artifactPath", "scan.log"));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("second build");
            });
        }
    }

    @McpClientTest
    void testGetArtifactContentNonPositiveMaxBytesFallsBackToDefault(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-maxbytes-zero");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'scan.log', text: 'hello world'\n"
                        + "  archiveArtifacts artifacts: '**/scan.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // maxBytes <= 0 must be treated as "unset" and fall back to the default limit.
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of(
                            "jobFullName",
                            project.getFullName(),
                            "buildNumber",
                            1,
                            "artifactPath",
                            "scan.log",
                            "maxBytes",
                            0));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("hello world");
                assertThat(textContent.text()).doesNotContain("\"truncated\":true");
            });
        }
    }

    @McpClientTest
    void testGetArtifactContentDirectoryRejected(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-dir-path");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  dir('reports') {\n"
                        + "    writeFile file: 'inner.txt', text: 'nested'\n"
                        + "  }\n"
                        + "  archiveArtifacts artifacts: 'reports/**', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // Point at the archived directory itself, not a file inside it.
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of("jobFullName", project.getFullName(), "buildNumber", 1, "artifactPath", "reports"));

            var response = client.callTool(request);

            assertThat(response.isError()).isTrue();
            assertThat(response.content())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            textContent -> assertThat(textContent.text()).contains("is a directory"));
        }
    }
}
