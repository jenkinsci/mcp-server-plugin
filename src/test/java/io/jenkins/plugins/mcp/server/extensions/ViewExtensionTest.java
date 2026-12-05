package io.jenkins.plugins.mcp.server.extensions;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.ListView;
import hudson.model.User;
import hudson.model.View;
import hudson.security.ACL;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
class ViewExtensionTest {

    @McpClientTest
    void testGetViews(JenkinsRule jenkins, JenkinsMcpClientBuilder clientBuilder) throws Exception {

        ListView testView = new ListView("Test View");
        jenkins.jenkins.addView(testView);

        try (var client = clientBuilder.jenkins(jenkins).build()) {

            var response = client.callTool(new McpSchema.CallToolRequest("getViews", Map.of()));

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).isNotEmpty();
            assertThat(response.content().get(0)).isInstanceOf(McpSchema.TextContent.class);

            DocumentContext documentContext = JsonPath.using(Configuration.defaultConfiguration())
                    .parse(((McpSchema.TextContent) response.content().get(0)).text());

            var contentList = documentContext.read("$.result", List.class);

            assertThat(contentList)
                    .as("The getViews tool should return Jenkins views")
                    .isNotEmpty();

            assertThat(contentList).anySatisfy(view -> {
                assertThat(view).isInstanceOfSatisfying(Map.class, viewMap -> {
                    assertThat(viewMap)
                            .containsEntry("name", testView.getViewName())
                            .containsEntry("url", testView.getUrl());
                });
            });
        }
    }

    @McpClientTest
    void testGetViewsReturnsMultipleViews(JenkinsRule jenkins, JenkinsMcpClientBuilder clientBuilder) throws Exception {

        ListView developmentView = new ListView("Development");
        ListView productionView = new ListView("Production");

        jenkins.jenkins.addView(developmentView);
        jenkins.jenkins.addView(productionView);

        try (var client = clientBuilder.jenkins(jenkins).build()) {

            var response = client.callTool(new McpSchema.CallToolRequest("getViews", Map.of()));

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).isNotEmpty();
            assertThat(response.content().get(0)).isInstanceOf(McpSchema.TextContent.class);

            DocumentContext documentContext = JsonPath.using(Configuration.defaultConfiguration())
                    .parse(((McpSchema.TextContent) response.content().get(0)).text());

            List<Map<String, Object>> views = documentContext.read("$.result");

            assertThat(views).extracting(view -> view.get("name")).contains("Development", "Production");

            assertThat(views).anySatisfy(view -> {
                assertThat(view)
                        .containsEntry("name", developmentView.getViewName())
                        .containsEntry("url", developmentView.getUrl());
            });

            assertThat(views).anySatisfy(view -> {
                assertThat(view)
                        .containsEntry("name", productionView.getViewName())
                        .containsEntry("url", productionView.getUrl());
            });
        }
    }

    @McpClientTest
    void testGetViewJobs(JenkinsRule jenkins, JenkinsMcpClientBuilder clientBuilder) throws Exception {

        var includedJob = jenkins.createFreeStyleProject("included-job");
        jenkins.createFreeStyleProject("excluded-job");

        ListView developmentView = new ListView("Development");
        jenkins.jenkins.addView(developmentView);
        developmentView.add(includedJob);

        assertThat(developmentView.getItems()).contains(includedJob).hasSize(1);

        try (var client = clientBuilder.jenkins(jenkins).build()) {

            var response =
                    client.callTool(new McpSchema.CallToolRequest("getViewJobs", Map.of("viewName", "Development")));

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).isNotEmpty();
            assertThat(response.content().get(0)).isInstanceOf(McpSchema.TextContent.class);

            DocumentContext documentContext = JsonPath.using(Configuration.defaultConfiguration())
                    .parse(((McpSchema.TextContent) response.content().get(0)).text());

            List<Map<String, Object>> jobs = documentContext.read("$.result");

            assertThat(jobs).extracting(job -> job.get("name")).containsExactly("included-job");
        }
    }

    @McpClientTest
    void testGetViewJobsPagination(JenkinsRule jenkins, JenkinsMcpClientBuilder clientBuilder) throws Exception {

        ListView view = new ListView("Paginated View");
        jenkins.jenkins.addView(view);

        for (int i = 0; i < 5; i++) {
            var job = jenkins.createFreeStyleProject("job-" + i);
            view.add(job);
        }

        try (var client = clientBuilder.jenkins(jenkins).build()) {

            var response = client.callTool(new McpSchema.CallToolRequest(
                    "getViewJobs",
                    Map.of(
                            "viewName", "Paginated View",
                            "skip", 2,
                            "limit", 2)));

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).isNotEmpty();
            assertThat(response.content().get(0)).isInstanceOf(McpSchema.TextContent.class);

            DocumentContext documentContext = JsonPath.using(Configuration.defaultConfiguration())
                    .parse(((McpSchema.TextContent) response.content().get(0)).text());

            List<Map<String, Object>> jobs = documentContext.read("$.result");

            assertThat(jobs).extracting(job -> job.get("name")).containsExactly("job-2", "job-3");
        }
    }

    @McpClientTest
    void testGetViewJobsRespectsItemReadPermission(JenkinsRule jenkins, JenkinsMcpClientBuilder clientBuilder)
            throws Exception {

        var visibleJob = jenkins.createFreeStyleProject("visible-job");
        var restrictedJob = jenkins.createFreeStyleProject("restricted-job");

        ListView view = new ListView("Secured View");
        jenkins.jenkins.addView(view);

        view.add(visibleJob);
        view.add(restrictedJob);

        assertThat(view.getItems()).hasSize(2);

        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());

        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, View.READ)
                .everywhere()
                .to("reader")
                .grant(Item.READ)
                .onItems(visibleJob)
                .to("reader"));

        jenkins.jenkins.save();

        String credentials = Base64.getEncoder().encodeToString("reader:reader".getBytes());

        try (var client = clientBuilder
                .jenkins(jenkins)
                .requestCustomizer((builder, method, endpoint, body, context) ->
                        builder.setHeader("Authorization", "Basic " + credentials))
                .build()) {

            var response =
                    client.callTool(new McpSchema.CallToolRequest("getViewJobs", Map.of("viewName", "Secured View")));

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).isNotEmpty();

            DocumentContext documentContext = JsonPath.using(Configuration.defaultConfiguration())
                    .parse(((McpSchema.TextContent) response.content().get(0)).text());

            List<Map<String, Object>> jobs = documentContext.read("$.result");

            assertThat(jobs).extracting(job -> job.get("name")).containsExactly("visible-job");
        }
    }

    @McpClientTest
    void testGetViewJobsDeniedWithoutJenkinsRead(JenkinsRule jenkins, JenkinsMcpClientBuilder clientBuilder)
            throws Exception {

        var job = jenkins.createFreeStyleProject("restricted-job");

        ListView view = new ListView("Restricted View");
        jenkins.jenkins.addView(view);
        view.add(job);

        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());

        jenkins.jenkins.setAuthorizationStrategy(
                new MockAuthorizationStrategy().grant(Item.READ).everywhere().to("reader"));

        jenkins.jenkins.save();

        try (var ignored = ACL.as2(User.getById("reader", true).impersonate2())) {

            assertThat(jenkins.jenkins.hasPermission(Jenkins.READ))
                    .as("Reader must not have Jenkins.READ")
                    .isFalse();
        }

        String credentials = Base64.getEncoder().encodeToString("reader:reader".getBytes());

        try (var client = clientBuilder
                .jenkins(jenkins)
                .requestCustomizer((builder, method, endpoint, body, context) ->
                        builder.setHeader("Authorization", "Basic " + credentials))
                .build()) {

            var response = client.callTool(
                    new McpSchema.CallToolRequest("getViewJobs", Map.of("viewName", "Restricted View")));

            assertThat(response.isError()).isTrue();
        }
    }

    @McpClientTest
    void testGetViewJobsRecursive(JenkinsRule jenkins, JenkinsMcpClientBuilder clientBuilder) throws Exception {

        // Create a folder containing a nested job.
        var backendFolder = jenkins.createFolder("Backend");
        var nestedJob = backendFolder.createProject(FreeStyleProject.class, "backend-build");

        // Create another job that should not match our view.
        jenkins.createFreeStyleProject("unrelated-job");

        // Configure a root-level recursive view.
        ListView view = new ListView("Recursive View");
        jenkins.jenkins.addView(view);

        view.setRecurse(true);
        view.setIncludeRegex("Backend/backend-build");

        // Verify that Jenkins itself includes the nested job.
        assertThat(view.getItems()).contains(nestedJob);

        // Verify the same behavior through the MCP tool.
        try (var client = clientBuilder.jenkins(jenkins).build()) {

            var response =
                    client.callTool(new McpSchema.CallToolRequest("getViewJobs", Map.of("viewName", "Recursive View")));

            assertThat(response.isError()).isFalse();
            assertThat(response.content()).isNotEmpty();

            DocumentContext documentContext = JsonPath.using(Configuration.defaultConfiguration())
                    .parse(((McpSchema.TextContent) response.content().get(0)).text());

            List<Map<String, Object>> jobs = documentContext.read("$.result");

            assertThat(jobs).extracting(job -> job.get("fullName")).containsExactly("Backend/backend-build");
        }
    }
}
