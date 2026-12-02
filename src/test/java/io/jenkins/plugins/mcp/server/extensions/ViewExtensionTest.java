package io.jenkins.plugins.mcp.server.extensions;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import hudson.model.ListView;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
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
}
