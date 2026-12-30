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

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.jenkins.plugins.mcp.server.junit.TestUtils;
import io.jenkins.plugins.mcp.server.tool.ToolResponse;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.spec.McpSchema;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import net.minidev.json.JSONArray;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
public class BuildLogExtensionTest {
    ObjectMapper objectMapper = new ObjectMapper();

    @ParameterizedTest
    @MethodSource("buildLogTestParameters")
    void testMcpToolCallGetBuildLog(
            Long skip,
            Integer limit,
            Integer expectedContentSize,
            boolean hasMoreContent,
            List<String> expectedLines,
            JenkinsMcpClientBuilder jenkinsMcpClientBuilder,
            JenkinsRule jenkins)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "demo-job");
        project.setDefinition(new CpsFlowDefinition("", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            if (limit != null) {
                params.put("limit", limit);
            }
            if (skip != null) {
                params.put("skip", skip);
            }
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest("getBuildLog", params);

            var response = client.callTool(request);
            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);
            response.content().forEach(content -> {
                assertThat(content.type()).isEqualTo("text");
                assertThat(content).isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                    DocumentContext documentContext =
                            JsonPath.using(Configuration.defaultConfiguration()).parse(textContent.text());
                    var contentMap = documentContext.read("$.result", Map.class);
                    assertThat((Boolean) contentMap.get("hasMoreContent"))
                            .matches(expected -> expected == hasMoreContent);

                    // Verify new fields exist
                    assertThat(contentMap.get("totalLines")).isNotNull();
                    assertThat(contentMap.get("startLine")).isNotNull();
                    assertThat(contentMap.get("endLine")).isNotNull();

                    JSONArray linesArray = (JSONArray) contentMap.get("lines");
                    assertThat(linesArray.size()).isEqualTo(expectedContentSize);
                    for (Object lineNode : linesArray) {
                        assertThat(((String) lineNode).trim()).isNotEmpty();
                    }
                    if (!expectedLines.isEmpty()) {
                        List lines = objectMapper.convertValue(linesArray, List.class);
                        assertThat(lines).isEqualTo(expectedLines);
                    }
                });
            });
        }
    }

    @McpClientTest
    void testMcpToolCallWithIncorrectBuildNumber(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "demo-job");
        project.setDefinition(new CpsFlowDefinition("", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            params.put("buildNumber", 100);

            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest("getBuildLog", params);

            var response = client.callTool(request);
            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);
            var contentMap = new ObjectMapper()
                    .readValue(((McpSchema.TextContent) response.content().get(0)).text(), Map.class);
            assertThat(contentMap.get("result")).isNull();
            assertThat((String) contentMap.get("message")).isEqualTo(ToolResponse.NO_DATA_MSG);
        }
    }

    static Stream<Arguments> buildLogTestParameters() {
        WorkflowRun workflowRun;
        // all lines Started;[Pipeline] Start of Pipeline;[Pipeline] End of Pipeline;Finished: SUCCESS
        // "Started;[Pipeline] Start of Pipeline;[Pipeline] End of Pipeline;Finished: SUCCESS"
        Stream<Arguments> baseArgs = Stream.of(
                Arguments.of(
                        null,
                        100,
                        4,
                        false,
                        List.of(
                                "Started",
                                "[Pipeline] Start of Pipeline",
                                "[Pipeline] End of Pipeline",
                                "Finished: SUCCESS")),
                Arguments.of(
                        1L,
                        100,
                        3,
                        false,
                        List.of("[Pipeline] Start of Pipeline", "[Pipeline] End of Pipeline", "Finished: SUCCESS")),
                Arguments.of(
                        null,
                        3,
                        3,
                        true,
                        List.of("Started", "[Pipeline] Start of Pipeline", "[Pipeline] End of Pipeline")),
                Arguments.of(-1L, 100, 1, false, List.of("Finished: SUCCESS")),
                Arguments.of(
                        -4L,
                        3,
                        3,
                        true,
                        List.of("Started", "[Pipeline] Start of Pipeline", "[Pipeline] End of Pipeline")),
                Arguments.of(-2L, 3, 2, false, List.of("[Pipeline] End of Pipeline", "Finished: SUCCESS")),
                Arguments.of(
                        -3L,
                        100,
                        3,
                        false,
                        List.of("[Pipeline] Start of Pipeline", "[Pipeline] End of Pipeline", "Finished: SUCCESS")),
                Arguments.of(-2L, 2, 2, false, List.of("[Pipeline] End of Pipeline", "Finished: SUCCESS")),
                Arguments.of(-1L, 10, 1, false, List.of("Finished: SUCCESS")),
                Arguments.of(-1L, -2, 2, true, List.of("[Pipeline] Start of Pipeline", "[Pipeline] End of Pipeline")),
                Arguments.of(2L, -2, 2, true, List.of("Started", "[Pipeline] Start of Pipeline")),
                // Test skip=0, limit<0: should return last -limit lines
                Arguments.of(0L, -2, 2, false, List.of("[Pipeline] End of Pipeline", "Finished: SUCCESS")),
                Arguments.of(0L, -1, 1, false, List.of("Finished: SUCCESS")));

        // 扩展成 2 倍：每组参数 + 两个不同的 McpClientProvider
        return TestUtils.appendMcpClientArgs(baseArgs);
    }

    @McpClientTest
    void testSearchBuildLog(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "search-test-job");
        // Create a job with predictable log output
        project.setDefinition(new CpsFlowDefinition(
                "echo 'Starting build'\n"
                        + "echo 'Building project'\n"
                        + "echo 'ERROR: Something went wrong'\n"
                        + "echo 'WARNING: Check configuration'\n"
                        + "echo 'Build completed'",
                true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // Test simple string search
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            params.put("pattern", "ERROR");
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest("searchBuildLog", params);

            var response = client.callTool(request);
            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);
            var content = response.content().get(0);
            assertThat(content.type()).isEqualTo("text");
            assertThat(content).isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                DocumentContext documentContext =
                        JsonPath.using(Configuration.defaultConfiguration()).parse(textContent.text());
                var contentMap = documentContext.read("$.result", Map.class);

                assertThat(contentMap.get("pattern")).isNotNull();
                assertThat((String) contentMap.get("pattern")).isEqualTo("ERROR");
                assertThat(contentMap.get("matchCount")).isNotNull();
                assertThat((Integer) contentMap.get("matchCount")).isGreaterThan(0);
                assertThat(contentMap.get("matches")).isNotNull();
            });
        }
    }

    @McpClientTest
    void testSearchBuildLogRejectsAnExpensivePattern(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        // A short pattern that never matches this line, but costs a lot to decide. The call should
        // come back as an error rather than keep working.
        String commaRichLine = "a,".repeat(30) + "X";
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "expensive-pattern-job");
        project.setDefinition(new CpsFlowDefinition("echo '" + commaRichLine + "'", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            params.put("pattern", "(.*,){11}P");
            params.put("useRegex", true);

            long start = System.nanoTime();
            var response = client.callTool(new McpSchema.CallToolRequest("searchBuildLog", params));
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;

            assertThat(response.isError()).isTrue();
            assertThat(response.content()).hasSize(1);
            assertThat(response.content().get(0))
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            text -> assertThat(text.text())
                                    .contains("too expensive")
                                    .contains("useRegex=false"));
            // Generous for CI; the point is that it returns at all.
            assertThat(elapsedMs).isLessThan(30_000L);
        }
    }

    @McpClientTest
    void testSearchBuildLogRejectsAnOverlongPattern(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "overlong-pattern-job");
        project.setDefinition(new CpsFlowDefinition("echo 'hello'", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            // Deeply nested patterns are slow to compile, so length is capped first.
            params.put("pattern", "(".repeat(600) + "a" + ")".repeat(600));
            params.put("useRegex", true);

            var response = client.callTool(new McpSchema.CallToolRequest("searchBuildLog", params));

            assertThat(response.isError()).isTrue();
            assertThat(response.content().get(0))
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            text -> assertThat(text.text()).contains("too long"));

            // The cap is only about compiling a regex, so plain text is unaffected.
            Map<String, Object> literalParams = new HashMap<>();
            literalParams.put("jobFullName", project.getFullName());
            literalParams.put("pattern", "z".repeat(1200));
            literalParams.put("useRegex", false);

            var literalResponse = client.callTool(new McpSchema.CallToolRequest("searchBuildLog", literalParams));
            assertThat(literalResponse.isError()).isFalse();
        }
    }

    @McpClientTest
    void testSearchBuildLogWithRegex(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "regex-test-job");
        project.setDefinition(
                new CpsFlowDefinition("echo 'Error 123'\n" + "echo 'Error 456'\n" + "echo 'Success'", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            params.put("pattern", "Error \\d+");
            params.put("useRegex", true);
            McpSchema.CallToolRequest request = new McpSchema.CallToolRequest("searchBuildLog", params);

            var response = client.callTool(request);
            assertThat(response.isError()).isFalse();
            assertThat(response.content()).hasSize(1);

            var content = response.content().get(0);
            assertThat(content.type()).isEqualTo("text");
            assertThat(content).isInstanceOfSatisfying(McpSchema.TextContent.class, textContent -> {
                DocumentContext documentContext =
                        JsonPath.using(Configuration.defaultConfiguration()).parse(textContent.text());
                var contentMap = documentContext.read("$.result", Map.class);

                assertThat((Boolean) contentMap.get("useRegex")).isTrue();
                assertThat((Integer) contentMap.get("matchCount")).isGreaterThanOrEqualTo(2);
            });
        }
    }

    /**
     * Small models routinely send scalars as strings: "true" for a boolean, "1" for an integer. The call should
     * still work, because the tool can read those just fine.
     */
    @McpClientTest
    void testSearchBuildLogAcceptsScalarsSentAsStrings(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "string-scalars-job");
        project.setDefinition(
                new CpsFlowDefinition("echo 'Error 123'\n" + "echo 'Error 456'\n" + "echo 'Success'", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            params.put("buildNumber", "1");
            params.put("pattern", "Error \\d+");
            params.put("useRegex", "true");
            params.put("ignoreCase", "false");
            params.put("maxMatches", "1");
            var response = client.callTool(new McpSchema.CallToolRequest("searchBuildLog", params));

            assertThat(response.isError())
                    .as("response: %s", response.content())
                    .isFalse();
            assertThat(response.content().get(0)).isInstanceOfSatisfying(McpSchema.TextContent.class, text -> {
                var result = JsonPath.using(Configuration.defaultConfiguration())
                        .parse(text.text())
                        .read("$.result", Map.class);
                assertThat((Boolean) result.get("useRegex")).isTrue();
                assertThat((Boolean) result.get("ignoreCase")).isFalse();
                // two lines match, so getting one back shows maxMatches was applied
                assertThat((Integer) result.get("matchCount")).isEqualTo(1);
            });
        }
    }

    /** Lenient on types, not on meaning: a string that is not a boolean is still refused. */
    @McpClientTest
    void testSearchBuildLogStillRejectsAStringThatIsNotABoolean(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "not-a-boolean-job");
        project.setDefinition(new CpsFlowDefinition("echo 'Error 123'", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            params.put("pattern", "Error");
            params.put("useRegex", "maybe");
            var response = client.callTool(new McpSchema.CallToolRequest("searchBuildLog", params));

            assertThat(response.isError()).isTrue();
            assertThat(response.content().get(0))
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            text -> assertThat(text.text()).contains("input validation failed"));
        }
    }

    @McpClientTest
    void testGetBuildLogCursorPagination(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "cursor-job");
        project.setDefinition(new CpsFlowDefinition("for (int i = 1; i <= 25; i++) { echo \"LINE-\" + i }", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // A single large read returns the whole log; forward reads do not compute the total.
            Map<String, Object> full = getBuildLogResult(client, project.getFullName(), 0L, 1000, null);
            List<String> fullLines = toStringList(full.get("lines"));
            assertThat(fullLines.size()).isGreaterThanOrEqualTo(25);
            assertThat((Boolean) full.get("hasMoreContent")).isFalse();
            assertThat(((Number) full.get("totalLines")).longValue()).isEqualTo(-1L);

            // Page through the same log 5 lines at a time using the returned cursor.
            List<String> paged = new ArrayList<>();
            String cursor = null;
            boolean more = true;
            int guard = 0;
            while (more && guard++ < 1000) {
                Map<String, Object> page = getBuildLogResult(client, project.getFullName(), 0L, 5, cursor);
                paged.addAll(toStringList(page.get("lines")));
                more = (Boolean) page.get("hasMoreContent");
                cursor = (String) page.get("nextCursor");
                if (cursor == null) {
                    break;
                }
            }
            assertThat(paged).isEqualTo(fullLines);
        }
    }

    @McpClientTest
    void testCursorBoundToBuildNumber(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "cursor-bind-job");
        project.setDefinition(new CpsFlowDefinition("for (int i = 1; i <= 5; i++) { echo \"A-\" + i }", true));
        project.scheduleBuild2(0).get();
        // Second build with different log content
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS)
                .until(() ->
                        project.getLastBuild() != null && project.getLastBuild().getNumber() == 2);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // Get a cursor from build #1
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            params.put("buildNumber", 1);
            params.put("limit", 2);
            Map<String, Object> page = readResult(client, "getBuildLog", params);
            String cursor = (String) page.get("nextCursor");
            assertThat(cursor).isNotNull();

            // Reusing it against build #2 must be rejected
            Map<String, Object> wrong = new HashMap<>();
            wrong.put("jobFullName", project.getFullName());
            wrong.put("buildNumber", 2);
            wrong.put("cursor", cursor);
            var response = client.callTool(new McpSchema.CallToolRequest("getBuildLog", wrong));
            assertThat(response.isError()).isTrue();
        }
    }

    @McpClientTest
    void testGetBuildLogRejectsCursorFromDifferentJob(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob jobA = jenkins.createProject(WorkflowJob.class, "cursor-scope-job-a");
        jobA.setDefinition(new CpsFlowDefinition("for (int i = 1; i <= 10; i++) { echo \"JOB-A-\" + i }", true));
        jobA.scheduleBuild2(0).get();

        WorkflowJob jobB = jenkins.createProject(WorkflowJob.class, "cursor-scope-job-b");
        jobB.setDefinition(new CpsFlowDefinition("for (int i = 1; i <= 10; i++) { echo \"JOB-B-\" + i }", true));
        jobB.scheduleBuild2(0).get();

        await().atMost(10, SECONDS).until(() -> jobA.getLastBuild() != null && jobB.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", jobA.getFullName());
            params.put("buildNumber", 1);
            params.put("limit", 2);
            Map<String, Object> page = readResult(client, "getBuildLog", params);
            String cursor = (String) page.get("nextCursor");
            assertThat(cursor).isNotNull();

            // Reusing jobA's cursor against jobB build #1 must be rejected
            Map<String, Object> wrongJob = new HashMap<>();
            wrongJob.put("jobFullName", jobB.getFullName());
            wrongJob.put("buildNumber", 1);
            wrongJob.put("cursor", cursor);
            var response = client.callTool(new McpSchema.CallToolRequest("getBuildLog", wrongJob));
            assertThat(response.isError()).isTrue();
        }
    }

    @McpClientTest
    void testGetBuildLogRejectsLegacyUnscopedCursor(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "cursor-legacy-job");
        project.setDefinition(new CpsFlowDefinition("for (int i = 1; i <= 10; i++) { echo \"LEGACY-\" + i }", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            String legacyCursor = java.util.Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString("1:10".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            Map<String, Object> params = new HashMap<>();
            params.put("jobFullName", project.getFullName());
            params.put("buildNumber", 1);
            params.put("cursor", legacyCursor);
            var response = client.callTool(new McpSchema.CallToolRequest("getBuildLog", params));
            assertThat(response.isError()).isTrue();
        }
    }

    @McpClientTest
    void testTailReadReportsExactTotalLines(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "tail-total-job");
        project.setDefinition(new CpsFlowDefinition("for (int i = 1; i <= 10; i++) { echo \"LINE-\" + i }", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            long total = project.getLastBuild().getLog(Integer.MAX_VALUE).size();

            // End-relative read: totalLines is exact, and only the last 3 lines are returned.
            Map<String, Object> tail = getBuildLogResult(client, project.getFullName(), 0L, -3, null);
            assertThat(toStringList(tail.get("lines"))).hasSize(3);
            assertThat(((Number) tail.get("totalLines")).longValue()).isEqualTo(total);
            assertThat(((Number) tail.get("endLine")).longValue()).isEqualTo(total);
        }
    }

    @McpClientTest
    void testEndRelativeReadFartherBackThanTheMaxLimit(
            JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "far-tail-job");
        project.setDefinition(new CpsFlowDefinition("for (int i = 1; i <= 30; i++) { echo \"LINE-\" + i }", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        String maxLimit = BuildLogsExtension.class.getName() + ".limit.max";
        String previous = System.clearProperty(maxLimit);
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // The windows as they are while the max limit is larger than the log.
            long[][] windows = {{-30, 5}, {-12, 5}, {-11, 5}, {-10, 5}, {-8, -5}, {Long.MIN_VALUE, 5}};
            List<Map<String, Object>> expected = new ArrayList<>();
            for (long[] w : windows) {
                expected.add(getBuildLogResult(client, project.getFullName(), w[0], (int) w[1], null));
            }
            assertThat(toStringList(expected.get(0).get("lines"))).hasSize(5);
            // A skip far before line 1 must not overflow: it reads from the top.
            assertThat(((Number) expected.get(5).get("startLine")).longValue()).isEqualTo(1L);

            // The max limit caps how many lines are returned, not how far from the end they may be.
            System.setProperty(maxLimit, "10");
            assertThat(toStringList(getBuildLogResult(client, project.getFullName(), 0L, -20, null)
                            .get("lines")))
                    .hasSize(10);
            for (int i = 0; i < windows.length; i++) {
                assertThat(getBuildLogResult(client, project.getFullName(), windows[i][0], (int) windows[i][1], null))
                        .as("skip %d limit %d", windows[i][0], windows[i][1])
                        .isEqualTo(expected.get(i));
            }
        } finally {
            if (previous == null) {
                System.clearProperty(maxLimit);
            } else {
                System.setProperty(maxLimit, previous);
            }
        }
    }

    @McpClientTest
    void testDefaultWindowIsTail(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "default-tail-job");
        project.setDefinition(new CpsFlowDefinition("for (int i = 1; i <= 150; i++) { echo \"LINE-\" + i }", true));
        project.scheduleBuild2(0).get();
        await().atMost(10, SECONDS).until(() -> project.getLastBuild() != null);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            long total = project.getLastBuild().getLog(Integer.MAX_VALUE).size();

            // No skip and no limit: the default window is the TAIL of the log (last 100 lines),
            // because for CI logs the errors and the result live at the end.
            Map<String, Object> defaultWindow = getBuildLogResult(client, project.getFullName(), null, null, null);
            assertThat(toStringList(defaultWindow.get("lines"))).hasSize(100);
            assertThat(((Number) defaultWindow.get("endLine")).longValue()).isEqualTo(total);

            // With an explicit skip the historical forward default (100 lines) is preserved.
            Map<String, Object> forward = getBuildLogResult(client, project.getFullName(), 0L, null, null);
            assertThat(toStringList(forward.get("lines"))).hasSize(100);
            assertThat(toStringList(forward.get("lines")).get(0)).contains("Started");
        }
    }

    @McpClientTest
    void testReadingLogOfRunningBuildDoesNotBlock(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder)
            throws Exception {
        WorkflowJob project = jenkins.createProject(WorkflowJob.class, "running-job");
        // Emit a couple of lines, then keep the build in progress with a long sleep.
        project.setDefinition(new CpsFlowDefinition(
                "echo 'MARKER-ONE'\necho 'MARKER-TWO'\nsleep(time: 600, unit: 'SECONDS')\necho 'DONE'", true));
        project.scheduleBuild2(0);

        await().atMost(30, SECONDS).until(() -> {
            WorkflowRun b = project.getLastBuild();
            return b != null && b.isBuilding() && b.getLog(100).stream().anyMatch(l -> l.contains("MARKER-TWO"));
        });
        WorkflowRun build = project.getLastBuild();

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            // Previously these calls used Run#writeWholeLogTo, which blocks until the build finishes.
            // They must now return a snapshot promptly while the build is still in progress.
            Map<String, Object> logResult = assertTimeoutPreemptively(
                    Duration.ofSeconds(30), () -> getBuildLogResult(client, project.getFullName(), 0L, 1000, null));
            assertThat(toStringList(logResult.get("lines"))).anyMatch(l -> l.contains("MARKER-TWO"));
            assertThat(build.isBuilding()).isTrue();

            Map<String, Object> searchResult = assertTimeoutPreemptively(Duration.ofSeconds(30), () -> {
                Map<String, Object> params = new HashMap<>();
                params.put("jobFullName", project.getFullName());
                params.put("pattern", "MARKER");
                var response = client.callTool(new McpSchema.CallToolRequest("searchBuildLog", params));
                assertThat(response.isError()).isFalse();
                return JsonPath.using(Configuration.defaultConfiguration())
                        .parse(((McpSchema.TextContent) response.content().get(0)).text())
                        .read("$.result", Map.class);
            });
            assertThat((Integer) searchResult.get("matchCount")).isGreaterThanOrEqualTo(2);
        } finally {
            build.doStop();
            await().atMost(30, SECONDS).until(() -> !build.isBuilding());
        }
    }

    private Map<String, Object> getBuildLogResult(
            McpSyncClient client, String jobFullName, Long skip, Integer limit, String cursor) {
        Map<String, Object> params = new HashMap<>();
        params.put("jobFullName", jobFullName);
        if (skip != null) {
            params.put("skip", skip);
        }
        if (limit != null) {
            params.put("limit", limit);
        }
        if (cursor != null) {
            params.put("cursor", cursor);
        }
        return readResult(client, "getBuildLog", params);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readResult(McpSyncClient client, String tool, Map<String, Object> params) {
        var response = client.callTool(new McpSchema.CallToolRequest(tool, params));
        assertThat(response.isError()).isFalse();
        assertThat(response.content()).hasSize(1);
        String text = ((McpSchema.TextContent) response.content().get(0)).text();
        DocumentContext documentContext =
                JsonPath.using(Configuration.defaultConfiguration()).parse(text);
        return documentContext.read("$.result", Map.class);
    }

    @SuppressWarnings("unchecked")
    private static List<String> toStringList(Object linesNode) {
        return new ArrayList<>((List<String>) linesNode);
    }
}
