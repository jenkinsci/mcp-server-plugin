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

package io.jenkins.plugins.mcp.server.extensions;

import hudson.model.Cause;
import hudson.model.CauseAction;
import hudson.model.Item;
import hudson.model.Queue;
import io.jenkins.plugins.mcp.server.McpServerExtension;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.annotation.ToolParam;
import jakarta.annotation.Nullable;
import jenkins.model.Jenkins;
import org.jenkinsci.plugins.variant.OptionalExtension;
import org.jenkinsci.plugins.workflow.multibranch.WorkflowMultiBranchProject;

@OptionalExtension(requirePlugins = "workflow-multibranch")
public class MultibranchPipelineExtension implements McpServerExtension {

    public enum ScanStatus {
        SCHEDULED,
        ALREADY_QUEUED,
        ALREADY_RUNNING
    }

    public record ScanResult(ScanStatus status, @Nullable Long queueId, String scanUrl) {}

    @Tool(
            description =
                    "Schedule branch indexing for an existing Multibranch Pipeline using its configured SCM sources"
                            + " and build strategies. Returns SCHEDULED, ALREADY_QUEUED, or ALREADY_RUNNING, along with"
                            + " the Jenkins scan page and the queue ID when available. Use getQueueItem to inspect a queued scan.",
            structuredOutput = true)
    public ScanResult scanMultibranchPipeline(
            @ToolParam(description = "Full path of the Multibranch Pipeline parent (e.g., 'folder/my-pipeline')")
                    String jobFullName) {
        if (jobFullName == null || jobFullName.isBlank()) {
            throw new IllegalArgumentException("jobFullName is required");
        }
        var jenkins = Jenkins.get();
        var item = jenkins.getItemByFullName(jobFullName);
        if (item == null) {
            throw new IllegalArgumentException("No readable Jenkins item found at '" + jobFullName + "'");
        }
        if (!(item instanceof WorkflowMultiBranchProject project)) {
            throw new IllegalArgumentException("Jenkins item '" + jobFullName + "' is not a Multibranch Pipeline");
        }
        project.checkPermission(Item.BUILD);

        String scanPath = project.getComputation().getUrl();
        String rootUrl = jenkins.getRootUrl();
        String scanUrl = rootUrl == null ? scanPath : rootUrl + scanPath;

        // The executor moves a scan from the queue to the running computation under the same lock.
        return Queue.callWithLock(() -> {
            var queued = jenkins.getQueue().getItem(project);
            if (queued != null) {
                return new ScanResult(ScanStatus.ALREADY_QUEUED, queued.getId(), scanUrl);
            }
            if (project.getComputation().isBuilding()) {
                return new ScanResult(ScanStatus.ALREADY_RUNNING, null, scanUrl);
            }
            if (!project.isBuildable()) {
                throw new IllegalStateException(
                        "Multibranch Pipeline '" + jobFullName + "' must be enabled and have a branch source to scan");
            }

            var scheduled = project.scheduleBuild2(0, new CauseAction(new Cause.UserIdCause()));
            if (scheduled == null) {
                throw new IllegalStateException("Jenkins refused to queue a scan for '" + jobFullName + "'");
            }
            return new ScanResult(ScanStatus.SCHEDULED, scheduled.getId(), scanUrl);
        });
    }
}
