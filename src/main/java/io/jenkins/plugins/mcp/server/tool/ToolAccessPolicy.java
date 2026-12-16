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

package io.jenkins.plugins.mcp.server.tool;

import hudson.security.Permission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import org.springframework.lang.Nullable;
import org.springframework.security.core.Authentication;

/**
 * Decides which tools a caller may see and call. A tool is visible when the caller holds one of its
 * {@code @Tool(permissions = ...)} (see {@link ToolPermissions#isAllowed}) and, while read-only mode is
 * on, the tool is known to be read-only. A tool that is not in {@code readOnlyTools} is treated as one
 * that changes Jenkins, so unknown names are hidden in read-only mode.
 */
public final class ToolAccessPolicy {

    private final Map<String, List<Permission>> permissions;
    private final Set<String> readOnlyTools;
    private final BooleanSupplier readOnlyMode;

    /**
     * @param permissions the permissions each tool requires; a tool with no entry needs none
     * @param readOnlyTools names of the tools whose effective {@code readOnlyHint} is {@code true}
     * @param readOnlyMode whether read-only mode is on; asked on every check, so it can change at runtime
     */
    public ToolAccessPolicy(
            Map<String, List<Permission>> permissions, Set<String> readOnlyTools, BooleanSupplier readOnlyMode) {
        this.permissions = Map.copyOf(permissions);
        this.readOnlyTools = Set.copyOf(readOnlyTools);
        this.readOnlyMode = readOnlyMode;
    }

    /**
     * A policy that only checks permissions and never applies read-only mode. Backs the deprecated
     * {@code Map<String, List<Permission>>} signatures kept for plugins built against older releases.
     */
    public static ToolAccessPolicy permissionsOnly(Map<String, List<Permission>> permissions) {
        return new ToolAccessPolicy(permissions, Set.of(), () -> false);
    }

    /**
     * Which tool names {@code auth} may see and call. Read-only mode is looked up once here, so one
     * {@code tools/list} response is filtered against a single state.
     */
    public Predicate<String> visibleTo(@Nullable Authentication auth) {
        boolean readOnly = readOnlyMode.getAsBoolean();
        return name -> (!readOnly || readOnlyTools.contains(name))
                && ToolPermissions.isAllowed(auth, permissions.getOrDefault(name, List.of()));
    }

    /** Whether {@code auth} may see and call the tool {@code toolName}. */
    public boolean isVisible(String toolName, @Nullable Authentication auth) {
        return visibleTo(auth).test(toolName);
    }

    /** Whether the tool declares {@code readOnlyHint = true} and so stays available in read-only mode. */
    public boolean isReadOnlyTool(String toolName) {
        return readOnlyTools.contains(toolName);
    }

    /** Whether read-only mode is on and {@code toolName} is not a read-only tool. */
    public boolean isBlockedByReadOnlyMode(String toolName) {
        return !readOnlyTools.contains(toolName) && readOnlyMode.getAsBoolean();
    }
}
