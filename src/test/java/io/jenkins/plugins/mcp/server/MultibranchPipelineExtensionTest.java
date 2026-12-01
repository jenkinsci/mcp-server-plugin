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

package io.jenkins.plugins.mcp.server.extensions;

import static io.jenkins.plugins.mcp.server.junit.TestUtils.MIN_1;
import static org.assertj.core.api.Assertions.assertThat;

import hudson.model.Cause;
import hudson.model.Item;
import hudson.model.Result;
import io.jenkins.plugins.mcp.server.extensions.MultibranchPipelineExtension.ScanResult;
import io.jenkins.plugins.mcp.server.extensions.MultibranchPipelineExtension.ScanStatus;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestUtils;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import jenkins.branch.BranchSource;
import jenkins.model.Jenkins;
import jenkins.scm.impl.mock.MockLatency;
import jenkins.scm.impl.mock.MockSCMController;
import jenkins.scm.impl.mock.MockSCMDiscoverBranches;
import jenkins.scm.impl.mock.MockSCMSource;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import tools.jackson.databind.json.JsonMapper;

@WithJenkins
class MultibranchPipelineExtensionTest {

    private static final String TOOL = "scanMultibranchPipeline";
    private static final JsonMapper MAPPER = new JsonMapper();

    @McpClientTest
    void discoversBranchAndReusesRunningScan(JenkinsRule jenkins, JenkinsMcpClientBuilder builder) throws Exception {
        var folder = jenkins.createFolder("team");
        var project = folder.createProject(WorkflowMultiBranchProject.class, "repo");
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .to("scanner")
                .grant(Item.READ)
                .onItems(folder)
                .to("scanner")
                .grant(Item.READ, Item.BUILD)
                .onItems(project)
                .to("scanner"));

