package com.tencent.trtcasr;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.DataInputStream;
import java.io.InputStream;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.tencent.trtcasr.asr.SpeechRecognitionListener;
import com.tencent.trtcasr.asr.SpeechRecognitionResponse;
import com.tencent.trtcasr.common.ASRException;
import com.tencent.trtcasr.common.Credential;
import com.tencent.trtcasr.common.ErrorCodes;
import com.tencent.trtcasr.common.HttpTransport;
import com.tencent.trtcasr.v3.FileRecognizer;
import com.tencent.trtcasr.v3.FlashRecognizer;
import com.tencent.trtcasr.v3.SentenceRecognizer;
import com.tencent.trtcasr.v3.SpeechRecognizer;
import com.tencent.trtcasr.v3.Wire;

/**
 * Transport-level boundary and Java 8 compatibility regression tests.
 */
class HttpTransportAndCompatTest {

    private static Credential v3Credential() {
        return Wire.newCredential(1400000000L, "test-secret");
    }

    @Test
    void compiledBytecodeTargetsJava8() throws Exception {
        Class<?>[] classes = new Class<?>[] {
                HttpTransport.class,
                SpeechRecognizer.class,
                SentenceRecognizer.class,
                FileRecognizer.class,
                FlashRecognizer.class,
                com.tencent.trtcasr.asr.SpeechRecognizer.class,
                com.tencent.trtcasr.asr.SentenceRecognizer.class,
                com.tencent.trtcasr.asr.FileRecognizer.class,
        };
        for (Class<?> cls : classes) {
            String resource = "/" + cls.getName().replace('.', '/') + ".class";
            try (InputStream in = cls.getResourceAsStream(resource)) {
                assertNotNull(in, "missing class resource: " + resource);
                DataInputStream dis = new DataInputStream(in);
                int magic = dis.readInt();
                assertEquals(0xCAFEBABE, magic, cls.getName());
                dis.readUnsignedShort(); // minor
                int major = dis.readUnsignedShort();
                // Class file major version 52 == Java 8.
                assertEquals(52, major,
                        cls.getName() + " must target Java 8 bytecode (major 52), got " + major);
            }
        }
    }

    @Test
    void sanitizeErrorMessageRedactsSensitiveQueryParams() {
        String raw = "failed to connect https://asr.cloud-rtc.com/v3/flash_transcribe?"
                + "sdkappid=1400000000&usersig=SECRET_SIG_123&signature=OLD_SIG_456&voice_format=wav";
        String sanitized = HttpTransport.sanitizeErrorMessage(raw);
        assertFalse(sanitized.contains("SECRET_SIG_123"), sanitized);
        assertFalse(sanitized.contains("OLD_SIG_456"), sanitized);
        assertTrue(sanitized.contains("usersig=***"), sanitized);
        assertTrue(sanitized.contains("signature=***"), sanitized);
        assertTrue(sanitized.contains("voice_format=wav"), sanitized);
    }

    @Test
    void v3FragmentedTextFramesAreReassembled() throws Exception {
        final CountDownLatch complete = new CountDownLatch(1);
        final AtomicReference<String> endText = new AtomicReference<>("");
        final AtomicReference<ASRException> failure = new AtomicReference<>();

        SpeechRecognitionListener listener = new SpeechRecognitionListener() {
            @Override
            public void onSentenceEnd(SpeechRecognitionResponse r) {
                endText.set(r.getResult().getVoiceTextStr());
            }

            @Override
            public void onRecognitionComplete(SpeechRecognitionResponse r) {
                complete.countDown();
            }

            @Override
            public void onFail(SpeechRecognitionResponse r, ASRException e) {
                failure.set(e);
            }
        };

        try (MiniWebSocketServer server = new MiniWebSocketServer(ws -> {
            ws.read(); // start frame
            ws.sendText("{\"code\":0,\"message\":\"success\",\"voice_id\":\"v1\"}");
            MiniWebSocketServer.Frame f;
            while ((f = ws.read()) != null) {
                if (f.isText() && f.text().contains("\"end\"")) {
                    break;
                }
            }
            ws.sendFragmentedText(
                    "{\"code\":0,\"message\":\"success\",",
                    "\"voice_id\":\"v1\",\"final\":1,",
                    "\"result\":{\"slice_type\":2,\"index\":0,\"voice_text_str\":\"分片重组成功\"}}");
            while (ws.read() != null) {
            }
        })) {
            SpeechRecognizer r = new SpeechRecognizer(v3Credential(), "bigmodel", listener);
            r.setEndpoint(server.url());
            r.start();
            r.write(new byte[320]);
            r.stop();

            assertTrue(complete.await(3, TimeUnit.SECONDS), "fragmented final must complete");
            assertEquals("分片重组成功", endText.get());
            assertNull(failure.get());
            assertNull(server.handlerError());
        }
    }

