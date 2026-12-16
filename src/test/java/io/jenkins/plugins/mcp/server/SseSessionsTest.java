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

import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransport;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

/** The keep-alive of {@link SseSessions}, without Jenkins or HTTP. */
class SseSessionsTest {

    @Test
    void sessionIsNotPingedBeforeTheTransportHasServedItsRequest() {
        AtomicReference<McpServerSession.Factory> sdkFactory = new AtomicReference<>();
        SseSessions sseSessions = new SseSessions(proxy(McpServerTransportProvider.class, (p, method, args) -> {
            if (method.getName().equals("setSessionFactory")) {
                sdkFactory.set((McpServerSession.Factory) args[0]);
            }
            return objectMethod(p, method, args);
        }));
        sseSessions.setSessionFactory(transport ->
                new McpServerSession("session", Duration.ofMinutes(1), transport, null, Map.of(), Map.of()));
        AtomicInteger servedPings = new AtomicInteger();
        AtomicInteger pendingPings = new AtomicInteger();

        // The SDK calls the factory while serving the GET, and adds the session to its map afterwards
        sdkFactory.get().create(countingTransport(servedPings));
        assertThat(sseSessions.takeCreatedSession()).isNotNull();
        sdkFactory.get().create(countingTransport(pendingPings));

        sseSessions.startKeepAlive(Duration.ofMillis(20), Duration.ofMinutes(1));
        try {
            await().atMost(Duration.ofSeconds(10)).until(() -> servedPings.get() >= 3);
            assertThat(pendingPings).hasValue(0);

            assertThat(sseSessions.takeCreatedSession()).isNotNull();
            await().atMost(Duration.ofSeconds(10)).until(() -> pendingPings.get() > 0);
        } finally {
            sseSessions.stopKeepAlive();
        }
    }

    /** A transport that counts the messages written to it, which are the pings. */
    private static McpServerTransport countingTransport(AtomicInteger written) {
        return proxy(McpServerTransport.class, (p, method, args) -> {
            if (method.getName().equals("sendMessage")) {
                written.incrementAndGet();
                return Mono.empty();
            }
            return objectMethod(p, method, args);
        });
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return (T) Proxy.newProxyInstance(SseSessionsTest.class.getClassLoader(), new Class<?>[] {type}, handler);
    }

    private static Object objectMethod(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
            case "equals":
                return proxy == args[0];
            case "hashCode":
                return System.identityHashCode(proxy);
            case "toString":
                return "proxy";
            default:
                return null;
        }
    }
}
