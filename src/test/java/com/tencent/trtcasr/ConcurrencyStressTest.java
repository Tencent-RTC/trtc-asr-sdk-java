package com.tencent.trtcasr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.trtcasr.asr.SpeechRecognitionListener;
import com.tencent.trtcasr.asr.SpeechRecognitionResponse;
import com.tencent.trtcasr.common.ASRException;
import com.tencent.trtcasr.common.Credential;
import com.tencent.trtcasr.v3.FlashRecognizer;
import com.tencent.trtcasr.v3.SentenceRecognizer;
import com.tencent.trtcasr.v3.SpeechRecognizer;
import com.tencent.trtcasr.v3.Wire;

/**
 * High-concurrency stress tests covering shared OkHttp transport, >512
 * simultaneous WebSocket streams (regression for OkHttp Dispatcher defaults),
 * shared singleton HTTP recognizers, and zero callback-thread leakage.
 */
class ConcurrencyStressTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * Multi-connection RFC 6455 mock server accepting concurrent WebSocket
     * clients for high-concurrency stress testing.
     */
    private static final class MultiClientWsServer implements AutoCloseable {
        private final ServerSocket serverSocket;
        private final ExecutorService workers;
        private final Thread acceptThread;
        private volatile boolean closed;

        MultiClientWsServer() throws IOException {
            this.serverSocket = new ServerSocket(0, 1024, InetAddress.getLoopbackAddress());
            this.workers = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "multi-ws-server");
                t.setDaemon(true);
                return t;
            });
            this.acceptThread = new Thread(this::acceptLoop, "multi-ws-accept");
            this.acceptThread.setDaemon(true);
            this.acceptThread.start();
        }

        String url() {
            return "ws://127.0.0.1:" + serverSocket.getLocalPort();
        }

        private void acceptLoop() {
            while (!closed) {
                try {
                    final Socket sock = serverSocket.accept();
                    workers.execute(() -> serve(sock));
                } catch (IOException e) {
                    if (closed) {
                        return;
                    }
                }
            }
        }

        private void serve(Socket socket) {
            try (Socket s = socket) {
                InputStream in = s.getInputStream();
                OutputStream out = s.getOutputStream();
                handshake(in, out);

                // 1) Read v3 start frame and extract voice_id.
                Frame start = readFrame(in, out);
                if (start == null) {
                    return;
                }
                JsonNode root = MAPPER.readTree(start.text());
                String voiceId = root.path("params").path("voice_id").asText("v");
                writeText(out, "{\"code\":0,\"message\":\"success\",\"voice_id\":\"" + voiceId + "\"}");

                // 2) Read binary audio frames until {"type":"end"}.
                Frame f;
                while ((f = readFrame(in, out)) != null) {
                    if (f.opcode == 0x1 && f.text().contains("\"end\"")) {
                        writeText(out, "{\"code\":0,\"message\":\"success\",\"voice_id\":\""
                                + voiceId + "\",\"final\":1,\"result\":{\"slice_type\":2,"
                                + "\"index\":0,\"voice_text_str\":\"ok-" + voiceId + "\"}}");
                        while (readFrame(in, out) != null) {
                            // wait for client disconnect
                        }
                        return;
                    }
                }
            } catch (Exception ignored) {
            }
        }

        private static void handshake(InputStream in, OutputStream out) throws Exception {
            StringBuilder head = new StringBuilder();
            int p3 = -1, p2 = -1, p1 = -1;
            while (true) {
                int c = in.read();
                if (c < 0) {
                    throw new EOFException("handshake EOF");
                }
                head.append((char) c);
                if (p3 == '\r' && p2 == '\n' && p1 == '\r' && c == '\n') {
                    break;
                }
                p3 = p2;
                p2 = p1;
                p1 = c;
            }
            String key = null;
            for (String line : head.toString().split("\r\n")) {
                int idx = line.indexOf(':');
                if (idx > 0 && line.substring(0, idx).trim().equalsIgnoreCase("Sec-WebSocket-Key")) {
                    key = line.substring(idx + 1).trim();
                }
            }
            String accept = Base64.getEncoder().encodeToString(MessageDigest
                    .getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
                            .getBytes(StandardCharsets.UTF_8)));
            String resp = "HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n";
            out.write(resp.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private static final class Frame {
            final int opcode;
            final byte[] payload;

            Frame(int opcode, byte[] payload) {
                this.opcode = opcode;
                this.payload = payload;
            }

            String text() {
                return new String(payload, StandardCharsets.UTF_8);
            }
        }

        private static Frame readFrame(InputStream in, OutputStream out) throws IOException {
            int b0 = in.read();
            if (b0 < 0) return null;
            int b1 = in.read();
            if (b1 < 0) return null;
            int opcode = b0 & 0x0F;
            boolean masked = (b1 & 0x80) != 0;
            long len = b1 & 0x7F;
            if (len == 126) {
                len = readN(in, 2);
            } else if (len == 127) {
                len = readN(in, 8);
            }
            byte[] mask = masked ? readBytes(in, 4) : null;
            byte[] payload = readBytes(in, (int) len);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] ^= mask[i % 4];
                }
            }
            if (opcode == 0x9) {
                writeFrame(out, 0xA, payload);
                return readFrame(in, out);
            }
            if (opcode == 0x8) {
                return null;
            }
            return new Frame(opcode, payload);
        }

        private static long readN(InputStream in, int n) throws IOException {
            long v = 0;
            for (int i = 0; i < n; i++) {
                int b = in.read();
                if (b < 0) throw new EOFException();
                v = (v << 8) | b;
            }
            return v;
        }

        private static byte[] readBytes(InputStream in, int n) throws IOException {
            byte[] buf = new byte[n];
            int off = 0;
            while (off < n) {
                int r = in.read(buf, off, n - off);
                if (r < 0) throw new EOFException();
                off += r;
            }
            return buf;
        }

        private static void writeText(OutputStream out, String text) throws IOException {
            writeFrame(out, 0x1, text.getBytes(StandardCharsets.UTF_8));
        }

        private static void writeFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(0x80 | opcode);
            int len = payload.length;
            if (len < 126) {
                frame.write(len);
            } else if (len <= 0xFFFF) {
                frame.write(126);
                frame.write((len >> 8) & 0xFF);
                frame.write(len & 0xFF);
            } else {
                frame.write(127);
                for (int i = 7; i >= 0; i--) {
                    frame.write((int) ((len >> (8 * i)) & 0xFF));
                }
            }
            frame.write(payload);
            synchronized (out) {
                out.write(frame.toByteArray());
                out.flush();
            }
        }

        @Override
        public void close() {
            closed = true;
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            workers.shutdownNow();
        }
    }

    private static int countCallbackThreads() {
        int count = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            String name = t.getName();
            if (name != null && (name.startsWith("trtc-asr-v3-callback")
                    || name.startsWith("trtc-asr-callback"))) {
                count++;
            }
        }
        return count;
    }

    /**
     * Opens 600 simultaneous WebSocket streams against the same host (exceeding
     * OkHttp's previous 512 per-host dispatcher cap), holds all 600 open at the
     * same time, writes audio, stops cleanly, and asserts zero errors and zero
     * leaked SDK callback threads.
     */
    @Test
    void over512SimultaneousWebSocketStreamsSucceedWithoutThrottlingOrThreadLeak() throws Exception {
        final int streams = 600;
        final Credential sharedCred = Wire.newCredential(1400000000L, "test-secret");
        final CountDownLatch allStarted = new CountDownLatch(streams);
        final CountDownLatch releaseStop = new CountDownLatch(1);
        final AtomicInteger completed = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();

        ExecutorService pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "ws-stress-client");
            t.setDaemon(true);
            return t;
        });
        try (MultiClientWsServer server = new MultiClientWsServer()) {
            List<Future<?>> futures = new ArrayList<>(streams);
            for (int i = 0; i < streams; i++) {
                final String vid = "conc-" + i;
                futures.add(pool.submit(() -> {
                    final String[] endText = {""};
                    SpeechRecognitionListener l = new SpeechRecognitionListener() {
                        @Override
                        public void onSentenceEnd(SpeechRecognitionResponse r) {
                            endText[0] = r.getResult().getVoiceTextStr();
                        }

                        @Override
                        public void onRecognitionComplete(SpeechRecognitionResponse r) {
                            completed.incrementAndGet();
                        }

                        @Override
                        public void onFail(SpeechRecognitionResponse r, ASRException e) {
                            failed.incrementAndGet();
                        }
                    };
                    SpeechRecognizer r = new SpeechRecognizer(sharedCred, "bigmodel", l);
                    r.setEndpoint(server.url());
                    r.setVoiceId(vid);
                    r.setStopTimeout(Duration.ofSeconds(5));
                    try {
                        r.start();
                        allStarted.countDown();
                        // Keep all 600 connections open simultaneously before stopping.
                        if (!releaseStop.await(15, TimeUnit.SECONDS)) {
                            failed.incrementAndGet();
                            return;
                        }
                        r.write(new byte[]{1, 2, 3, 4});
                        r.stop();
                        if (!("ok-" + vid).equals(endText[0])) {
                            failed.incrementAndGet();
                        }
                    } catch (Exception e) {
                        allStarted.countDown();
                        failed.incrementAndGet();
                    }
                }));
            }

            // Wait for all 600 connections to be established concurrently.
            assertTrue(allStarted.await(15, TimeUnit.SECONDS),
                    "all 600 streams must connect concurrently; remaining=" + allStarted.getCount());
            releaseStop.countDown();
            for (Future<?> f : futures) {
                f.get(20, TimeUnit.SECONDS);
            }
            assertEquals(0, failed.get(), "concurrent WebSocket failures");
            assertEquals(streams, completed.get(), "all 600 streams must complete");

            // Allow single-thread callback executors to terminate.
            long deadline = System.currentTimeMillis() + 3000;
            while (countCallbackThreads() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(0, countCallbackThreads(), "callback threads must not leak");
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Shares one Credential, one FlashRecognizer, and one SentenceRecognizer
     * across 64 concurrent threads to verify thread safety and zero response
     * cross-talk.
     */
    @Test
    void sharedHttpRecognizersAreThreadSafeUnder64WayConcurrency() throws Exception {
        final Credential sharedCred = Wire.newCredential(1400000000L, "test-secret");
        final int threads = 64;
        final int rounds = 4;

        try (MockHttpServer server = new MockHttpServer(req -> {
            try {
                JsonNode root = MAPPER.readTree(req.body);
                String lang = root.path("params").path("language").asText("");
                if ("/v3/flash_transcribe".equals(req.path)) {
                    String reqId = req.queryParam("request_id");
                    return MockHttpServer.MockResponse.json(
                            "{\"code\":0,\"request_id\":\"" + reqId + "\",\"audio_duration\":100,"
                                    + "\"flash_result\":[{\"channel_id\":0,\"text\":\"flash-" + lang
                                    + "\",\"sentence_list\":[{\"text\":\"flash-" + lang
                                    + "\",\"start_time\":0,\"end_time\":100}]}]}");
                }
                String reqId = root.path("auth").path("request_id").asText("");
                return MockHttpServer.MockResponse.json(
                        "{\"code\":0,\"request_id\":\"" + reqId + "\",\"audio_duration\":100,"
                                + "\"result\":\"sent-" + lang + "\"}");
            } catch (Exception e) {
                return new MockHttpServer.MockResponse(500, "{\"code\":5000,\"message\":\"" + e + "\"}");
            }
        })) {
            final FlashRecognizer flash = new FlashRecognizer(sharedCred);
            flash.setEndpoint(server.url());
            flash.setTimeout(Duration.ofSeconds(5));

            final SentenceRecognizer sentence = new SentenceRecognizer(sharedCred);
            sentence.setEndpoint(server.url());
            sentence.setTimeout(Duration.ofSeconds(5));

            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                List<Future<?>> futures = new ArrayList<>(threads);
                for (int i = 0; i < threads; i++) {
                    final int workerId = i;
                    futures.add(pool.submit(() -> {
                        for (int r = 0; r < rounds; r++) {
                            String tag = "w" + workerId + "r" + r;
                            try {
                                FlashRecognizer.FlashTranscribeRequest freq =
                                        new FlashRecognizer.FlashTranscribeRequest();
                                freq.engineModelType = "bigmodel";
                                freq.voiceFormat = "wav";
                                freq.data = new byte[]{1, 2, 3, (byte) workerId};
                                freq.language = tag;
                                FlashRecognizer.FlashTranscribeResponse fresp = flash.recognize(freq);
                                assertEquals("flash-" + tag, fresp.flashResult.get(0).text);

                                com.tencent.trtcasr.v3.TranscribeRequest sreq =
                                        new com.tencent.trtcasr.v3.TranscribeRequest();
                                sreq.engineModelType = "bigmodel";
                                sreq.voiceFormat = "pcm";
                                sreq.language = tag;
                                com.tencent.trtcasr.v3.TranscribeResponse sresp =
                                        sentence.recognizeDataWithOptions(new byte[]{4, 5, 6}, sreq);
                                assertEquals("sent-" + tag, sresp.result);
                            } catch (Exception e) {
                                throw new AssertionError("worker " + tag + " failed", e);
                            }
                        }
                    }));
                }
                for (Future<?> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
