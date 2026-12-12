/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, the MCP Server Plugin contributors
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

import static io.jenkins.plugins.mcp.server.extensions.util.JenkinsUtil.getBuildByNumberOrLast;

import hudson.console.AnnotatedLargeText;
import hudson.model.Result;
import hudson.model.Run;
import io.jenkins.plugins.mcp.server.McpServerExtension;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.annotation.ToolParam;
import io.jenkins.plugins.mcp.server.extensions.BuildLogsExtension.BuildLogResponse;
import jakarta.annotation.Nullable;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import jenkins.model.CauseOfInterruption;
import org.jenkinsci.plugins.variant.OptionalExtension;
import org.jenkinsci.plugins.workflow.actions.ErrorAction;
import org.jenkinsci.plugins.workflow.actions.LabelAction;
import org.jenkinsci.plugins.workflow.actions.LogAction;
import org.jenkinsci.plugins.workflow.actions.TagsAction;
import org.jenkinsci.plugins.workflow.actions.ThreadNameAction;
import org.jenkinsci.plugins.workflow.actions.TimingAction;
import org.jenkinsci.plugins.workflow.actions.WarningAction;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.graph.BlockEndNode;
import org.jenkinsci.plugins.workflow.graph.BlockStartNode;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graphanalysis.DepthFirstScanner;
import org.jenkinsci.plugins.workflow.steps.FlowInterruptedException;

/**
 * Stages and parallel branches of a Pipeline build, read from its flow graph with workflow-api only, so they are
 * available whichever Pipeline visualization plugin is installed, or none.
 */
@OptionalExtension(requirePlugins = {"workflow-job"})
public class PipelineStagesExtension implements McpServerExtension {

    /**
     * Tag that Declarative Pipeline puts on a stage it did not run, with values such as {@code SKIPPED_FOR_FAILURE},
     * {@code SKIPPED_FOR_UNSTABLE} or {@code SKIPPED_FOR_CONDITIONAL}. Read by name, as in
     * {@code org.jenkinsci.plugins.pipeline.StageStatus}, so that pipeline-model-definition is not needed.
     */
    static final String STAGE_STATUS_TAG = "STAGE_STATUS";

    /** Declarative's {@code STAGE_STATUS} value for a stage that failed while the build went on. */
    static final String FAILED_AND_CONTINUED = "FAILED_AND_CONTINUED";

    public enum StageType {
        STAGE,
        PARALLEL_BRANCH
    }

    public enum StageStatus {
        SUCCESS,
        FAILURE,
        UNSTABLE,
        ABORTED,
        SKIPPED,
        NOT_BUILT,
        IN_PROGRESS
    }

    public record PipelineStage(
            String id,
            String name,
            StageType type,
            String parentId,
            StageStatus status,
            long startTimeMillis,
            long durationMillis,
            String errorMessage) {}

    public record PipelineStagesResponse(int buildNumber, boolean building, List<PipelineStage> stages) {}

