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

import hudson.Extension;
import hudson.model.Run;
import io.jenkins.plugins.mcp.server.McpServerExtension;
import io.jenkins.plugins.mcp.server.annotation.Tool;
import io.jenkins.plugins.mcp.server.annotation.ToolParam;
import jakarta.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.util.VirtualFile;
import lombok.Getter;

/**
 * Tools to enumerate the artifacts of a build.
 *
 * <p>The download URL is the canonical Jenkins artifact URL ({@code <build>/artifact/<path>}). Depending on the
 * configured artifact manager, fetching that URL may redirect to object storage (for example a presigned S3 link),
 * so the client can retrieve the file directly without going through the Jenkins UI.
 */
@Extension
public class ArtifactExtension implements McpServerExtension {

    /** Default cap on how many bytes of an artifact are returned in one call. */
    private static final int DEFAULT_MAX_BYTES = 1 << 20;

    @Tool(
            description = "Lists the artifacts of a Jenkins build (a given build number, or the last build). "
                    + "Returns one entry per artifact with its file name, archive-relative path, size in bytes "
                    + "and download URL. The URL is the canonical Jenkins artifact URL (<build>/artifact/<path>); "
                    + "depending on the configured artifact manager, fetching it may redirect to object storage "
                    + "(e.g. a presigned S3 link). Artifacts without a downloadable URL are omitted. Returns an "
                    + "empty list when the build has no archived artifacts or the build does not exist.",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true))
    public List<ArtifactInfo> listArtifacts(
            @ToolParam(description = "Job full name of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description =
                                    "Build number (optional, if not provided, returns the artifacts of the last build)",
                            required = false)
                    Integer buildNumber) {
        return getBuildByNumberOrLast(jobFullName, buildNumber)
                .map(run -> {
                    // getBuildByNumberOrLast hands back a raw Run, so getArtifacts() is a raw List here.
                    List<Run.Artifact> artifacts = run.getArtifacts();
                    return artifacts.stream()
                            // Artifacts without an href have no downloadable URL and are skipped.
                            .filter(artifact -> artifact.getHref() != null)
                            .map(artifact -> toArtifactInfo(run, artifact))
                            .collect(Collectors.toList());
                })
                .orElse(List.of());
    }

    private static ArtifactInfo toArtifactInfo(Run<?, ?> run, Run.Artifact artifact) {
        return new ArtifactInfo(
                artifact.getFileName(),
                artifact.relativePath,
                artifact.getFileSize(),
                Jenkins.get().getRootUrl() + run.getUrl() + "artifact/" + artifact.getHref());
    }

    @Tool(
            description = "Returns the content of a single build artifact, read directly by the Jenkins server, so no "
                    + "separate download/authentication is needed. Give the artifact's relative path (the 'relativePath' "
                    + "reported by listArtifacts). The content is returned as UTF-8 when the bytes are valid UTF-8, "
                    + "otherwise base64-encoded; both encodings round-trip losslessly, so the content always maps back to "
                    + "the exact original bytes. Content is truncated at maxBytes (default 1 MiB) with 'truncated' set "
                    + "to true when the file is larger. Returns an error when the build or artifact does not exist.",
            annotations = @Tool.Annotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true))
    public ArtifactContent getArtifactContent(
            @ToolParam(description = "Job full name of the Jenkins job (e.g., 'folder/job-name')") String jobFullName,
            @Nullable
                    @ToolParam(
                            description = "Build number (optional, if not provided, uses the last build)",
                            required = false)
                    Integer buildNumber,
            @ToolParam(
                            description = "Archive-relative path of the artifact, as reported by listArtifacts (e.g. "
                                    + "'.sh-action/python-vulnerability-scan_log')",
                            required = true)
                    String artifactPath,
            @Nullable
                    @ToolParam(
                            description =
                                    "Maximum number of bytes to return (defaults to 1 MiB). Larger files are truncated and "
                                            + "'truncated' is set to true.",
                            required = false)
                    Integer maxBytes)
            throws IOException {
        Run<?, ?> run = getBuildByNumberOrLast(jobFullName, buildNumber)
                .orElseThrow(() -> new IllegalArgumentException("Build not found: " + jobFullName + "#" + buildNumber));
        int limit = (maxBytes != null && maxBytes > 0) ? maxBytes : DEFAULT_MAX_BYTES;

        VirtualFile file = run.getArtifactManager().root().child(artifactPath);
        if (!file.exists()) {
            throw new IllegalArgumentException("Artifact not found: " + artifactPath);
        }
        if (file.isDirectory()) {
            throw new IllegalArgumentException("Artifact path is a directory, not a file: " + artifactPath);
        }

        long totalSize = file.length();
        byte[] data = readLimited(file, limit);
        boolean truncated = totalSize > data.length;

        // Strict UTF-8 validation decides the encoding: a chunk that decodes cleanly round-trips
        // losslessly by definition, so returning it as text is always safe. Anything else is
        // returned base64. No heuristics, no silent corruption.
        boolean text;
        String content;
        try {
            content = StandardCharsets.UTF_8
                    .newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data))
                    .toString();
            text = true;
        } catch (CharacterCodingException e) {
            content = Base64.getEncoder().encodeToString(data);
            text = false;
        }

        return new ArtifactContent(
                file.getName(), artifactPath, text ? "utf8" : "base64", content, totalSize, truncated);
    }

    /** Reads at most {@code limit} bytes from the file, so oversized artifacts never blow up the response. */
    private static byte[] readLimited(VirtualFile file, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        try (InputStream in = file.open()) {
            int n;
            while (out.size() < limit && (n = in.read(buffer, 0, Math.min(buffer.length, limit - out.size()))) != -1) {
                out.write(buffer, 0, n);
            }
        }
        return out.toByteArray();
    }

    /** A single archived artifact of a build. */
    @Getter
    public static class ArtifactInfo {
        /** The file name of the artifact, e.g. {@code python-vulnerability-scan_log}. */
        private final String fileName;
        /** Path of the artifact relative to the archive root, e.g. {@code .sh-action/python-vulnerability-scan_log}. */
        private final String relativePath;
        /** Size of the artifact in bytes. */
        private final long sizeBytes;
        /** Download URL for the artifact (canonical Jenkins artifact URL; may redirect to object storage). */
        private final String url;

        public ArtifactInfo(String fileName, String relativePath, long sizeBytes, String url) {
            this.fileName = fileName;
            this.relativePath = relativePath;
            this.sizeBytes = sizeBytes;
            this.url = url;
        }
    }

    /** The content of a single build artifact, decoded for the caller. */
    @Getter
    public static class ArtifactContent {
        /** The file name of the artifact. */
        private final String fileName;
        /** Archive-relative path of the artifact. */
        private final String relativePath;
        /** Encoding of {@code content}: {@code utf8} for text, {@code base64} for binary. */
        private final String encoding;
        /** The (possibly truncated) artifact content. */
        private final String content;
        /** Full size of the artifact in bytes. */
        private final long sizeBytes;
        /** True when the content was truncated to the requested size limit. */
        private final boolean truncated;

        public ArtifactContent(
                String fileName,
                String relativePath,
                String encoding,
                String content,
                long sizeBytes,
                boolean truncated) {
            this.fileName = fileName;
            this.relativePath = relativePath;
            this.encoding = encoding;
            this.content = content;
            this.sizeBytes = sizeBytes;
            this.truncated = truncated;
        }
    }
}
