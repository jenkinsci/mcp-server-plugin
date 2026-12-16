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

import static io.jenkins.plugins.casc.misc.Util.getUnclassifiedRoot;
import static io.jenkins.plugins.casc.misc.Util.toStringFromYamlFile;
import static io.jenkins.plugins.casc.misc.Util.toYamlString;
import static org.assertj.core.api.Assertions.assertThat;

import io.jenkins.plugins.casc.ConfigurationContext;
import io.jenkins.plugins.casc.ConfiguratorRegistry;
import io.jenkins.plugins.casc.misc.ConfiguredWithCode;
import io.jenkins.plugins.casc.misc.JenkinsConfiguredWithCodeRule;
import io.jenkins.plugins.casc.misc.junit.jupiter.WithJenkinsConfiguredWithCode;
import io.jenkins.plugins.casc.model.CNode;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

@WithJenkinsConfiguredWithCode
@ExtendWith(TestCrumbIssuerMcpExtension.class)
class McpServerConfigurationJCasCTest {

    private static final String EXPECTED =
            "This server controls the CI Jenkins.\nRead job and build data before you start a build.";

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void importsInstructions(JenkinsConfiguredWithCodeRule jenkins) throws Exception {
        assertThat(McpServerConfiguration.get().getInstructions()).isEqualTo(EXPECTED);

        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(client.getInitializeResult().instructions()).isEqualTo(EXPECTED);
        }
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void exportsInstructions(JenkinsConfiguredWithCodeRule jenkins) throws Exception {
        ConfigurationContext context = new ConfigurationContext(ConfiguratorRegistry.get());
        CNode node = getUnclassifiedRoot(context).get("mcpServer");

        String exported = toYamlString(node);
        String expected = toStringFromYamlFile(this, "configuration-as-code-expected.yml");
        assertThat(exported).isEqualTo(expected);
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-empty.yml")
    void emptyInstructionsAreNotExported(JenkinsConfiguredWithCodeRule jenkins) throws Exception {
        assertThat(McpServerConfiguration.get().getInstructions()).isNull();

        ConfigurationContext context = new ConfigurationContext(ConfiguratorRegistry.get());
        CNode node = getUnclassifiedRoot(context).get("mcpServer");
        if (node != null) {
            assertThat(toYamlString(node)).doesNotContain("instructions");
        }
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-read-only.yml")
    void importsReadOnly(JenkinsConfiguredWithCodeRule jenkins) throws Exception {
        assertThat(McpServerConfiguration.get().isReadOnly()).isTrue();
        assertThat(McpServerConfiguration.isReadOnlyModeEnabled()).isTrue();

        try (var client = new StatelessMcpTestClient(jenkins)) {
            assertThat(client.listTools().tools())
                    .extracting(tool -> tool.name())
                    .contains("getJob")
                    .doesNotContain("triggerBuild");
        }
    }

    @Test
    @ConfiguredWithCode("configuration-as-code-read-only.yml")
    void exportsReadOnly(JenkinsConfiguredWithCodeRule jenkins) throws Exception {
        ConfigurationContext context = new ConfigurationContext(ConfiguratorRegistry.get());
        CNode node = getUnclassifiedRoot(context).get("mcpServer");

        String exported = toYamlString(node);
        String expected = toStringFromYamlFile(this, "configuration-as-code-read-only-expected.yml");
        assertThat(exported).isEqualTo(expected);
    }

    @Test
    @ConfiguredWithCode("configuration-as-code.yml")
    void readOnlyIsOffByDefault(JenkinsConfiguredWithCodeRule jenkins) {
        assertThat(McpServerConfiguration.get().isReadOnly()).isFalse();
        assertThat(McpServerConfiguration.isReadOnlyModeEnabled()).isFalse();
    }
}
