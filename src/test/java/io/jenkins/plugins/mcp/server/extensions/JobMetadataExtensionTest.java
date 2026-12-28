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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import com.jayway.jsonpath.JsonPath;
import hudson.ExtensionList;
import hudson.model.Item;
import hudson.model.User;
import hudson.security.ACL;
import io.jenkins.plugins.mcp.server.junit.JenkinsMcpClientBuilder;
import io.jenkins.plugins.mcp.server.junit.McpClientTest;
import io.modelcontextprotocol.spec.McpSchema;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import jenkins.model.Jenkins;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.json.JsonMapper;

@WithJenkins
class JobMetadataExtensionTest {

    @Test
    void previewDefaultsToNoMutation(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        job.setDescription("original");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var result = extension.updateJobMetadata("job", before.revision(), " Friendly ", "proposed", null, null);

        assertThat(result.applied()).isFalse();
        assertThat(result.before()).isEqualTo(before);
        assertThat(result.after().displayName()).isEqualTo("Friendly");
        assertThat(result.after().description()).isEqualTo("proposed");
        assertThat(result.confirmationToken()).isNotBlank();
        assertThat(result.changeId()).isNull();
        assertThat(extension.getJobMetadataChanges("job")).isEmpty();
        assertThat(extension.getJobMetadata("job")).isEqualTo(before);
        job.getConfigFile().unmarshal(job);
        assertThat(job.getDescription()).isEqualTo("original");
    }

    @Test
    void appliesAndPersistsOnlySuppliedFields(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        job.setDisplayName("Friendly");
        job.setDescription("original");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");

        var result = apply(extension, "job", before.revision(), null, "updated");
        assertThat(result.applied()).isTrue();
        assertThat(result.after().revision()).isNotEqualTo(before.revision());
        job.getConfigFile().unmarshal(job);
        assertThat(job.getName()).isEqualTo("job");
        assertThat(job.getDisplayNameOrNull()).isEqualTo("Friendly");
        assertThat(job.getDescription()).isEqualTo("updated");

        result = apply(extension, "job", result.after().revision(), "", "");
        job.getConfigFile().unmarshal(job);
        assertThat(job.getDisplayNameOrNull()).isNull();
        assertThat(job.getDescription()).isEmpty();
        assertThat(result.after()).isEqualTo(extension.getJobMetadata("job"));
    }

