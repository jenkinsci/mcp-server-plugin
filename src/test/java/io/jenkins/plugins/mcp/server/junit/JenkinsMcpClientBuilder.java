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

package io.jenkins.plugins.mcp.server.junit;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.customizer.McpSyncHttpClientRequestCustomizer;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.function.Consumer;
import org.jvnet.hudson.test.JenkinsRule;

public interface JenkinsMcpClientBuilder {

    JenkinsMcpClientBuilder jenkins(JenkinsRule jenkinsRule);

    JenkinsMcpClientBuilder requestCustomizer(McpSyncHttpClientRequestCustomizer requestCustomizer);

    JenkinsMcpClientBuilder requestTimeoutSeconds(int seconds);

    /** Called with the new tool list each time the server sends notifications/tools/list_changed. */
    JenkinsMcpClientBuilder toolsChangeConsumer(Consumer<List<McpSchema.Tool>> consumer);

    McpSyncClient build();

    abstract class AbstractJenkinsMcpClientBuilder implements JenkinsMcpClientBuilder {
        protected JenkinsRule jenkins;
        protected McpSyncHttpClientRequestCustomizer requestCustomizer;
        protected int requestTimeoutSeconds = 300;
        protected int initializationTimeoutSeconds = 300;
        protected Consumer<List<McpSchema.Tool>> toolsChangeConsumer;

        @Override
        public JenkinsMcpClientBuilder jenkins(JenkinsRule jenkinsRule) {
            this.jenkins = jenkinsRule;
            return this;
        }

        @Override
        public JenkinsMcpClientBuilder requestCustomizer(McpSyncHttpClientRequestCustomizer requestCustomizer) {
            this.requestCustomizer = requestCustomizer;
            return this;
        }

        @Override
        public JenkinsMcpClientBuilder requestTimeoutSeconds(int seconds) {
            this.requestTimeoutSeconds = seconds;
            return this;
        }

        @Override
        public JenkinsMcpClientBuilder toolsChangeConsumer(Consumer<List<McpSchema.Tool>> consumer) {
            this.toolsChangeConsumer = consumer;
            return this;
        }
    }
}
