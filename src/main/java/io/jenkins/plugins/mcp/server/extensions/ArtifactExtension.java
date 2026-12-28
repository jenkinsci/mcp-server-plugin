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
import hudson.Functions;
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
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.util.SystemProperties;
import jenkins.util.VirtualFile;
import lombok.Getter;

/**
 * Tools to download the artifacts of a build.
 *
 * <p>The download URL is the canonical Jenkins artifact URL ({@code <build>/artifact/<path>}). Depending on the
 * configured artifact manager, fetching that URL may redirect to object storage (for example a presigned S3 link),
 * so the client can retrieve the file directly without going through the Jenkins UI.
 */
@Extension
public class ArtifactExtension implements McpServerExtension {

    /** Default cap on how many bytes of an artifact are returned in one call. */
    private static final int DEFAULT_MAX_BYTES = 1 << 20;

    /**
     * Upper bound (in bytes) on what a single call may request via {@code maxBytes}, overrideable via the
     * {@code io.jenkins.plugins.mcp.server.extensions.ArtifactExtension.maxBytes.max} system property. Guards the
     * controller against buffering arbitrarily large artifacts (plus their base64 expansion) in memory.
     */
    private static final int DEFAULT_MAX_BYTES_CAP = 16 << 20;

    /**
     * Serializes a build's archived artifacts for tool results, omitting artifacts without a downloadable URL.
     *
     * <p>Used by {@link DefaultMcpServer#getBuild(String, Integer, Boolean)} when the caller opts into the
     * {@code includeArtifacts} result field, so both surfaces report exactly the same shape.
     */
    // Raw on purpose, like getBuildByNumberOrLast: Run#getArtifacts only returns List<Run.Artifact> on the raw type.
    @SuppressWarnings("rawtypes")
    static List<ArtifactInfo> toArtifactInfos(Run run) {
        List<Run.Artifact> artifacts = run.getArtifacts();
        return artifacts.stream()
                // Artifacts without an href have no downloadable URL and are skipped.
                .filter(artifact -> artifact.getHref() != null)
                .map(artifact -> toArtifactInfo(run, artifact))
                .collect(Collectors.toList());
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
                    + "reported by getBuild with includeArtifacts). The content is returned as UTF-8 when the bytes are "
                    + "valid UTF-8, "
                    + "otherwise base64-encoded. The response covers at most maxBytes (default 1 MiB, capped by the "
                    + "controller configuration) starting at 'offset'; 'truncated' is true when more content remains "
                    + "after the returned range, in which case request the next page with offset + bytesReturned. "
                    + "Returns an error when the build or artifact does not exist.",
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
                                    + "'.sh-action/python-vulnerability-scan_log'). Must be relative to the archive "
                                    + "root; absolute paths and '..' segments are rejected.",
                            required = true)
                    String artifactPath,
            @Nullable
                    @ToolParam(
                            description =
                                    "Maximum number of bytes to return in this call (defaults to 1 MiB, capped by the "
                                            + "controller's maximum). When 'truncated' is true, more content remains.",
                            required = false)
                    Integer maxBytes,
            @Nullable
                    @ToolParam(
                            description =
                                    "Position in bytes to start reading at (default 0). Page through large artifacts by "
                                            + "repeating the call with offset + bytesReturned while 'truncated' is true.",
                            required = false)
                    Long offset)
            throws IOException {
        Run<?, ?> run = getBuildByNumberOrLast(jobFullName, buildNumber)
                .orElseThrow(() -> new IllegalArgumentException("Build not found: " + jobFullName + "#" + buildNumber));

        // Match core's Run.doArtifact(): honor the Run.ARTIFACTS permission when the controller enables it.
        if (Functions.isArtifactsPermissionEnabled()) {
            run.checkPermission(Run.ARTIFACTS);
        }

        long start = (offset == null) ? 0L : offset;
        if (start < 0) {
            throw new IllegalArgumentException("offset must be zero or positive");
        }
        int defaultOrRequested = (maxBytes != null && maxBytes > 0) ? maxBytes : DEFAULT_MAX_BYTES;
        int cap =
                SystemProperties.getInteger(ArtifactExtension.class.getName() + ".maxBytes.max", DEFAULT_MAX_BYTES_CAP);
        int limit = (int) Math.min(defaultOrRequested, Math.max(cap, 1));

        validateArtifactPath(artifactPath);

        VirtualFile file = run.getArtifactManager().root().child(artifactPath);
        if (!file.exists()) {
            throw new IllegalArgumentException("Artifact not found: " + artifactPath);
        }
        if (file.isDirectory()) {
            throw new IllegalArgumentException("Artifact path is a directory, not a file: " + artifactPath);
        }

        long totalSize = file.length();
        byte[] data = readLimited(file, start, limit);
        boolean truncated = start + data.length < totalSize;

        // Strict UTF-8 validation decides the encoding: a chunk that decodes cleanly round-trips
        // losslessly by definition, so returning it as text is always safe. Anything else is
        // returned base64. No heuristics, no silent corruption.
        String content = "";
        boolean text;
        int bytesReturned;
        byte[] payload = data;
        boolean decoded = false;
        try {
            content = strictDecodeUtf8(payload);
            decoded = true;
        } catch (CharacterCodingException malformed) {
            // A truncated page that cuts inside a multi-byte UTF-8 character fails strict decoding and would
            // demote a text file to base64. Drop the incomplete trailing sequence and retry; binary files are
            // not affected, because their retry fails again and falls through to the full-length base64.
            if (truncated) {
                int boundary = utf8CharBoundaryEnd(data);
                if (boundary < data.length) {
                    payload = Arrays.copyOf(data, boundary);
                    try {
                        content = strictDecodeUtf8(payload);
                        decoded = true;
                    } catch (CharacterCodingException stillMalformed) {
                        // Not text after all; fall through to base64 with the untouched bytes.
                    }
                }
            }
        }
        if (decoded) {
            text = true;
            // The page resumes at the boundary, so concatenated pages reproduce the original bytes exactly.
            bytesReturned = payload.length;
        } else {
            content = Base64.getEncoder().encodeToString(data);
            text = false;
            bytesReturned = data.length;
        }

        return new ArtifactContent(
                file.getName(), artifactPath, text ? "utf8" : "base64", content, totalSize, truncated, bytesReturned);
    }

    private static String strictDecodeUtf8(byte[] data) throws CharacterCodingException {
        return StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(data))
                .toString();
    }

    /**
     * Rejects absolute paths and {@code ..} segments. {@link VirtualFile#child(String)} documents a relative path
     * without {@code ..}; core's {@code FileVF} enforces it, but other artifact managers may not, so the tool must not
     * rely on them. Both Unix ({@code /}) and Windows ({@code \}) separators are considered, mirroring the
     * normalization Jenkins core applies to artifact paths.
     */
    private static void validateArtifactPath(String path) {
        if (path == null
                || path.isEmpty()
                || path.startsWith("/")
                || path.startsWith("\\")
                || (Character.isLetter(path.charAt(0)) && path.length() > 1 && path.charAt(1) == ':')) {
            throw new IllegalArgumentException(
                    "Invalid artifact path '" + path + "': must be relative to the archive root");
        }
        for (String segment : path.split("[/\\\\]")) {
            if ("..".equals(segment)) {
                throw new IllegalArgumentException(
                        "Invalid artifact path '" + path + "': '..' segments are not allowed");
            }
        }
    }

    /**
     * Index (exclusive end) of the longest prefix of {@code data} ending on a UTF-8 character boundary. Equal to
     * {@code data.length} when the trailing sequence is already complete. Used only before decoding a range that was
     * known to cut a multi-byte character.
     */
    private static int utf8CharBoundaryEnd(byte[] data) {
        int i = data.length - 1;
        int continuation = 0;
        while (i >= 0 && (data[i] & 0xC0) == 0x80) {
            i--;
            continuation++;
        }
        if (i < 0) {
            // Whole buffer is continuation bytes (never valid UTF-8); keep whatever is there.
            return data.length;
        }
        int lead = data[i] & 0xFF;
        int requiredContinuation;
        if (lead < 0x80) {
            requiredContinuation = 0;
        } else if ((lead & 0xE0) == 0xC0) {
            requiredContinuation = 1;
        } else if ((lead & 0xF0) == 0xE0) {
            requiredContinuation = 2;
        } else if ((lead & 0xF8) == 0xF0) {
            requiredContinuation = 3;
        } else {
            // Invalid lead byte; leave it to the strict decoder (which will emit base64).
            return data.length;
        }
        return continuation < requiredContinuation ? i : data.length;
    }

    /** Reads at most {@code limit} bytes from the file starting at {@code offset}, so oversized artifacts never blow up the response. */
    private static byte[] readLimited(VirtualFile file, long offset, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(limit, 8192));
        byte[] buffer = new byte[8192];
        try (InputStream in = file.open()) {
            // Skip toward the offset; hitting the end early is fine (the file is just shorter than the offset).
            long skipped = 0;
            while (skipped < offset) {
                long s = in.skip(offset - skipped);
                if (s <= 0) {
                    break;
                }
                skipped += s;
            }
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
        /** True when more content remains after the returned range. */
        private final boolean truncated;
        /**
         * Number of bytes of the artifact this call covers, from the requested offset onward. Request the next page
         * with {@code offset + bytesReturned} while {@code truncated} is true.
         */
        private final int bytesReturned;

        public ArtifactContent(
                String fileName,
                String relativePath,
                String encoding,
                String content,
                long sizeBytes,
                boolean truncated,
                int bytesReturned) {
            this.fileName = fileName;
            this.relativePath = relativePath;
            this.encoding = encoding;
            this.content = content;
            this.sizeBytes = sizeBytes;
            this.truncated = truncated;
            this.bytesReturned = bytesReturned;
        }
    }
}