    @Test
    void refusesStaleOrOtherJobRevisionWithoutMutation(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        var other = jenkins.createFreeStyleProject("other");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var stale = extension.getJobMetadata("job").revision();
        job.setDescription("changed by another editor");

        assertThatThrownBy(() -> extension.updateJobMetadata("job", stale, "new", null, false, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("metadata changed");
        var otherRevision = extension.getJobMetadata(other.getFullName()).revision();
        assertThatThrownBy(() -> extension.updateJobMetadata("job", otherRevision, "new", null, false, null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(job.getDescription()).isEqualTo("changed by another editor");
        assertThat(job.getDisplayNameOrNull()).isNull();
    }

    @Test
    void readersCannotPreviewOrApplyChanges(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ)
                .everywhere()
                .to("reader", "editor")
                .grant(Item.CONFIGURE)
                .everywhere()
                .to("editor"));
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        String revision;
        try (var ignored = ACL.as2(User.getById("reader", true).impersonate2())) {
            revision = extension.getJobMetadata("job").revision();
            assertThatThrownBy(() -> extension.updateJobMetadata("job", revision, "new", null, true, null))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> extension.updateJobMetadata("job", revision, "new", null, false, null))
                    .isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> extension.getJobMetadataChanges("job")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> extension.revertJobMetadata("job", "invalid", true, null))
                    .isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored = ACL.as2(User.getById("editor", true).impersonate2())) {
            assertThat(apply(extension, "job", revision, "new", null).applied()).isTrue();
        }
        try (var ignored = ACL.as2(Jenkins.ANONYMOUS2)) {
            assertThatThrownBy(() -> extension.getJobMetadata("job")).isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(job.getDisplayName()).isEqualTo("new");
    }

    @Test
    void rejectsIncompleteRequests(JenkinsRule jenkins) throws Exception {
        jenkins.createFreeStyleProject("job");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        String revision = extension.getJobMetadata("job").revision();
        assertThatThrownBy(() -> extension.updateJobMetadata("job", revision, null, null, false, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> extension.updateJobMetadata("job", "", "new", null, false, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> extension.updateJobMetadata("job", null, "new", null, false, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("expectedRevision is required");
        for (String name : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> extension.getJobMetadata(name))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("jobFullName is required");
        }
        assertThatThrownBy(() -> extension.revertJobMetadata("job", null, true, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid metadata change ID");
        assertThatThrownBy(() -> extension.getJobMetadata("missing")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void applyingRequiresConfirmationForExactOperationAndCaller(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var preview = extension.updateJobMetadata("job", before.revision(), "approved", null, true, null);

        assertThatThrownBy(() -> extension.updateJobMetadata("job", before.revision(), "approved", null, false, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("confirmationToken");
        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "not approved", null, false, preview.confirmationToken()))
                .isInstanceOf(IllegalArgumentException.class);
        try (var ignored = ACL.as2(User.getById("other", true).impersonate2())) {
            assertThatThrownBy(() -> extension.updateJobMetadata(
                            "job", before.revision(), "approved", null, false, preview.confirmationToken()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(job.getDisplayNameOrNull()).isNull();
        assertThat(extension.getJobMetadataChanges("job")).isEmpty();
    }

    @Test
    void durableHistoryAndRevertRestoreExactNullsAndAreReversible(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var applied = apply(extension, "job", before.revision(), "Friendly", "description");
        assertThat(applied.changeId()).isNotBlank();

        // Reload Jenkins to prove rollback does not depend on the original job/extension instance.
        jenkins.jenkins.reload();
        extension = new JobMetadataExtension();
        job = jenkins.jenkins.getItemByFullName("job", hudson.model.FreeStyleProject.class);
        var history = extension.getJobMetadataChanges("job");
        assertThat(history).singleElement().satisfies(saved -> {
            assertThat(saved.before()).isEqualTo(before);
            assertThat(saved.after()).isEqualTo(applied.after());
            assertThat(saved.changeId()).isEqualTo(applied.changeId());
        });
        var preview = extension.revertJobMetadata("job", applied.changeId(), null, null);
        assertThat(preview.applied()).isFalse();
        assertThat(preview.after()).isEqualTo(before);
        assertThat(extension.getJobMetadata("job")).isEqualTo(applied.after());
        JobMetadataExtension reloaded = extension;
        assertThatThrownBy(() -> reloaded.revertJobMetadata("job", applied.changeId(), false, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> reloaded.revertJobMetadata("job", applied.changeId(), false, applied.confirmationToken()))
                .isInstanceOf(IllegalArgumentException.class);
        var reverted = extension.revertJobMetadata("job", applied.changeId(), false, preview.confirmationToken());
        job.getConfigFile().unmarshal(job);
        assertThat(extension.getJobMetadata("job")).isEqualTo(before);
        assertThat(job.getDisplayNameOrNull()).isNull();
        assertThat(job.getDescription()).isNull();
        assertThat(extension.getJobMetadataChanges("job")).hasSize(2);
        var redo = extension.revertJobMetadata("job", reverted.changeId(), true, null);
        extension.revertJobMetadata("job", reverted.changeId(), false, redo.confirmationToken());
        assertThat(extension.getJobMetadata("job")).isEqualTo(applied.after());
    }

    @Test
    void revertRefusesDriftOtherJobsAndInvalidRecords(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        var other = jenkins.createFreeStyleProject("other");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var applied = apply(extension, "job", extension.getJobMetadata("job").revision(), "Friendly", null);
        var preview = extension.revertJobMetadata("job", applied.changeId(), true, null);
        job.setDescription("newer edit");
        assertThatThrownBy(() ->
                        extension.revertJobMetadata("job", applied.changeId(), false, preview.confirmationToken()))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> extension.revertJobMetadata("other", applied.changeId(), false, null))
                .isInstanceOf(java.io.IOException.class);
        var otherHistory = other.getRootDir().toPath().resolve("mcp-job-metadata");
        Files.createDirectories(otherHistory);
        Files.copy(
                job.getRootDir().toPath().resolve("mcp-job-metadata").resolve(applied.changeId() + ".json"),
                otherHistory.resolve(applied.changeId() + ".json"));
        assertThatThrownBy(() -> extension.revertJobMetadata("other", applied.changeId(), true, null))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Invalid metadata rollback record");
        assertThatThrownBy(() -> extension.revertJobMetadata("job", "../config", false, null))
                .isInstanceOf(IllegalArgumentException.class);
        Files.writeString(
                job.getRootDir().toPath().resolve("mcp-job-metadata").resolve(applied.changeId() + ".json"), "{}");
        assertThatThrownBy(() -> extension.revertJobMetadata("job", applied.changeId(), true, null))
                .isInstanceOf(java.io.IOException.class);
        assertThat(job.getDescription()).isEqualTo("newer edit");
    }

    @Test
    void backupAndSaveFailuresNeverReturnSuccess(JenkinsRule jenkins) throws Exception {
        var job = new FailingProject(jenkins.jenkins, "job");
        jenkins.jenkins.add(job, "job");
        job.save();
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var preview = extension.updateJobMetadata("job", before.revision(), "Friendly", null, true, null);
        var directory = job.getRootDir().toPath().resolve("mcp-job-metadata");
        Files.writeString(directory, "not a directory");
        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "Friendly", null, false, preview.confirmationToken()))
                .isInstanceOf(java.io.IOException.class);
        assertThat(extension.getJobMetadata("job")).isEqualTo(before);
        Files.delete(directory);
        var applied = apply(extension, "job", before.revision(), "Friendly", null);
        var revertPreview = extension.revertJobMetadata("job", applied.changeId(), true, null);
        job.failNextSave = true;
        assertThatThrownBy(() -> extension.revertJobMetadata(
                        "job", applied.changeId(), false, revertPreview.confirmationToken()))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("rollback record");
        job.getConfigFile().unmarshal(job);
        assertThat(extension.getJobMetadata("job")).isEqualTo(applied.after());
        assertThat(extension.getJobMetadataChanges("job")).hasSize(2);
        var next = extension.updateJobMetadata("job", applied.after().revision(), "Next", null, true, null);
        job.failNextSave = true;
        job.descriptionOnFailure = "newer external edit";
        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", applied.after().revision(), "Next", null, false, next.confirmationToken()))
                .isInstanceOf(java.io.IOException.class);
        job.getConfigFile().unmarshal(job);
        assertThat(job.getDescription()).isEqualTo("newer external edit");
        assertThat(job.getDisplayNameOrNull()).isEqualTo("Next");
    }

    private static class FailingProject extends hudson.model.FreeStyleProject {
        transient boolean failNextSave;
        transient String descriptionOnFailure;
        transient boolean failNextDisplayName;
        transient boolean failNextDescription;
        transient Runnable beforeRootDirAccess;
        transient Runnable afterSuccessfulSave;

        FailingProject(Jenkins parent, String name) {
            super(parent, name);
        }

        @Override
        public java.io.File getRootDir() {
            if (beforeRootDirAccess != null) {
                Runnable action = beforeRootDirAccess;
                beforeRootDirAccess = null;
                action.run();
            }
            return super.getRootDir();
        }

        @Override
        public void setDisplayNameOrNull(String displayName) throws java.io.IOException {
            if (failNextDisplayName) {
                failNextDisplayName = false;
                throw new IllegalStateException("simulated display name failure");
            }
            super.setDisplayNameOrNull(displayName);
        }

        @Override
        public void setDescription(String description) throws java.io.IOException {
            if (failNextDescription) {
                failNextDescription = false;
                throw new java.io.IOException("simulated description failure");
            }
            super.setDescription(description);
        }

        @Override
        public synchronized void save() throws java.io.IOException {
            if (failNextSave && !hudson.BulkChange.contains(this)) {
                failNextSave = false;
                if (descriptionOnFailure != null) {
                    setDescription(descriptionOnFailure);
                }
                throw new java.io.IOException("simulated save failure");
            }
            super.save();
            if (afterSuccessfulSave != null && !hudson.BulkChange.contains(this)) {
                Runnable action = afterSuccessfulSave;
                afterSuccessfulSave = null;
                action.run();
            }
        }
    }

    @Test
    void rejectsSymbolicLinkHistoryWithoutWritingToItsTarget(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var preview = extension.updateJobMetadata("job", before.revision(), "Friendly", null, true, null);
        var target = Files.createDirectory(jenkins.jenkins.getRootDir().toPath().resolve("history-target"));
        var directory = job.getRootDir().toPath().resolve("mcp-job-metadata");
        org.junit.jupiter.api.Assumptions.assumeTrue(!hudson.Functions.isWindows(), "Requires symbolic link support");
        Files.createSymbolicLink(directory, target);

        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "Friendly", null, false, preview.confirmationToken()))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("must not be a symbolic link");
        assertThatThrownBy(() -> extension.getJobMetadataChanges("job"))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("must not be a symbolic link");
        assertThat(extension.getJobMetadata("job")).isEqualTo(before);
        try (var entries = Files.list(target)) {
            assertThat(entries).isEmpty();
        }
        Files.delete(directory);
    }

    @Test
    void rejectsMalformedAndTamperedRollbackRecordsWithoutMutation(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var applied = apply(extension, "job", extension.getJobMetadata("job").revision(), "Friendly", null);
        var file = job.getRootDir().toPath().resolve("mcp-job-metadata").resolve(applied.changeId() + ".json");
        Files.writeString(file, "{broken");
        assertThatThrownBy(() -> extension.revertJobMetadata("job", applied.changeId(), true, null))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Unreadable metadata rollback record");

        var invalidRevision = new JobMetadataExtension.JobMetadata(
                "job", applied.after().displayName(), applied.after().description(), "invalid");
        var mapper = JsonMapper.builder().build();
        for (String json : List.of(
                "null",
                mapper.writeValueAsString(new JobMetadataExtension.SavedChange(
                        "wrong-id", "author", null, applied.before(), applied.after())),
                mapper.writeValueAsString(new JobMetadataExtension.SavedChange(
                        applied.changeId(), "author", null, null, applied.after())),
                mapper.writeValueAsString(new JobMetadataExtension.SavedChange(
                        applied.changeId(), "author", null, applied.before(), null)),
                mapper.writeValueAsString(new JobMetadataExtension.SavedChange(
                        applied.changeId(), "author", null, invalidRevision, applied.after())),
                mapper.writeValueAsString(new JobMetadataExtension.SavedChange(
                        applied.changeId(), "author", null, applied.before(), invalidRevision)))) {
            Files.writeString(file, json);
            assertThatThrownBy(() -> extension.revertJobMetadata("job", applied.changeId(), true, null))
                    .isInstanceOf(java.io.IOException.class)
                    .hasMessageContaining("Invalid metadata rollback record");
            assertThat(extension.getJobMetadata("job")).isEqualTo(applied.after());
        }
    }

    @Test
    void refusesMetadataDriftWhileSavingBackup(JenkinsRule jenkins) throws Exception {
        var job = new FailingProject(jenkins.jenkins, "job");
        jenkins.jenkins.add(job, "job");
        job.save();
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var preview = extension.updateJobMetadata("job", before.revision(), "Friendly", null, true, null);
        job.beforeRootDirAccess = () -> assertDoesNotThrow(() -> job.setDisplayNameOrNull("external edit"));

        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "Friendly", null, false, preview.confirmationToken()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refusing to write");
        job.getConfigFile().unmarshal(job);
        assertThat(job.getDisplayNameOrNull()).isEqualTo("external edit");
        assertThat(extension.getJobMetadataChanges("job")).singleElement().satisfies(saved -> {
            assertThat(saved.before()).isEqualTo(before);
            assertThat(saved.after()).isEqualTo(preview.after());
        });
    }

    @Test
    void refusesDetachedJobWhileSavingBackup(JenkinsRule jenkins) throws Exception {
        var job = new FailingProject(jenkins.jenkins, "job");
        jenkins.jenkins.add(job, "job");
        job.save();
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var preview = extension.updateJobMetadata("job", before.revision(), "Friendly", null, true, null);
        job.beforeRootDirAccess = () -> assertDoesNotThrow(() -> jenkins.jenkins.remove(job));

        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "Friendly", null, false, preview.confirmationToken()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("refusing to write");
        job.getConfigFile().unmarshal(job);
        assertThat(job.getDisplayNameOrNull()).isNull();
        assertThat(jenkins.jenkins.getItem("job")).isNull();
    }

    @Test
    void restoresOriginalMetadataAfterSetterFailures(JenkinsRule jenkins) throws Exception {
        var job = new FailingProject(jenkins.jenkins, "job");
        jenkins.jenkins.add(job, "job");
        job.setDescription("original");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var preview = extension.updateJobMetadata("job", before.revision(), "Friendly", "updated", true, null);

        job.failNextDisplayName = true;
        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "Friendly", "updated", false, preview.confirmationToken()))
                .isInstanceOf(java.io.IOException.class)
                .hasCauseInstanceOf(IllegalStateException.class);
        job.getConfigFile().unmarshal(job);
        assertThat(extension.getJobMetadata("job")).isEqualTo(before);

        job.failNextDescription = true;
        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "Friendly", "updated", false, preview.confirmationToken()))
                .isInstanceOf(java.io.IOException.class)
                .hasCauseInstanceOf(java.io.IOException.class);
        job.getConfigFile().unmarshal(job);
        assertThat(extension.getJobMetadata("job")).isEqualTo(before);
        assertThat(extension.getJobMetadataChanges("job")).hasSize(2);
    }

    @Test
    void reportsDriftAfterSuccessfulSaveWithoutOverwritingExternalEdit(JenkinsRule jenkins) throws Exception {
        var job = new FailingProject(jenkins.jenkins, "job");
        jenkins.jenkins.add(job, "job");
        job.save();
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var preview = extension.updateJobMetadata("job", before.revision(), "Friendly", null, true, null);
        job.afterSuccessfulSave = () -> assertDoesNotThrow(() -> job.setDisplayNameOrNull("external edit"));

        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "Friendly", null, false, preview.confirmationToken()))
                .isInstanceOf(java.io.IOException.class)
                .hasMessageContaining("Metadata changed during the write");
        job.getConfigFile().unmarshal(job);
        assertThat(job.getDisplayNameOrNull()).isEqualTo("external edit");
        assertThat(extension.getJobMetadataChanges("job")).hasSize(1);
    }

    @Test
    void refusesRestorationWhenFailedWriteDetachesJob(JenkinsRule jenkins) throws Exception {
        var job = new FailingProject(jenkins.jenkins, "job");
        jenkins.jenkins.add(job, "job");
        job.save();
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var before = extension.getJobMetadata("job");
        var preview = extension.updateJobMetadata("job", before.revision(), "Friendly", null, true, null);
        job.afterSuccessfulSave = () -> {
            assertDoesNotThrow(() -> jenkins.jenkins.remove(job));
            throw new IllegalStateException("simulated detached save failure");
        };

        assertThatThrownBy(() -> extension.updateJobMetadata(
                        "job", before.revision(), "Friendly", null, false, preview.confirmationToken()))
                .isInstanceOf(java.io.IOException.class)
                .cause()
                .satisfies(failure -> assertThat(failure.getSuppressed())
                        .singleElement()
                        .satisfies(suppressed ->
                                assertThat(suppressed).hasMessageContaining("refusing automatic restoration")));
        job.getConfigFile().unmarshal(job);
        assertThat(job.getDisplayNameOrNull()).isEqualTo("Friendly");
        assertThat(jenkins.jenkins.getItem("job")).isNull();
    }

    @Test
    void noOpsCreateNoBackupAndHistoryReturnsOnlyLatestTwenty(JenkinsRule jenkins) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        var current = extension.getJobMetadata("job");
        var noOp = apply(extension, "job", current.revision(), "", null);
        assertThat(noOp.applied()).isFalse();
        assertThat(noOp.changeId()).isNull();
        assertThat(extension.getJobMetadataChanges("job")).isEmpty();
        String firstId = null;
        for (int index = 0; index < 21; index++) {
            var result = apply(extension, "job", current.revision(), "name-" + index, null);
            if (index == 0) {
                firstId = result.changeId();
            }
            current = result.after();
        }
        assertThat(extension.getJobMetadataChanges("job"))
                .hasSize(20)
                .extracting(JobMetadataExtension.SavedChange::changeId)
                .doesNotContain(firstId);
        assertThat(Files.exists(
                        job.getRootDir().toPath().resolve("mcp-job-metadata").resolve(firstId + ".json")))
                .isTrue();
    }

