/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.binding.nuki.internal.dataexchange;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.http.HttpStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.openhab.binding.nuki.internal.constants.NukiLinkBuilder;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

/**
 * Tests for {@link NukiHttpClient} request timeout and cancellation handling.
 *
 * @author Jan Vybíral - Initial contribution
 */
@NonNullByDefault
class NukiHttpClientTest {

    private static final String INFO_JSON = """
            {"bridgeType":1,"ids":{"hardwareId":123,"serverId":456},\
            "versions":{"firmwareVersion":"1.2.3","wifiFirmwareVersion":"4.5.6"},\
            "uptime":10,"currentTime":"2026-01-01T00:00:00Z","serverConnected":true,"scanResults":[]}""";

    private HttpClient httpClient = new HttpClient();
    private HttpServer server = createServer();
    private ExecutorService serverExecutor = Executors.newCachedThreadPool();
    private final CountDownLatch releaseHandlers = new CountDownLatch(1);

    private static HttpServer createServer() {
        try {
            return HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        server.setExecutor(serverExecutor);
        httpClient.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        // Unblock any handler still waiting so that stopping the server cannot hang.
        releaseHandlers.countDown();
        server.stop(0);
        serverExecutor.shutdownNow();
        httpClient.stop();
    }

    /**
     * Makes the server accept requests to /info, /callback/list and /callback/remove and never answer them (until
     * teardown), counting how many arrived.
     */
    private void blockRequests(AtomicInteger receivedRequests, CountDownLatch firstRequestReceived) {
        HttpHandler handler = exchange -> {
            receivedRequests.incrementAndGet();
            firstRequestReceived.countDown();
            try {
                releaseHandlers.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        };
        server.createContext("/info", handler);
        server.createContext("/callback/list", handler);
        server.createContext("/callback/remove", handler);
    }

    private static void assertCancelled(CompletableFuture<?> future) {
        Throwable thrown = assertThrows(Throwable.class, () -> future.get(10, TimeUnit.SECONDS));
        // CompletableFuture rethrows a CancellationException as it is and wraps any other failure
        assertInstanceOf(CancellationException.class,
                thrown instanceof ExecutionException ? thrown.getCause() : thrown);
    }

    /**
     * Runs the request in a new thread, completing the returned future with its response or the exception it threw.
     */
    private static <T> CompletableFuture<T> startThread(Callable<T> request, Thread[] threadHolder) {
        CompletableFuture<T> result = new CompletableFuture<>();
        Thread thread = new Thread(() -> {
            try {
                result.complete(request.call());
            } catch (Throwable t) {
                result.completeExceptionally(t);
            }
        });
        thread.setDaemon(true);
        threadHolder[0] = thread;
        thread.start();
        return result;
    }

    private static void awaitWaiting(Thread thread) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (thread.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(Thread.State.WAITING, thread.getState(), "request did not wait for the previous request");
    }

    private NukiHttpClient createClient(int timeoutSeconds) {
        server.start();
        NukiLinkBuilder linkBuilder = new NukiLinkBuilder(server.getAddress().getHostString(),
                server.getAddress().getPort(), "token", false);
        return new NukiHttpClient(httpClient, linkBuilder, timeoutSeconds);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void requestFailsWithRequestTimeoutWhenBridgeDoesNotRespond() {
        server.createContext("/info", exchange -> {
            try {
                releaseHandlers.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        NukiHttpClient client = createClient(1);

        long start = System.nanoTime();
        BridgeInfoResponse response = client.getBridgeInfo();
        long elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);

        assertEquals(HttpStatus.REQUEST_TIMEOUT_408, response.getStatus());
        assertFalse(response.isSuccess());
        assertTrue(elapsedSeconds < 15, "request was not bounded by the configured timeout");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void callbackRemoveTimeoutOverridesConfiguredTimeout() {
        blockRequests(new AtomicInteger(), new CountDownLatch(1));
        NukiHttpClient client = createClient(60);

        long start = System.nanoTime();
        BridgeCallbackRemoveResponse response = client.getBridgeCallbackRemove(0, 1);
        long elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);

        assertEquals(HttpStatus.REQUEST_TIMEOUT_408, response.getStatus());
        assertTrue(elapsedSeconds < 15, "request was not bounded by the overriding timeout");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void callbackListTimeoutOverridesConfiguredTimeout() {
        blockRequests(new AtomicInteger(), new CountDownLatch(1));
        NukiHttpClient client = createClient(60);

        long start = System.nanoTime();
        BridgeCallbackListResponse response = client.getBridgeCallbackList(1);
        long elapsedSeconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start);

        assertEquals(HttpStatus.REQUEST_TIMEOUT_408, response.getStatus());
        assertTrue(elapsedSeconds < 15, "request was not bounded by the overriding timeout");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void cancelPendingAbortsRunningRequestAndReleasesWaitingRequests() throws Exception {
        AtomicInteger receivedRequests = new AtomicInteger();
        CountDownLatch firstRequestReceived = new CountDownLatch(1);
        blockRequests(receivedRequests, firstRequestReceived);
        NukiHttpClient client = createClient(60);

        CompletableFuture<BridgeInfoResponse> running = CompletableFuture.supplyAsync(client::getBridgeInfo);
        assertTrue(firstRequestReceived.await(10, TimeUnit.SECONDS));
        Thread[] waitingThread = new Thread[1];
        CompletableFuture<BridgeInfoResponse> waiting = startThread(client::getBridgeInfo, waitingThread);
        awaitWaiting(waitingThread[0]);

        client.cancelPending();

        assertCancelled(running);
        assertCancelled(waiting);
        assertEquals(1, receivedRequests.get(), "waiting request must not be sent after cancellation");
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void clientIsUsableAfterCancelPending() throws Exception {
        AtomicInteger receivedRequests = new AtomicInteger();
        CountDownLatch firstRequestReceived = new CountDownLatch(1);
        blockRequests(receivedRequests, firstRequestReceived);
        NukiHttpClient client = createClient(60);
        CompletableFuture<BridgeInfoResponse> running = CompletableFuture.supplyAsync(client::getBridgeInfo);
        assertTrue(firstRequestReceived.await(10, TimeUnit.SECONDS));
        client.cancelPending();
        assertCancelled(running);

        // reaches the server and times out there, i.e. is not cancelled
        BridgeCallbackRemoveResponse response = client.getBridgeCallbackRemove(0, 1);

        assertEquals(HttpStatus.REQUEST_TIMEOUT_408, response.getStatus());
        assertEquals(2, receivedRequests.get());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void requestsAfterCloseAreCancelledImmediately() {
        AtomicInteger receivedRequests = new AtomicInteger();
        blockRequests(receivedRequests, new CountDownLatch(1));
        NukiHttpClient client = createClient(60);

        client.close();

        assertThrows(CancellationException.class, client::getBridgeInfo);
        assertEquals(0, receivedRequests.get());
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void interruptedWaitingRequestIsCancelledAndKeepsInterruptFlag() throws Exception {
        CountDownLatch firstRequestReceived = new CountDownLatch(1);
        blockRequests(new AtomicInteger(), firstRequestReceived);
        NukiHttpClient client = createClient(60);
        CompletableFuture<BridgeInfoResponse> running = CompletableFuture.supplyAsync(client::getBridgeInfo);
        assertTrue(firstRequestReceived.await(10, TimeUnit.SECONDS));
        AtomicBoolean interruptFlagKept = new AtomicBoolean();
        Thread[] waitingThread = new Thread[1];
        CompletableFuture<BridgeInfoResponse> response = startThread(() -> {
            try {
                return client.getBridgeInfo();
            } finally {
                interruptFlagKept.set(Thread.currentThread().isInterrupted());
            }
        }, waitingThread);
        awaitWaiting(waitingThread[0]);

        waitingThread[0].interrupt();

        assertCancelled(response);
        waitingThread[0].join(10_000);
        assertTrue(interruptFlagKept.get(), "interrupt flag must be preserved");
        // the interrupted request must not have affected the one that is running
        assertFalse(running.isDone());

        client.close();
        assertCancelled(running);
    }

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void requestSucceedsWhenBridgeRespondsWithinTimeout() {
        server.createContext("/info", exchange -> {
            byte[] body = INFO_JSON.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        NukiHttpClient client = createClient(5);

        BridgeInfoResponse response = client.getBridgeInfo();

        assertEquals(HttpStatus.OK_200, response.getStatus());
        assertTrue(response.isSuccess());
        assertEquals(123, response.getHardwareId());
        assertEquals("1.2.3", response.getFirmwareVersion());
    }
}
