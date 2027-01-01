package com.swonal.mcbbridge;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Loopback-only ({@code 127.0.0.1}) HTTP + RFC 6455 WebSocket server for the Tonal 2 MCB Bridge.
 * Pure Java with zero Android imports so it can be exercised directly in JVM integration tests.
 */
public class LocalWsServer {
    public static final int DEFAULT_PORT = 8765;
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int MAX_HTTP_BODY_BYTES = 64 * 1024;
    private static final char[] BASE64_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private final McbBridgeCore core;
    private final int configuredPort;
    private final BridgeLogger log;

    private volatile boolean running = false;
    private volatile ServerSocket serverSocket;
    private volatile int boundPort = -1;
    private final CountDownLatch boundLatch = new CountDownLatch(1);
    private final CopyOnWriteArrayList<WsClient> clients = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService ticker;
    private volatile long lastBroadcastMs = 0L;

    public LocalWsServer(McbBridgeCore core) {
        this(core, DEFAULT_PORT, BridgeLogger.NOOP);
    }

    public LocalWsServer(McbBridgeCore core, int port, BridgeLogger log) {
        this.core = core;
        this.configuredPort = port;
        this.log = log != null ? log : BridgeLogger.NOOP;
    }

    public int clientCount() {
        return clients.size();
    }

    public int getBoundPort() {
        return boundPort;
    }

    public boolean awaitBound(long timeoutMs) throws InterruptedException {
        return boundLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && boundPort > 0;
    }

    public void start() {
        running = true;
        Thread acceptThread = new Thread(this::acceptLoop, "McbWsAccept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "McbWsTicker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleAtFixedRate(() -> {
            if (!clients.isEmpty()) {
                long now = System.nanoTime() / 1_000_000L;
                if (now - lastBroadcastMs >= 200) {
                    broadcastTelemetry(true);
                }
            }
        }, 250, 200, TimeUnit.MILLISECONDS);
    }

    public void stop() {
        running = false;
        if (ticker != null) ticker.shutdownNow();
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        for (WsClient c : clients) c.close();
        clients.clear();
        boundLatch.countDown();
    }

    public void broadcastTelemetry(boolean force) {
        if (clients.isEmpty()) return;
        long now = System.nanoTime() / 1_000_000L;
        if (!force && (now - lastBroadcastMs) < 33) return;
        lastBroadcastMs = now;
        String payload = core.buildTelemetryJson();
        for (WsClient c : clients) c.sendText(payload, true);
    }

    public void broadcastHandleEvent(String action, JSONObject body) {
        if (clients.isEmpty()) return;
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", "handle_event");
            ev.put("action", action);
            ev.put("timestamp", core.currentEpochMillis() / 1000.0);
            String payload = ev.toString();
            for (WsClient c : clients) c.sendText(payload, false);
        } catch (Throwable ignored) {}
    }

