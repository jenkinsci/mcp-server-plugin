/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, the MCP Server Plugin contributors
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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.JsonPath;
import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Result;
import hudson.model.User;
import hudson.security.ACL;
import io.jenkins.plugins.mcp.server.extensions.BuildLogsExtension.BuildLogResponse;
import io.jenkins.plugins.mcp.server.extensions.PipelineStagesExtension.PipelineStage;
import io.jenkins.plugins.mcp.server.extensions.PipelineStagesExtension.PipelineStagesResponse;
import io.jenkins.plugins.mcp.server.extensions.PipelineStagesExtension.StageStatus;
import io.jenkins.plugins.mcp.server.extensions.PipelineStagesExtension.StageType;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
class PipelineStagesExtensionTest {

    /** The build of the issue: one stage fails, and the stages after it, a parallel group among them, are skipped. */
    private static final String DECLARATIVE_FAILURE = """
            pipeline {
              agent any
              stages {
                stage('Checkout') {
                  steps { echo 'checking out' }
                }
                stage('Code Compilation') {
                  steps {
                    echo 'compiling'
                    sh 'echo "Task :app:compileJava FAILED"; echo "BUILD FAILED in 4m 48s"; exit 1'
                  }
                }
                stage('Tests') {
                  parallel {
                    stage('Tests With Device') {
                      steps { echo 'device tests' }
                    }
                    stage('Nexus') {
                      steps { echo 'nexus upload' }
                    }
                  }
                }
                stage('Deploy') {
                  steps { echo 'deploying' }
                }
              }
            }
            """;

