package com.swonal.mcbbridge;

import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LocalWsServerTest {
    private McbBridgeCore core;
    private LocalWsServer server;
    private final AtomicBoolean autoConfirmRack = new AtomicBoolean(true);
    private final AtomicReference<String> lastDisengageReason = new AtomicReference<>();
    private volatile CountDownLatch disengageLatch = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws Exception {
        McbBridgeCore.Transport transport = new McbBridgeCore.Transport() {
            @Override
            public boolean isBound() {
                return true;
            }

            @Override
            public boolean sendJson(String jsonPayload) {
                try {
                    JSONObject msg = new JSONObject(jsonPayload);
                    if (msg.optInt("msgtype") == McbBridgeCore.MSG_RACK
                            && msg.getJSONObject("body").optInt("rack_en") == 1
                            && autoConfirmRack.get()) {
                        Thread t = new Thread(() -> {
                            for (int i = 0; i < 3; i++) {
                                core.handleMcbMessage("{\"msgtype\":4132,\"body\":{\"is_racked\":true}}");
                                try { Thread.sleep(10); } catch (InterruptedException ignored) {}
                            }
                        });
                        t.setDaemon(true);
                        t.start();
                    }
                } catch (Exception ignored) {}
                return true;
            }
        };

        McbBridgeCore.Clock clock = new McbBridgeCore.Clock() {
            @Override
            public long elapsedRealtimeMs() {
                return System.nanoTime() / 1_000_000L;
            }

            @Override
            public long epochMillis() {
                return System.currentTimeMillis();
            }

            @Override
            public void sleepMs(long ms) throws InterruptedException {
                Thread.sleep(ms);
            }
        };

        core = new McbBridgeCore(transport, clock, null, BridgeLogger.NOOP);
        server = new LocalWsServer(core, 0, BridgeLogger.NOOP);
        core.setEvents(new McbBridgeCore.Events() {
            @Override
            public void onTelemetryUpdated(boolean force) {
                server.broadcastTelemetry(force);
            }

            @Override
            public void onHandleEvent(String action, JSONObject body) {
                server.broadcastHandleEvent(action, body);
            }

            @Override
            public void onSafetyEvent(String reason, String source, String message) {
                server.broadcastSafetyEvent(reason, source, message);
            }

            @Override
            public int activeClientCount() {
                return server.clientCount();
            }

            @Override
            public void scheduleAsyncSafetyDisengage(String reason, String message) {
                lastDisengageReason.set(reason);
                disengageLatch.countDown();
                Thread t = new Thread(() -> core.executeAsyncSafetyDisengage(reason, message));
                t.setDaemon(true);
                t.start();
            }
        });

        core.handleMcbMessage("{\"msgtype\":4130,\"body\":{\"part_number\":\"500-0131\",\"hardware_revision\":\"003\",\"firmware_version\":\"2.2.0.0\"}}");
        core.handleMcbMessage("{\"msgtype\":4132,\"body\":{\"is_racked\":true}}");
        server.start();
        assertTrue(server.awaitBound(3000), "Server failed to bind loopback port");
    }

    @AfterEach
    void tearDown() {
        if (server != null) server.stop();
    }

    @Test
    void rfc6455WebSocketAcceptMatchesStandardTestVector() throws Exception {
        // RFC 6455 Section 1.3 canonical test vector
        assertEquals(
                "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
                LocalWsServer.computeWsAccept("dGhlIHNhbXBsZSBub25jZQ==")
        );
    }

    @Test
    void httpHealthAndMotorRecoveryEndpointsWorkOverLoopback() throws Exception {
        HttpResult health = http("GET", "/health", null);
        assertEquals(200, health.code);
        assertEquals("tonal2", new JSONObject(health.body).getString("machine_model"));

        HttpResult disable = http("POST", "/api/motor/disable", "{}");
        assertEquals(200, disable.code);
        assertEquals("ok", new JSONObject(disable.body).getString("status"));

        HttpResult clearFault = http("POST", "/api/motor/clear-fault", "{}");
        assertEquals(200, clearFault.code);

        // Maintenance lock: 400 on non-boolean, 200 on acquire/release, 503 when WEIGHT OFF unconfirmed
        HttpResult badMaint = http("POST", "/api/motor/maintenance", "{\"locked\":\"yes\"}");
        assertEquals(400, badMaint.code);

        HttpResult lockOn = http("POST", "/api/motor/maintenance", "{\"locked\":true}");
        assertEquals(200, lockOn.code);
        assertTrue(new JSONObject(lockOn.body).getBoolean("maintenance_locked"));
        assertTrue(core.isMaintenanceLocked());

        HttpResult lockOff = http("POST", "/api/motor/maintenance", "{\"locked\":false}");
        assertEquals(200, lockOff.code);
        assertFalse(new JSONObject(lockOff.body).getBoolean("maintenance_locked"));
        assertFalse(core.isMaintenanceLocked());

        autoConfirmRack.set(false);
        HttpResult lockUnconfirmed = http("POST", "/api/motor/maintenance", "{\"locked\":true}");
        assertEquals(503, lockUnconfirmed.code);
        assertTrue(core.isMaintenanceLocked());
        autoConfirmRack.set(true);
        assertEquals(200, http("POST", "/api/motor/maintenance", "{\"locked\":false}").code);
        assertEquals(200, http("POST", "/api/motor/clear-fault", "{}").code);

        HttpResult customMode = http("POST", "/api/mode/custom", "{}");
        assertEquals(200, customMode.code);

        HttpResult emergencyFallback = http("POST", "/api/mock/ble-event", "{\"action\":\"emergency_stop\"}");
        assertEquals(200, emergencyFallback.code);

        HttpResult badMock = http("POST", "/api/mock/ble-event", "{\"action\":\"simulate_rep\"}");
        assertEquals(400, badMock.code);

        // Native sleep: 501 when admin not active, 200 when active + board confirms WEIGHT OFF, 503 when unconfirmed
        HttpResult sleepUnavailable = http("POST", "/api/power/sleep", "{}");
        assertEquals(501, sleepUnavailable.code);

        AtomicBoolean sleepCalled = new AtomicBoolean(false);
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() {
                return true;
            }

            @Override
            public boolean sleepNow() {
                sleepCalled.set(true);
                return true;
            }
        });
        assertTrue(new JSONObject(http("GET", "/health", null).body).getBoolean("supports_native_sleep"));

        HttpResult sleepOk = http("POST", "/api/power/sleep", "{}");
        assertEquals(200, sleepOk.code);
        assertTrue(sleepCalled.get());

        sleepCalled.set(false);
        autoConfirmRack.set(false);
        HttpResult sleepUnconfirmed = http("POST", "/api/power/sleep", "{}");
        assertEquals(503, sleepUnconfirmed.code);
        assertTrue(!sleepCalled.get());
        autoConfirmRack.set(true);

        // Browser cross-origin POSTs to control endpoints must be rejected with 403 Forbidden
        sleepCalled.set(false);
        for (String postPath : new String[]{
                "/api/motor/disable",
                "/api/motor/clear-fault",
                "/api/motor/maintenance",
                "/api/mode/custom",
                "/api/power/sleep",
                "/api/power/wake",
                "/api/mock/ble-event"
        }) {
            String respHeaders = rawHttpPostWithOrigin(postPath, "{}", "https://evil.example");
            assertTrue(
                    respHeaders.contains("403"),
                    "Expected 403 for cross-origin POST to " + postPath + ", got: " + respHeaders
            );
        }
        assertFalse(sleepCalled.get(), "Cross-origin POST /api/power/sleep must not invoke sleepNow()");
    }

    @Test
    void postPowerWakeReturnsOkAndInvokesWakeScreen() throws Exception {
        AtomicBoolean interactive = new AtomicBoolean(false);
        AtomicBoolean wakeCalled = new AtomicBoolean(false);
        core.setSleepController(new McbBridgeCore.SleepController() {
            @Override
            public boolean isNativeSleepAvailable() { return true; }
            @Override
            public boolean sleepNow() {
                interactive.set(false);
                return true;
            }
            @Override
            public boolean isScreenInteractive() { return interactive.get(); }
            @Override
            public boolean wakeScreen(String reason) {
                wakeCalled.set(true);
                interactive.set(true);
                return true;
            }
        });

        assertFalse(new JSONObject(http("GET", "/health", null).body).getBoolean("screen_interactive"));
        HttpResult wakeResp = http("POST", "/api/power/wake", "{}");
        assertEquals(200, wakeResp.code);
        assertTrue(wakeCalled.get());
        assertTrue(new JSONObject(wakeResp.body).getBoolean("screen_interactive"));
        assertTrue(new JSONObject(http("GET", "/health", null).body).getBoolean("screen_interactive"));

        // Already awake returns 200 idempotently
        wakeCalled.set(false);
        HttpResult alreadyAwake = http("POST", "/api/power/wake", "{}");
        assertEquals(200, alreadyAwake.code);
        assertFalse(wakeCalled.get());
    }

    @Test
    void webSocketRejectsBrowserOriginHeaderWithForbidden() throws Exception {
        try (Socket sock = new Socket("127.0.0.1", server.getBoundPort())) {
            sock.setSoTimeout(3000);
            OutputStream out = sock.getOutputStream();
            InputStream in = sock.getInputStream();

            String handshake = "GET /ws HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + server.getBoundPort() + "\r\n"
                    + "Origin: https://evil.example\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: AAAAAAAAAAAAAAAAAAAAAA==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(handshake.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String headers = readHttpHeaders(in);
            assertTrue(headers.contains("403 Forbidden"), "Expected 403 Forbidden, got: " + headers);
            assertEquals(0, server.clientCount());
        }
    }

    @Test
    void webSocketHandshakeCommandsAndDisconnectSafetyDisengage() throws Exception {
        try (Socket sock = new Socket("127.0.0.1", server.getBoundPort())) {
            sock.setSoTimeout(3000);
            OutputStream out = sock.getOutputStream();
            InputStream in = sock.getInputStream();

            String handshake = "GET /ws HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + server.getBoundPort() + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";
            out.write(handshake.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String headers = readHttpHeaders(in);
            assertTrue(headers.contains("101 Switching Protocols"));
            assertTrue(headers.contains("Sec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo="));

            // Initial telemetry frame on connect
            JSONObject initial = new JSONObject(readWsTextFrame(in));
            assertEquals("telemetry", initial.getString("type"));

            // Ping -> Pong
            sendMaskedTextFrame(out, "{\"type\":\"ping\"}");
            JSONObject pong = readUntilType(in, "pong");
            assertEquals("pong", pong.getString("type"));

            // set_weight with require_disengaged -> load_applied ack with matching request ID
            sendMaskedTextFrame(
                    out,
                    "{\"type\":\"set_weight\",\"weight_lb\":45,\"profile\":\"chains\",\"modifier_pct\":10,\"require_disengaged\":true,\"request\":\"req-42\"}"
            );
            JSONObject ack = readUntilType(in, "load_applied");
            assertEquals("set_weight", ack.getString("command"));
            assertEquals("req-42", ack.getString("request"));

            // expect_accessory -> accessory_expectation reply with honest persisted=false
            sendMaskedTextFrame(out, "{\"type\":\"expect_accessory\",\"accessory\":\"BAR\",\"request\":\"acc-1\"}");
            JSONObject accReply = readUntilType(in, "accessory_expectation");
            assertEquals("BAR", accReply.getString("expected_accessory"));
            assertTrue(accReply.getBoolean("button_engage_held"));
            assertFalse(accReply.getBoolean("persisted"));
            assertEquals("NOT_PERSISTED", accReply.getString("code"));
            assertEquals("acc-1", accReply.getString("request"));

            // Invalid accessory on expect_accessory returns an error frame
            sendMaskedTextFrame(out, "{\"type\":\"expect_accessory\",\"accessory\":\"INVALID_BENCH\"}");
            JSONObject badAccErr = readUntilType(in, "error");
            assertEquals("expect_accessory", badAccErr.getString("command"));
            assertFalse(badAccErr.has("code"));

            // Clear expected_accessory so engagement is not held
            sendMaskedTextFrame(out, "{\"type\":\"expect_accessory\",\"accessory\":null,\"request\":\"acc-clear\"}");
            JSONObject clearReply = readUntilType(in, "accessory_expectation");
            assertTrue(clearReply.isNull("expected_accessory"));
            assertFalse(clearReply.getBoolean("button_engage_held"));

            // Invalid profile returns uncoded error frame
            sendMaskedTextFrame(out, "{\"type\":\"set_weight\",\"weight_lb\":45,\"profile\":\"turbo\",\"require_disengaged\":true}");
            JSONObject badProfErr = readUntilType(in, "error");
            assertEquals("set_weight", badProfErr.getString("command"));
            assertFalse(badProfErr.has("code"));

            // Engage weight, then verify set_weight and set_accessory return coded ENGAGED refusals
            core.enableWeight();
            core.handleMcbMessage("{\"msgtype\":4132,\"body\":{\"is_racked\":false,\"total_weight_applied_lbs\":45.0}}");

            sendMaskedTextFrame(out, "{\"type\":\"set_weight\",\"weight_lb\":50,\"profile\":\"standard\",\"require_disengaged\":true}");
            JSONObject engWeightErr = readUntilType(in, "error");
            assertEquals("set_weight", engWeightErr.getString("command"));
            assertEquals("ENGAGED", engWeightErr.getString("code"));

            sendMaskedTextFrame(out, "{\"type\":\"set_accessory\",\"accessory\":\"BAR\",\"require_disengaged\":true}");
            JSONObject engAccErr = readUntilType(in, "error");
            assertEquals("set_accessory", engAccErr.getString("command"));
            assertEquals("ENGAGED", engAccErr.getString("code"));

            // Drop the sole WebSocket client while engaged -> must trigger WS_DISCONNECT disengage
            disengageLatch = new CountDownLatch(1);
        }

        assertTrue(disengageLatch.await(3, TimeUnit.SECONDS), "Expected WS_DISCONNECT safety disengage");
        assertEquals("WS_DISCONNECT", lastDisengageReason.get());
    }

    private String rawHttpPostWithOrigin(String path, String body, String origin) throws IOException {
        try (Socket sock = new Socket("127.0.0.1", server.getBoundPort())) {
            sock.setSoTimeout(3000);
            OutputStream out = sock.getOutputStream();
            InputStream in = sock.getInputStream();
            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            String req = "POST " + path + " HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + server.getBoundPort() + "\r\n"
                    + "Origin: " + origin + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + bodyBytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.write(bodyBytes);
            out.flush();
            return readHttpHeaders(in);
        }
    }

    private HttpResult http(String method, String path, String body) throws IOException {
        URL url = new URL("http://127.0.0.1:" + server.getBoundPort() + path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(2000);
        conn.setReadTimeout(3000);
        if (body != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(bytes.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(bytes);
            }
        }
        int code = conn.getResponseCode();
        InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String respBody = stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        return new HttpResult(code, respBody);
    }

    private static String readHttpHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            baos.write(b);
            String s = baos.toString(StandardCharsets.US_ASCII);
            if (s.endsWith("\r\n\r\n")) return s;
        }
        return baos.toString(StandardCharsets.US_ASCII);
    }

    private static JSONObject readUntilType(InputStream in, String expectedType) throws Exception {
        for (int i = 0; i < 15; i++) {
            JSONObject obj = new JSONObject(readWsTextFrame(in));
            if (expectedType.equals(obj.optString("type"))) return obj;
        }
        throw new AssertionError("Did not receive WS message of type " + expectedType);
    }

    private static String readWsTextFrame(InputStream in) throws IOException {
        int b1 = in.read();
        int b2 = in.read();
        if (b1 < 0 || b2 < 0) throw new IOException("EOF reading WS frame");
        int len = b2 & 0x7F;
        if (len == 126) {
            len = ((in.read() & 0xFF) << 8) | (in.read() & 0xFF);
        }
        byte[] data = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(data, off, len - off);
            if (n < 0) throw new IOException("EOF reading WS payload");
            off += n;
        }
        return new String(data, StandardCharsets.UTF_8);
    }

    private static void sendMaskedTextFrame(OutputStream out, String text) throws IOException {
        byte[] payload = text.getBytes(StandardCharsets.UTF_8);
        byte[] mask = new byte[]{0x12, 0x34, 0x56, 0x78};
        out.write(0x81);
        if (payload.length < 126) {
            out.write(0x80 | payload.length);
        } else {
            out.write(0x80 | 126);
            out.write((payload.length >> 8) & 0xFF);
            out.write(payload.length & 0xFF);
        }
        out.write(mask);
        for (int i = 0; i < payload.length; i++) {
            out.write(payload[i] ^ mask[i & 3]);
        }
        out.flush();
    }

    private static class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }
}
