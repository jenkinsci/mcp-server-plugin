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

import edu.umd.cs.findbugs.annotations.CheckForNull;
import hudson.Extension;
import hudson.Util;
import jenkins.model.GlobalConfiguration;
import jenkins.util.SystemProperties;
import lombok.extern.slf4j.Slf4j;
import org.jenkinsci.Symbol;
import org.kohsuke.stapler.DataBoundSetter;

/**
 * Global settings of the MCP server, shown on the system configuration page and available to
 * Configuration as Code under {@code unclassified.mcpServer}.
 */
@Extension
@Symbol("mcpServer")
@Slf4j
public class McpServerConfiguration extends GlobalConfiguration {

    static final int DEFAULT_MAX_INSTRUCTIONS_LENGTH = 10_000;

    /**
     * Longest {@code instructions} text sent to clients. Longer text is cut to this length and a
     * warning is logged. A negative system property value is ignored and the default is used.
     */
    public static final int MAX_INSTRUCTIONS_LENGTH = maxInstructionsLength(SystemProperties.getInteger(
            McpServerConfiguration.class.getName() + ".maxInstructionsLength", DEFAULT_MAX_INSTRUCTIONS_LENGTH));

    private String instructions;

    // Written on save, read by every MCP request thread.
    private volatile boolean readOnly;

    public McpServerConfiguration() {
        load();
    }

    public static McpServerConfiguration get() {
        return GlobalConfiguration.all().getInstance(McpServerConfiguration.class);
    }

    /**
     * Text the server returns as {@code instructions} in the MCP {@code initialize} result, or
     * {@code null} when none is set.
     */
    @CheckForNull
    public String getInstructions() {
        return instructions;
    }

    @DataBoundSetter
    public void setInstructions(@CheckForNull String instructions) {
        this.instructions = Util.fixEmptyAndTrim(instructions);
        save();
    }

    /**
     * Whether read-only mode is switched on here. See {@link #isReadOnlyModeEnabled()} for the value
     * the server actually uses.
     */
    public boolean isReadOnly() {
        return readOnly;
    }

    /**
     * Switches read-only mode on or off. While it is on, MCP clients only see and can only call tools
     * whose {@code readOnlyHint} is {@code true}. Takes effect on the next request, without a restart.
     */
    @DataBoundSetter
    public void setReadOnly(boolean readOnly) {
        boolean changed = this.readOnly != readOnly;
        if (changed) {
            log.info(
                    "MCP read-only mode setting switched {}{}",
                    readOnly ? "on" : "off",
                    Endpoint.READ_ONLY ? " (no effect: forced on by the system property)" : "");
        }
        this.readOnly = readOnly;
        save();
        // The server advertises tools.listChanged, so clients only list the tools again when told to.
        if (changed && !Endpoint.READ_ONLY) {
            Endpoint.notifyToolsListChanged();
        }
    }

    /** Whether the system property {@code io.jenkins.plugins.mcp.server.Endpoint.readOnly} forces read-only mode. */
    public boolean isReadOnlyForcedBySystemProperty() {
        return Endpoint.READ_ONLY;
    }

    /**
     * Whether the MCP server runs in read-only mode: the system property
     * {@code io.jenkins.plugins.mcp.server.Endpoint.readOnly=true} forces it on, otherwise the checkbox on
     * the system configuration page (or {@code unclassified.mcpServer.readOnly} in JCasC) decides. The
     * property cannot switch read-only mode off.
     */
    public static boolean isReadOnlyModeEnabled() {
        if (Endpoint.READ_ONLY) {
            return true;
        }
        McpServerConfiguration configuration = get();
        return configuration != null && configuration.isReadOnly();
    }

    /** Returns {@code configured}, or the default with a warning when it is negative. */
    static int maxInstructionsLength(int configured) {
        if (configured < 0) {
            log.warn(
                    "{}.maxInstructionsLength is {}, which is negative; using {}",
                    McpServerConfiguration.class.getName(),
                    configured,
                    DEFAULT_MAX_INSTRUCTIONS_LENGTH);
            return DEFAULT_MAX_INSTRUCTIONS_LENGTH;
        }
        return configured;
    }

    /**
     * The instructions to pass to the MCP server builders: {@code null} when none are set, otherwise
     * the configured text cut to {@link #MAX_INSTRUCTIONS_LENGTH} characters.
     */
    @CheckForNull
    String instructionsForServer() {
        String text = instructions;
        if (text == null || text.length() <= MAX_INSTRUCTIONS_LENGTH) {
            return text;
        }
        log.warn(
                "MCP server instructions are {} characters long; sending the first {} characters",
                text.length(),
                MAX_INSTRUCTIONS_LENGTH);
        return text.substring(0, MAX_INSTRUCTIONS_LENGTH);
    }
}
