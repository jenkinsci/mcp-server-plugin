package io.jenkins.plugins.mcp.server.extensions;

import static io.jenkins.plugins.mcp.server.extensions.BuildLogsExtension.SearchingOutputStream;
import static org.assertj.core.api.Assertions.*;

import hudson.console.PlainTextConsoleOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class SearchingOutputStreamTest {

    @Test
    void stopsWhenOutOfTimeAndKeepsTheMatchesSoFar() throws Exception {
        SearchingOutputStream sos = new SearchingOutputStream("test", false, false, 10, 0);
        sos.stopAfter(Duration.ofSeconds(1));
        sos.write("test 1\n".getBytes(StandardCharsets.UTF_8));
        assertThat(sos.timedOut).isFalse();

        Thread.sleep(1100);
        assertThatThrownBy(() -> sos.write("test 2\n".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(RuntimeException.class);
        assertThat(sos.timedOut).isTrue();
        assertThat(sos.getMatches())
                .extracting(BuildLogsExtension.SearchMatch::getMatchedLine)
                .containsExactly("test 1");
        // Closing after a timeout must not scan or throw again.
        sos.close();
    }

    @Test
    void stopsWhenOutOfTimeEvenWithoutANewline() throws Exception {
        SearchingOutputStream sos = new SearchingOutputStream("test", false, false, 10, 0);
        sos.stopAfter(Duration.ofSeconds(1));
        OutputStream raw = sos.checkingTime(new PlainTextConsoleOutputStream(sos));
        byte[] chunk = "test, no newline ".repeat(100).getBytes(StandardCharsets.UTF_8);
        raw.write(chunk);

        Thread.sleep(1100);
        assertThatThrownBy(() -> raw.write(chunk)).isInstanceOf(RuntimeException.class);
        assertThat(sos.timedOut).isTrue();
    }

    @Test
    void testSimpleStringMatch() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("test", false, false, 10, 1);
        writeLines(sos, "line 1", "test line", "line 3");

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(1);
        assertThat(matches.get(0))
                .extracting(
                        BuildLogsExtension.SearchMatch::getMatchedLine,
                        BuildLogsExtension.SearchMatch::getMatchedLineNumber)
                .containsExactly("test line", 2L);
        assertThat(matches.get(0).getContextLines()).hasSize(3);
    }

    @Test
    void testCaseInsensitiveMatch() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("TEST", false, true, 10, 1);
        writeLines(sos, "line 1", "test line", "line 3");

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(1);
        assertThat(matches.get(0).getMatchedLine()).isEqualTo("test line");
    }

    @Test
    void testRegexMatch() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("t.st", true, false, 10, 1);
        writeLines(sos, "line 1", "test line", "tast line", "line 4");

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(2);
        assertThat(matches)
                .extracting(BuildLogsExtension.SearchMatch::getMatchedLine)
                .containsExactly("test line", "tast line");
    }

    @Test
    void testMaxMatches() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("test", false, false, 2, 1);
        writeLines(sos, "test 1", "test 2", "test 3", "test 4");

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(2);
        assertThat(sos.hasMoreMatches()).isTrue();
    }

    @Test
    void testContextLines() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("middle", false, false, 10, 2);
        writeLines(sos, "line 1", "line 2", "middle line", "line 4", "line 5");

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(1);

        BuildLogsExtension.SearchMatch match = matches.get(0);
        assertThat(match.getContextLines())
                .hasSize(5)
                .containsExactly("line 1", "line 2", "middle line", "line 4", "line 5");
    }

    @Test
    void testSearchingOutputStreamWithLargeContext() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("Match on line 10", false, false, 10, 5);

        // Write 20 lines of log
        for (int i = 1; i <= 20; i++) {
            if (i == 10) {
                writeLines(sos, "Match on line 10");
            } else {
                writeLines(sos, "Line " + i);
            }
        }

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(1);

        BuildLogsExtension.SearchMatch match = matches.get(0);
        assertThat(match.getMatchedLineNumber()).isEqualTo(10);
        assertThat(match.getMatchedLine()).isEqualTo("Match on line 10");

        assertThat(match.getContextLines())
                .hasSize(11) // 5 before + match + 5 after
                .containsExactly(
                        "Line 5",
                        "Line 6",
                        "Line 7",
                        "Line 8",
                        "Line 9",
                        "Match on line 10",
                        "Line 11",
                        "Line 12",
                        "Line 13",
                        "Line 14",
                        "Line 15");

        assertThat(match.getContextStartLine()).isEqualTo(5);
        assertThat(match.getContextEndLine()).isEqualTo(15);
    }

    @Test
    void testSearchingOutputStreamWithMatchAtStart() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("Match on line 1", false, false, 10, 5);

        for (int i = 1; i <= 10; i++) {
            writeLines(sos, "Line " + i + (i == 1 ? " Match on line 1" : ""));
        }

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(1);

        BuildLogsExtension.SearchMatch match = matches.get(0);
        assertThat(match.getMatchedLineNumber()).isEqualTo(1);
        assertThat(match.getMatchedLine()).isEqualTo("Line 1 Match on line 1");

        assertThat(match.getContextLines())
                .hasSize(6) // match + 5 after
                .containsExactly("Line 1 Match on line 1", "Line 2", "Line 3", "Line 4", "Line 5", "Line 6");

        assertThat(match.getContextStartLine()).isEqualTo(1);
        assertThat(match.getContextEndLine()).isEqualTo(6);
    }

    @Test
    void testSearchingOutputStreamWithMatchAtEnd() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("Match on line 10", false, false, 10, 5);

        for (int i = 1; i <= 10; i++) {
            writeLines(sos, "Line " + i + (i == 10 ? " Match on line 10" : ""));
        }

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(1);

        BuildLogsExtension.SearchMatch match = matches.get(0);
        assertThat(match.getMatchedLineNumber()).isEqualTo(10);
        assertThat(match.getMatchedLine()).isEqualTo("Line 10 Match on line 10");

        assertThat(match.getContextLines())
                .hasSize(6) // 5 before + match
                .containsExactly("Line 5", "Line 6", "Line 7", "Line 8", "Line 9", "Line 10 Match on line 10");

        assertThat(match.getContextStartLine()).isEqualTo(5);
        assertThat(match.getContextEndLine()).isEqualTo(10);
    }

    @Test
    void testSearchingOutputStreamWithZeroContext() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("test", false, false, 10, 0);
        writeLines(sos, "line 1", "test line", "another test line", "line 4");

        List<BuildLogsExtension.SearchMatch> matches = sos.getMatches();
        assertThat(matches).hasSize(2);

        assertThat(matches)
                .extracting(
                        BuildLogsExtension.SearchMatch::getMatchedLine,
                        BuildLogsExtension.SearchMatch::getMatchedLineNumber,
                        match -> match.getContextLines().size())
                .containsExactly(tuple("test line", 2L, 1), tuple("another test line", 3L, 1));

        for (BuildLogsExtension.SearchMatch match : matches) {
            assertThat(match.getContextLines()).containsExactly(match.getMatchedLine());
            assertThat(match.getContextStartLine()).isEqualTo(match.getMatchedLineNumber());
            assertThat(match.getContextEndLine()).isEqualTo(match.getMatchedLineNumber());
        }
    }

    @Test
    void testEarlyTerminationStopsAfterBudgetReached() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("test", false, false, 2, 0, true, StandardCharsets.UTF_8);

        // Once we've taken 2 matches and seen a 3rd, there's nothing left worth scanning for, so the
        // stream throws to short-circuit the rest of the read.
        assertThatThrownBy(() -> writeLines(sos, "test 1", "test 2", "test 3", "test 4"))
                .isInstanceOf(RuntimeException.class);

        assertThat(sos.getMatches()).hasSize(2);
        assertThat(sos.hasMoreMatches()).isTrue();
    }

    @Test
    void testCloseAfterEarlyTerminationDoesNotRethrow() throws IOException {
        // Regression: after early termination, close() flushes any pending partial line via forceEol(),
        // which calls eol() again. That second call must not re-throw — otherwise the throw escapes
        // try-with-resources and the cleanup looks like an error.
        SearchingOutputStream sos = new SearchingOutputStream("x", false, false, 1, 0, true, StandardCharsets.UTF_8);
        sos.write("x\n".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> sos.write("x\n".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(RuntimeException.class);
        sos.write("trailing-x".getBytes(StandardCharsets.UTF_8));

        sos.close(); // must not throw

        assertThat(sos.getMatches()).hasSize(1);
        assertThat(sos.hasMoreMatches()).isTrue();
    }

    @Test
    void anExpensivePatternIsAbandonedInsteadOfRunningOn() throws IOException {
        // A short pattern that never matches, but costs a lot to decide. It should stop and say so.
        SearchingOutputStream sos =
                new SearchingOutputStream("(.*,){11}P", true, false, 10, 0, false, StandardCharsets.UTF_8, 500_000L);
        String hostileLine = "a,".repeat(60) + "X";

        long start = System.nanoTime();
        assertThatThrownBy(() -> writeLines(sos, hostileLine))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too expensive")
                .hasMessageContaining("useRegex=false")
                // No cause on purpose, or the caller would be shown the vaguer message instead.
                .hasNoCause();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;

        // Generous, since CI is slow; the point is that it finishes at all.
        assertThat(elapsedMs).isLessThan(10_000L);
    }

    @Test
    void anExpensivePatternFailsEvenWhenAnEarlierLineMatched() throws IOException {
        // A cheap match first must not get the costly line a pass.
        SearchingOutputStream sos =
                new SearchingOutputStream("(.*,){11}P", true, false, 10, 0, false, StandardCharsets.UTF_8, 500_000L);

        assertThatThrownBy(() -> writeLines(sos, "a,a,a,a,a,a,a,a,a,a,a,P", "a,".repeat(60) + "X"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("too expensive");
    }

    @Test
    void anOrdinaryRegexIsUnaffectedByTheBudget() throws IOException {
        // An everyday pattern never gets near the budget.
        SearchingOutputStream sos =
                new SearchingOutputStream("t.st", true, false, 10, 1, false, StandardCharsets.UTF_8, 500_000L);
        writeLines(sos, "line 1", "test line", "tast line", "line 4");

        assertThat(sos.getMatches())
                .extracting(BuildLogsExtension.SearchMatch::getMatchedLine)
                .containsExactly("test line", "tast line");
    }

    @Test
    void aLiteralSearchIsNotSubjectToTheBudget() throws IOException {
        // Plain text has no budget, and it is what the error suggests, so it must work on a long line.
        SearchingOutputStream sos =
                new SearchingOutputStream("needle", false, false, 10, 0, false, StandardCharsets.UTF_8, 10L);
        writeLines(sos, "x".repeat(5000) + "needle" + "y".repeat(5000));

        assertThat(sos.getMatches()).hasSize(1);
    }

    @Test
    void anInterruptedScanStopsReading() throws IOException {
        SearchingOutputStream sos = new SearchingOutputStream("test", false, false, 10, 0);
        try {
            Thread.currentThread().interrupt();
            assertThatThrownBy(() -> writeLines(sos, "test line"))
                    .isInstanceOf(InterruptedIOException.class)
                    .hasMessageContaining("cancelled");
        } finally {
            // Clear the flag so it cannot leak into the next test.
            Thread.interrupted();
        }
    }

    private void writeLines(SearchingOutputStream sos, String... lines) throws IOException {
        for (String line : lines) {
            sos.write(line.getBytes(StandardCharsets.UTF_8));
            sos.write('\n');
        }
        sos.close();
    }
}
