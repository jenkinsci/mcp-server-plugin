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

import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.extern.slf4j.Slf4j;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import reactor.core.publisher.Mono;

/**
 * Keeps track of the sessions of the legacy SSE transport, closes them when their request ends, and pings them.
 *
 * <p>The SDK transport drops a session only when it is closed or when a write to it fails. Nothing tells it
 * that the client has gone, so {@link Endpoint} closes the session from the {@code AsyncListener} of its
 * request through {@link #close(Session)}.
 *
 * <p>The keep-alive replaces the SDK one for this transport. The SDK writes every ping from one thread, so a
 * single write that never returns stops the pings to all sessions. Here a timer only decides what to do; each
 * ping is written, and each session closed, by its own task. A session has at most one ping in flight. When a ping is still being
 * written after the write timeout, the session is closed and its task is left behind, so a write that never
 * returns holds one pool thread and nothing else. A ping that is written but not answered is only logged,
 * as the SDK does.
 *
 * <p>Give this provider to {@code McpServer.sync(...)}, but keep serving HTTP from the SDK provider.
 */
@Restricted(NoExternalUse.class)
@Slf4j
final class SseSessions implements McpServerTransportProvider {

    private static final TypeRef<Object> OBJECT_TYPE_REF = new TypeRef<>() {};

    private final McpServerTransportProvider delegate;

    private final Set<Session> sessions = ConcurrentHashMap.newKeySet();

    /** The session the SDK created while serving the SSE request on this thread. */
    private final ThreadLocal<Session> created = new ThreadLocal<>();

    private ScheduledExecutorService timer;

    private ExecutorService pingers;

    SseSessions(McpServerTransportProvider delegate) {
        this.delegate = delegate;
    }

    /** One SSE session, with the ping currently being written to it, if any. */
    static final class Session {
        private final McpServerSession session;
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicBoolean evicting = new AtomicBoolean();
        private volatile Future<?> ping;
        private volatile long pingStartedNanos;

        private Session(McpServerSession session) {
            this.session = session;
        }
    }

    @Override
    public void setSessionFactory(McpServerSession.Factory sessionFactory) {
        // The SDK creates the session on the thread that serves the GET, before it returns. It adds the
        // session to its own map only after this factory returns, so the session is tracked, and can be
        // pinged or closed, from takeCreatedSession on.
        delegate.setSessionFactory(sessionTransport -> {
            McpServerSession session = sessionFactory.create(sessionTransport);
            created.set(new Session(session));
            return session;
        });
    }

    /**
     * Returns the session created by the SSE request just served on this thread, and starts tracking it.
     * Call it once the SDK transport has served the request, so the session is in its map.
     *
     * @return the session, or null if the request created none
     */
    Session takeCreatedSession() {
        Session session = created.get();
        created.remove();
        if (session != null) {
            sessions.add(session);
        }
        return session;
    }

    /**
     * Closes the session and removes it from the SDK transport, which also completes its async request.
     * Does nothing if the session is already closed.
     */
    void close(Session session) {
        if (session == null || !session.closed.compareAndSet(false, true)) {
            return;
        }
        sessions.remove(session);
        Future<?> ping = session.ping;
        if (ping != null) {
            ping.cancel(true);
        }
        session.session.close();
    }

    /**
     * Starts pinging every session once per interval.
     *
     * @param interval time between pings
     * @param writeTimeout how long a ping may take to be written before its session is closed
     */
    synchronized void startKeepAlive(Duration interval, Duration writeTimeout) {
        if (timer != null) {
            throw new IllegalStateException("Keep-alive already started");
        }
        timer = Executors.newSingleThreadScheduledExecutor(daemonThreads("mcp-sse-keep-alive"));
        // No cap: a thread is only kept by a write that never returns, and its session is closed then.
        pingers = new ThreadPoolExecutor(
                0, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS, new SynchronousQueue<>(), daemonThreads("mcp-sse-ping"));
        long millis = interval.toMillis();
        timer.scheduleWithFixedDelay(() -> pingAll(writeTimeout), millis, millis, TimeUnit.MILLISECONDS);
    }

    /** Stops the keep-alive. Pings being written are interrupted. */
    synchronized void stopKeepAlive() {
        if (timer != null) {
            timer.shutdownNow();
            pingers.shutdownNow();
            timer = null;
            pingers = null;
        }
    }

    private void pingAll(Duration writeTimeout) {
        ExecutorService executor;
        synchronized (this) {
            executor = pingers;
        }
        if (executor == null) {
            return;
        }
        // A throw would cancel the schedule, so nothing may escape.
        try {
            for (Session session : sessions) {
                Future<?> ping = session.ping;
                if (ping != null && !ping.isDone()) {
                    if (System.nanoTime() - session.pingStartedNanos >= writeTimeout.toNanos()
                            && session.evicting.compareAndSet(false, true)) {
                        log.warn(
                                "Closing SSE session {}: keep-alive ping not written after {} ms",
                                session.session.getId(),
                                writeTimeout.toMillis());
                        // Completing a request whose write is stuck may block too, so not on this thread
                        executor.execute(() -> close(session));
                    }
                    continue;
                }
                if (session.closed.get()) {
                    continue;
                }
                session.pingStartedNanos = System.nanoTime();
                Future<?> next = executor.submit(() -> ping(session));
                session.ping = next;
                // close() sets closed before it reads ping, so either it cancels this ping or this sees closed
                if (session.closed.get()) {
                    next.cancel(true);
                }
            }
        } catch (RejectedExecutionException e) {
            log.debug("SSE keep-alive stopped");
        } catch (RuntimeException e) {
            log.warn("SSE keep-alive run failed", e);
        }
    }

    /**
     * Writes a ping. The SDK writes it while subscribing, so this returns once the write has returned. The
     * answer is awaited for the request timeout of the server.
     */
    private static void ping(Session session) {
        session.session
                .sendRequest(McpSchema.METHOD_PING, null, OBJECT_TYPE_REF)
                .subscribe(
                        answer -> {},
                        e -> log.warn(
                                "Keep-alive ping to SSE session {} failed: {}",
                                session.session.getId(),
                                e.getMessage()));
    }

    private static ThreadFactory daemonThreads(String name) {
        AtomicInteger count = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, name + "-" + count.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    @Override
    public Mono<Void> notifyClients(String method, Object params) {
        return delegate.notifyClients(method, params);
    }

    @Override
    public Mono<Void> notifyClient(String sessionId, String method, Object params) {
        return delegate.notifyClient(sessionId, method, params);
    }

    @Override
    public Mono<Void> closeGracefully() {
        return delegate.closeGracefully().doFinally(signal -> {
            stopKeepAlive();
            sessions.clear();
        });
    }

    @Override
    public List<String> protocolVersions() {
        return delegate.protocolVersions();
    }
}
