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

import hudson.BulkChange;
import hudson.Extension;
import hudson.Util;
import hudson.model.Item;
import hudson.model.Job;
import hudson.util.AtomicFileWriter;
import io.jenkins.plugins.mcp.server.McpServerExtension;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.annotation.ToolParam;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import jenkins.security.HMACConfidentialKey;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Inspection and bounded edits of job display names and descriptions. */
@Extension
@Slf4j
public class JobMetadataExtension implements McpServerExtension {
    private static final ObjectMapper MAPPER = JsonMapper.builder().build();
    private static final HMACConfidentialKey CONFIRMATION_KEY =
            new HMACConfidentialKey(JobMetadataExtension.class, "confirmation");
    private static final Pattern CHANGE_ID =
            Pattern.compile("[0-9]{13}-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

    public record JobMetadata(String fullName, String displayName, String description, String revision) {}

    public record MetadataChange(
            boolean applied, JobMetadata before, JobMetadata after, String confirmationToken, String changeId) {}

    public record SavedChange(
            String changeId, String author, String reversesChangeId, JobMetadata before, JobMetadata after) {}

    @Tool(
            description = "Read a job's configured display name and description and an opaque metadata revision. "
                    + "A null displayName means Jenkins uses the job name. Does not return config.xml or credentials.",
            structuredOutput = true,
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public JobMetadata getJobMetadata(@ToolParam(description = "Full path of the Jenkins job") String jobFullName) {
        Job<?, ?> job = readableJob(jobFullName);
        synchronized (job) {
            return snapshot(job);
        }
    }

    @Tool(
            description = "Preview or update a job's display name and/or description. Requires Item/Configure. "
                    + "dryRun defaults to true. Applying requires confirmationToken from a preview of these exact "
                    + "changes, after approval. A durable rollback record must be saved before any write. "
                    + "expectedRevision must come from getJobMetadata and is checked again before applying. "
                    + "An omitted field is unchanged; an empty displayName clears the display-name override. "
                    + "Does not rename, move or delete the job, replace XML, or modify its pipeline script.",
            structuredOutput = true,
            annotations = @Tool.Annotations(readOnlyHint = false, destructiveHint = true))
    public MetadataChange updateJobMetadata(
            @ToolParam(description = "Full path of the Jenkins job") String jobFullName,
            @ToolParam(description = "Metadata revision returned by getJobMetadata") String expectedRevision,
            @ToolParam(description = "New display name; empty string clears it", required = false) String displayName,
            @ToolParam(description = "New description; empty string clears its content", required = false)
                    String description,
            @ToolParam(description = "Preview only unless explicitly false (default: true)", required = false)
                    Boolean dryRun,
            @ToolParam(
                            description = "Confirmation token from the approved preview; required to apply",
                            required = false)
                    String confirmationToken)
            throws IOException {
        Job<?, ?> job = readableJob(jobFullName);
        if (expectedRevision == null || expectedRevision.isBlank()) {
            throw new IllegalArgumentException("expectedRevision is required");
        }
        if (displayName == null && description == null) {
            throw new IllegalArgumentException("Provide displayName and/or description");
        }
        synchronized (job) {
            job.checkPermission(Item.CONFIGURE);
            JobMetadata before = snapshot(job);
            if (!expectedRevision.equals(before.revision())) {
                throw new IllegalStateException("Job metadata changed; inspect it again and obtain new approval");
            }
            String nextDisplayName = displayName == null ? before.displayName() : Util.fixEmptyAndTrim(displayName);
            String nextDescription = description == null ? before.description() : description;
            JobMetadata after = metadata(job.getFullName(), nextDisplayName, nextDescription);
            return change(job, before, after, null, dryRun, confirmationToken);
        }
    }

    @Tool(
            description = "List the latest 20 durable metadata rollback records for a job, newest first. "
                    + "Requires Item/Configure. Records describe attempted writes, not proof they succeeded; "
                    + "compare with getJobMetadata after a lost response or error. May contain sensitive descriptions.",
            structuredOutput = true,
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false))
    public List<SavedChange> getJobMetadataChanges(
            @ToolParam(description = "Full path of the Jenkins job") String jobFullName) throws IOException {
        Job<?, ?> job = readableJob(jobFullName);
        synchronized (job) {
            job.checkPermission(Item.CONFIGURE);
            Path directory = historyDirectory(job);
            if (!Files.exists(directory)) {
                return List.of();
            }
            List<Path> files;
            try (var entries = Files.list(directory)) {
                files = entries.filter(path -> path.toFile().getName().endsWith(".json"))
                        .sorted(Comparator.comparing(
                                        (Path path) -> path.toFile().getName())
                                .reversed())
                        .limit(20)
                        .toList();
            }
            var changes = new java.util.ArrayList<SavedChange>();
            for (Path file : files) {
                String name = file.toFile().getName();
                changes.add(readChange(job, name.substring(0, name.length() - ".json".length())));
            }
            return List.copyOf(changes);
        }
    }

    @Tool(
            description = "Preview or revert a recorded job metadata change. Requires Item/Configure. "
                    + "Refuses if current metadata differs from the record's after state, including newer edits. "
                    + "dryRun defaults to true; applying requires confirmationToken from an approved revert preview. "
                    + "Restores exact prior metadata, including null fields. The revert itself gets a durable rollback "
                    + "record. Does not restore XML, scripts, paths, moved or deleted jobs.",
            structuredOutput = true,
            annotations = @Tool.Annotations(readOnlyHint = false, destructiveHint = true))
    public MetadataChange revertJobMetadata(
            @ToolParam(description = "Full path of the Jenkins job") String jobFullName,
            @ToolParam(description = "Change ID returned by an update or getJobMetadataChanges") String changeId,
            @ToolParam(description = "Preview only unless explicitly false (default: true)", required = false)
                    Boolean dryRun,
            @ToolParam(
                            description = "Confirmation token from the approved revert preview; required to apply",
                            required = false)
                    String confirmationToken)
            throws IOException {
        Job<?, ?> job = readableJob(jobFullName);
        synchronized (job) {
            job.checkPermission(Item.CONFIGURE);
            SavedChange saved = readChange(job, changeId);
            JobMetadata before = snapshot(job);
            if (!before.equals(saved.after())) {
                throw new IllegalStateException(
                        "Job metadata differs from the recorded after state; refusing to revert");
            }
            return change(job, before, saved.before(), changeId, dryRun, confirmationToken);
        }
    }

    private static MetadataChange change(
            Job<?, ?> job,
            JobMetadata before,
            JobMetadata after,
            String reversesChangeId,
            Boolean dryRun,
            String confirmationToken)
            throws IOException {
        String payload = encode(Jenkins.getAuthentication2().getName())
                + encode(reversesChangeId)
                + encode(before.revision())
                + encode(after.revision());
        String token = CONFIRMATION_KEY.mac(payload);
        if (!Boolean.FALSE.equals(dryRun)) {
            return new MetadataChange(false, before, after, token, null);
        }
        if (confirmationToken == null || !CONFIRMATION_KEY.checkMac(payload, confirmationToken)) {
            throw new IllegalArgumentException("A confirmationToken from the approved exact preview is required");
        }
        if (before.equals(after)) {
            return new MetadataChange(false, before, after, token, null);
        }
        String id = System.currentTimeMillis() + "-" + UUID.randomUUID();
        SavedChange saved =
                new SavedChange(id, Jenkins.getAuthentication2().getName(), reversesChangeId, before, after);
        saveChange(job, saved);
        if (!snapshot(job).equals(before) || Jenkins.get().getItemByFullName(before.fullName(), Job.class) != job) {
            throw new IllegalStateException("Job changed while saving rollback record " + id + "; refusing to write");
        }
        try {
            writeMetadata(job, after);
        } catch (IOException | RuntimeException failure) {
            try {
                restoreAfterFailure(job, before, after);
            } catch (IOException | RuntimeException recoveryFailure) {
                failure.addSuppressed(recoveryFailure);
            }
            log.error(
                    "Metadata write failed for {} (rollback record {}); inspect state before retrying",
                    job.getFullName(),
                    id,
                    failure);
            throw new IOException("Metadata write failed; inspect current state and rollback record " + id, failure);
        }
        JobMetadata actual = snapshot(job);
        if (!actual.equals(after)) {
            throw new IOException("Metadata changed during the write; inspect state and rollback record " + id);
        }
        log.info(
                "Changed job metadata for {} by {} (change {}, reverses {})",
                job.getFullName(),
                saved.author(),
                id,
                reversesChangeId);
        return new MetadataChange(true, before, actual, token, id);
    }

    private static void restoreAfterFailure(Job<?, ?> job, JobMetadata before, JobMetadata after) throws IOException {
        JobMetadata current = snapshot(job);
        JobMetadata partial = metadata(before.fullName(), after.displayName(), before.description());
        if ((!current.equals(before) && !current.equals(after) && !current.equals(partial))
                || Jenkins.get().getItemByFullName(before.fullName(), Job.class) != job) {
            throw new IOException("Metadata drift detected; refusing automatic restoration over newer edits");
        }
        writeMetadata(job, before);
    }

    private static void writeMetadata(Job<?, ?> job, JobMetadata metadata) throws IOException {
        try (BulkChange change = new BulkChange(job)) {
            job.setDisplayNameOrNull(metadata.displayName());
            job.setDescription(metadata.description());
            change.commit();
        }
    }

    private static Path historyDirectory(Job<?, ?> job) throws IOException {
        Path directory = job.getRootDir().toPath().resolve("mcp-job-metadata");
        if (Files.isSymbolicLink(directory)) {
            throw new IOException("Metadata history directory must not be a symbolic link");
        }
        return directory;
    }

    private static void saveChange(Job<?, ?> job, SavedChange change) throws IOException {
        Path directory = historyDirectory(job);
        Files.createDirectories(directory);
        try (AtomicFileWriter writer =
                new AtomicFileWriter(directory.resolve(change.changeId() + ".json"), StandardCharsets.UTF_8)) {
            try {
                writer.write(MAPPER.writeValueAsString(change));
                writer.commit();
            } finally {
                writer.abort();
            }
        }
    }

    private static SavedChange readChange(Job<?, ?> job, String changeId) throws IOException {
        if (changeId == null || !CHANGE_ID.matcher(changeId).matches()) {
            throw new IllegalArgumentException("Invalid metadata change ID");
        }
        Path file = historyDirectory(job).resolve(changeId + ".json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Metadata rollback record is missing or not a regular file: " + changeId);
        }
        SavedChange saved;
        try {
            saved = MAPPER.readValue(Files.readString(file, StandardCharsets.UTF_8), SavedChange.class);
        } catch (JacksonException e) {
            throw new IOException("Unreadable metadata rollback record " + changeId, e);
        }
        if (saved == null
                || !changeId.equals(saved.changeId())
                || !validMetadata(job, saved.before())
                || !validMetadata(job, saved.after())) {
            throw new IOException("Invalid metadata rollback record " + changeId);
        }
        return saved;
    }

