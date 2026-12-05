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

package io.jenkins.plugins.mcp.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import hudson.ExtensionList;
import io.modelcontextprotocol.server.transport.HttpServletSseServerTransportProvider;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Legacy SSE sessions are removed from the transport when their request ends, and one ping write that never
 * returns does not stop the pings to the other sessions. See issue #313.
 *
 * <p>The SSE requests are fakes handed straight to the endpoint, so a test can decide when a write blocks and
 * when the request ends. Whether a session is still held is read from the SDK transport's session map.
 */
@WithJenkins
class SseSessionLeakTest {

    private static final Pattern SESSION_ID = Pattern.compile("sessionId=([0-9a-f-]+)");

    private int previousKeepAliveInterval;

    @BeforeEach
    void saveKeepAliveInterval() throws Exception {
        previousKeepAliveInterval = keepAliveIntervalField().getInt(null);
    }

    @AfterEach
    void restoreKeepAliveInterval() throws Exception {
        keepAliveIntervalField().setInt(null, previousKeepAliveInterval);
    }

    @Test
    void pingWriteThatNeverReturnsDoesNotStopPingsToOtherSessions(JenkinsRule jenkins) throws Exception {
        setKeepAliveInterval(1);
        Endpoint endpoint = ExtensionList.lookupSingleton(Endpoint.class);
        StuckWriter stuck = new StuckWriter();
        try {
            FakeSseRequest blocked = FakeSseRequest.open(endpoint, stuck);
            // Completing the stuck request may block as well, until the write returns
            blocked.async.blockCompleteUntil(stuck.released);
            FakeSseRequest healthy = FakeSseRequest.open(endpoint, new StuckWriter().neverBlock());
            assertThat(sessions(endpoint)).containsKeys(blocked.sessionId(), healthy.sessionId());

            await().atMost(Duration.ofSeconds(20)).until(() -> healthy.pings() >= 3);
            await().atMost(Duration.ofSeconds(20))
                    .until(() -> !sessions(endpoint).containsKey(blocked.sessionId()));
            assertThat(sessions(endpoint)).containsKey(healthy.sessionId());
            assertThat(healthy.async.completed).isFalse();
        } finally {
            stuck.release();
        }
    }

    @Test
    void asyncErrorRemovesSessionWithoutPing(JenkinsRule jenkins) throws Exception {
        setKeepAliveInterval(0);
        Endpoint endpoint = ExtensionList.lookupSingleton(Endpoint.class);
        FakeSseRequest request = FakeSseRequest.open(endpoint, new StuckWriter().neverBlock());
        assertThat(sessions(endpoint)).containsKey(request.sessionId());

        request.async.fail();

        assertThat(sessions(endpoint)).doesNotContainKey(request.sessionId());
        assertThat(request.pings()).isZero();
    }

    @Test
    void completedRequestRemovesSession(JenkinsRule jenkins) throws Exception {
        setKeepAliveInterval(0);
        Endpoint endpoint = ExtensionList.lookupSingleton(Endpoint.class);
        FakeSseRequest request = FakeSseRequest.open(endpoint, new StuckWriter().neverBlock());
        assertThat(sessions(endpoint)).containsKey(request.sessionId());

        request.async.complete();

        assertThat(sessions(endpoint)).doesNotContainKey(request.sessionId());
    }

    // The field, not the system property: Endpoint reads that in a static initializer. The value is used
    // when the endpoint builds its transports, on the first MCP request of each Jenkins.
    private static Field keepAliveIntervalField() throws NoSuchFieldException {
        Field field = Endpoint.class.getDeclaredField("keepAliveInterval");
        field.setAccessible(true);
        return field;
    }

    private static void setKeepAliveInterval(int seconds) throws Exception {
        keepAliveIntervalField().setInt(null, seconds);
    }

    /** The SDK transport's sessions, by the id it sends to the client in the endpoint event. */
    @SuppressWarnings("unchecked")
    private static Map<String, ?> sessions(Endpoint endpoint) throws Exception {
        Field field = HttpServletSseServerTransportProvider.class.getDeclaredField("sessions");
        field.setAccessible(true);
        return (Map<String, ?>) field.get(endpoint.httpServletSseServerTransportProvider);
    }

    /** An SSE GET handed to the endpoint, with the response written to {@link #writer}. */
    private static final class FakeSseRequest {
        final FakeAsyncContext async = new FakeAsyncContext();
        final StringBuffer written;

