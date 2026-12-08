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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jetty.client.HttpClient;
import org.eclipse.jetty.http.HttpStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.openhab.binding.nuki.internal.constants.NukiLinkBuilder;

import com.sun.net.httpserver.HttpServer;

/**
 * Tests for {@link NukiHttpClient} request timeout handling.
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
