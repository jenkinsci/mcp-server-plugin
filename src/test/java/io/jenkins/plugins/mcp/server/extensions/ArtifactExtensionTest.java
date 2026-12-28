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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import hudson.ExtensionList;
import hudson.model.Item;
import hudson.model.Run;
import hudson.model.User;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Base64;
import java.util.Map;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;

@ExtendWith(TestCrumbIssuerMcpExtension.class)
@WithJenkins
public class ArtifactExtensionTest {

    @McpClientTest
    void testGetBuildIncludesArtifactsWhenRequested(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-getbuild-artifacts");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'scan.log', text: 'hello world'\n"
                        + "  archiveArtifacts artifacts: '**/scan.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // Opt in: the build's artifacts come along.
            McpSchema.CallToolRequest withArtifacts = new McpSchema.CallToolRequest(
                    "getBuild",
                    Map.of("jobFullName", project.getFullName(), "buildNumber", 1, "includeArtifacts", true));

            var response = client.callTool(withArtifacts);

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("\"build\"");
                assertThat(textContent.text()).contains("scan.log");
                assertThat(textContent.text()).contains("/artifact/");
                assertThat(textContent.text()).contains("\"relativePath\":\"scan.log\"");
            });

            // Off by default: no artifact entries in the response.
            McpSchema.CallToolRequest withoutArtifacts = new McpSchema.CallToolRequest(
                    "getBuild", Map.of("jobFullName", project.getFullName(), "buildNumber", 1));

            var plain = client.callTool(withoutArtifacts);

            assertThat(plain.isError()).isFalse();
            assertThat(plain.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(plain.content()).isNotEmpty();
                assertThat(textContent.text()).contains("\"build\"");
                assertThat(textContent.text()).doesNotContain("scan.log");
            });

            // A build without archived artifacts reports an empty list, not an error.
            WorkflowJob empty = jenkins.createProject(WorkflowJob.class, "test-getbuild-no-artifacts");
            empty.setDefinition(new CpsFlowDefinition("node { echo 'nothing to archive' }", true));
            jenkins.buildAndAssertSuccess(empty);

            McpSchema.CallToolRequest emptyRequest = new McpSchema.CallToolRequest(
                    "getBuild", Map.of("jobFullName", empty.getFullName(), "buildNumber", 1, "includeArtifacts", true));
            var emptyResponse = client.callTool(emptyRequest);

            assertThat(emptyResponse.isError()).isFalse();
            assertThat(emptyResponse.content())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            textContent -> assertThat(textContent.text()).contains("\"artifacts\":[]"));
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

    @McpClientTest
    void testGetArtifactContentTraversalPathRejected(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-traversal");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'scan.log', text: 'hello world'\n"
                        + "  archiveArtifacts artifacts: '**/scan.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // ".." segments must be rejected regardless of the artifact manager.
            McpSchema.CallToolRequest badPath = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of("jobFullName", project.getFullName(), "buildNumber", 1, "artifactPath", "../outside.log"));
            var denied = client.callTool(badPath);
            assertThat(denied.isError()).isTrue();
            assertThat(denied.content())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            textContent -> assertThat(textContent.text()).contains("segments are not allowed"));

            // Absolute paths are rejected the same way.
            McpSchema.CallToolRequest absolutePath = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of("jobFullName", project.getFullName(), "buildNumber", 1, "artifactPath", "/etc/passwd"));
            var absolute = client.callTool(absolutePath);
            assertThat(absolute.isError()).isTrue();
            assertThat(absolute.content())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            textContent ->
                                    assertThat(textContent.text()).contains("must be relative to the archive root"));
        }
    }

    @McpClientTest
    void testGetArtifactContentPagesWithOffset(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-offset");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'big.log', text: 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'\n"
                        + "  archiveArtifacts artifacts: '**/big.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // First page: bytes 0-4 of the 30-byte file.
            McpSchema.CallToolRequest first = new McpSchema.CallToolRequest(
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
            var firstResponse = client.callTool(first);
            assertThat(firstResponse.isError()).isFalse();
            assertThat(firstResponse.content())
                    .first()
                    .isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                        assertThat(textContent.text()).contains("\"content\":\"aaaaa\"");
                        assertThat(textContent.text()).contains("\"truncated\":true");
                        assertThat(textContent.text()).contains("\"bytesReturned\":5");
                    });

            // Middle page: bytes 10-14.
            McpSchema.CallToolRequest middle = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of(
                            "jobFullName",
                            project.getFullName(),
                            "buildNumber",
                            1,
                            "artifactPath",
                            "big.log",
                            "maxBytes",
                            5,
                            "offset",
                            10));
            var middleResponse = client.callTool(middle);
            assertThat(middleResponse.isError()).isFalse();
            assertThat(middleResponse.content())
                    .first()
                    .isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                        assertThat(textContent.text()).contains("\"content\":\"aaaaa\"");
                        assertThat(textContent.text()).contains("\"truncated\":true");
                    });

            // Last page: bytes 25-29, nothing left afterwards.
            McpSchema.CallToolRequest last = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of(
                            "jobFullName",
                            project.getFullName(),
                            "buildNumber",
                            1,
                            "artifactPath",
                            "big.log",
                            "maxBytes",
                            5,
                            "offset",
                            25));
            var lastResponse = client.callTool(last);
            assertThat(lastResponse.isError()).isFalse();
            assertThat(lastResponse.content())
                    .first()
                    .isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                        assertThat(textContent.text()).contains("\"content\":\"aaaaa\"");
                        assertThat(textContent.text()).doesNotContain("\"truncated\":true");
                    });

            // Offset past the end of the file returns an empty page.
            McpSchema.CallToolRequest beyond = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of(
                            "jobFullName",
                            project.getFullName(),
                            "buildNumber",
                            1,
                            "artifactPath",
                            "big.log",
                            "offset",
                            99));
            var beyondResponse = client.callTool(beyond);
            assertThat(beyondResponse.isError()).isFalse();
            assertThat(beyondResponse.content())
                    .first()
                    .isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                        assertThat(textContent.text()).contains("\"content\":\"\"");
                        assertThat(textContent.text()).contains("\"bytesReturned\":0");
                        assertThat(textContent.text()).doesNotContain("\"truncated\":true");
                    });
        }
    }

    @McpClientTest
    void testGetArtifactContentUtf8CutMidCharacterStaysReadable(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        // "abééé" is 8 bytes: a, b, C3 A9, C3 A9, C3 A9. Cutting at 5 bytes splits the third é.
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-utf8-split");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n" + "  writeFile file: 'split.txt', text: 'ab\\u00e9\\u00e9\\u00e9'\n" + "  archiveArtifacts "
                        + "artifacts: '**/split.txt', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // Cut the third é in half: bytes 0-4 are a, b, C3 A9, C3.
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of(
                            "jobFullName",
                            project.getFullName(),
                            "buildNumber",
                            1,
                            "artifactPath",
                            "split.txt",
                            "maxBytes",
                            5));

            var response = client.callTool(request);

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                // The incomplete trailing é is dropped, so the page stays text instead of falling back to
                // base64 for the whole chunk.
                assertThat(textContent.text()).contains("\"encoding\":\"utf8\"");
                assertThat(textContent.text()).contains("\"content\":\"abé\"");
                assertThat(textContent.text()).contains("\"truncated\":true");
                // bytesReturned points at the character boundary, so pages concatenate seamlessly.
                assertThat(textContent.text()).contains("\"bytesReturned\":4");
            });

            // Resuming at bytesReturned delivers the remainder, reproducing the original file byte for byte.
            McpSchema.CallToolRequest rest = new McpSchema.CallToolRequest(
                    "getArtifactContent",
                    Map.of(
                            "jobFullName",
                            project.getFullName(),
                            "buildNumber",
                            1,
                            "artifactPath",
                            "split.txt",
                            "offset",
                            4));
            var restResponse = client.callTool(rest);
            assertThat(restResponse.isError()).isFalse();
            assertThat(restResponse.content())
                    .first()
                    .isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                        assertThat(textContent.text()).contains("\"content\":\"éé\"");
                        assertThat(textContent.text()).doesNotContain("\"truncated\":true");
                    });
        }
    }

    @McpClientTest
    void testGetArtifactContentMaxBytesIsCapped(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-cap");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'big.log', text: 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'\n"
                        + "  archiveArtifacts artifacts: '**/big.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        System.setProperty(ArtifactExtension.class.getName() + ".maxBytes.max", "10");
        try {
            try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
                // Ask for all 30 bytes; the controller must refuse to buffer more than the configured cap.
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
                                30));

                var response = client.callTool(request);

                assertThat(response.isError()).isFalse();
                assertThat(response.content())
                        .first()
                        .isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                            assertThat(textContent.text()).contains("\"content\":\"aaaaaaaaaa\"");
                            assertThat(textContent.text()).contains("\"bytesReturned\":10");
                            assertThat(textContent.text()).contains("\"truncated\":true");
                        });
            }
        } finally {
            System.clearProperty(ArtifactExtension.class.getName() + ".maxBytes.max");
        }
    }

    @Test
    void getArtifactContentEnforcesArtifactsPermissionWhenEnabled(JenkinsRule jenkins) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "test-artifact-permission");
        project.setDefinition(new CpsFlowDefinition(
                "node {\n"
                        + "  writeFile file: 'scan.log', text: 'hello world'\n"
                        + "  archiveArtifacts artifacts: '**/scan.log', fingerprint: false\n"
                        + "}",
                true));
        jenkins.buildAndAssertSuccess(project);

        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ)
                .everywhere()
                .to("reader")
                .grant(Jenkins.READ, Item.READ, Run.ARTIFACTS)
                .everywhere()
                .to("operator"));

        System.setProperty("hudson.security.ArtifactsPermission", "true");
        try {
            var extension = ExtensionList.lookupSingleton(ArtifactExtension.class);

            // Item.READ alone must not suffice once the artifacts permission is switched on.
            try (ACLContext ignored = ACL.as2(User.getById("reader", true).impersonate2())) {
                assertThatThrownBy(() -> extension.getArtifactContent(project.getFullName(), 1, "scan.log", null, null))
                        .isInstanceOf(AccessDeniedException.class);
            }

            // Run.ARTIFACTS holders keep working, matching core's behavior.
            try (ACLContext ignored = ACL.as2(User.getById("operator", true).impersonate2())) {
                var content = extension.getArtifactContent(project.getFullName(), 1, "scan.log", null, null);
                assertThat(content.getContent()).contains("hello world");
            }
        } finally {
            System.clearProperty("hudson.security.ArtifactsPermission");
        }
    }
}