    @McpClientTest
    void declarativeStageFailureSkipsTheLaterStages(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "declarative");
        job.setDefinition(new CpsFlowDefinition(DECLARATIVE_FAILURE, true));
        WorkflowRun build = jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0));

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            var response = client.callTool(new McpSchema.CallToolRequest(
                    "getPipelineStages", Map.of("jobFullName", "declarative", "buildNumber", build.getNumber())));
            assertThat(response.isError()).isFalse();
            String json = ((McpSchema.TextContent) response.content().get(0)).text();
            var result = JsonPath.using(Configuration.defaultConfiguration()).parse(json);
            assertThat(result.read("$.result.buildNumber", Integer.class)).isEqualTo(build.getNumber());
            assertThat(result.read("$.result.building", Boolean.class)).isFalse();
            List<Map<String, Object>> stages = result.read("$.result.stages");

            Map<String, Object> checkout = stageNamed(stages, "Checkout", "STAGE");
            assertThat(checkout.get("status")).isEqualTo("SUCCESS");
            assertThat(checkout.get("parentId")).isNull();
            assertThat(checkout.get("errorMessage")).isNull();

            Map<String, Object> compilation = stageNamed(stages, "Code Compilation", "STAGE");
            assertThat(compilation.get("status")).isEqualTo("FAILURE");
            assertThat(compilation.get("errorMessage")).isEqualTo("script returned exit code 1");
            assertThat(((Number) compilation.get("startTimeMillis")).longValue())
                    .isGreaterThanOrEqualTo(((Number) checkout.get("startTimeMillis")).longValue());
            assertThat(((Number) compilation.get("durationMillis")).longValue()).isGreaterThanOrEqualTo(0);

            Map<String, Object> tests = stageNamed(stages, "Tests", "STAGE");
            assertThat(tests.get("status")).isEqualTo("SKIPPED");
            assertThat(stageNamed(stages, "Deploy", "STAGE").get("status")).isEqualTo("SKIPPED");

            // The log says "Failed in branch" for these; they were skipped, and must not carry the error.
            for (String name : List.of("Tests With Device", "Nexus")) {
                List<Map<String, Object>> entries = stages.stream()
                        .filter(stage -> name.equals(stage.get("name")))
                        .toList();
                assertThat(entries).isNotEmpty();
                for (Map<String, Object> entry : entries) {
                    assertThat(entry.get("status")).as(name).isEqualTo("SKIPPED");
                    assertThat(entry.get("errorMessage")).as(name).isNull();
                }
                Map<String, Object> branch = stageNamed(stages, name, "PARALLEL_BRANCH");
                assertThat(branch.get("parentId")).isEqualTo(tests.get("id"));
            }

            var logResponse = client.callTool(new McpSchema.CallToolRequest(
                    "getStageLog",
                    Map.of(
                            "jobFullName",
                            "declarative",
                            "buildNumber",
                            build.getNumber(),
                            "stageId",
                            compilation.get("id"),
                            "skip",
                            -4)));
            assertThat(logResponse.isError()).isFalse();
            var log = JsonPath.using(Configuration.defaultConfiguration())
                    .parse(((McpSchema.TextContent) logResponse.content().get(0)).text());
            List<String> lines = log.read("$.result.lines");
            // The last 4 lines of the stage, which hold the sh output and the commands it traced.
            assertThat(lines).hasSize(4).contains("Task :app:compileJava FAILED", "BUILD FAILED in 4m 48s");
            assertThat(lines).noneMatch(line -> line.contains("checking out"));
            int totalLines = log.read("$.result.totalLines", Integer.class);
            assertThat(log.read("$.result.startLine", Integer.class)).isEqualTo(totalLines - 3);
            assertThat(log.read("$.result.hasMoreContent", Boolean.class)).isFalse();
        }
    }

    @Test
    void parallelBranchesAndNestedStages(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "parallel");
        job.setDefinition(new CpsFlowDefinition("""
                stage('Build') {
                  echo 'BUILD-LOG'
                }
                stage('Test') {
                  parallel(
                    unit: {
                      echo 'UNIT-1'
                      echo 'UNIT-2'
                      echo 'UNIT-3'
                    },
                    integration: {
                      stage('Integration DB') {
                        echo 'INTEGRATION-LOG'
                        unstable 'flaky database'
                      }
                    },
                    lint: {
                      echo 'LINT-LOG'
                      error 'lint found 3 problems'
                    }
                  )
                }
                """, true));
        WorkflowRun build = jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0));
        var extension = ExtensionList.lookupSingleton(PipelineStagesExtension.class);

        PipelineStagesResponse response = extension.getPipelineStages("parallel", build.getNumber());
        List<PipelineStage> stages = response.stages();
        assertThat(stages)
                .extracting(PipelineStage::name)
                .containsExactly("Build", "Test", "unit", "integration", "lint", "Integration DB");

        PipelineStage buildStage = stage(stages, "Build");
        assertThat(buildStage.status()).isEqualTo(StageStatus.SUCCESS);
        assertThat(buildStage.parentId()).isNull();

        PipelineStage test = stage(stages, "Test");
        assertThat(test.status()).isEqualTo(StageStatus.FAILURE);
        assertThat(test.errorMessage()).isEqualTo("lint found 3 problems");

        PipelineStage unit = stage(stages, "unit");
        assertThat(unit.type()).isEqualTo(StageType.PARALLEL_BRANCH);
        assertThat(unit.parentId()).isEqualTo(test.id());
        assertThat(unit.status()).isEqualTo(StageStatus.SUCCESS);
        assertThat(unit.errorMessage()).isNull();

        PipelineStage integration = stage(stages, "integration");
        assertThat(integration.status()).isEqualTo(StageStatus.UNSTABLE);
        assertThat(integration.errorMessage()).isNull();
        PipelineStage integrationDb = stage(stages, "Integration DB");
        assertThat(integrationDb.type()).isEqualTo(StageType.STAGE);
        assertThat(integrationDb.parentId()).isEqualTo(integration.id());
        assertThat(integrationDb.status()).isEqualTo(StageStatus.UNSTABLE);

        PipelineStage lint = stage(stages, "lint");
        assertThat(lint.status()).isEqualTo(StageStatus.FAILURE);
        assertThat(lint.errorMessage()).isEqualTo("lint found 3 problems");

        // A branch's log holds only its own lines; its parent's log holds all of them.
        assertThat(extension
                        .getStageLog("parallel", build.getNumber(), unit.id(), null, null)
                        .lines())
                .containsExactly("UNIT-1", "UNIT-2", "UNIT-3");
        assertThat(extension
                        .getStageLog("parallel", build.getNumber(), test.id(), 0L, 100)
                        .lines())
                .contains("UNIT-1", "INTEGRATION-LOG", "LINT-LOG")
                .doesNotContain("BUILD-LOG");

        // Paging works as in getBuildLog.
        BuildLogResponse tail = extension.getStageLog("parallel", build.getNumber(), unit.id(), -2L, null);
        assertThat(tail.lines()).containsExactly("UNIT-2", "UNIT-3");
        assertThat(tail.totalLines()).isEqualTo(3);
        assertThat(tail.startLine()).isEqualTo(2);
        BuildLogResponse head = extension.getStageLog("parallel", build.getNumber(), unit.id(), 0L, 2);
        assertThat(head.lines()).containsExactly("UNIT-1", "UNIT-2");
        assertThat(head.hasMoreContent()).isTrue();
        assertThat(head.totalLines()).isEqualTo(-1);
        BuildLogResponse middle = extension.getStageLog("parallel", build.getNumber(), unit.id(), 1L, 1);
        assertThat(middle.lines()).containsExactly("UNIT-2");
        assertThat(middle.startLine()).isEqualTo(2);

        assertThatThrownBy(() -> extension.getStageLog("parallel", build.getNumber(), "999999", null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("no stage or parallel branch with id '999999'");
    }

    @Test
    void runningBuild(JenkinsRule jenkins) throws Exception {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "running");
        job.setDefinition(new CpsFlowDefinition("""
                stage('Prepare') {
                  echo 'PREPARED'
                }
                stage('Wait') {
                  echo 'WAITING-MARKER'
                  sleep(time: 600, unit: 'SECONDS')
                }
                stage('Never') {
                  echo 'never reached'
                }
                """, true));
        job.scheduleBuild2(0).waitForStart();
        await().atMost(60, SECONDS).until(() -> {
            WorkflowRun b = job.getLastBuild();
            return b != null && b.isBuilding() && b.getLog(100).stream().anyMatch(l -> l.contains("Sleeping for"));
        });
        WorkflowRun build = job.getLastBuild();
        var extension = ExtensionList.lookupSingleton(PipelineStagesExtension.class);
        try {
            PipelineStagesResponse response = extension.getPipelineStages("running", null);
            assertThat(response.buildNumber()).isEqualTo(build.getNumber());
            assertThat(response.building()).isTrue();
            // A scripted stage that has not started yet is not in the flow graph.
            assertThat(response.stages()).extracting(PipelineStage::name).containsExactly("Prepare", "Wait");
            assertThat(stage(response.stages(), "Prepare").status()).isEqualTo(StageStatus.SUCCESS);
            PipelineStage wait = stage(response.stages(), "Wait");
            assertThat(wait.status()).isEqualTo(StageStatus.IN_PROGRESS);
            assertThat(wait.durationMillis()).isGreaterThanOrEqualTo(0);
            assertThat(extension
                            .getStageLog("running", build.getNumber(), wait.id(), null, null)
                            .lines())
                    .contains("WAITING-MARKER");
        } finally {
            try (var ignored = ACL.as2(User.getById("alice", true).impersonate2())) {
                build.doStop();
            }
            await().atMost(30, SECONDS).until(() -> !build.isBuilding());
        }
        PipelineStage wait = stage(extension.getPipelineStages("running", null).stages(), "Wait");
        assertThat(wait.status()).isEqualTo(StageStatus.ABORTED);
        assertThat(wait.errorMessage()).isEqualTo("Aborted by alice");
    }

    @Test
    void notAPipeline(JenkinsRule jenkins) throws Exception {
        FreeStyleProject job = jenkins.createFreeStyleProject("freestyle");
        jenkins.buildAndAssertSuccess(job);
        var extension = ExtensionList.lookupSingleton(PipelineStagesExtension.class);
        assertThatThrownBy(() -> extension.getPipelineStages("freestyle", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not a Pipeline build");
        assertThat(extension.getPipelineStages("no-such-job", null)).isNull();
    }

    @Test
    void needsReadPermissionOnTheJob(JenkinsRule jenkins) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "secret");
        job.setDefinition(new CpsFlowDefinition("stage('Only') { echo 'SECRET-LOG' }", true));
        WorkflowRun build = jenkins.buildAndAssertSuccess(job);
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ)
                .everywhere()
                .to("outsider")
                .grant(Jenkins.READ, Item.READ)
                .everywhere()
                .to("reader"));
        var extension = ExtensionList.lookupSingleton(PipelineStagesExtension.class);
        String stageId;
        try (var ignored = ACL.as2(User.getById("reader", true).impersonate2())) {
            PipelineStagesResponse response = extension.getPipelineStages("secret", build.getNumber());
            assertThat(response.stages()).hasSize(1);
            stageId = response.stages().get(0).id();
            assertThat(extension
                            .getStageLog("secret", build.getNumber(), stageId, null, null)
                            .lines())
                    .contains("SECRET-LOG");
        }
        try (var ignored = ACL.as2(User.getById("outsider", true).impersonate2())) {
            assertThat(extension.getPipelineStages("secret", build.getNumber())).isNull();
            assertThat(extension.getStageLog("secret", build.getNumber(), stageId, null, null))
                    .isNull();
        }
    }

    private static Map<String, Object> stageNamed(List<Map<String, Object>> stages, String name, String type) {
        return stages.stream()
                .filter(stage -> name.equals(stage.get("name")) && type.equals(stage.get("type")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No " + type + " named " + name + " in " + stages));
    }

    private static PipelineStage stage(List<PipelineStage> stages, String name) {
        return stages.stream()
                .filter(stage -> stage.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No stage named " + name + " in " + stages));
    }
}
