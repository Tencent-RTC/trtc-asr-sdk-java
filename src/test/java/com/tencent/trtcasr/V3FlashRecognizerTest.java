package com.tencent.trtcasr;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.trtcasr.common.ASRException;
import com.tencent.trtcasr.common.Credential;
import com.tencent.trtcasr.common.ErrorCodes;
import com.tencent.trtcasr.v3.FlashRecognizer;
import com.tencent.trtcasr.v3.FlashRecognizer.FlashTranscribeRequest;
import com.tencent.trtcasr.v3.SpeakerRole;
import com.tencent.trtcasr.v3.Wire;

class V3FlashRecognizerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private FlashRecognizer recognizer(String endpoint) {
        FlashRecognizer r = new FlashRecognizer(Wire.newCredential(1400000000L, "test-secret"));
        r.setEndpoint(endpoint);
        r.setTimeout(Duration.ofSeconds(2));
        return r;
    }

    private FlashTranscribeRequest request() {
        FlashTranscribeRequest req = new FlashTranscribeRequest();
        req.engineModelType = "bigmodel";
        req.voiceFormat = "wav";
        req.data = new byte[]{0, 1, (byte) 0xff};
        return req;
    }

    @Test
    void jsonDataModeHeaderAuthAndResponse() throws Exception {
        try (MockHttpServer server = new MockHttpServer(req -> {
            assertEquals("POST", req.method);
            assertEquals("/v3/flash_transcribe", req.path);
            assertEquals("application/json; charset=utf-8", req.header("Content-Type"));
            // Header auth only; no auth or business fields in query.
            assertEquals("1400000000", req.header("X-TRTC-SdkAppId"));
            assertNotNull(req.header("X-TRTC-UserSig"));
            assertFalse(req.header("X-TRTC-UserSig").isEmpty());
            assertNull(req.header("X-Business-Name"));
            assertNotNull(req.queryParam("request_id"));
            assertNull(req.queryParam("sdkappid"));
            assertNull(req.queryParam("usersig"));
            assertNull(req.queryParam("business"));
            assertNull(req.queryParam("engine_model_type"));
            assertNull(req.queryParam("voice_format"));

            JsonNode root;
            try {
                root = MAPPER.readTree(req.body);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            assertFalse(root.has("auth"), "JSON flash body must not carry auth block");
            JsonNode params = root.path("params");
            assertEquals("bigmodel", params.path("engine_model_type").asText());
            assertEquals("wav", params.path("voice_format").asText());
            assertEquals(1, params.path("source_type").asInt());
            assertArrayEquals(new byte[]{0, 1, (byte) 0xff},
                    Base64.getDecoder().decode(params.path("data").asText()));
            assertEquals(3, params.path("data_len").asInt());
            assertEquals(0, params.path("first_channel_only").asInt());
            assertEquals("腾讯|10", params.path("hotword_list").asText());
            assertEquals(2, params.path("filter_dirty").asInt());
            assertEquals(0, params.path("convert_num_mode").asInt());
            assertEquals(2, params.path("word_info").asInt());
            assertEquals("zh", params.path("language").asText());
            assertFalse(params.has("url"));
            assertFalse(params.has("business"));
            assertFalse(params.has("context"));
            assertFalse(params.has("domain"));
            JsonNode sdkInfo = params.path("sdk_info");
            for (String key : new String[]{"platform", "sdk_lang", "sdk_type", "version"}) {
                assertFalse(sdkInfo.path(key).asText("").isEmpty(), "missing sdk_info." + key);
            }

            return MockHttpServer.MockResponse.json(
                    "{\"code\":0,\"request_id\":\"r1\",\"audio_duration\":1800,"
                    + "\"flash_result\":[{\"channel_id\":0,\"text\":\"你好\","
                    + "\"sentence_list\":[{\"text\":\"你好\",\"start_time\":0,\"end_time\":1800,"
                    + "\"speaker_id\":0,\"speaker_role_name\":\"teacher\","
                    + "\"word_list\":[{\"word\":\"你好\",\"start_time\":0,\"end_time\":1800}]}]}]}");
        })) {
            FlashTranscribeRequest req = request();
            req.firstChannelOnly = 0;
            req.hotwordList = "腾讯|10";
            req.filterDirty = 2;
            req.convertNumMode = 0;
            req.wordInfo = 2;
            req.language = "zh";
            FlashRecognizer.FlashTranscribeResponse result = recognizer(server.url()).recognize(req);
            assertEquals(1800, result.audioDuration);
            assertEquals(Integer.valueOf(0), result.flashResult.get(0).sentenceList.get(0).speakerId);
            assertEquals("teacher", result.flashResult.get(0).sentenceList.get(0).speakerRoleName);
            assertEquals("你好", result.flashResult.get(0).sentenceList.get(0).wordList.get(0).word);
        }
    }

    @Test
    void jsonUrlModeWireFormat() throws Exception {
        try (MockHttpServer server = new MockHttpServer(req -> {
            assertEquals("application/json; charset=utf-8", req.header("Content-Type"));
            assertNotNull(req.header("X-TRTC-SdkAppId"));
            assertNotNull(req.header("X-TRTC-UserSig"));
            assertNull(req.queryParam("url"));
            JsonNode params;
            try {
                params = MAPPER.readTree(req.body).path("params");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            assertEquals(0, params.path("source_type").asInt());
            assertEquals("https://example.com/a.wav?x=1&y=2", params.path("url").asText());
            assertFalse(params.has("data"));
            assertFalse(params.has("data_len"));
            return MockHttpServer.MockResponse.json("{\"code\":0,\"flash_result\":[]}");
        })) {
            recognizer(server.url()).recognizeURL(
                    "https://example.com/a.wav?x=1&y=2", "wav", "bigmodel");
        }
    }

    @Test
    void voiceprintDiarizationAndSpeakerRolesWireFormat() throws Exception {
        try (MockHttpServer server = new MockHttpServer(req -> {
            JsonNode params;
            try {
                params = MAPPER.readTree(req.body).path("params");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            assertEquals(3, params.path("speaker_diarization").asInt());
            assertEquals(2, params.path("speaker_number").asInt());
            assertEquals(1, params.path("voiceprint_ids").size());
            assertEquals("vp-1", params.path("voiceprint_ids").get(0).asText());
            assertEquals(1, params.path("speaker_roles").size());
            assertEquals("teacher", params.path("speaker_roles").get(0).path("role_name").asText());
            assertEquals("https://example.com/teacher.wav",
                    params.path("speaker_roles").get(0).path("audio_url").asText());
            return MockHttpServer.MockResponse.json(
                    "{\"code\":0,\"request_id\":\"r2\",\"audio_duration\":1000,"
                    + "\"flash_result\":[{\"channel_id\":0,\"text\":\"上课了\","
                    + "\"sentence_list\":[{\"text\":\"上课了\",\"start_time\":0,\"end_time\":1000,"
                    + "\"speaker_id\":1,\"speaker_role_name\":\"teacher\"}]}]}");
        })) {
            FlashTranscribeRequest req = request();
            req.speakerDiarization = Wire.SPEAKER_DIARIZATION_VOICEPRINT;
            req.speakerNumber = 2;
            req.voiceprintIds = Collections.singletonList("vp-1");
            req.speakerRoles = Collections.singletonList(
                    new SpeakerRole("teacher", "https://example.com/teacher.wav"));
            FlashRecognizer.FlashTranscribeResponse result = recognizer(server.url()).recognize(req);
            assertEquals("teacher", result.flashResult.get(0).sentenceList.get(0).speakerRoleName);
        }
    }

    @Test
    void serverCodeWinsOverHttpStatus() throws Exception {
        try (MockHttpServer server = new MockHttpServer(req -> new MockHttpServer.MockResponse(
                504, "{\"code\":5003,\"message\":\"recognition timeout\",\"request_id\":\"r1\"}"))) {
            ASRException err = assertThrows(ASRException.class,
                    () -> recognizer(server.url()).recognize(request()));
            assertEquals(5003, err.getCode());
        }
    }

    @Test
    void connectionErrorNeverLeaksUserSig() {
        Credential credential = Wire.newCredential(1400000000L, "test-secret");
        credential.setUserSig("SECRET-SIG-XYZ");
        FlashRecognizer r = new FlashRecognizer(credential);
        r.setEndpoint("http://127.0.0.1:1");
        r.setTimeout(Duration.ofSeconds(1));
        ASRException err = assertThrows(ASRException.class, () -> r.recognize(request()));
        assertFalse(err.getMessage().contains("SECRET-SIG-XYZ"));
        assertFalse(err.getMessage().contains("usersig="));
    }

    @Test
    void oversizedAudioIsRejected() {
        ASRException err = assertThrows(ASRException.class,
                () -> recognizer("http://127.0.0.1:1").recognizeData(
                        new byte[100 * 1024 * 1024 + 1], "wav", "bigmodel"));
        assertEquals(ErrorCodes.INVALID_PARAM, err.getCode());
    }

    @Test
    void oversizedNonDataJsonParamsIsRejected() {
        FlashTranscribeRequest req = request();
        req.speakerDiarization = Wire.SPEAKER_DIARIZATION_VOICEPRINT;
        List<SpeakerRole> roles = new ArrayList<>();
        String longUrl = "https://example.com/" + String.join("", Collections.nCopies(600, "a")) + ".wav";
        for (int i = 0; i < 500; i++) {
            roles.add(new SpeakerRole("role_" + i, longUrl));
        }
        req.speakerRoles = roles;
        ASRException err = assertThrows(ASRException.class,
                () -> recognizer("http://127.0.0.1:1").recognize(req));
        assertEquals(ErrorCodes.INVALID_PARAM, err.getCode());
        assertTrue(err.getMessage().contains("256KB"), err.getMessage());
    }

    @Test
    void validationMatrix() {
        List<FlashTranscribeRequest> cases = new ArrayList<>();
        cases.add(new FlashTranscribeRequest());
        FlashTranscribeRequest req = request(); req.engineModelType = String.join("", Collections.nCopies(65, "a")); cases.add(req);
        req = request(); req.voiceFormat = "flac"; cases.add(req);
        req = request(); req.data = new byte[0]; cases.add(req);
        req = request(); req.url = "https://example.com/a.wav"; cases.add(req);
        req = request(); req.data = new byte[0]; req.url = "file:///a.wav"; cases.add(req);
        req = request(); req.firstChannelOnly = 2; cases.add(req);
        req = request(); req.firstChannelOnly = 0; req.speakerDiarization = 1; cases.add(req);
        req = request(); req.speakerDiarization = 2; cases.add(req);
        // speaker_diarization=3 requires voiceprint_ids or speaker_roles
        req = request(); req.speakerDiarization = 3; cases.add(req);
        // speaker_number without diarization
        req = request(); req.speakerNumber = 2; cases.add(req);
        req = request(); req.speakerDiarization = 1; req.speakerNumber = -1; cases.add(req);
        // enrollment fields without speaker_diarization=3
        req = request(); req.speakerDiarization = 1; req.voiceprintIds = Collections.singletonList("vp-1"); cases.add(req);
        req = request(); req.speakerDiarization = 1; req.speakerRoles = Collections.singletonList(new SpeakerRole("t", "https://example.com/a.wav")); cases.add(req);
        // invalid speaker_roles / voiceprint_ids entries
        req = request(); req.speakerDiarization = 3; req.speakerRoles = Collections.singletonList(new SpeakerRole("", "https://example.com/a.wav")); cases.add(req);
        req = request(); req.speakerDiarization = 3; req.speakerRoles = Collections.singletonList(new SpeakerRole("t", "ftp://example.com/a.wav")); cases.add(req);
        req = request(); req.speakerDiarization = 3; req.voiceprintIds = Collections.singletonList(""); cases.add(req);
        // >1000 voiceprintIds / speakerRoles
        req = request(); req.speakerDiarization = 3; req.voiceprintIds = Collections.nCopies(1001, "vp"); cases.add(req);
        req = request(); req.speakerDiarization = 3; req.speakerRoles = Collections.nCopies(1001, new SpeakerRole("t", "https://example.com/a.wav")); cases.add(req);
        req = request(); req.wordInfo = 3; cases.add(req);
        req = request(); req.filterPunc = 3; cases.add(req);
        req = request(); req.convertNumMode = 3; cases.add(req);
        req = request(); req.inputSampleRate = 8000; cases.add(req);
        req = request(); req.voiceFormat = "pcm"; req.inputSampleRate = 16000; cases.add(req);
        req = request(); req.sampleFormat = "s16le"; cases.add(req);
        req = request(); req.voiceFormat = "pcm"; req.sampleFormat = "f32le"; cases.add(req);
        req = request(); req.hotwordList = String.join(",", Collections.nCopies(129, "w|10")); cases.add(req);
        req = request(); req.sampleFormat = null; cases.add(req);
        req = request(); req.hotwordList = null; cases.add(req);
        for (FlashTranscribeRequest candidate : cases) {
            ASRException err = assertThrows(ASRException.class,
                    () -> recognizer("http://127.0.0.1:1").recognize(candidate));
            assertEquals(ErrorCodes.INVALID_PARAM, err.getCode());
        }
        // Valid voiceprintIds-only mode 3 passes validation (fails at dial, not INVALID_PARAM).
        FlashTranscribeRequest ok = request();
        ok.speakerDiarization = 3;
        ok.voiceprintIds = Arrays.asList("vp-1", "vp-2");
        ASRException dialErr = assertThrows(ASRException.class,
                () -> recognizer("http://127.0.0.1:1").recognize(ok));
        assertEquals(ErrorCodes.CONNECT_FAILED, dialErr.getCode());
    }
}
