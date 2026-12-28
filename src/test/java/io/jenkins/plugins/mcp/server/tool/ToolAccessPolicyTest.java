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

import static org.assertj.core.api.Assertions.assertThat;

import hudson.model.User;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class ToolAccessPolicyTest {

    @Test
    void readOnlyModeHidesEverythingNotKnownToBeReadOnly(JenkinsRule jenkins) {
        AtomicBoolean readOnly = new AtomicBoolean(false);
        var policy = new ToolAccessPolicy(Map.of(), Set.of("getJob"), readOnly::get);

        assertThat(policy.isVisible("getJob", null)).isTrue();
        assertThat(policy.isVisible("triggerBuild", null)).isTrue();
        assertThat(policy.isBlockedByReadOnlyMode("triggerBuild")).isFalse();

        readOnly.set(true);
        assertThat(policy.isVisible("getJob", null)).isTrue();
        assertThat(policy.isVisible("triggerBuild", null)).isFalse();
        // fail closed: a name the policy never heard of is not read-only
        assertThat(policy.isVisible("unknownTool", null)).isFalse();
        assertThat(policy.isBlockedByReadOnlyMode("triggerBuild")).isTrue();
        assertThat(policy.isBlockedByReadOnlyMode("getJob")).isFalse();
    }

    @Test
    void visibleToSnapshotsTheModeOnce(JenkinsRule jenkins) {
        AtomicBoolean readOnly = new AtomicBoolean(false);
        var policy = new ToolAccessPolicy(Map.of(), Set.of(), readOnly::get);

        var isVisible = policy.visibleTo(null);
        readOnly.set(true);
        // one tools/list response is filtered against one state
        assertThat(isVisible.test("triggerBuild")).isTrue();
        assertThat(policy.visibleTo(null).test("triggerBuild")).isFalse();
    }

    @Test
    void permissionsStillApplyToReadOnlyTools(JenkinsRule jenkins) {
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ)
                .everywhere()
                .to("reader"));
        var admin = User.getById("admin", true).impersonate2();
        var reader = User.getById("reader", true).impersonate2();

        var policy = new ToolAccessPolicy(
                Map.of("getSystemLog", List.of(Jenkins.SYSTEM_READ)), Set.of("getSystemLog"), () -> true);

        assertThat(policy.isVisible("getSystemLog", admin)).isTrue();
        assertThat(policy.isVisible("getSystemLog", reader)).isFalse();
    }
}
