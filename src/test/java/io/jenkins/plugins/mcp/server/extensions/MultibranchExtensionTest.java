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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import hudson.ExtensionList;
import hudson.model.Item;
import hudson.model.Queue;
import hudson.model.TaskListener;
import hudson.model.User;
import hudson.model.queue.CauseOfBlockage;
import hudson.model.queue.QueueTaskDispatcher;
import hudson.security.ACL;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.IOException;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import jenkins.branch.BranchSource;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import jenkins.scm.api.SCMHeadEvent;
import jenkins.scm.api.SCMHeadObserver;
import jenkins.scm.api.SCMSourceCriteria;
import jenkins.scm.impl.mock.MockSCMController;
import jenkins.scm.impl.mock.MockSCMSource;
import org.awaitility.Awaitility;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;

@WithJenkins
class MultibranchExtensionTest {

    private static final String BUILDER_USER = "builder";

    @McpClientTest
    void testMcpToolCallScanMultibranchPipelineSuccess(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        var mbp = jenkins.createProject(WorkflowMultiBranchProject.class, "demo-mbp");
        setupBranchSource(mbp);
        secure(jenkins);

        try (var client = clientAsBuilder(jenkins, jenkinsMcpClientBuilder)) {
            McpSchema.CallToolRequest request =
                    new McpSchema.CallToolRequest("scanMultibranchPipeline", Map.of("jobFullName", "demo-mbp"));

            var response = client.callTool(request);
            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content().get(0).type()).isEqualTo("text");

            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                DocumentContext documentContext =
                        JsonPath.using(Configuration.defaultConfiguration()).parse(textContent.text());
                var contentMap = documentContext.read("$.result", Map.class);
                assertThat(contentMap).containsEntry("scheduled", true);
                assertThat(contentMap).containsEntry("jobFullName", "demo-mbp");
                assertThat(contentMap).containsEntry("message", "Branch indexing scheduled successfully");
                assertThat(contentMap.get("scanUrl").toString()).contains("demo-mbp");
                assertThat(contentMap.get("queueId")).isNotNull();
            });
        }

        // let the queued indexing finish, or Windows can't delete its open indexing.log at teardown
        jenkins.waitUntilNoActivity();
    }

    @McpClientTest
    void testMcpToolCallScanMultibranchPipelineInFolder(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        var folder = jenkins.createFolder("test-folder");
        var mbp = folder.createProject(WorkflowMultiBranchProject.class, "nested-mbp");
        setupBranchSource(mbp);
        secure(jenkins);

        try (var client = clientAsBuilder(jenkins, jenkinsMcpClientBuilder)) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "scanMultibranchPipeline", Map.of("jobFullName", "test-folder/nested-mbp"));

            var response = client.callTool(request);
            assertThat(response.isError()).isFalse();

            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                DocumentContext documentContext =
                        JsonPath.using(Configuration.defaultConfiguration()).parse(textContent.text());
                var contentMap = documentContext.read("$.result", Map.class);
                assertThat(contentMap).containsEntry("scheduled", true);
                assertThat(contentMap).containsEntry("jobFullName", "test-folder/nested-mbp");
                assertThat(contentMap.get("scanUrl").toString()).contains("test-folder");
                assertThat(contentMap.get("scanUrl").toString()).contains("nested-mbp");
            });
        }

        // let the queued indexing finish, or Windows can't delete its open indexing.log at teardown
        jenkins.waitUntilNoActivity();
    }

    @McpClientTest
    void testMcpToolCallScanProjectNotFound(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        secure(jenkins);

        try (var client = clientAsBuilder(jenkins, jenkinsMcpClientBuilder)) {
            McpSchema.CallToolRequest request =
                    new McpSchema.CallToolRequest("scanMultibranchPipeline", Map.of("jobFullName", "nonexistent-job"));

            var response = client.callTool(request);
            assertThat(response.isError()).isTrue();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("Project not found: nonexistent-job");
            });
        }
    }

    @McpClientTest
    void testMcpToolCallScanNotMultibranch(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        jenkins.createProject(WorkflowJob.class, "standard-pipeline");
        secure(jenkins);

        try (var client = clientAsBuilder(jenkins, jenkinsMcpClientBuilder)) {
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest(
                    "scanMultibranchPipeline", Map.of("jobFullName", "standard-pipeline"));

            var response = client.callTool(request);
            assertThat(response.isError()).isTrue();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content()).first().isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                assertThat(textContent.text()).contains("is not a Multibranch Pipeline or Organization Folder");
            });
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void testScanPermission(boolean allowBuild, JenkinsRule jenkins) throws Exception {
        var mbp = jenkins.createProject(WorkflowMultiBranchProject.class, "perm-mbp");
        setupBranchSource(mbp);
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        var authorization = new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ)
                .everywhere()
                .to(BUILDER_USER);
        if (allowBuild) {
            authorization.grant(Item.BUILD).everywhere().to(BUILDER_USER);
        }
        jenkins.jenkins.setAuthorizationStrategy(authorization);

        try (var ignored = ACL.as2(User.getById(BUILDER_USER, true).impersonate2())) {
            var extension = ExtensionList.lookupSingleton(MultibranchExtension.class);
            if (allowBuild) {
                var result = extension.scanMultibranchPipeline("perm-mbp");
                assertThat(result).isNotNull();
                assertThat(result.scheduled()).isTrue();
            } else {
                assertThatThrownBy(() -> extension.scanMultibranchPipeline("perm-mbp"))
                        .isInstanceOf(AccessDeniedException.class);
            }
        }

        // let the queued indexing finish, or Windows can't delete its open indexing.log at teardown
        jenkins.waitUntilNoActivity();
    }

    @McpClientTest
    void testMcpToolAnnotationsReflectDestructiveHint(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        secure(jenkins);

        try (var client = clientAsBuilder(jenkins, jenkinsMcpClientBuilder)) {
            var toolsResult = client.listTools();
            var scanTool = toolsResult.tools().stream()
                    .filter(tool -> "scanMultibranchPipeline".equals(tool.name()))
                    .findFirst()
                    .orElseThrow();
            assertThat(scanTool.annotations().readOnlyHint()).isFalse();
            assertThat(scanTool.annotations().destructiveHint()).isTrue();
        }
    }

    @Test
    void testScanMultibranchPipelineFallsBackToRelativeUrlWhenRootUrlUnset(JenkinsRule jenkins) throws Exception {
        var mbp = jenkins.createProject(WorkflowMultiBranchProject.class, "no-root-mbp");
        setupBranchSource(mbp);
        secure(jenkins);
        JenkinsLocationConfiguration.get().setUrl(null);
        assertThat(jenkins.jenkins.getRootUrl()).isNull();

        try (var ignored = ACL.as2(User.getById(BUILDER_USER, true).impersonate2())) {
            var extension = ExtensionList.lookupSingleton(MultibranchExtension.class);
            var result = extension.scanMultibranchPipeline("no-root-mbp");
            assertThat(result.scheduled()).isTrue();
            assertThat(result.scanUrl()).isEqualTo(mbp.getComputation().getUrl());
            assertThat(result.scanUrl()).doesNotStartWith("null");
        }

        // let the queued indexing finish, or Windows can't delete its open indexing.log at teardown
        jenkins.waitUntilNoActivity();
    }

    @Test
    void testConcurrentScanCallsDeduplicateWhileQueued(JenkinsRule jenkins) throws Exception {
        var mbp = jenkins.createProject(WorkflowMultiBranchProject.class, "queued-race-mbp");
        setupBranchSource(mbp);
        secure(jenkins);

        var dispatcher = ExtensionList.lookupSingleton(HoldInQueueDispatcher.class);
        var builder = User.getById(BUILDER_USER, true);
        var extension = ExtensionList.lookupSingleton(MultibranchExtension.class);

        try {
            var barrier = new CyclicBarrier(2);
            var executor = Executors.newFixedThreadPool(2);
            try {
                Callable<MultibranchExtension.ScanMultibranchPipelineResult> task = () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try (var ignored = ACL.as2(builder.impersonate2())) {
                        return extension.scanMultibranchPipeline("queued-race-mbp");
                    }
                };
                Future<MultibranchExtension.ScanMultibranchPipelineResult> f1 = executor.submit(task);
                Future<MultibranchExtension.ScanMultibranchPipelineResult> f2 = executor.submit(task);
                var results = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));

                var scheduledResults = results.stream()
                        .filter(MultibranchExtension.ScanMultibranchPipelineResult::scheduled)
                        .toList();
                var duplicateResults =
                        results.stream().filter(r -> !r.scheduled()).toList();
                assertThat(scheduledResults).hasSize(1);
                assertThat(duplicateResults).hasSize(1);

                Long queueId = scheduledResults.get(0).queueId();
                assertThat(queueId).isNotNull();
                assertThat(scheduledResults.get(0).message()).isEqualTo("Branch indexing scheduled successfully");
                assertThat(duplicateResults.get(0).message()).isEqualTo("Branch indexing is already queued");
                assertThat(duplicateResults.get(0).queueId()).isEqualTo(queueId);
                assertThat(jenkins.jenkins.getQueue().getItems(mbp)).hasSize(1);
            } finally {
                executor.shutdownNow();
            }
        } finally {
            dispatcher.release();
            jenkins.jenkins.getQueue().scheduleMaintenance();
            jenkins.waitUntilNoActivity();
        }
    }

    @Test
    void testConcurrentScanCallsDeduplicateAcrossExecutionStart(JenkinsRule jenkins) throws Exception {
        var mbp = jenkins.createProject(WorkflowMultiBranchProject.class, "running-race-mbp");
        BlockingMockSCMSource.reset();
        MockSCMController c = MockSCMController.create();
        c.createRepository("repo");
        c.createBranch("repo", "main");
        mbp.getSourcesList().add(new BranchSource(new BlockingMockSCMSource(c, "repo")));
        secure(jenkins);

        var builder = User.getById(BUILDER_USER, true);
        var extension = ExtensionList.lookupSingleton(MultibranchExtension.class);

        try {
            var barrier = new CyclicBarrier(2);
            var executor = Executors.newFixedThreadPool(2);
            try {
                Callable<MultibranchExtension.ScanMultibranchPipelineResult> task = () -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    try (var ignored = ACL.as2(builder.impersonate2())) {
                        return extension.scanMultibranchPipeline("running-race-mbp");
                    }
                };
                Future<MultibranchExtension.ScanMultibranchPipelineResult> f1 = executor.submit(task);
                Future<MultibranchExtension.ScanMultibranchPipelineResult> f2 = executor.submit(task);
                var results = List.of(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS));

                assertThat(BlockingMockSCMSource.scanStarted.await(10, TimeUnit.SECONDS))
                        .isTrue();

                var scheduledResults = results.stream()
                        .filter(MultibranchExtension.ScanMultibranchPipelineResult::scheduled)
                        .toList();
                var rejectedResults =
                        results.stream().filter(r -> !r.scheduled()).toList();
                assertThat(scheduledResults).hasSize(1);
                assertThat(scheduledResults.get(0).queueId()).isNotNull();
                assertThat(rejectedResults).hasSize(1);
                assertThat(rejectedResults.get(0).message())
                        .isIn("Branch indexing is already queued", "Branch indexing is currently in progress");

                Awaitility.await()
                        .atMost(10, TimeUnit.SECONDS)
                        .until(() -> mbp.getComputation().isBuilding());
                try (var ignored = ACL.as2(builder.impersonate2())) {
                    var whileBuilding = extension.scanMultibranchPipeline("running-race-mbp");
                    assertThat(whileBuilding.scheduled()).isFalse();
                    assertThat(whileBuilding.message()).isEqualTo("Branch indexing is currently in progress");
                    assertThat(whileBuilding.queueId()).isNull();
                }
            } finally {
                BlockingMockSCMSource.allowFinish.countDown();
                executor.shutdownNow();
            }
            jenkins.waitUntilNoActivity();
            assertThat(BlockingMockSCMSource.scanCount.get()).isEqualTo(1);
        } finally {
            BlockingMockSCMSource.allowFinish.countDown();
        }
    }

    @TestExtension("testConcurrentScanCallsDeduplicateWhileQueued")
    public static class HoldInQueueDispatcher extends QueueTaskDispatcher {
        private final AtomicBoolean hold = new AtomicBoolean(true);

        void release() {
            hold.set(false);
        }

        @Override
        public CauseOfBlockage canRun(Queue.Item item) {
            if (hold.get() && item.task instanceof WorkflowMultiBranchProject) {
                return CauseOfBlockage.fromMessage(
                        hudson.model.Messages._Queue_init()); // held deterministically for concurrency test
            }
            return null;
        }
    }

    public static class BlockingMockSCMSource extends MockSCMSource {
        static volatile CountDownLatch scanStarted = new CountDownLatch(1);
        static volatile CountDownLatch allowFinish = new CountDownLatch(1);
        static final AtomicInteger scanCount = new AtomicInteger();

        static void reset() {
            scanStarted = new CountDownLatch(1);
            allowFinish = new CountDownLatch(1);
            scanCount.set(0);
        }

        public BlockingMockSCMSource(MockSCMController controller, String repository) {
            super(controller, repository);
        }

        @Override
        protected void retrieve(
                SCMSourceCriteria criteria, SCMHeadObserver observer, SCMHeadEvent<?> event, TaskListener listener)
                throws IOException, InterruptedException {
            scanCount.incrementAndGet();
            scanStarted.countDown();
            if (!allowFinish.await(15, TimeUnit.SECONDS)) {
                throw new AssertionError("Timed out waiting for allowFinish latch");
            }
            super.retrieve(criteria, observer, event, listener);
        }
    }

    private static void secure(JenkinsRule jenkins) throws Exception {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ, Item.BUILD)
                .everywhere()
                .to(BUILDER_USER));
        jenkins.jenkins.save();
    }

    private static McpSyncClient clientAsBuilder(JenkinsRule jenkins, JenkinsMcpClientBuilder builder) {
        return builder.jenkins(jenkins)
                .requestCustomizer((httpRequestBuilder, method, endpoint, body, context) ->
                        httpRequestBuilder.setHeader("Authorization", basicAuth(BUILDER_USER)))
                .build();
    }

    private static void setupBranchSource(WorkflowMultiBranchProject mbp) throws Exception {
        MockSCMController c = MockSCMController.create();
        c.createRepository("repo");
        c.createBranch("repo", "main");
        mbp.getSourcesList().add(new BranchSource(new MockSCMSource(c, "repo")));
    }

    private static String basicAuth(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + user).getBytes());
    }
}
