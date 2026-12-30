package io.jenkins.plugins.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import hudson.ExtensionList;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.Queue;
import hudson.model.User;
import hudson.model.labels.LabelAtom;
import hudson.security.ACL;
import hudson.security.ACLContext;
import io.jenkins.plugins.mcp.server.extensions.DefaultMcpServer;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.jenkins.plugins.mcp.server.junit.TestCrumbIssuerMcpExtension;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import jenkins.model.queue.QueueItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Tests for {@link DefaultMcpServer#getQueueItems(Integer, Integer)}, including pagination and
 * permission filtering matching {@link DefaultMcpServer#getQueueItem(long)}.
 */
@WithJenkins
@ExtendWith(TestCrumbIssuerMcpExtension.class)
class GetQueueItemsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private long parkJobInQueue(JenkinsRule j, String name) throws Exception {
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            FreeStyleProject p = j.createFreeStyleProject(name);
            p.setAssignedLabel(new LabelAtom("no-such-agent-exists"));
            p.scheduleBuild2(0);
            Queue.Item item = j.jenkins.getQueue().getItem(p);
            assertNotNull(item, "job should be parked in the queue");
            return item.getId();
        }
    }

    @Test
    void returnsEmptyListWhenQueueIsEmpty(JenkinsRule j) {
        DefaultMcpServer server = ExtensionList.lookupSingleton(DefaultMcpServer.class);
        assertThat(server.getQueueItems(null, null)).isEmpty();
    }

    @Test
    void hidesUnreadableJobsFromQueueListing(JenkinsRule j) throws Exception {
        j.jenkins.setSecurityRealm(j.createDummySecurityRealm());
        long secretId = parkJobInQueue(j, "secret-queued-job");
        long publicId = parkJobInQueue(j, "public-queued-job");
        FreeStyleProject publicJob = j.jenkins.getItemByFullName("public-queued-job", FreeStyleProject.class);

        j.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader")
                .grant(Item.READ)
                .onItems(publicJob)
                .to("reader"));

        DefaultMcpServer server = ExtensionList.lookupSingleton(DefaultMcpServer.class);

        User reader = User.getById("reader", true);
        try (ACLContext ignored = ACL.as2(reader.impersonate2())) {
            var visible = server.getQueueItems(0, 20);
            assertEquals(1, visible.size(), "reader should only see queue items for readable jobs");
            assertEquals(publicId, visible.get(0).getId());
        }

        User admin = User.getById("admin", true);
        try (ACLContext ignored = ACL.as2(admin.impersonate2())) {
            var all = server.getQueueItems(0, 20);
            assertThat(all).extracting(QueueItem::getId).containsExactly(secretId, publicId);
        }
    }

    @Test
    void supportsPaginationAndBounds(JenkinsRule j) throws Exception {
        long id1 = parkJobInQueue(j, "queued-job-1");
        long id2 = parkJobInQueue(j, "queued-job-2");
        long id3 = parkJobInQueue(j, "queued-job-3");

        DefaultMcpServer server = ExtensionList.lookupSingleton(DefaultMcpServer.class);
        assertThat(server.getQueueItems(0, 2)).extracting(QueueItem::getId).containsExactly(id1, id2);
        assertThat(server.getQueueItems(2, 2)).extracting(QueueItem::getId).containsExactly(id3);
        // Invalid skip/limit fall back cleanly
        assertThat(server.getQueueItems(-5, 999)).extracting(QueueItem::getId).containsExactly(id1, id2, id3);
    }

    @McpClientTest
    void returnsQueuedItemsOverMcp(JenkinsRule j, JenkinsMcpClientBuilder clientBuilder) throws Exception {
        long id = parkJobInQueue(j, "mcp-queued-job");

        try (var client = clientBuilder.jenkins(j).build()) {
            Map<String, Object> args = new HashMap<>();
            args.put("limit", 10);
            var response = client.callTool(new McpSchema.CallToolRequest("getQueueItems", args));
            assertThat(response.isError()).isFalse();
            String json = ((McpSchema.TextContent) response.content().get(0)).text();
            Map<String, Object> envelope = MAPPER.readValue(json, new TypeReference<>() {});
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) envelope.get("result");
            assertThat(items).hasSize(1);
            assertEquals(id, ((Number) items.get(0).get("id")).longValue());
        }
    }
}
