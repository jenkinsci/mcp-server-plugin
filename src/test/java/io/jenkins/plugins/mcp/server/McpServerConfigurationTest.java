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

import static org.assertj.core.api.Assertions.assertThat;

import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
class McpServerConfigurationTest {

    private static final String INSTRUCTIONS =
            "This server controls the CI Jenkins.\nRead job and build data before you start a build.";

    @McpClientTest
    void instructionsAreSentInInitialize(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        McpServerConfiguration.get().setInstructions(INSTRUCTIONS);

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            assertThat(client.getServerInstructions()).isEqualTo(INSTRUCTIONS);
        }
    }

    @McpClientTest
    void noInstructionsByDefault(JenkinsRule jenkins, JenkinsMcpClientBuilder jenkinsMcpClientBuilder) {
        assertThat(McpServerConfiguration.get().getInstructions()).isNull();

        try (var client = jenkinsMcpClientBuilder.jenkins(jenkins).build()) {
            assertThat(client.getServerInstructions()).isNull();
        }
    }

    @Test
    void statelessInitializeHasInstructions(JenkinsRule jenkins) throws Exception {
        McpServerConfiguration.get().setInstructions(INSTRUCTIONS);

        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(client.getInitializeResult().instructions()).isEqualTo(INSTRUCTIONS);
            assertThat(rawInitializeResult(client)).containsEntry("instructions", INSTRUCTIONS);
        }
    }

    @Test
    void statelessInitializeOmitsInstructionsKeyWhenUnset(JenkinsRule jenkins) throws Exception {
        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(rawInitializeResult(client)).doesNotContainKey("instructions");
        }
    }

    @Test
    void blankInstructionsAreStoredAsUnset(JenkinsRule jenkins) throws Exception {
        McpServerConfiguration.get().setInstructions("   \n  ");
        assertThat(McpServerConfiguration.get().getInstructions()).isNull();

        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(rawInitializeResult(client)).doesNotContainKey("instructions");
        }
    }

    @Test
    void longInstructionsAreCutToTheLimit(JenkinsRule jenkins) throws Exception {
        int max = McpServerConfiguration.MAX_INSTRUCTIONS_LENGTH;
        McpServerConfiguration.get().setInstructions("a".repeat(max) + "b".repeat(10));

        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(client.getInitializeResult().instructions()).isEqualTo("a".repeat(max));
        }
    }

    @Test
    void negativeLimitFallsBackToTheDefault(JenkinsRule jenkins) {
        assertThat(McpServerConfiguration.maxInstructionsLength(-1))
                .isEqualTo(McpServerConfiguration.DEFAULT_MAX_INSTRUCTIONS_LENGTH);
        assertThat(McpServerConfiguration.maxInstructionsLength(Integer.MIN_VALUE))
                .isEqualTo(McpServerConfiguration.DEFAULT_MAX_INSTRUCTIONS_LENGTH);
        assertThat(McpServerConfiguration.maxInstructionsLength(0)).isZero();
        assertThat(McpServerConfiguration.maxInstructionsLength(25)).isEqualTo(25);
    }

    @Test
    void instructionsSurviveReload(JenkinsRule jenkins) {
        McpServerConfiguration.get().setInstructions(INSTRUCTIONS);

        McpServerConfiguration reloaded = new McpServerConfiguration();
        assertThat(reloaded.getInstructions()).isEqualTo(INSTRUCTIONS);
    }

    @Test
    void instructionsSurviveConfigFormRoundTrip(JenkinsRule jenkins) throws Exception {
        McpServerConfiguration.get().setInstructions(INSTRUCTIONS);

        jenkins.configRoundtrip();

        assertThat(McpServerConfiguration.get().getInstructions()).isEqualTo(INSTRUCTIONS);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> rawInitializeResult(StatelessMcpTestClient client) {
        assertThat(client.getRawInitializeResult()).isInstanceOf(Map.class);
        return (Map<String, Object>) client.getRawInitializeResult();
    }

    @Test
    void readOnlySurvivesConfigRoundtrip(JenkinsRule jenkins) throws Exception {
        McpServerConfiguration.get().setReadOnly(true);
        jenkins.configRoundtrip();
        assertThat(McpServerConfiguration.get().isReadOnly()).isTrue();

        McpServerConfiguration.get().setReadOnly(false);
        jenkins.configRoundtrip();
        assertThat(McpServerConfiguration.get().isReadOnly()).isFalse();
    }

    @Test
    void readOnlySurvivesReload(JenkinsRule jenkins) {
        McpServerConfiguration.get().setReadOnly(true);

        McpServerConfiguration reloaded = new McpServerConfiguration();
        assertThat(reloaded.isReadOnly()).isTrue();
    }
}
