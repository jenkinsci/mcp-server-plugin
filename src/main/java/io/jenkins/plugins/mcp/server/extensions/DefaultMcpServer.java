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

package io.jenkins.plugins.mcp.server.extensions;

import static io.jenkins.plugins.mcp.server.extensions.util.JenkinsUtil.getBuildByNumberOrLast;
import static io.jenkins.plugins.mcp.server.extensions.util.ParameterValueFactory.createParameterValue;

import hudson.Extension;
import hudson.ExtensionList;
import hudson.model.AbstractBuild;
import hudson.model.AbstractItem;
import hudson.model.Action;
import hudson.model.AdministrativeMonitor;
import hudson.model.Cause;
import hudson.model.CauseAction;
import hudson.model.Computer;
import hudson.model.Item;
import hudson.model.ItemGroup;
import hudson.model.Job;
import hudson.model.ParametersAction;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.model.User;
import hudson.security.AccessControlled;
import hudson.slaves.Cloud;
import io.jenkins.plugins.mcp.server.McpServerExtension;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.annotation.ToolParam;
import io.jenkins.plugins.mcp.server.tool.JenkinsMcpContext;
import jakarta.annotation.Nullable;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import jenkins.health.HealthCheck;
import jenkins.model.Jenkins;
import jenkins.model.ParameterizedJobMixIn;
import jenkins.model.queue.QueueItem;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.jenkinsci.plugins.workflow.cps.replay.ReplayAction;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.kohsuke.stapler.export.Exported;

@Extension
@Slf4j
public class DefaultMcpServer implements McpServerExtension {

    public static final String FULL_NAME = "fullName";

    public static boolean isWorkflowJobPluginInstalled() {
        var plugin = Jenkins.get().getPluginManager().getPlugin("workflow-job");
        return plugin != null && plugin.isActive();
    }

    /** What happened when cancelBuild was called. */
    public enum CancelStatus {
        STOP_REQUESTED,
        CANCELLED,
        NOT_RUNNING,
        NOT_FOUND,
        NO_PERMISSION,
        NOT_SUPPORTED
    }

    @Tool(
            description =
                    "Cancel a running build (give jobFullName and buildNumber) or an entry in the Jenkins queue "
                            + "(give queueId only). Returns one of: "
                            + "STOP_REQUESTED (the build was asked to stop, Jenkins may take some time to actually stop it, "
                            + "e.g. while a Pipeline runs its cleanup, so use getBuild to check whether it is still building "
                            + "and call this tool again if needed), CANCELLED (the queue item was removed), "
                            + "NOT_RUNNING (the build has already finished), NOT_FOUND (no such job, build or queue item), "
                            + "NO_PERMISSION (you are not allowed to cancel it), NOT_SUPPORTED (this kind of build cannot be stopped).")
    public CancelStatus cancelBuild(
            @Nullable
                    @ToolParam(
                            description = "Job full name of the Jenkins job (e.g., 'folder/job-name')",
                            required = false)
                    String jobFullName,
            @Nullable @ToolParam(description = "Build number of the build to stop", required = false)
                    Integer buildNumber,
            @Nullable @ToolParam(description = "Id of the queue item to cancel", required = false) Long queueId)
            throws ServletException, IOException {
        boolean hasJob = jobFullName != null && !jobFullName.isEmpty();
        if (queueId != null) {
            if (hasJob || buildNumber != null) {
                throw new IllegalArgumentException("Give either queueId, or jobFullName and buildNumber, not both");
            }
            Queue queue = Jenkins.get().getQueue();
            var queueItem = queue.getItem(queueId);
            if (queueItem == null || !queueItem.getTask().hasReadPermission()) {
                return CancelStatus.NOT_FOUND;
            }
            if (!queueItem.hasCancelPermission()) {
                return CancelStatus.NO_PERMISSION;
            }
            // false means the item left the queue in the meantime
            return queue.cancel(queueItem) ? CancelStatus.CANCELLED : CancelStatus.NOT_FOUND;
        }
        if (!hasJob || buildNumber == null) {
            throw new IllegalArgumentException("Give either queueId, or jobFullName and buildNumber");
        }
        var job = Jenkins.get().getItemByFullName(jobFullName, Job.class);
        if (job == null) {
            return CancelStatus.NOT_FOUND;
        }
        if (!job.hasPermission(Item.CANCEL)) {
            return CancelStatus.NO_PERMISSION;
        }

        var build = job.getBuildByNumber(buildNumber);
        if (build == null) {
            return CancelStatus.NOT_FOUND;
        }
        if (!build.isBuilding()) {
            return CancelStatus.NOT_RUNNING;
        }
        if (build instanceof AbstractBuild<?, ?> ab) {
            if (ab.getExecutor() == null && ab.getOneOffExecutor() == null) {
                // still marked as building, but there is nothing left to stop
                return CancelStatus.NOT_RUNNING;
            }
            ab.doStop();
        } else if (isWorkflowJobPluginInstalled() && build instanceof WorkflowRun wr) {
            wr.doStop();
        } else {
            return CancelStatus.NOT_SUPPORTED;
        }
        return CancelStatus.STOP_REQUESTED;
    }

