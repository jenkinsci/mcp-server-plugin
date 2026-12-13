/*
 *
 * The MIT License
 *
 * Copyright (c) 2026, Olivier Lamy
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

import hudson.console.AnnotatedLargeText;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BuildLogReadingTest {

    @Test
    void checkpointsStayWithinTheBudget() throws IOException {
        // Odd budget on purpose: halving must still keep the checkpoints evenly spaced.
        for (int budget : new int[] {4, 5}) {
            var collector = new BuildLogsExtension.TailLineCollector(StandardCharsets.UTF_8, 1, true, budget);
            int lines = 100;
            for (int i = 0; i < lines; i++) {
                // Every line is 4 bytes, so line n starts at byte 4 * n.
                collector.write(String.format("%03d\n", i).getBytes(StandardCharsets.US_ASCII));
            }
            collector.forceEol();

            assertThat(collector.totalLines).isEqualTo(lines);
            assertThat(collector.checkpointCount).isBetween(1, budget);
            // Every line has a checkpoint at or before it, at most checkpointEvery lines back.
            assertThat((long) collector.checkpointCount * collector.checkpointEvery)
                    .isGreaterThanOrEqualTo(lines);
            for (int i = 0; i < collector.checkpointCount; i++) {
                assertThat(collector.checkpoints[i])
                        .as("budget %d checkpoint %d", budget, i)
                        .isEqualTo(4L * i * collector.checkpointEvery);
            }
        }
    }

    @Test
    void drainStopsWhenTheThreadIsInterrupted(@TempDir Path dir) throws IOException {
        // A finished log, and a running one with no complete line yet, which writes nothing.
        assertDrainIsCancelled(dir.resolve("done"), "line\n".repeat(10_000), true);
        assertDrainIsCancelled(dir.resolve("running"), "partial line", false);
    }

    @Test
    void drainStopsMidwayThroughAFinishedLog(@TempDir Path dir) throws IOException {
        // A finished log is copied in one writeRawLogTo call, so only the per-chunk check can stop it.
        String content = "line\n".repeat(100_000);
        Path log = Files.writeString(dir.resolve("log"), content);
        var logText = new AnnotatedLargeText<Void>(log.toFile(), StandardCharsets.UTF_8, true, null);
        var out = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                super.write(b, off, len);
                // Cancel as soon as the first chunk arrives.
                Thread.currentThread().interrupt();
            }
        };
        try {
            assertThatThrownBy(() -> BuildLogsExtension.drain(logText, 0L, out))
                    .isInstanceOf(InterruptedIOException.class);
            assertThat(out.size()).isPositive().isLessThan(content.length());
        } finally {
            Thread.interrupted();
        }
    }

    private static void assertDrainIsCancelled(Path log, String content, boolean completed) throws IOException {
        Files.writeString(log, content);
        var logText = new AnnotatedLargeText<Void>(log.toFile(), StandardCharsets.UTF_8, completed, null);
        var out = new ByteArrayOutputStream();
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> BuildLogsExtension.drain(logText, 0L, out))
                    .as("completed=%s", completed)
                    .isInstanceOf(InterruptedIOException.class);
            assertThat(out.size()).isZero();
        } finally {
            Thread.interrupted();
        }
    }
}
