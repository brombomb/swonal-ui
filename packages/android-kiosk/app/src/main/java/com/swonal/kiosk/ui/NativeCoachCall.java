package com.swonal.kiosk.ui;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.util.Base64;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;


final class NativeCoachCall {
    private static final int RATE = 24000;
    private static final int FRAME_BYTES = 960;

    private final String token;
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile ServerSocket listener;
    private volatile Socket socket;
    private final Object playerLock = new Object();
    private final ArrayBlockingQueue<AudioChunk> queue = new ArrayBlockingQueue<>(128);
    private volatile boolean muted;
    private volatile long micResumeAtMs;
    private volatile boolean lifting;
    private volatile boolean discardReply;
    void setLifting(boolean value) {
        if (lifting == value) return;
        synchronized (playerLock) {
            lifting = value;
            if (!value) return;
            generation++;
            discardReply = true;
            queue.clear();
            if (player != null) {
                player.pause();
                player.flush();
                player.play();
            }
            item = "";
            submittedFrames = totalFrames = chunkStartFrame = 0;
        }
    }
    private volatile int generation;
    private OutputStream output;
    private AudioTrack player;
    private String item = "";
    private String suppressed = "";
    private int contentIndex;
    private long submittedFrames;

    NativeCoachCall(String token, Listener listener) { this.token = token; this.events = listener; }
    interface Listener { void status(String message); void ended(String message); }
    private final Listener events;
    private final java.util.concurrent.atomic.AtomicReference<JSONObject> pendingSet = new java.util.concurrent.atomic.AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicReference<JSONObject> pendingState = new java.util.concurrent.atomic.AtomicReference<>();
    private boolean relaySupportsState;
    void workoutState(JSONObject state) { pendingState.set(state); }
    void completedSet(JSONObject context) { pendingSet.set(context); }
    void setMuted(boolean value) { muted = value; }
    private String proof(String role, String nonce) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(token.getBytes(StandardCharsets.US_ASCII), "HmacSHA256"));
        return Base64.encodeToString(mac.doFinal((role + ":" + nonce).getBytes(StandardCharsets.US_ASCII)), Base64.NO_WRAP);
    }

    void run() {
        String result = "Connection lost. Start a new call when ready.";
        try {
            listener = new ServerSocket();
            if (closed.get()) { listener.close(); return; }
            listener.bind(new InetSocketAddress("127.0.0.1", 18373));
            listener.setSoTimeout(30000);
            socket = listener.accept();
            listener.close();
            if (closed.get()) {
                socket.close();
                return;
            }
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(15000);
            output = socket.getOutputStream();
            byte[] random = new byte[24];
            new java.security.SecureRandom().nextBytes(random);
            String nonce = Base64.encodeToString(random, Base64.NO_WRAP);
            send(new JSONObject().put("type", "challenge").put("nonce", nonce));
            BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            String reply = input.readLine();
            if (reply == null || !java.security.MessageDigest.isEqual(proof("relay", nonce).getBytes(StandardCharsets.US_ASCII),
                    new JSONObject(reply).optString("proof").getBytes(StandardCharsets.US_ASCII))) {
                result = "Pairing failed. Check the relay and code.";
                return;
            }
            send(new JSONObject().put("type", "paired").put("proof", proof("trainer", nonce)));
            String hello = input.readLine();
            if (hello == null) throw new IllegalStateException("Garage relay closed the connection.");
            JSONObject first = new JSONObject(hello);
            if (!first.optString("type").equals("ready")) {
                result = first.optString("message", "Garage relay declined the call.");
                return;
            }
            relaySupportsState = first.optBoolean("workoutState");
            socket.setSoTimeout(0);
            startPlayback();
            new Thread(this::capture, "voice-test-mic").start();
            show(first.optBoolean("mock") ? "Listening Â· local audio loopback" : "Listening Â· live coach");
            for (String line; !closed.get() && (line = input.readLine()) != null;) {
                JSONObject event = new JSONObject(line);
                switch (event.optString("type")) {
                    case "set_received":
                        show("Set " + event.optInt("number") + " received");
                        break;
                    case "audio":
                        enqueue(event);
                        break;
                    case "interrupt":
                        interrupt(event.optString("item"));
                        show("Listening");
                        break;
                    case "speaking":
                        discardReply = lifting;
                        show("Speaking");
                        break;
                    case "listening":
                        show("Listening");
                        break;
                    case "error":
                        result = event.optString("message", result);
                        return;
                    default:
                        break;
                }
            }
        } catch (Exception ex) {
            if (!closed.get()) result = "Voice test failed: " + ex.getClass().getSimpleName();
        } finally {
            close();
            final String message = result;
            events.ended(message);
        }
    }

    private synchronized void send(JSONObject event) throws Exception {
        if (closed.get()) return;
        output.write((event.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        output.flush();
    }

    private void startPlayback() {
        synchronized (playerLock) {
            if (closed.get()) return;
            int minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IllegalStateException("PCM playback is unavailable");
            player = new AudioTrack(AudioManager.STREAM_MUSIC, RATE, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, FRAME_BYTES * 4), AudioTrack.MODE_STREAM);
            if (player.getState() != AudioTrack.STATE_INITIALIZED) throw new IllegalStateException("PCM playback could not start");
            player.play();
        }
        new Thread(this::play, "voice-test-speaker").start();
    }

    private void capture() {
        AudioRecord mic = null;
        AcousticEchoCanceler echo = null;
        try {
            int minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IllegalStateException("PCM capture is unavailable");
            mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum, FRAME_BYTES * 4));
            if (mic.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("PCM capture could not start");
            if (AcousticEchoCanceler.isAvailable()) {
                echo = AcousticEchoCanceler.create(mic.getAudioSessionId());
                if (echo != null) echo.setEnabled(true);
            }
            byte[] frame = new byte[FRAME_BYTES];
            while (!closed.get()) {
                JSONObject state = pendingState.getAndSet(null);
                if (state != null && relaySupportsState) send(state);
                JSONObject context = pendingSet.getAndSet(null);
                if (context != null) send(context);
                if (muted || lifting) {
                    if (mic.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) mic.stop();
                    Thread.sleep(25);
                    continue;
                }
                if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) mic.startRecording();
                int count = mic.read(frame, 0, frame.length);
                if (count < 0) throw new IllegalStateException("Microphone read failed");
                if (count > 0 && !muted && !lifting && !closed.get() && android.os.SystemClock.elapsedRealtime() >= micResumeAtMs) {
                    send(new JSONObject().put("type", "audio")
                        .put("pcm", Base64.encodeToString(frame, 0, count, Base64.NO_WRAP)));
                }
            }
        } catch (Exception ex) {
            if (!closed.get()) { close(); events.ended("Native mic capture failed."); }
        } finally {
            if (echo != null) echo.release();
            if (mic != null) {
                if (mic.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) mic.stop();
                mic.release();
            }
        }
    }

    private void enqueue(JSONObject event) {
        String id = event.optString("item");
        if (lifting || discardReply || id.equals(suppressed)) return;
        byte[] pcm = Base64.decode(event.optString("pcm"), Base64.DEFAULT);
        if (!queue.offer(new AudioChunk(generation, id, event.optInt("index"), pcm))) {
            throw new IllegalStateException("Playback queue is full");
        }
    }

    private void play() {
        try {
            while (!closed.get()) {
                AudioChunk chunk = queue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (chunk == null) continue;
                for (int offset = 0; offset < chunk.pcm.length && !closed.get();) {
                    synchronized (playerLock) {
                        if (lifting || chunk.generation != generation || player == null) break;
                        if (!item.equals(chunk.item)) {
                            item = chunk.item;
                            contentIndex = chunk.index;
                            submittedFrames = 0;
                            chunkStartFrame = playbackHead() + queuedFrames();
                        }
                        int count = player.write(chunk.pcm, offset, chunk.pcm.length - offset, AudioTrack.WRITE_NON_BLOCKING);
                        if (count < 0) throw new IllegalStateException("Speaker write failed");
                        offset += count;
                        totalFrames += count / 2;
                        if (count > 0) micResumeAtMs = android.os.SystemClock.elapsedRealtime()
                            + queuedFrames() * 1000 / RATE + 650;
                        submittedFrames += count / 2;
                    }
                    if (offset < chunk.pcm.length) Thread.sleep(5);
                }
            }
        } catch (Exception ex) {
            if (!closed.get()) { close(); events.ended("Native speaker playback failed."); }
        }
    }

    private long totalFrames;
    private long chunkStartFrame;
    private long playbackHead() { return player.getPlaybackHeadPosition() & 0xffffffffL; }
    private long queuedFrames() { return Math.max(0, totalFrames - playbackHead()); }

    private void interrupt(String responseItem) throws Exception {
        String interrupted;
        long heard;
        int index;
        synchronized (playerLock) {
            generation++;
            queue.clear();
            interrupted = responseItem.isEmpty() ? item : responseItem;
            boolean playingInterruptedItem = interrupted.equals(item) && player != null;
            index = playingInterruptedItem ? contentIndex : 0;
            heard = playingInterruptedItem
                ? Math.min(submittedFrames, Math.max(0, playbackHead() - chunkStartFrame)) : 0;
            if (player != null) {
                player.pause();
                player.flush();
                player.play();
            }
            suppressed = interrupted;
            item = "";
            totalFrames = submittedFrames = chunkStartFrame = 0;
        }
        if (!interrupted.isEmpty()) send(new JSONObject().put("type", "truncate")
            .put("item", interrupted).put("index", index).put("heardMs", heard * 1000 / RATE));
    }

    private void show(String message) {
        events.status(message);
    }

    void close() {
        if (!closed.compareAndSet(false, true)) return;
        try { if (listener != null) listener.close(); } catch (java.io.IOException ignored) {}
        try { if (socket != null) socket.close(); } catch (java.io.IOException ignored) {}
        synchronized (playerLock) {
            queue.clear();
            if (player != null) {
                if (player.getState() == AudioTrack.STATE_INITIALIZED) player.stop();
                player.release();
                player = null;
            }
        }
    }
    private static final class AudioChunk {
        final int generation;
        final String item;
        final int index;
        final byte[] pcm;
        AudioChunk(int generation, String item, int index, byte[] pcm) {
            this.generation = generation;
            this.item = item;
            this.index = index;
            this.pcm = pcm;
        }
    }
}