    private static JobMetadataExtension.MetadataChange apply(
            JobMetadataExtension extension, String name, String revision, String displayName, String description)
            throws Exception {
        var preview = extension.updateJobMetadata(name, revision, displayName, description, true, null);
        return extension.updateJobMetadata(
                name, revision, displayName, description, false, preview.confirmationToken());
    }

    @McpClientTest
    void toolsAreDiscoveredAndTransportHonorsPreviewApplyAndStaleState(
            JenkinsRule jenkins, JenkinsMcpClientBuilder builder) throws Exception {
        var job = jenkins.createFreeStyleProject("job");
        jenkins.jenkins.setSecurityRealm(jenkins.createDummySecurityRealm());
        jenkins.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.READ, Item.READ, Item.CONFIGURE)
                .everywhere()
                .to("editor"));
        var extension = ExtensionList.lookupSingleton(JobMetadataExtension.class);
        String revision = extension.getJobMetadata("job").revision();
        String authorization =
                "Basic " + Base64.getEncoder().encodeToString("editor:editor".getBytes(StandardCharsets.UTF_8));
        try (var client = builder.jenkins(jenkins)
                .requestCustomizer(
                        (request, method, endpoint, body, context) -> request.setHeader("Authorization", authorization))
                .build()) {
            var tools = client.listTools().tools();
            assertThat(tools).anySatisfy(tool -> {
                assertThat(tool.name()).isEqualTo("getJobMetadata");
                assertThat(tool.annotations().readOnlyHint()).isTrue();
            });
            assertThat(tools).anySatisfy(tool -> {
                assertThat(tool.name()).isEqualTo("updateJobMetadata");
                assertThat(tool.annotations().destructiveHint()).isTrue();
            });
            var read = client.callTool(new McpSchema.CallToolRequest("getJobMetadata", Map.of("jobFullName", "job")));
            assertThat(read.isError()).isFalse();
            var preview = client.callTool(new McpSchema.CallToolRequest(
                    "updateJobMetadata",
                    Map.of("jobFullName", "job", "expectedRevision", revision, "displayName", "proposed")));
            assertThat(preview.isError()).isFalse();
            assertThat(preview.content().get(0))
                    .isInstanceOfSatisfying(
                            McpSchema.TextContent.class,
                            text -> assertThat(JsonPath.<Boolean>read(text.text(), "$.result.applied"))
                                    .isFalse());
            assertThat(job.getDisplayNameOrNull()).isNull();
            var previewText = (McpSchema.TextContent) preview.content().get(0);
            String token = JsonPath.read(previewText.text(), "$.result.confirmationToken");
            var apply = client.callTool(new McpSchema.CallToolRequest(
                    "updateJobMetadata",
                    Map.of(
                            "jobFullName",
                            "job",
                            "expectedRevision",
                            revision,
                            "displayName",
                            "proposed",
                            "dryRun",
                            false,
                            "confirmationToken",
                            token)));
            assertThat(apply.isError()).isFalse();
            assertThat(job.getDisplayName()).isEqualTo("proposed");
            var stale = client.callTool(new McpSchema.CallToolRequest(
                    "updateJobMetadata",
                    Map.of(
                            "jobFullName",
                            "job",
                            "expectedRevision",
                            revision,
                            "displayName",
                            "stale",
                            "dryRun",
                            false,
                            "confirmationToken",
                            token)));
            assertThat(stale.isError()).isTrue();
            assertThat(job.getDisplayName()).isEqualTo("proposed");
            var changes = client.callTool(
                    new McpSchema.CallToolRequest("getJobMetadataChanges", Map.of("jobFullName", "job")));
            assertThat(changes.isError()).isFalse();
            var applyText = (McpSchema.TextContent) apply.content().get(0);
            String changeId = JsonPath.read(applyText.text(), "$.result.changeId");
            var revertPreview = client.callTool(new McpSchema.CallToolRequest(
                    "revertJobMetadata", Map.of("jobFullName", "job", "changeId", changeId)));
            assertThat(revertPreview.isError()).isFalse();
            String revertToken = JsonPath.read(
                    ((McpSchema.TextContent) revertPreview.content().get(0)).text(), "$.result.confirmationToken");
            var revert = client.callTool(new McpSchema.CallToolRequest(
                    "revertJobMetadata",
                    Map.of(
                            "jobFullName",
                            "job",
                            "changeId",
                            changeId,
                            "dryRun",
                            false,
                            "confirmationToken",
                            revertToken)));
            assertThat(revert.isError()).isFalse();
            assertThat(job.getDisplayNameOrNull()).isNull();
        }
    }
}
