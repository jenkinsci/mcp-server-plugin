package io.jenkins.plugins.mcp.server.extensions;

import hudson.Extension;
import hudson.model.View;
import io.jenkins.plugins.mcp.server.McpServerExtension;
import io.jenkins.plugins.mcp.server.annotation.Tool;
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
}
