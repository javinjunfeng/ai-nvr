package com.ainvr.web.service;

import java.util.Map;
import java.util.Optional;

/** 可替换的本地语音识别适配器。模型不可用时必须返回空结果，不能伪造字幕。 */
public interface SpeechToTextService {
    record Transcription(String text, String language, double confidence) {}

    Map<String, Object> status();

    Optional<Transcription> transcribe(short[] pcm16k, String language);
}