        var indexingStarted = new CountDownLatch(1);
        var finishIndexing = new CountDownLatch(1);
        try (var scm = MockSCMController.create().withLatency(new MockLatency() {
            @Override
            public void apply() throws InterruptedException {
                indexingStarted.countDown();
                finishIndexing.await();
            }
        })) {
            scm.createRepository("repo");
            scm.createBranch("repo", "feature");
            scm.addFile(
                    "repo", "feature", "First commit", "Jenkinsfile", "echo 'hello'".getBytes(StandardCharsets.UTF_8));
            configureSource(project, scm);
            assertThat(project.getItem("feature")).isNull();

            try (var client = clientAs(jenkins, builder, "scanner")) {
                assertThat(TestUtils.findToolByName(client.listTools(), TOOL)).isNotNull();
                var scheduled = scan(client, project);
                assertThat(scheduled.status()).isEqualTo(ScanStatus.SCHEDULED);
                assertThat(scheduled.queueId()).isPositive();
                assertThat(scheduled.scanUrl()).isEqualTo(jenkins.getURL() + "job/team/job/repo/indexing/");

                assertThat(indexingStarted.await(30, TimeUnit.SECONDS)).isTrue();
                assertThat(scan(client, project))
                        .isEqualTo(new ScanResult(ScanStatus.ALREADY_RUNNING, null, scheduled.scanUrl()));
                assertThat(jenkins.jenkins.getQueue().getItem(project)).isNull();
                assertThat(project.getIndexing().getCauses())
                        .singleElement()
                        .isInstanceOfSatisfying(
                                Cause.UserIdCause.class,
                                cause -> assertThat(cause.getUserId()).isEqualTo("scanner"));
            } finally {
                finishIndexing.countDown();
            }

            jenkins.waitUntilNoActivityUpTo(MIN_1);
            assertThat(project.getIndexing().getResult()).isEqualTo(Result.SUCCESS);
            var branch = project.getItem("feature");
            assertThat(branch).isNotNull();
            assertThat(branch.getLastBuild()).isNotNull();
            assertThat(branch.getLastBuild().getResult()).isEqualTo(Result.SUCCESS);
        }
    }

    @McpClientTest
    void reusesQueuedScan(JenkinsRule jenkins, JenkinsMcpClientBuilder builder) throws Exception {
        var project = jenkins.createProject(WorkflowMultiBranchProject.class, "repo");
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin"));
        try (var scm = MockSCMController.create();
                var client = clientAs(jenkins, builder, "admin")) {
            scm.createRepository("repo");
            configureSource(project, scm);
            var queue = jenkins.jenkins.getQueue();
            var queued = project.scheduleBuild2(120);
            assertThat(queued).isNotNull();
            try {
                var result = scan(client, project);
                assertThat(result.status()).isEqualTo(ScanStatus.ALREADY_QUEUED);
                assertThat(result.queueId()).isEqualTo(queued.getId());
                var details =
                        client.callTool(new McpSchema.CallToolRequest("getQueueItem", Map.of("id", result.queueId())));
                assertThat(details.isError()).isFalse();
                assertThat(queue.getItems(project)).containsExactly(queued);
            } finally {
                queue.cancel(queued);
            }
        }
    }

    @McpClientTest
    void reportsInvalidTargetsAndMissingPermissions(JenkinsRule jenkins, JenkinsMcpClientBuilder builder)
            throws Exception {
        var emptyProject = jenkins.createProject(WorkflowMultiBranchProject.class, "empty");
        var hiddenProject = jenkins.createProject(WorkflowMultiBranchProject.class, "hidden");
        var freestyle = jenkins.createFreeStyleProject("freestyle");
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader", "scanner")
                .grant(Item.READ)
                .onItems(emptyProject, freestyle)
                .to("reader", "scanner")
                .grant(Item.BUILD)
                .onItems(emptyProject)
                .to("scanner"));

        try (var client = clientAs(jenkins, builder, "reader")) {
            assertError(client, Map.of("jobFullName", "empty"), "Job/Build");
            assertError(client, Map.of("jobFullName", hiddenProject.getFullName()), "No readable Jenkins item found");
            assertError(client, Map.of("jobFullName", "missing"), "No readable Jenkins item found");
            assertError(client, Map.of("jobFullName", "freestyle"), "is not a Multibranch Pipeline");
            assertError(client, Map.of(), "required property 'jobFullName'");
            assertError(client, Map.of("jobFullName", "  "), "jobFullName is required");
        }
        try (var client = clientAs(jenkins, builder, "scanner")) {
            assertError(client, Map.of("jobFullName", "empty"), "have a branch source");
        }
        assertThat(jenkins.jenkins.getQueue().getItems()).isEmpty();
    }

    private static void configureSource(WorkflowMultiBranchProject project, MockSCMController scm) throws Exception {
        project.getSourcesList()
                .add(new BranchSource(new MockSCMSource(scm.getId(), "repo", List.of(new MockSCMDiscoverBranches()))));
    }

    private static ScanResult scan(McpSyncClient client, WorkflowMultiBranchProject project) {
        var response =
                client.callTool(new McpSchema.CallToolRequest(TOOL, Map.of("jobFullName", project.getFullName())));
        assertThat(response.isError()).as("%s", response.content()).isFalse();
        return MAPPER.convertValue(response.structuredContent(), ScanResult.class);
    }

    private static void assertError(McpSyncClient client, Map<String, Object> arguments, String message) {
        var response = client.callTool(new McpSchema.CallToolRequest(TOOL, arguments));
        assertThat(response.isError()).isTrue();
        assertThat(response.content())
                .singleElement()
                .isInstanceOfSatisfying(
                        McpSchema.TextContent.class,
                        content -> assertThat(content.text()).contains(message));
    }

    private static McpSyncClient clientAs(JenkinsRule jenkins, JenkinsMcpClientBuilder builder, String user) {
        String credentials = Base64.getEncoder().encodeToString((user + ":" + user).getBytes(StandardCharsets.UTF_8));
        return builder.jenkins(jenkins)
                .requestCustomizer((request, method, endpoint, body, context) ->
                        request.setHeader("Authorization", "Basic " + credentials))
                .build();
    }
}