        private FakeSseRequest(StuckWriter writer) {
            this.written = writer.written;
        }

        static FakeSseRequest open(Endpoint endpoint, StuckWriter writer) throws Exception {
            FakeSseRequest request = new FakeSseRequest(writer);
            Method dispatch =
                    Endpoint.class.getDeclaredMethod("dispatch", HttpServletRequest.class, HttpServletResponse.class);
            dispatch.setAccessible(true);
            dispatch.invoke(endpoint, request.request(), request.response(new PrintWriter(writer)));
            return request;
        }

        String sessionId() {
            Matcher matcher = SESSION_ID.matcher(written);
            assertThat(matcher.find()).as("endpoint event in %s", written).isTrue();
            return matcher.group(1);
        }

        int pings() {
            return written.toString().split("\"method\":\"ping\"", -1).length - 1;
        }

        private HttpServletRequest request() {
            return (HttpServletRequest) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {HttpServletRequest.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getRequestURI":
                                return "/jenkins/" + Endpoint.MCP_SERVER_SSE;
                            case "getContextPath":
                                return "/jenkins";
                            case "getMethod":
                                return "GET";
                            case "getProtocol":
                                return "HTTP/1.1";
                            case "getRemoteAddr":
                                return "127.0.0.1";
                            case "getHeader":
                            case "getParameter":
                                return null;
                            case "getHeaders":
                            case "getHeaderNames":
                                return Collections.emptyEnumeration();
                            case "startAsync":
                                async.started = true;
                                return async.proxy;
                            case "isAsyncStarted":
                                return async.started && !async.completed;
                            case "getAsyncContext":
                                return async.proxy;
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private HttpServletResponse response(PrintWriter printWriter) {
            return (HttpServletResponse) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {HttpServletResponse.class}, (proxy, method, args) -> {
                        if (method.getName().equals("getWriter")) {
                            return printWriter;
                        }
                        if (method.getName().equals("sendError")) {
                            throw new AssertionError("sendError " + List.of(args));
                        }
                        return defaultValue(method.getReturnType());
                    });
        }
    }

    /** Runs its listeners like a container: on {@link #complete()} and when the request fails. */
    private static final class FakeAsyncContext {
        final List<AsyncListener> listeners = new CopyOnWriteArrayList<>();
        final AsyncContext proxy = (AsyncContext) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {AsyncContext.class}, (p, method, args) -> {
                    switch (method.getName()) {
                        case "addListener":
                            listeners.add((AsyncListener) args[0]);
                            return null;
                        case "complete":
                            complete();
                            return null;
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
        volatile boolean started;
        volatile boolean completed;
        private volatile CountDownLatch completeBlockedUntil = new CountDownLatch(0);

        void blockCompleteUntil(CountDownLatch latch) {
            completeBlockedUntil = latch;
        }

        void complete() throws IOException {
            awaitUninterruptibly(completeBlockedUntil);
            synchronized (this) {
                if (completed) {
                    return;
                }
                completed = true;
            }
            for (AsyncListener listener : listeners) {
                listener.onComplete(new AsyncEvent(proxy));
            }
        }

        /** What the container does when the request fails: report the error, then complete. */
        void fail() throws IOException {
            for (AsyncListener listener : listeners) {
                listener.onError(new AsyncEvent(proxy, new IOException("Connection reset by peer")));
            }
            complete();
        }
    }

    /**
     * Records what is written. After {@link #neverBlock()} every flush returns; otherwise a flush returns until
     * a ping has been written, and from then on waits, ignoring interrupts, until {@link #release()}.
     */
    private static final class StuckWriter extends Writer {
        final StringBuffer written = new StringBuffer();
        final CountDownLatch released = new CountDownLatch(1);
        private volatile boolean block = true;

        StuckWriter neverBlock() {
            block = false;
            return this;
        }

        void release() {
            released.countDown();
        }

        @Override
        public void write(char[] buf, int off, int len) {
            written.append(buf, off, len);
        }

        @Override
        public void flush() {
            if (block && written.toString().contains("\"method\":\"ping\"")) {
                awaitUninterruptibly(released);
            }
        }

        @Override
        public void close() {}
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (latch.getCount() > 0) {
            try {
                latch.await();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == String.class) {
            return "fake";
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }
}