    @Tool(
            description = "Get the stages and parallel branches of a Pipeline build, in the order they started."
                    + " Each entry has its 'id', 'name', 'type' (STAGE or PARALLEL_BRANCH), 'parentId' (the"
                    + " enclosing stage or branch, null at the top level), 'status' (SUCCESS, FAILURE, UNSTABLE,"
                    + " ABORTED, SKIPPED, NOT_BUILT or IN_PROGRESS), 'startTimeMillis', 'durationMillis' (up to now"
                    + " for a stage still running) and 'errorMessage' when it failed or was aborted."
                    + " Works on running builds. Pass an 'id' to getStageLog to read the log of one stage.",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public PipelineStagesResponse getPipelineStages(
            @ToolParam(description = "Job full name of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description = "The build number (optional, if not provided, uses the last build)",
                            required = false)
                    Integer buildNumber) {
        var run = getBuildByNumberOrLast(jobFullName, buildNumber).orElse(null);
        if (run == null) {
            return null;
        }
        FlowGraph graph = FlowGraph.of(run);
        List<PipelineStage> stages = new ArrayList<>();
        for (BlockStartNode start : graph.stageStarts) {
            stages.add(graph.describe(start));
        }
        return new PipelineStagesResponse(run.getNumber(), run.isBuilding(), stages);
    }

    @Tool(
            description = "Retrieves the log lines of one stage or parallel branch of a Pipeline build, including"
                    + " the stages and branches nested in it. Lines from parallel branches inside it are in the"
                    + " order the steps started. 'skip' and 'limit' work as in getBuildLog: with neither, the"
                    + " last 100 lines are returned, and a negative 'skip' counts from the end. There is no"
                    + " cursor; 'totalLines' is exact for end-relative reads and -1 for forward reads."
                    + " Pipeline step markers such as '[Pipeline] sh' are not part of a stage log.",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public BuildLogResponse getStageLog(
            @ToolParam(description = "Job full name of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description = "The build number (optional, if not provided, uses the last build)",
                            required = false)
                    Integer buildNumber,
            @ToolParam(description = "The 'id' of the stage or parallel branch, as returned by getPipelineStages")
                    String stageId,
            @Nullable
                    @ToolParam(
                            description =
                                    "The skip (optional, if not provided, returns from the first line). Negative values function as 'from the end', with -1 meaning starting with the last line",
                            required = false)
                    Long skip,
            @Nullable
                    @ToolParam(
                            description =
                                    "The number of lines to return (optional; if neither limit nor skip is provided, returns the LAST 100 lines; with skip set, defaults to 100 lines forward), positive values return lines from the start, negative values return lines from the end",
                            required = false)
                    Integer limit)
            throws IOException {
        var run = getBuildByNumberOrLast(jobFullName, buildNumber).orElse(null);
        if (run == null) {
            return null;
        }
        FlowGraph graph = FlowGraph.of(run);
        BlockStartNode stage = graph.stageStarts.stream()
                .filter(start -> start.getId().equals(stageId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Build #" + run.getNumber() + " of " + jobFullName
                        + " has no stage or parallel branch with id '" + stageId + "'"));
        List<AnnotatedLargeText<?>> logs = new ArrayList<>();
        for (FlowNode node : graph.nodesIn(stage)) {
            LogAction logAction = node.getAction(LogAction.class);
            if (logAction != null) {
                logs.add(logAction.getLogText());
            }
        }
        return BuildLogsExtension.readLines(logs, run.getCharset(), skip, limit);
    }

    /** The nodes of one build's flow graph, in the order they were created, with what is needed to report stages. */
    private static final class FlowGraph {
        private final Run<?, ?> run;
        private final FlowExecution execution;
        private final List<FlowNode> nodes;
        private final Map<String, BlockEndNode<?>> endNodes = new HashMap<>();
        private final List<BlockStartNode> stageStarts = new ArrayList<>();

        private FlowGraph(Run<?, ?> run, FlowExecution execution) {
            this.run = run;
            this.execution = execution;
            this.nodes = new ArrayList<>(new DepthFirstScanner().allNodes(execution));
            this.nodes.sort(NODE_ORDER);
            for (FlowNode node : nodes) {
                if (node instanceof BlockEndNode<?> end) {
                    endNodes.put(end.getStartNode().getId(), end);
                } else if (node instanceof BlockStartNode start && start.getAction(LabelAction.class) != null) {
                    stageStarts.add(start);
                }
            }
        }

        static FlowGraph of(Run<?, ?> run) {
            if (!(run instanceof FlowExecutionOwner.Executable executable)) {
                throw new IllegalArgumentException(run.getFullDisplayName() + " is not a Pipeline build");
            }
            FlowExecutionOwner owner = executable.asFlowExecutionOwner();
            FlowExecution execution = owner != null ? owner.getOrNull() : null;
            if (execution == null) {
                throw new IllegalArgumentException(
                        run.getFullDisplayName() + " has no flow graph yet (it has not started, or failed to start)");
            }
            return new FlowGraph(run, execution);
        }

        /** The nodes inside the block that {@code start} opens, the start node first. */
        List<FlowNode> nodesIn(BlockStartNode start) {
            List<FlowNode> inside = new ArrayList<>();
            for (FlowNode node : nodes) {
                if (node == start || node.getAllEnclosingIds().contains(start.getId())) {
                    inside.add(node);
                }
            }
            return inside;
        }

        PipelineStage describe(BlockStartNode start) {
            BlockEndNode<?> end = endNodes.get(start.getId());
            long startTime = TimingAction.getStartTime(start);
            long endTime = end != null ? TimingAction.getStartTime(end) : System.currentTimeMillis();
            long duration = startTime > 0 ? Math.max(0, endTime - startTime) : 0;

            StageStatus status;
            String errorMessage = null;
            String tag = stageStatusTag(start);
            ErrorAction errorAction = end != null ? end.getError() : null;
            Throwable error = errorAction != null ? errorAction.getError() : null;
            if (tag != null && tag.startsWith("SKIPPED")) {
                status = StageStatus.SKIPPED;
            } else if (end == null && !execution.isComplete()) {
                status = StageStatus.IN_PROGRESS;
            } else if (end == null) {
                // Every block of a finished build has an end node unless the build was killed.
                status = toStatus(run.getResult() != null ? run.getResult() : Result.ABORTED);
            } else if (error != null) {
                status = error instanceof FlowInterruptedException interrupted
                        ? toStatus(interrupted.getResult())
                        : StageStatus.FAILURE;
                FlowNode origin = ErrorAction.findOrigin(error, execution);
                // The error is also recorded on the end of every block it propagated out of: report its message
                // only on the blocks that contain the node where it was thrown.
                if (origin == null
                        || origin == start
                        || origin.getAllEnclosingIds().contains(start.getId())) {
                    errorMessage = errorMessage(error);
                }
            } else if (FAILED_AND_CONTINUED.equals(tag)) {
                status = StageStatus.FAILURE;
            } else {
                status = toStatus(worstWarning(start));
            }

            ThreadNameAction branch = start.getAction(ThreadNameAction.class);
            return new PipelineStage(
                    start.getId(),
                    branch != null ? branch.getThreadName() : start.getDisplayName(),
                    branch != null ? StageType.PARALLEL_BRANCH : StageType.STAGE,
                    parentId(start),
                    status,
                    startTime,
                    duration,
                    errorMessage);
        }

        /** The {@code STAGE_STATUS} tag of the labelled block, or else of the node just above it, the stage step's own start. */
        private static String stageStatusTag(BlockStartNode start) {
            String tag = TagsAction.getTagValue(start, STAGE_STATUS_TAG);
            if (tag == null && start.getParents().size() == 1) {
                tag = TagsAction.getTagValue(start.getParents().get(0), STAGE_STATUS_TAG);
            }
            return tag;
        }

        /** The worst result set with a {@link WarningAction} (by {@code unstable} or {@code catchError}) inside the block. */
        private Result worstWarning(BlockStartNode start) {
            Result worst = Result.SUCCESS;
            for (FlowNode node : nodesIn(start)) {
                WarningAction warning = node.getPersistentAction(WarningAction.class);
                if (warning != null && warning.getResult().isWorseThan(worst)) {
                    worst = warning.getResult();
                }
            }
            return worst;
        }

        private String parentId(BlockStartNode start) {
            for (BlockStartNode enclosing : start.iterateEnclosingBlocks()) {
                if (enclosing.getAction(LabelAction.class) != null) {
                    return enclosing.getId();
                }
            }
            return null;
        }

        private static String errorMessage(Throwable error) {
            String message = error.getMessage();
            if (message != null && !message.isBlank()) {
                return message;
            }
            if (error instanceof FlowInterruptedException interrupted) {
                // The causes read like "Aborted by admin"; an interruption by the system has none.
                return interrupted.getCauses().isEmpty()
                        ? "Interrupted (" + interrupted.getResult() + ")"
                        : interrupted.getCauses().stream()
                                .map(CauseOfInterruption::getShortDescription)
                                .collect(Collectors.joining("; "));
            }
            return error.getClass().getName();
        }

        private static StageStatus toStatus(Result result) {
            if (result == Result.SUCCESS) {
                return StageStatus.SUCCESS;
            } else if (result == Result.UNSTABLE) {
                return StageStatus.UNSTABLE;
            } else if (result == Result.NOT_BUILT) {
                return StageStatus.NOT_BUILT;
            } else if (result == Result.ABORTED) {
                return StageStatus.ABORTED;
            }
            return StageStatus.FAILURE;
        }

        /** Creation order: node ids are increasing numbers in a CPS flow graph. */
        private static final Comparator<FlowNode> NODE_ORDER = Comparator.comparingLong(
                        (FlowNode node) -> parseId(node.getId()))
                .thenComparing(FlowNode::getId);

        private static long parseId(String id) {
            try {
                return Long.parseLong(id);
            } catch (NumberFormatException e) {
                return Long.MAX_VALUE;
            }
        }
    }
}
