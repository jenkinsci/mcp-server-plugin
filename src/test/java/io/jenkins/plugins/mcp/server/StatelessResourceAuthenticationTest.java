/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, Austin Chang.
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

import hudson.model.User;
import io.jenkins.plugins.mcp.server.junit.StatelessMcpTestClient;
import io.modelcontextprotocol.server.McpServerFeatures;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.TestExtension;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Resource and prompt handlers from {@link McpServerExtension} must run as the caller on the stateless
 * endpoint, like programmatic tools do. That endpoint calls them with a null exchange, so the only way a
 * handler learns who is calling is {@code Jenkins.getAuthentication2()}.
 */
@WithJenkins
class StatelessResourceAuthenticationTest {

    static final String RESOURCE_URI = "probe://whoami";
    static final String PROMPT_NAME = "whoami";
    static final String USERNAME = "alice";

    @Test
    void resourceHandlerRunsAsCaller(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        try (var client = new StatelessMcpTestClient(jenkins, basicAuth(USERNAME))) {
            McpSchema.ReadResourceResult result = client.readResource(RESOURCE_URI);
            assertThat(result.contents())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextResourceContents.class,
                            text -> assertThat(text.text()).isEqualTo(USERNAME));
        }
    }

    @Test
    void promptHandlerRunsAsCaller(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        try (var client = new StatelessMcpTestClient(jenkins, basicAuth(USERNAME))) {
            McpSchema.GetPromptResult result = client.getPrompt(PROMPT_NAME, Map.of());
            assertThat(result.messages())
                    .first()
                    .satisfies(message -> assertThat(message.content())
                            .isInstanceOfSatisfying(
                                    McpSchema.TextContent.class,
                                    text -> assertThat(text.text()).isEqualTo(USERNAME)));
        }
    }

    /** Restoring the caller must not grant more: an anonymous request still runs as anonymous. */
    @Test
    void anonymousRequestStillRunsAsAnonymous(JenkinsRule jenkins) throws Exception {
        secure(jenkins);
        // JenkinsRule's TestCrumbIssuer would reject this crumb-free anonymous POST before the handler runs.
        jenkins.jenkins.setCrumbIssuer(null);
        try (var client = new StatelessMcpTestClient(jenkins)) {
            McpSchema.ReadResourceResult result = client.readResource(RESOURCE_URI);
            assertThat(result.contents())
                    .first()
                    .isInstanceOfSatisfying(
                            McpSchema.TextResourceContents.class,
                            text -> assertThat(text.text()).isEqualTo(Jenkins.ANONYMOUS2.getName()));
        }
    }

    private static void secure(JenkinsRule jenkins) throws Exception {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(
                new MockAuthorizationStrategy().grant(Jenkins.READ).everywhere().to(USERNAME));
        User.getById(USERNAME, true);
    }

    private static String basicAuth(String user) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + user).getBytes(StandardCharsets.UTF_8));
    }

    /** Reports the authentication each handler sees. */
    @TestExtension
    public static class WhoAmIResourceAndPrompt implements McpServerExtension {
        @Override
        public List<McpServerFeatures.SyncResourceSpecification> getSyncResources() {
            return List.of(new McpServerFeatures.SyncResourceSpecification(
                    McpSchema.Resource.builder()
                            .uri(RESOURCE_URI)
                            .name("whoami")
                            .mimeType("text/plain")
                            .build(),
                    (exchange, request) -> new McpSchema.ReadResourceResult(List.of(new McpSchema.TextResourceContents(
                            request.uri(),
                            "text/plain",
                            Jenkins.getAuthentication2().getName())))));
        }

        @Override
        public List<McpServerFeatures.SyncPromptSpecification> getSyncPrompts() {
            return List.of(new McpServerFeatures.SyncPromptSpecification(
                    new McpSchema.Prompt(PROMPT_NAME, "Reports the caller", List.of()),
                    (exchange, request) -> new McpSchema.GetPromptResult(
                            "caller",
                            List.of(new McpSchema.PromptMessage(
                                    McpSchema.Role.USER,
                                    new McpSchema.TextContent(
                                            Jenkins.getAuthentication2().getName()))))));
        }
    }
}
