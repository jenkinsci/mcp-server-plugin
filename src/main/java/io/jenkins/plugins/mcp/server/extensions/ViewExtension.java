package io.jenkins.plugins.mcp.server.extensions;

import hudson.Extension;
import hudson.model.Item;
import hudson.model.TopLevelItem;
import hudson.model.View;
import io.jenkins.plugins.mcp.server.McpServerExtension;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.annotation.ToolParam;
import java.util.Comparator;
import java.util.List;
import jenkins.model.Jenkins;

@Extension
public class ViewExtension implements McpServerExtension {

    public record ViewInfo(String name, String url) {}

    @Tool(
            description = "List accessible Jenkins views",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public List<ViewInfo> getViews() {
        return Jenkins.get().getViews().stream()
                .filter(view -> view.hasPermission(View.READ))
                .map(view -> new ViewInfo(view.getViewName(), view.getUrl()))
                .toList();
    }

    @Tool(
            description = "Get a paginated list of jobs belonging to a Jenkins view",
            defaultTree = "name,fullName,url,color,lastBuild[number,result,timestamp]",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public List<TopLevelItem> getViewJobs(
            @ToolParam(description = "Name of the Jenkins view") String viewName,
            @ToolParam(description = "Zero-based starting index", required = false) Integer skip,
            @ToolParam(description = "Maximum number of items to return, up to 10", required = false) Integer limit) {

        if (viewName == null || viewName.isBlank()) {
            return List.of();
        }

        View view = Jenkins.get().getView(viewName);

        if (view == null) {
            return List.of();
        }

        view.checkPermission(View.READ);

        int offset = skip == null || skip < 0 ? 0 : skip;
        int pageSize = limit == null || limit < 0 || limit > 10 ? 10 : limit;

        return view.getItems().stream()
                .filter(item -> item.hasPermission(Item.READ))
                .sorted(Comparator.comparing(Item::getFullName))
                .skip(offset)
                .limit(pageSize)
                .toList();
    }
}