    @Tool(
            description = "Get a specific build or the last build of a Jenkins job",
            defaultTree = "number,url,result,building,timestamp,duration,displayName,description",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public Run getBuild(
            @ToolParam(description = "Job full name of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description = "Build number (optional, if not provided, returns the last build)",
                            required = false)
                    Integer buildNumber) {
        return getBuildByNumberOrLast(jobFullName, buildNumber).orElse(null);
    }

    @Tool(
            description = "Get a Jenkins job by its full path",
            defaultTree = "name,fullName,url,description,buildable,color,inQueue,"
                    + "lastBuild[number,url,result,building,timestamp],"
                    + "lastCompletedBuild[number,url,result],healthReport[score,description]",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public Job getJob(
            @ToolParam(description = "Job full name of the Jenkins job (e.g., 'folder/job-name')") String jobFullName) {
        return Jenkins.get().getItemByFullName(jobFullName, Job.class);
    }

    /**
     * A {@link Cause} that indicates a Jenkins build was triggered via MCP call.
     * <p>
     * This is useful for the end user to understand that the call was trigger through this plugin's code
     * and not some manual user intervention.</p>
     * <p>And among others, it allows plugins like
     * <a href="https://plugins.jenkins.io/buildtriggerbadge/">...</a> to offer custom badges</p>
     *
     * @see #triggerBuild(String, Map)
     */
    @Data
    @AllArgsConstructor
    public static class MCPCause extends Cause {
        private String addr;
        private String userId;

        public MCPCause(String addr) {
            this(addr, null);
        }

        @Exported(visibility = 3)
        public String getAddr() {
            return this.addr;
        }

        /**
         * The Jenkins user who initiated the MCP request, when available.
         *
         * <p>The MCP cause precedes the standard {@link Cause.UserIdCause} in the build's cause list.
         * Exporting the same user ID here preserves the identity expected by existing Pipelines that
         * inspect the first cause, without changing cause ordering or removing the dedicated user cause.
         */
        @Exported(visibility = 3)
        public String getUserId() {
            return this.userId;
        }

        /** The initiating user's current Jenkins display name, when available. */
        @Exported(visibility = 3)
        public String getUserName() {
            if (userId == null) {
                return null;
            }
            User user = User.getById(userId, false);
            return user != null ? user.getDisplayName() : userId;
        }

        @Override
        public String getShortDescription() {
            return "Triggered via MCP Client from " + addr;
        }
    }

    private static CauseAction createMcpCauseAction(String remoteAddr) {
        var userCause = new Cause.UserIdCause();
        return new CauseAction(new MCPCause(remoteAddr, userCause.getUserId()), userCause);
    }

    @Tool(description = "Trigger a build for a Jenkins job", treePruneSupported = true)
    public QueueItem triggerBuild(
            @ToolParam(description = "Full path of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @ToolParam(
                            description = "Build parameters (optional, e.g., {key1=value1,key2=value2})",
                            required = false,
                            additionalProperties =
                                    "{\"type\":[\"string\",\"boolean\",\"integer\",\"number\",\"array\"]}")
                    Map<String, Object> parameters) {
        var job = Jenkins.get().getItemByFullName(jobFullName, ParameterizedJobMixIn.ParameterizedJob.class);

        if (job != null) {
            job.checkPermission(Item.BUILD);
            // Queue#schedule2 does not check this, unlike the Build Now button and the REST API
            if (!job.isBuildable()) {
                throw new IllegalStateException(jobFullName + " is not buildable (it may be disabled)");
            }
            var remoteAddr = JenkinsMcpContext.get().getHttpServletRequest().getRemoteAddr();
            List<Action> actions = new ArrayList<>();
            actions.add(createMcpCauseAction(remoteAddr));

            if (job.isParameterized() && job instanceof Job j) {
                ParametersDefinitionProperty parametersDefinition =
                        (ParametersDefinitionProperty) j.getProperty(ParametersDefinitionProperty.class);
                var parameterValues = parametersDefinition.getParameterDefinitions().stream()
                        .map(param -> {
                            if (parameters != null && parameters.containsKey(param.getName())) {
                                var value = parameters.get(param.getName());
                                return createParameterValue(param, value);
                            } else {
                                return param.getDefaultParameterValue();
                            }
                        })
                        .filter(Objects::nonNull)
                        .toList();

                actions.add(new ParametersAction(parameterValues));
            }

            var scheduleResult = Jenkins.get().getQueue().schedule2(job, 0, actions);
            return scheduleResult.getItem();
        }
        return null;
    }

    @Tool(
            description =
                    "Get a paginated list of Jenkins jobs, sorted by name. Returns up to 'limit' jobs starting from the 'skip' index. If no jobs are available in the requested range, returns an empty list.",
            defaultTree = "name,fullName,url,color,lastBuild[number,result,timestamp]",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public List<Job> getJobs(
            @ToolParam(
                            description =
                                    "The full path of the Jenkins folder (e.g., 'folder'), if not specified, it returns the items under root",
                            required = false)
                    String parentFullName,
            @ToolParam(
                            description = "The 0 based started index, if not specified, then start from the first (0)",
                            required = false)
                    Integer skip,
            @ToolParam(
                            description =
                                    "The maximum number of items to return. If not specified, returns 10 items. Cannot exceed 10 items.",
                            required = false)
                    Integer limit) {

        if (skip == null || skip < 0) {
            skip = 0;
        }
        if (limit == null || limit < 0 || limit > 10) {
            limit = 10;
        }
        ItemGroup parent = null;
        if (parentFullName == null || parentFullName.isEmpty()) {
            parent = Jenkins.get();
        } else {
            var fullNameItem = Jenkins.get().getItemByFullName(parentFullName, AbstractItem.class);
            if (fullNameItem instanceof ItemGroup) {
                parent = (ItemGroup) fullNameItem;
            }
        }
        if (parent != null) {
            return parent.getItemsStream()
                    .sorted(Comparator.comparing(Item::getName))
                    .skip(skip)
                    .limit(limit)
                    .toList();
        } else {
            return List.of();
        }
    }

    @Tool(description = "Update build display name and/or description") // keep the default value for destructive (true)
    @SneakyThrows
    public boolean updateBuild(
            @ToolParam(description = "Full path of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description = "Build number (optional, if not provided, updates the last build)",
                            required = false)
                    Integer buildNumber,
            @Nullable @ToolParam(description = "New display name for the build", required = false) String displayName,
            @Nullable @ToolParam(description = "New description for the build", required = false) String description) {

        var optBuild = getBuildByNumberOrLast(jobFullName, buildNumber);
        boolean updated = false;
        if (optBuild.isPresent()) {
            var build = optBuild.get();
            if (displayName != null && !displayName.isEmpty()) {
                build.setDisplayName(displayName);
                updated = true;
            }
            if (description != null && !description.isEmpty()) {
                build.setDescription(description);
                updated = true;
            }
        }

        return updated;
    }

    public record WhoAmIResponse(String fullName) {}

    public record GetReplayScriptsResult(String mainScript, Map<String, String> loadedScripts) {}

    @Tool(
            description =
                    "Get information about the currently authenticated user/principal, including their full name or 'anonymous' if not authenticated",
            structuredOutput = true,
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    @SneakyThrows
    public WhoAmIResponse whoAmI() {
        var name = Jenkins.getAuthentication2().getName();
        var user = User.getById(name, false);
        return new WhoAmIResponse(user != null ? user.getFullName() : name);
    }

    @Tool(
            description =
                    "Checks the health and readiness status of a Jenkins instance, including whether it's in quiet"
                            + " mode, has active administrative monitors, current queue size, root URL Status, and available executor capacity."
                            + " This tool provides a comprehensive overview of the controller's operational state to determine if"
                            + " it's stable and ready to build. Use this tool to assess Jenkins instance health rather than"
                            + " simple up/down status.",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public Map<String, Object> getStatus() {
        var map = new HashMap<String, Object>();
        var jenkins = Jenkins.get();
        var quietMode = jenkins.isQuietingDown();
        var queue = jenkins.getQueue();
        var availableExecutors = Arrays.stream(jenkins.getComputers())
                .filter(Computer::isOnline)
                .map(Computer::countExecutors)
                .reduce(0, Integer::sum);

        map.put("Quiet Mode", quietMode);
        if (quietMode) {
            map.put(
                    "Quiet Mode reason",
                    jenkins.getQuietDownReason() != null ? jenkins.getQuietDownReason() : "Unknown");
        }
        map.put("Full Queue Size", queue.getItems().length);
        map.put("Buildable Queue Size", queue.countBuildableItems());
        map.put("Available executors (any label)", availableExecutors);
        // Tell me which clouds are defined as they can be used to provision ephemeral agents
        if (Jenkins.get().hasAnyPermission(Jenkins.SYSTEM_READ)) {
            map.put(
                    "Defined clouds that can provide agents (any label)",
                    jenkins.clouds.stream()
                            .filter(cloud -> cloud.canProvision(new Cloud.CloudState(null, 1)))
                            .map(Cloud::getDisplayName)
                            .toList());
        }
        // getActiveAdministrativeMonitors is already protected, so no need to check the user
        map.put(
                "Active administrative monitors",
                jenkins.getActiveAdministrativeMonitors().stream()
                        .map(AdministrativeMonitor::getDisplayName)
                        .toList());

        // Explicit root URL health check
        if (jenkins.getRootUrl() == null || jenkins.getRootUrl().isEmpty()) {
            map.put(
                    "Root URL Status",
                    "ERROR: Jenkins root URL is not configured. Please configure the Jenkins URL under \"Manage Jenkins → Configure System → Jenkins Location\" so tools like getJobs can work properly.\n ");
        } else {
            map.put("Root URL Status", "OK");
        }

        // Query HealthCheck extensions
        var healthChecks = new ArrayList<Map<String, Object>>();
        var failingHealthChecks = new ArrayList<String>();
        boolean allHealthChecksPassed = true;

        for (HealthCheck healthCheck : ExtensionList.lookup(HealthCheck.class)) {
            var checkData = new HashMap<String, Object>();
            String checkName = healthCheck.getName();
            checkData.put("name", checkName);
            try {
                boolean passed = healthCheck.check();
                checkData.put("healthy", passed);
                if (!passed) {
                    allHealthChecksPassed = false;
                    failingHealthChecks.add(checkName);
                }
            } catch (Exception e) {
                allHealthChecksPassed = false;
                checkData.put("healthy", false);
                checkData.put(
                        "error",
                        e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
                failingHealthChecks.add(checkName);
            }
            healthChecks.add(checkData);
        }

        map.put("Healthy", allHealthChecksPassed);
        map.put("Health checks", healthChecks);
        if (!allHealthChecksPassed) {
            map.put("Failing health checks", failingHealthChecks);
        }

        return map;
    }

    @Tool(
            description =
                    "Get the queue item details by its ID. The caller can check the queue item's status, build details, and other relevant information.",
            treePruneSupported = true,
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public QueueItem getQueueItem(@ToolParam(description = "The queue item id") long id) {
        Queue.Item item = Jenkins.get().getQueue().getItem(id);
        if (item == null) {
            return null;
        }
        // Only expose the queue item if the caller can read the job behind it. Core hides this
        // data the same way in Queue.Item#getApi(); we serialize the item directly, so we have to
        // apply the check here or we leak details of jobs the caller cannot see.
        if (item.task instanceof AccessControlled ac) {
            ac.checkPermission(Item.READ);
            return item;
        }
        // Task isn't access-controlled: play it safe and hide it, like core does.
        return null;
    }

    @Tool(
            description =
                    "List items currently waiting in the Jenkins build queue, including their queue ID, task details, and why they are waiting or blocked. Only items for jobs the caller can read are returned.",
            treePruneSupported = true,
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public List<QueueItem> getQueueItems(
            @ToolParam(description = "The 0 based starting index; if not specified, starts from 0", required = false)
                    Integer skip,
            @ToolParam(
                            description =
                                    "The maximum number of items to return. If not specified, returns 20 items. Cannot exceed 50 items.",
                            required = false)
                    Integer limit) {
        if (skip == null || skip < 0) {
            skip = 0;
        }
        if (limit == null || limit <= 0 || limit > 50) {
            limit = 20;
        }
        // Filter by Item.READ before pagination so unreadable jobs are never leaked (directly or via
        // page gaps/counts). Hide non-AccessControlled tasks the same way getQueueItem does.
        return Arrays.stream(Jenkins.get().getQueue().getItems())
                .filter(item -> item.task instanceof AccessControlled ac && ac.hasPermission(Item.READ))
                .sorted(Comparator.comparingLong(Queue.Item::getId))
                .skip(skip)
                .limit(limit)
                .map(QueueItem.class::cast)
                .toList();
    }

    @Tool(
            description =
                    "Rebuild a Jenkins build: re-run it with the same parameters and the same trigger causes (for example a GitLab or GitHub webhook), like the Rebuild button. To re-run the original Pipeline script, use getReplayScripts and replayBuild. Returns the queue item for the new build.",
            treePruneSupported = true)
    public QueueItem rebuildBuild(
            @ToolParam(description = "Full path of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description = "Build number (optional, if not provided, rebuilds the last build)",
                            required = false)
                    Integer buildNumber) {
        var optBuild = getBuildByNumberOrLast(jobFullName, buildNumber);
        if (optBuild.isEmpty()) {
            return null;
        }
        Run<?, ?> run = optBuild.get();
        Job<?, ?> job = run.getParent();
        job.checkPermission(Item.BUILD);

        // Like the Rebuilder plugin: keep the original causes (a GitLab webhook cause tells the job what to
        // build), but credit the new run to the MCP caller instead of whoever started the original.
        // Not a Replay: ReplayAction.run2 drops the original causes and cannot be given others.
        // A copied restart cause would make Declarative skip the stages before the restarted one.
        var remoteAddr = JenkinsMcpContext.get().getHttpServletRequest().getRemoteAddr();
        List<Cause> causes = new ArrayList<>(createMcpCauseAction(remoteAddr).getCauses());
        run.getCauses().stream()
                .filter(c -> !(c instanceof Cause.UserIdCause)
                        && !(c instanceof MCPCause)
                        && !c.getClass().getName().equals(RESTART_DECLARATIVE_CAUSE))
                .forEach(causes::add);

        List<Action> actions = new ArrayList<>();
        actions.add(new CauseAction(causes));
        actions.addAll(run.getActions(ParametersAction.class));
        return ParameterizedJobMixIn.scheduleBuild2(job, 0, actions.toArray(new Action[0]));
    }

    private static final String RESTART_DECLARATIVE_CAUSE =
            "org.jenkinsci.plugins.pipeline.modeldefinition.causes.RestartDeclarativePipelineCause";

    @Tool(
            description =
                    "Get the pipeline script(s) of a build for replay. Returns the main script and loaded scripts. Only available for Pipeline (replayable) builds.",
            structuredOutput = true,
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public GetReplayScriptsResult getReplayScripts(
            @ToolParam(description = "Full path of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description = "Build number (optional, if not provided, uses the last build)",
                            required = false)
                    Integer buildNumber) {
        var optBuild = getBuildByNumberOrLast(jobFullName, buildNumber);
        if (optBuild.isEmpty()) {
            throw new IllegalArgumentException("Build not found for job " + jobFullName);
        }
        Run<?, ?> run = optBuild.get();
        ReplayAction replayAction = run.getAction(ReplayAction.class);
        if (replayAction == null) {
            throw new IllegalArgumentException(
                    "Not a replayable Pipeline build. Replay is only available for Pipeline jobs (workflow-cps).");
        }
        // SECURITY-3759: the replay script is the job's pipeline source, equivalent to config.xml, so gate
        // its disclosure on Item.EXTENDED_READ (same as getJobScm and GET /job/.../config.xml).
        if (run.getParent().hasPermission(Item.EXTENDED_READ)) {
            String mainScript = replayAction.getOriginalScript();
            Map<String, String> loadedScripts = replayAction.getOriginalLoadedScripts();
            return new GetReplayScriptsResult(mainScript, loadedScripts != null ? loadedScripts : Map.of());
        }
        return new GetReplayScriptsResult("", Map.of());
    }

    @Tool(
            description =
                    "Replay a Pipeline build with optionally modified script(s). Runs the job again with the given main script and optional loaded scripts. Only available for Pipeline jobs.",
            treePruneSupported = true)
    public QueueItem replayBuild(
            @ToolParam(description = "Full path of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description = "Build number (optional, if not provided, uses the last build)",
                            required = false)
                    Integer buildNumber,
            @ToolParam(description = "Main pipeline script content") String mainScript,
            @Nullable
                    @ToolParam(
                            description =
                                    "Loaded scripts map (optional): script name to content. If not provided, original loaded scripts are used.",
                            required = false)
                    Map<String, String> loadedScripts) {
        var optBuild = getBuildByNumberOrLast(jobFullName, buildNumber);
        if (optBuild.isEmpty()) {
            return null;
        }
        Run<?, ?> run = optBuild.get();
        ReplayAction replayAction = run.getAction(ReplayAction.class);
        if (replayAction == null) {
            throw new IllegalArgumentException(
                    "Not a replayable Pipeline build. Replay is only available for Pipeline jobs (workflow-cps).");
        }
        if (!replayAction.isEnabled() || !replayAction.isReplayableSandboxTest()) {
            throw new IllegalStateException("Replay not allowed for this build (permission or script approval).");
        }
        Map<String, String> scriptsToUse =
                loadedScripts != null ? loadedScripts : replayAction.getOriginalLoadedScripts();
        if (scriptsToUse == null) {
            scriptsToUse = Map.of();
        }
        Queue.Item item = replayAction.run2(mainScript, scriptsToUse);
        return item != null ? (QueueItem) item : null;
    }
}