    private static boolean validMetadata(Job<?, ?> job, JobMetadata value) {
        return value != null
                && job.getFullName().equals(value.fullName())
                && value.equals(metadata(value.fullName(), value.displayName(), value.description()));
    }

    private static Job<?, ?> readableJob(String jobFullName) {
        if (jobFullName == null || jobFullName.isBlank()) {
            throw new IllegalArgumentException("jobFullName is required");
        }
        Job<?, ?> job = Jenkins.get().getItemByFullName(jobFullName, Job.class);
        if (job == null) {
            throw new IllegalArgumentException("Job does not exist or is not readable");
        }
        job.checkPermission(Item.READ);
        return job;
    }

    private static JobMetadata snapshot(Job<?, ?> job) {
        return metadata(job.getFullName(), job.getDisplayNameOrNull(), job.getDescription());
    }

    private static JobMetadata metadata(String fullName, String displayName, String description) {
        String encoded = encode(fullName) + encode(displayName) + encode(description);
        try {
            String revision = HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(encoded.getBytes(StandardCharsets.UTF_8)));
            return new JobMetadata(fullName, displayName, description, revision);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Required SHA-256 algorithm is unavailable", e);
        }
    }

    private static String encode(String value) {
        return value == null ? "-1:" : value.length() + ":" + value;
    }
}