    @Test
    void v3ImmediateFinalAndCloseAfterAckPreservesOrderAndTerminalDelivery() throws Exception {
        final List<String> events = new CopyOnWriteArrayList<>();
        final CountDownLatch complete = new CountDownLatch(1);

        SpeechRecognitionListener listener = new SpeechRecognitionListener() {
            @Override
            public void onRecognitionStart(SpeechRecognitionResponse r) {
                events.add("start");
            }

            @Override
            public void onSentenceEnd(SpeechRecognitionResponse r) {
                events.add("end:" + r.getResult().getVoiceTextStr());
            }

            @Override
            public void onRecognitionComplete(SpeechRecognitionResponse r) {
                events.add("complete");
                complete.countDown();
            }

            @Override
            public void onFail(SpeechRecognitionResponse r, ASRException e) {
                events.add("fail:" + e.getCode());
            }
        };

        try (MiniWebSocketServer server = new MiniWebSocketServer(ws -> {
            ws.read(); // start frame
            ws.sendText("{\"code\":0,\"message\":\"success\",\"voice_id\":\"v1\"}");
            ws.sendText("{\"code\":0,\"message\":\"success\",\"voice_id\":\"v1\",\"final\":1,"
                    + "\"result\":{\"slice_type\":2,\"index\":0,\"voice_text_str\":\"立刻结束\"}}");
            ws.sendClose();
        })) {
            SpeechRecognizer r = new SpeechRecognizer(v3Credential(), "bigmodel", listener);
            r.setEndpoint(server.url());
            r.start();

            assertTrue(complete.await(3, TimeUnit.SECONDS),
                    "immediate final followed by close must still complete, events=" + events);
            assertEquals(3, events.size(), "events=" + events);
            assertEquals("start", events.get(0));
            assertEquals("end:立刻结束", events.get(1));
            assertEquals("complete", events.get(2));
            assertNull(server.handlerError());
        }
    }

    @Test
    void v3PrematureCloseDuringStopReportsFailure() throws Exception {
        final CountDownLatch failLatch = new CountDownLatch(1);
        final AtomicReference<ASRException> failure = new AtomicReference<>();

        SpeechRecognitionListener listener = new SpeechRecognitionListener() {
            @Override
            public void onFail(SpeechRecognitionResponse r, ASRException e) {
                failure.set(e);
                failLatch.countDown();
            }
        };

        try (MiniWebSocketServer server = new MiniWebSocketServer(ws -> {
            ws.read(); // start frame
            ws.sendText("{\"code\":0,\"message\":\"success\",\"voice_id\":\"v1\"}");
            MiniWebSocketServer.Frame f;
            while ((f = ws.read()) != null) {
                if (f.isText() && f.text().contains("\"end\"")) {
                    // Close without sending a final frame.
                    ws.sendClose();
                    return;
                }
            }
        })) {
            SpeechRecognizer r = new SpeechRecognizer(v3Credential(), "bigmodel", listener);
            r.setEndpoint(server.url());
            r.setStopTimeout(Duration.ofSeconds(2));
            r.start();
            r.stop();

            assertTrue(failLatch.await(3, TimeUnit.SECONDS),
                    "premature close during stop must report onFail");
            assertNotNull(failure.get());
            assertEquals(ErrorCodes.READ_FAILED, failure.get().getCode());
        }
    }

    @Test
    void httpCallTimeoutMapsToConnectFailed() throws Exception {
        try (MockHttpServer server = new MockHttpServer(req -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return MockHttpServer.MockResponse.json("{\"code\":0,\"result\":\"late\"}");
        })) {
            SentenceRecognizer r = new SentenceRecognizer(v3Credential());
            r.setEndpoint(server.url());
            r.setTimeout(Duration.ofMillis(150));

            ASRException err = assertThrows(ASRException.class,
                    () -> r.recognizeURL("https://example.com/a.wav", "wav", "bigmodel"));
            assertEquals(ErrorCodes.CONNECT_FAILED, err.getCode());
        }
    }

    @Test
    void v2LegacyHttpClientsDoNotExposeJdk11HttpClient() throws Exception {
        for (Class<?> cls : new Class<?>[] {
                com.tencent.trtcasr.asr.SentenceRecognizer.class,
                com.tencent.trtcasr.asr.FileRecognizer.class
        }) {
            for (java.lang.reflect.Method m : cls.getMethods()) {
                assertFalse("setHttpClient".equals(m.getName()),
                        cls.getName() + " must not expose JDK 11 HttpClient in public API");
            }
        }
        // Keep Collections import used on Java 8 compatibility sanity check.
        assertEquals(0, Collections.emptyList().size());
    }
}
