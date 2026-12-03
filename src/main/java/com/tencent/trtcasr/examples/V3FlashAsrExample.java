package com.tencent.trtcasr.examples;

import java.nio.file.Files;
import java.nio.file.Paths;

import com.tencent.trtcasr.v3.FlashRecognizer;
import com.tencent.trtcasr.v3.FlashRecognizer.FlashTranscribeRequest;
import com.tencent.trtcasr.v3.FlashRecognizer.FlashTranscribeResponse;
import com.tencent.trtcasr.v3.Wire;

/** Synchronous flash recognition (POST /v3/flash_transcribe). */
public class V3FlashAsrExample {
    public static void main(String[] args) throws Exception {
        long sdkAppId = Long.parseLong(System.getenv().getOrDefault("TRTC_ASR_SDK_APP_ID", "0"));
        String secretKey = System.getenv().getOrDefault("TRTC_ASR_SECRET_KEY", "");
        if (sdkAppId == 0 || secretKey.isEmpty()) {
            throw new IllegalArgumentException("Set TRTC_ASR_SDK_APP_ID and TRTC_ASR_SECRET_KEY first.");
        }
        boolean urlMode = args.length > 0 && args[0].equals("-u");
        int sourceIndex = urlMode ? 1 : 0;
        if (args.length <= sourceIndex + 1) {
            throw new IllegalArgumentException("Usage: V3FlashAsrExample <local.wav> <engine> | -u <url> <engine>");
        }
        FlashTranscribeRequest req = new FlashTranscribeRequest();
        req.engineModelType = args[sourceIndex + 1];
        req.voiceFormat = "wav";
        req.wordInfo = 1;
        if (req.engineModelType.equals("bigmodel")) req.language = "zh";
        if (urlMode) req.url = args[sourceIndex];
        else req.data = Files.readAllBytes(Paths.get(args[sourceIndex]));
        FlashTranscribeResponse result = new FlashRecognizer(
                Wire.newCredential(sdkAppId, secretKey)).recognize(req);
        System.out.println("Duration: " + result.audioDuration + " ms");
        if (result.flashResult != null) {
            for (FlashRecognizer.FlashChannelResult channel : result.flashResult) {
                System.out.println("Channel " + channel.channelId + ": " + channel.text);
                for (FlashRecognizer.FlashSentence sentence : channel.sentenceList) {
                    String role = sentence.speakerRoleName != null && !sentence.speakerRoleName.isEmpty()
                            ? " role=" + sentence.speakerRoleName : "";
                    System.out.printf("  [%d-%d] speaker=%s%s %s%n", sentence.startTime,
                            sentence.endTime, sentence.speakerId, role, sentence.text);
                }
            }
        }
    }
}
