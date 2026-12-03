package com.tencent.trtcasr.v3;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.trtcasr.common.ASRException;
import com.tencent.trtcasr.common.Credential;
import com.tencent.trtcasr.common.ErrorCodes;
import com.tencent.trtcasr.common.HttpTransport;
import com.tencent.trtcasr.common.SdkInfo;

/**
 * Synchronous long-audio recognition ({@code POST /v3/flash_transcribe}).
 *
 * <p>Uses HTTP header authentication ({@code X-TRTC-SdkAppId} /
 * {@code X-TRTC-UserSig}, with {@code request_id} in query) and sends an
 * {@code application/json} body {@code {"params":{...}}} carrying either
 * base64-encoded audio ({@code source_type=1}) or an HTTP(S) URL
 * ({@code source_type=0}).
 */
public class FlashRecognizer {
    /** Public audio size limit (100 MiB, before base64 encoding). */
    public static final int MAX_AUDIO_SIZE = 100 * 1024 * 1024;
    /** Maximum byte length of the JSON body excluding the base64 data literal. */
    public static final int MAX_JSON_PARAMS_BYTES = 256 * 1024;
    /** Maximum UTF-8 byte length of engine_model_type. */
    public static final int MAX_ENGINE_MODEL_TYPE_BYTES = 64;
    /** Decode-time cap on speaker_roles entries (mirrors server). */
    public static final int MAX_SPEAKER_ROLES = 1000;
    /** Decode-time cap on voiceprint_ids entries (mirrors server). */
    public static final int MAX_VOICEPRINT_IDS = 1000;

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> VALID_VOICE_FORMATS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "wav", "pcm", "mp3", "m4a", "aac", "ogg-opus", "silk", "amr", "speex")));
    private static final Set<String> VALID_URL_SCHEMES = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("http", "https")));
    private static final Set<String> VALID_SAMPLE_FORMATS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList("s16le", "u8")));

    private final Credential credential;
    private volatile String endpoint = "";
    /**
     * Total timeout budget: up to 170s upload read allowance for 150MB JSON body
     * plus 600s max server proxy budget plus 5s margin.
     */
    private volatile Duration timeout = Duration.ofSeconds(775);

    public FlashRecognizer(Credential credential) {
        this.credential = credential;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public void setTimeout(Duration timeout) {
        this.timeout = timeout;
    }

    public FlashTranscribeResponse recognizeData(byte[] data, String voiceFormat,
            String engineModelType) throws ASRException {
        FlashTranscribeRequest req = new FlashTranscribeRequest();
        req.data = data;
        req.voiceFormat = voiceFormat;
        req.engineModelType = engineModelType;
        return recognize(req);
    }

    public FlashTranscribeResponse recognizeURL(String audioUrl, String voiceFormat,
            String engineModelType) throws ASRException {
        FlashTranscribeRequest req = new FlashTranscribeRequest();
        req.url = audioUrl;
        req.voiceFormat = voiceFormat;
        req.engineModelType = engineModelType;
        return recognize(req);
    }

    public FlashTranscribeResponse recognize(FlashTranscribeRequest req) throws ASRException {
        if (req == null) {
            throw new ASRException(ErrorCodes.INVALID_PARAM, "request is null");
        }
        req.validate();

        String requestId = Wire.newRequestId();
        Map<String, String> auth = Wire.buildAuthBlock(credential, requestId);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("X-TRTC-SdkAppId", auth.get("sdkappid"));
        headers.put("X-TRTC-UserSig", auth.get("usersig"));

        byte[] payload = marshalJsonBody(req);
        String url = Credential.resolveHTTPEndpoint(endpoint, credential.getSite())
                + "/v3/flash_transcribe?request_id=" + HttpTransport.urlEncodeUtf8(requestId);
        try {
            HttpTransport.HttpResult response = HttpTransport.post(
                    url,
                    "application/json; charset=utf-8",
                    payload,
                    headers,
                    Duration.ofSeconds(10),
                    timeout);
            JsonNode data = Wire.decodeFlatResponse(MAPPER, response.body, response.statusCode);
            if (data.path("code").asLong(0) != 0) {
                throw Wire.serverError(data);
            }
            return MAPPER.treeToValue(data, FlashTranscribeResponse.class);
        } catch (ASRException e) {
            throw e;
        } catch (Exception e) {
            throw new ASRException(ErrorCodes.CONNECT_FAILED,
                    "http request failed: " + HttpTransport.sanitizeErrorMessage(e.getMessage()), e);
        }
    }

    private static byte[] marshalJsonBody(FlashTranscribeRequest req) throws ASRException {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("engine_model_type", req.engineModelType);
        params.put("voice_format", req.voiceFormat.toLowerCase(Locale.ROOT));

        String encodedData = null;
        if (req.data != null && req.data.length > 0) {
            params.put("source_type", Wire.SOURCE_TYPE_DATA);
            encodedData = Base64.getEncoder().encodeToString(req.data);
            params.put("data", encodedData);
            params.put("data_len", req.data.length);
        } else {
            params.put("source_type", Wire.SOURCE_TYPE_URL);
            params.put("url", req.url);
        }

        if (req.firstChannelOnly != null) {
            params.put("first_channel_only", req.firstChannelOnly);
        }
        if (req.speakerDiarization != 0) {
            params.put("speaker_diarization", req.speakerDiarization);
            if (req.speakerNumber != 0) {
                params.put("speaker_number", req.speakerNumber);
            }
        }
        if (req.speakerDiarization == Wire.SPEAKER_DIARIZATION_VOICEPRINT) {
            if (req.voiceprintIds != null && !req.voiceprintIds.isEmpty()) {
                params.put("voiceprint_ids", req.voiceprintIds);
            }
            if (req.speakerRoles != null && !req.speakerRoles.isEmpty()) {
                params.put("speaker_roles", req.speakerRoles);
            }
        }
        if (!req.hotwordId.isEmpty()) {
            params.put("hotword_id", req.hotwordId);
        }
        if (!req.hotwordList.isEmpty()) {
            params.put("hotword_list", req.hotwordList);
        }
        addNonZero(params, "filter_dirty", req.filterDirty);
        addNonZero(params, "filter_modal", req.filterModal);
        addNonZero(params, "filter_punc", req.filterPunc);
        if (req.convertNumMode != null) {
            params.put("convert_num_mode", req.convertNumMode);
        }
        addNonZero(params, "word_info", req.wordInfo);
        addNonZero(params, "input_sample_rate", req.inputSampleRate);
        if (!req.sampleFormat.isEmpty()) {
            params.put("sample_format", req.sampleFormat);
        }
        if (!req.language.isEmpty()) {
            params.put("language", req.language);
        }
        params.put("sdk_info", SdkInfo.reportParams());

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("params", params);

        byte[] payload;
        try {
            payload = MAPPER.writeValueAsBytes(envelope);
        } catch (Exception e) {
            throw new ASRException(ErrorCodes.READ_FAILED,
                    "marshal request failed: " + e.getMessage(), e);
        }
        int dataLiteralBytes = encodedData == null ? 0 : encodedData.length() + 2;
        if (payload.length - dataLiteralBytes > MAX_JSON_PARAMS_BYTES) {
            throw new ASRException(ErrorCodes.INVALID_PARAM,
                    "request body excluding data exceeds 256KB");
        }
        return payload;
    }

    private static void addNonZero(Map<String, Object> params, String key, int value) {
        if (value != 0) {
            params.put(key, value);
        }
    }

    public static class FlashTranscribeRequest {
        public String engineModelType = "";
        public String voiceFormat = "";
        public String url = "";
        /** Raw audio bytes (encoded to base64 internally by the SDK). */
        public byte[] data = new byte[0];
        /** Null selects server default 1; explicit 0 requests all channels. */
        public Integer firstChannelOnly;
        /** Speaker diarization: 0 off, 1 anonymous clustering, 3 voiceprint role auth. */
        public int speakerDiarization;
        /** Expected number of speakers; 0 = auto detect. Requires speakerDiarization=1 or 3. */
        public int speakerNumber;
        /** Enrolled voiceprint IDs (only when speakerDiarization=3). */
        public List<String> voiceprintIds = new ArrayList<>();
        /** Temporary voiceprint roles (only when speakerDiarization=3). */
        public List<SpeakerRole> speakerRoles = new ArrayList<>();
        public String hotwordId = "";
        public String hotwordList = "";
        public int filterDirty;
        public int filterModal;
        public int filterPunc;
        /** Null selects server default 1; explicit 0 disables number conversion. */
        public Integer convertNumMode;
        public int wordInfo;
        public int inputSampleRate;
        public String sampleFormat = "";
        public String language = "";

        void validate() throws ASRException {
            if (engineModelType == null || engineModelType.isEmpty()) {
                throw new ASRException(ErrorCodes.INVALID_PARAM, "engineModelType is required");
            }
            if (engineModelType.getBytes(StandardCharsets.UTF_8).length > MAX_ENGINE_MODEL_TYPE_BYTES) {
                throw new ASRException(ErrorCodes.INVALID_PARAM,
                        "engineModelType exceeds 64 bytes");
            }
            String format = voiceFormat == null ? "" : voiceFormat.toLowerCase(Locale.ROOT);
            if (!VALID_VOICE_FORMATS.contains(format)) {
                throw new ASRException(ErrorCodes.INVALID_PARAM,
                        "unsupported voiceFormat: " + voiceFormat);
            }
            boolean hasData = data != null && data.length > 0;
            boolean hasUrl = url != null && !url.isEmpty();
            if (hasData == hasUrl) {
                throw new ASRException(ErrorCodes.INVALID_PARAM,
                        "exactly one of data and url is required");
            }
            if (data != null && data.length > MAX_AUDIO_SIZE) {
                throw new ASRException(ErrorCodes.INVALID_PARAM, "audio data exceeds 100MB limit");
            }
            if (hasUrl) {
                try {
                    URI parsed = URI.create(url);
                    if (!VALID_URL_SCHEMES.contains(parsed.getScheme())
                            || parsed.getHost() == null) {
                        throw new IllegalArgumentException("invalid URL");
                    }
                } catch (IllegalArgumentException e) {
                    throw new ASRException(ErrorCodes.INVALID_PARAM,
                            "url must be a valid http/https URL");
                }
            }
            if (firstChannelOnly != null && firstChannelOnly != 0 && firstChannelOnly != 1) {
                throw new ASRException(ErrorCodes.INVALID_PARAM, "firstChannelOnly must be 0 or 1");
            }
            if (Integer.valueOf(0).equals(firstChannelOnly) && speakerDiarization != 0) {
                throw new ASRException(ErrorCodes.INVALID_PARAM,
                        "firstChannelOnly=0 does not support speakerDiarization");
            }
            if (speakerRoles != null) {
                if (speakerRoles.size() > MAX_SPEAKER_ROLES) {
                    throw new ASRException(ErrorCodes.INVALID_PARAM,
                            "speakerRoles exceeds 1000 entries");
                }
                for (int i = 0; i < speakerRoles.size(); i++) {
                    if (speakerRoles.get(i) == null) {
                        throw ASRException.invalidParam("SpeakerRoles[%d] is null", i);
                    }
                }
            }
            if (voiceprintIds != null && voiceprintIds.size() > MAX_VOICEPRINT_IDS) {
                throw new ASRException(ErrorCodes.INVALID_PARAM,
                        "voiceprintIds exceeds 1000 entries");
            }
            Wire.validateSpeakerDiarization(
                    speakerDiarization, speakerNumber, speakerRoles, voiceprintIds);
            if (speakerNumber != 0 && speakerDiarization == Wire.SPEAKER_DIARIZATION_OFF) {
                throw new ASRException(ErrorCodes.INVALID_PARAM,
                        "speakerNumber requires speakerDiarization=1 or 3");
            }
            if (speakerDiarization == Wire.SPEAKER_DIARIZATION_VOICEPRINT) {
                boolean hasIds = voiceprintIds != null && !voiceprintIds.isEmpty();
                boolean hasRoles = speakerRoles != null && !speakerRoles.isEmpty();
                if (!hasIds && !hasRoles) {
                    throw new ASRException(ErrorCodes.INVALID_PARAM,
                            "speakerDiarization=3 requires voiceprintIds or speakerRoles");
                }
            }
            if (wordInfo < 0 || wordInfo > 2) {
                throw new ASRException(ErrorCodes.INVALID_PARAM, "wordInfo must be 0, 1 or 2");
            }
            if (filterDirty < 0 || filterDirty > 2 || filterModal < 0 || filterModal > 2
                    || filterPunc < 0 || filterPunc > 2) {
                throw new ASRException(ErrorCodes.INVALID_PARAM, "filters must be 0, 1 or 2");
            }
            if (convertNumMode != null && convertNumMode != 0 && convertNumMode != 1) {
                throw new ASRException(ErrorCodes.INVALID_PARAM, "convertNumMode must be 0 or 1");
            }
            if (inputSampleRate != 0 && (inputSampleRate != 8000 || !format.equals("pcm"))) {
                throw new ASRException(ErrorCodes.INVALID_PARAM,
                        "inputSampleRate only supports 8000 with voiceFormat=pcm");
            }
            if (sampleFormat == null || hotwordId == null || hotwordList == null || language == null) {
                throw new ASRException(ErrorCodes.INVALID_PARAM, "string options must not be null");
            }
            if (!sampleFormat.isEmpty() && (!format.equals("pcm")
                    || !VALID_SAMPLE_FORMATS.contains(sampleFormat))) {
                throw new ASRException(ErrorCodes.INVALID_PARAM,
                        "sampleFormat only supports s16le or u8 with voiceFormat=pcm");
            }
            if (!hotwordList.isEmpty() && hotwordList.split(",", -1).length > 128) {
                throw new ASRException(ErrorCodes.INVALID_PARAM, "hotwordList exceeds 128 entries");
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FlashSentence {
        @JsonProperty("text") public String text = "";
        @JsonProperty("start_time") public long startTime;
        @JsonProperty("end_time") public long endTime;
        /** Null means absent; 0 is a valid speaker when diarization is enabled. */
        @JsonProperty("speaker_id") public Integer speakerId;
        /** Matched role name (speaker_roles) or enrolled speaker ID (voiceprint_ids) in mode 3. */
        @JsonProperty("speaker_role_name") public String speakerRoleName = "";
        @JsonProperty("word_list") public List<TranscribeResponse.Word> wordList;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FlashChannelResult {
        @JsonProperty("channel_id") public int channelId;
        @JsonProperty("text") public String text = "";
        @JsonProperty("sentence_list") public List<FlashSentence> sentenceList;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class FlashTranscribeResponse {
        @JsonProperty("code") public long code;
        @JsonProperty("message") public String message = "";
        @JsonProperty("request_id") public String requestId = "";
        @JsonProperty("audio_duration") public long audioDuration;
        @JsonProperty("flash_result") public List<FlashChannelResult> flashResult;
    }
}
