package io.jenkins.plugins.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;

import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junitpioneer.jupiter.ClearSystemProperty;
import org.junitpioneer.jupiter.SetSystemProperty;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
public class ServerNameTest {

    @McpClientTest
    @ClearSystemProperty(key = "io.jenkins.plugins.mcp.server.Endpoint.serverName")
    void testDefaultServerName(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            assertThat(client.getServerInfo().name()).isEqualTo("Jenkins MCP Server Plugin");
        }
    }

    @McpClientTest
    @SetSystemProperty(key = "io.jenkins.plugins.mcp.server.Endpoint.serverName", value = "Jenkins Production")
    void testCustomServerName(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            assertThat(client.getServerInfo().name()).isEqualTo("Jenkins Production");
        }
    }

    @Test
    @SetSystemProperty(key = "io.jenkins.plugins.mcp.server.Endpoint.serverName", value = "Jenkins Stateless")
    void testCustomServerNameOnStatelessTransport(JenkinsRule jenkins) throws Exception {
        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(client.getServerInfo().name()).isEqualTo("Jenkins Stateless");
        }
    }

    @Test
    @SetSystemProperty(key = "io.jenkins.plugins.mcp.server.Endpoint.serverName", value = "   ")
    void testBlankServerNameFallsBackToDefault() {
        assertThat(Endpoint.resolveServerName("Jenkins MCP Server Plugin")).isEqualTo("Jenkins MCP Server Plugin");
    }

    @Test
    @SetSystemProperty(key = "io.jenkins.plugins.mcp.server.Endpoint.serverName", value = "  My Jenkins  ")
    void testServerNameIsTrimmed() {
        assertThat(Endpoint.resolveServerName("Jenkins MCP Server Plugin")).isEqualTo("My Jenkins");
    }

    @Test
    @SetSystemProperty(key = "io.jenkins.plugins.mcp.server.Endpoint.serverName", value = "System Property Jenkins")
    void testStaticFieldOverridesSystemProperty() {
        String previous = Endpoint.SERVER_NAME;
        try {
            Endpoint.SERVER_NAME = "Script Console Jenkins";
            assertThat(Endpoint.resolveServerName("Jenkins MCP Server Plugin")).isEqualTo("Script Console Jenkins");
        } finally {
            Endpoint.SERVER_NAME = previous;
        }
    }
}