    public void broadcastSafetyEvent(String reason, String source, String message) {
        if (clients.isEmpty()) return;
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", "safety_event");
            ev.put("reason", reason);
            ev.put("source", source);
            ev.put("message", message);
            ev.put("timestamp", core.currentEpochMillis() / 1000.0);
            String payload = ev.toString();
            for (WsClient c : clients) c.sendText(payload, false);
        } catch (Throwable ignored) {}
    }

    private void acceptLoop() {
        try {
            serverSocket = new ServerSocket(configuredPort, 16, InetAddress.getByName("127.0.0.1"));
            boundPort = serverSocket.getLocalPort();
            boundLatch.countDown();
            log.info("Listening loopback-only on 127.0.0.1:" + boundPort);
            while (running) {
                Socket sock = serverSocket.accept();
                Thread clientThread = new Thread(() -> handleConnection(sock), "McbWsClient");
                clientThread.setDaemon(true);
                clientThread.start();
            }
        } catch (Throwable t) {
            boundLatch.countDown();
            if (running) log.error("ServerSocket error: " + t, t);
        }
    }

    private void handleConnection(Socket sock) {
        try {
            sock.setTcpNoDelay(true);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            String reqLine = readAsciiLine(in);
            if (reqLine == null) {
                sock.close();
                return;
            }
            String[] parts = reqLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String rawPath = parts.length > 1 ? parts[1] : "/";
            int qIdx = rawPath.indexOf('?');
            String path = qIdx >= 0 ? rawPath.substring(0, qIdx) : rawPath;

            String wsKey = null;
            String upgrade = null;
            String origin = null;
            int contentLength = 0;
            String line;
            while ((line = readAsciiLine(in)) != null && !line.isEmpty()) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = line.substring(colon + 1).trim();
                    if ("sec-websocket-key".equals(k)) wsKey = v;
                    else if ("upgrade".equals(k)) upgrade = v;
                    else if ("origin".equals(k)) origin = v;
                    else if ("content-length".equals(k)) {
                        try {
                            contentLength = Math.max(0, Integer.parseInt(v));
                        } catch (NumberFormatException ignored) {}
                    }
                }
            }

            if ("websocket".equalsIgnoreCase(upgrade) && wsKey != null && "/ws".equals(path)) {
                // Reject browser-originated cross-origin WebSocket handshakes (CSWSH defense).
                // Native swonal-kiosk (OkHttp) does not send an Origin header.
                if (origin != null && !origin.isEmpty()) {
                    byte[] errBody = "{\"detail\":\"Cross-origin WebSocket connections are not permitted\"}"
                            .getBytes(StandardCharsets.UTF_8);
                    String forbidden = "HTTP/1.1 403 Forbidden\r\n"
                            + "Content-Type: application/json\r\n"
                            + "Content-Length: " + errBody.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(forbidden.getBytes(StandardCharsets.US_ASCII));
                    out.write(errBody);
                    out.flush();
                    sock.close();
                    log.warn("Rejected browser-originated /ws upgrade (Origin=" + origin + ")");
                    return;
                }
                String accept = computeWsAccept(wsKey);
                String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                        + "Upgrade: websocket\r\n"
                        + "Connection: Upgrade\r\n"
                        + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();

                WsClient client = new WsClient(sock, out, () -> onClientClosed(null));
                clients.add(client);
                client.startWriter();
                core.updateHeartbeat();
                log.info("WS client connected (total=" + clients.size() + ")");
                client.sendText(core.buildTelemetryJson(), true);
                try {
                    readWsLoop(in, client);
                } finally {
                    clients.remove(client);
                    client.close();
                    log.info("WS client disconnected (total=" + clients.size() + ")");
                    if (clients.isEmpty() && core.isEngaged()) {
                        core.triggerAsyncSafetyDisengage(
                                "WS_DISCONNECT",
                                "All WebSocket clients disconnected while weight engaged"
                        );
                    }
                }
                return;
            }

            String reqBody = "";
            if (contentLength > 0 && contentLength <= MAX_HTTP_BODY_BYTES) {
                byte[] buf = new byte[contentLength];
                if (readFully(in, buf)) {
                    reqBody = new String(buf, StandardCharsets.UTF_8);
                }
            }

            String body;
            int code = 200;
            if ("POST".equalsIgnoreCase(method) && origin != null && !origin.isEmpty()) {
                // Reject cross-origin browser POSTs (CSRF defense); native kiosk sends no Origin.
                code = 403;
                body = "{\"detail\":\"Cross-origin HTTP control requests are not permitted\"}";
                log.warn("Rejected browser-originated HTTP POST to " + path + " (Origin=" + origin + ")");
            } else if ("/health".equals(path)) {
                body = core.buildHealthJson();
            } else if ("/debug/mcb".equals(path)) {
                body = core.buildDebugMcbJson();
            } else if ("/api/motor/disable".equals(path) && "POST".equalsIgnoreCase(method)) {
                boolean ok = core.disableWeightConfirmed("HTTP_API_DISABLE");
                code = ok ? 200 : 503;
                body = new JSONObject()
                        .put("status", ok ? "ok" : "error")
                        .put("weight_enabled", core.weightEnabled)
                        .put("state", core.motorState)
                        .toString();
            } else if ("/api/motor/clear-fault".equals(path) && "POST".equalsIgnoreCase(method)) {
                boolean ok = core.clearFault();
                code = ok ? 200 : 409;
                body = new JSONObject()
                        .put("status", ok ? "ok" : "error")
                        .put("weight_enabled", core.weightEnabled)
                        .put("state", core.motorState)
                        .toString();
            } else if ("/api/motor/maintenance".equals(path) && "POST".equalsIgnoreCase(method)) {
                Object rawLocked = null;
                try {
                    if (!reqBody.isEmpty()) {
                        rawLocked = new JSONObject(reqBody).opt("locked");
                    }
                } catch (Throwable ignored) {}
                if (!(rawLocked instanceof Boolean)) {
                    code = 400;
                    body = "{\"detail\":\"locked must be a boolean\"}";
                } else {
                    McbBridgeCore.MaintenanceLockResult res = core.setMaintenanceLock((Boolean) rawLocked);
                    code = res.ok ? 200 : 503;
                    JSONObject resp = new JSONObject()
                            .put("status", res.ok ? "ok" : "error")
                            .put("maintenance_locked", res.maintenanceLocked)
                            .put("weight_enabled", core.weightEnabled)
                            .put("state", core.motorState)
                            .put("persisted", res.persisted);
                    if (res.detail != null) resp.put("detail", res.detail);
                    body = resp.toString();
                }
            } else if ("/api/mode/custom".equals(path) && "POST".equalsIgnoreCase(method)) {
                boolean ok = core.ensureCustomMode();
                code = ok ? 200 : 503;
                body = new JSONObject()
                        .put("status", ok ? "ok" : "error")
                        .put("mode", "CUSTOM")
                        .put("weight_enabled", core.weightEnabled)
                        .put("state", core.motorState)
                        .toString();
            } else if ("/api/power/sleep".equals(path) && "POST".equalsIgnoreCase(method)) {
                if (!core.isNativeSleepAvailable()) {
                    code = 501;
                    body = new JSONObject()
                            .put("status", "error")
                            .put("detail", "Native sleep unavailable (SleepAdminReceiver device admin not active)")
                            .toString();
                } else {
                    String err = core.requestNativeSleep();
                    code = (err == null) ? 200 : 503;
                    JSONObject resp = new JSONObject()
                            .put("status", err == null ? "ok" : "error")
                            .put("weight_enabled", core.weightEnabled)
                            .put("state", core.motorState);
                    if (err != null) resp.put("detail", err);
                    body = resp.toString();
                }
            } else if ("/api/power/wake".equals(path) && "POST".equalsIgnoreCase(method)) {
                String err = core.requestNativeWake("HTTP_POWER_WAKE");
                code = (err == null) ? 200 : 503;
                JSONObject resp = new JSONObject()
                        .put("status", err == null ? "ok" : "error")
                        .put("screen_interactive", core.isScreenInteractive())
                        .put("weight_enabled", core.weightEnabled)
                        .put("state", core.motorState);
                if (err != null) resp.put("detail", err);
                body = resp.toString();
            } else if ("/api/mock/ble-event".equals(path) && "POST".equalsIgnoreCase(method)) {
                String action = "";
                try {
                    if (!reqBody.isEmpty()) {
                        action = new JSONObject(reqBody).optString("action", "");
                    }
                } catch (Throwable ignored) {}
                if ("emergency_stop".equals(action)) {
                    boolean ok = core.disableWeightConfirmed("HTTP_EMERGENCY_STOP");
                    code = ok ? 200 : 503;
                    body = new JSONObject()
                            .put("status", ok ? "ok" : "error")
                            .put("weight_enabled", core.weightEnabled)
                            .put("state", core.motorState)
                            .toString();
                } else {
                    code = 400;
                    body = "{\"detail\":\"Unsupported action on live hardware\"}";
                }
            } else {
                code = 404;
                body = "{\"detail\":\"Not found\"}";
            }

            byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 " + code + (code == 200 ? " OK" : " Error") + "\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + bodyBytes.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            out.write(bodyBytes);
            out.flush();
            sock.close();
        } catch (Throwable t) {
            try { sock.close(); } catch (IOException ignored) {}
        }
    }

    private void readWsLoop(InputStream in, WsClient client) throws IOException {
        while (running && !client.closed) {
            int b1 = in.read();
            if (b1 < 0) break;
            int b2 = in.read();
            if (b2 < 0) break;
            int opcode = b1 & 0x0F;
            boolean masked = (b2 & 0x80) != 0;
            long len = b2 & 0x7F;
            if (len == 126) {
                int h = in.read(), l = in.read();
                if (h < 0 || l < 0) break;
                len = ((h & 0xFF) << 8) | (l & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int b = in.read();
                    if (b < 0) return;
                    len = (len << 8) | (b & 0xFF);
                }
            }
            if (len > 1024 * 1024) break;
            byte[] mask = new byte[4];
            if (masked && !readFully(in, mask)) break;
            byte[] payload = new byte[(int) len];
            if (len > 0 && !readFully(in, payload)) break;
            if (masked) {
                for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
            }
            if (opcode == 0x8) break;
            else if (opcode == 0x9) client.sendFrame(0xA, payload);
            else if (opcode == 0x1) handleWsMessage(new String(payload, StandardCharsets.UTF_8), client);
        }
    }

    private void handleWsMessage(String text, WsClient client) {
        try {
            JSONObject data = new JSONObject(text);
            String type = data.optString("type", "");

            if ("ping".equals(type)) {
                core.updateHeartbeat();
                client.sendText("{\"type\":\"pong\"}");

            } else if ("disable_weight".equals(type)) {
                boolean ok = core.disableWeightConfirmed("WS_DISABLE");
                if (!ok) {
                    client.sendText(errorJson(type, "WEIGHT OFF not confirmed by board telemetry"));
                }

            } else if ("enable_weight".equals(type)) {
                String err = core.enableWeight();
                if (err != null) client.sendText(errorJson(type, err));

            } else if ("toggle_weight".equals(type)) {
                String err = core.toggleWeight();
                if (err != null) client.sendText(errorJson(type, err));

            } else if ("set_weight".equals(type)) {
                double w = data.optDouble("weight_lb", Double.NaN);
                String profile = data.optString("profile", "standard");
                int modPct = data.optInt("modifier_pct", 0);
                boolean reqDis = data.optBoolean("require_disengaged", false);
                McbBridgeCore.CommandResult res = core.setTargetWeight(w, profile, modPct, reqDis);
                if (!res.isOk()) {
                    client.sendText(errorJson(type, res.code, res.message));
                } else if (reqDis) {
                    sendLoadApplied(client, type, data);
                }

            } else if ("set_accessory".equals(type)) {
                String acc = data.optString("accessory", "");
                boolean reqDis = data.optBoolean("require_disengaged", false);
                McbBridgeCore.CommandResult res = core.setAccessory(acc, reqDis);
                if (!res.isOk()) {
                    client.sendText(errorJson(type, res.code, res.message));
                } else if (reqDis) {
                    sendLoadApplied(client, type, data);
                }

            } else if ("expect_accessory".equals(type)) {
                String rawExpected = data.isNull("accessory") ? null : data.optString("accessory", "");
                McbBridgeCore.CommandResult res = core.setExpectedAccessory(rawExpected);
                if (!res.isOk()) {
                    client.sendText(errorJson(type, res.code, res.message));
                } else {
                    JSONObject reply = new JSONObject();
                    reply.put("type", "accessory_expectation");
                    reply.put("accessory", core.activeAccessory);
                    reply.put("expected_accessory", core.expectedAccessory == null ? JSONObject.NULL : core.expectedAccessory);
                    reply.put("button_engage_held", core.isButtonEngageHeld());
                    reply.put("persisted", false);
                    reply.put("code", "NOT_PERSISTED");
                    reply.put("message", "Declared, but not saved: a daemon restart will not keep it");
                    String reqId = data.isNull("request") ? null : data.optString("request", null);
                    reply.put("request", (reqId != null && !reqId.isEmpty() && reqId.length() <= 64) ? reqId : JSONObject.NULL);
                    client.sendText(reply.toString());
                }

            } else if ("hold_button_engage".equals(type)) {
                Object held = data.opt("held");
                if (held instanceof Boolean) {
                    core.stepLoadHold = (Boolean) held;
                } else {
                    client.sendText(errorJson(type, "held must be a boolean"));
                }

            } else if ("off_tonal_step".equals(type)) {
                Object held = data.opt("held");
                if (held instanceof Boolean) {
                    core.offTonalStepHeld = (Boolean) held;
                } else {
                    client.sendText(errorJson(type, "held must be a boolean"));
                }

            } else if ("reset_reps".equals(type)) {
                core.repCount = 0;
            }
        } catch (Throwable t) {
            log.warn("WS message error: " + t.getMessage());
        }
    }

    private static void sendLoadApplied(WsClient client, String command, JSONObject reqData) {
        try {
            JSONObject ack = new JSONObject();
            ack.put("type", "load_applied");
            ack.put("command", command);
            String reqId = reqData.isNull("request") ? null : reqData.optString("request", null);
            ack.put("request", (reqId != null && !reqId.isEmpty() && reqId.length() <= 64) ? reqId : JSONObject.NULL);
            client.sendText(ack.toString());
        } catch (Throwable ignored) {}
    }

    private static String errorJson(String command, String message) {
        return errorJson(command, null, message);
    }

    private static String errorJson(String command, String code, String message) {
        try {
            JSONObject err = new JSONObject()
                    .put("type", "error")
                    .put("command", command)
                    .put("message", message);
            if (code != null && !code.isEmpty()) {
                err.put("code", code);
            }
            return err.toString();
        } catch (Throwable t) {
            return "{\"type\":\"error\",\"message\":\"Command failed\"}";
        }
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
            if (baos.size() > 8192) throw new IOException("Header line too long");
        }
        if (b == -1 && baos.size() == 0) return null;
        return new String(baos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) return false;
            off += n;
        }
        return true;
    }

    static String computeWsAccept(String key) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] hash = md.digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
        return base64Encode(hash);
    }

    /** Pure-Java RFC 4648 Base64 encoder (API 23+ & JVM compatible without android.util.Base64). */
    static String base64Encode(byte[] input) {
        StringBuilder sb = new StringBuilder(((input.length + 2) / 3) * 4);
        for (int i = 0; i < input.length; i += 3) {
            int b0 = input[i] & 0xFF;
            int b1 = (i + 1 < input.length) ? (input[i + 1] & 0xFF) : 0;
            int b2 = (i + 2 < input.length) ? (input[i + 2] & 0xFF) : 0;
            int triple = (b0 << 16) | (b1 << 8) | b2;
            sb.append(BASE64_ALPHABET[(triple >>> 18) & 0x3F]);
            sb.append(BASE64_ALPHABET[(triple >>> 12) & 0x3F]);
            sb.append((i + 1 < input.length) ? BASE64_ALPHABET[(triple >>> 6) & 0x3F] : '=');
            sb.append((i + 2 < input.length) ? BASE64_ALPHABET[triple & 0x3F] : '=');
        }
        return sb.toString();
    }

    private void onClientClosed(WsClient ignored) {
        // Closing sock unblocks readWsLoop(), whose finally block removes the client and
        // triggers WS_DISCONNECT if it was the last client while weight is engaged.
    }

    private static class QueuedFrame {
        final int opcode;
        final byte[] data;
        final boolean droppable;

        QueuedFrame(int opcode, byte[] data, boolean droppable) {
            this.opcode = opcode;
            this.data = data;
            this.droppable = droppable;
        }
    }

    /**
     * Non-blocking WebSocket client backed by a bounded queue and dedicated writer thread so a
     * stalled peer can never block Binder telemetry callbacks or {@code cmdLock}.
     */
    private static class WsClient {
        private static final int MAX_OUTBOUND_QUEUE = 32;

        private final Socket sock;
        private final OutputStream out;
        private final Runnable onStalledClose;
        private final ArrayBlockingQueue<QueuedFrame> outQueue = new ArrayBlockingQueue<>(MAX_OUTBOUND_QUEUE);
        private volatile Thread writerThread;
        volatile boolean closed = false;

        WsClient(Socket sock, OutputStream out, Runnable onStalledClose) {
            this.sock = sock;
            this.out = out;
            this.onStalledClose = onStalledClose;
        }

        void startWriter() {
            Thread t = new Thread(this::writeLoop, "McbWsWriter");
            t.setDaemon(true);
            writerThread = t;
            t.start();
        }

        void sendText(String msg) {
            sendText(msg, false);
        }

        void sendText(String msg, boolean droppable) {
            sendFrame(0x1, msg.getBytes(StandardCharsets.UTF_8), droppable);
        }

        void sendFrame(int opcode, byte[] data) {
            sendFrame(opcode, data, false);
        }

        void sendFrame(int opcode, byte[] data, boolean droppable) {
            if (closed) return;
            QueuedFrame frame = new QueuedFrame(opcode, data, droppable);
            if (outQueue.offer(frame)) return;
            if (droppable) {
                // Telemetry frame under backpressure: remove the exact checked telemetry frame by
                // identity so a concurrent writer pop can never cause a safety/control frame to be dropped.
                QueuedFrame head = outQueue.peek();
                if (head != null && head.droppable && outQueue.remove(head)) {
                    outQueue.offer(frame);
                }
                return;
            }
            // Control / safety / pong frame cannot be enqueued -> client is stalled; disconnect it.
            close();
            if (onStalledClose != null) onStalledClose.run();
        }

        private void writeLoop() {
            try {
                while (!closed) {
                    QueuedFrame frame = outQueue.take();
                    writeFrameBlocking(frame.opcode, frame.data);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                close();
            }
        }

        private void writeFrameBlocking(int opcode, byte[] data) throws IOException {
            out.write(0x80 | (opcode & 0x0F));
            int len = data.length;
            if (len < 126) {
                out.write(len);
            } else if (len <= 65535) {
                out.write(126);
                out.write((len >> 8) & 0xFF);
                out.write(len & 0xFF);
            } else {
                out.write(127);
                for (int i = 7; i >= 0; i--) {
                    out.write((int) ((len >>> (8 * i)) & 0xFF));
                }
            }
            out.write(data);
            out.flush();
        }

        void close() {
            if (closed) return;
            closed = true;
            outQueue.clear();
            Thread wt = writerThread;
            if (wt != null) wt.interrupt();
            try { sock.close(); } catch (IOException ignored) {}
        }
    }
}
