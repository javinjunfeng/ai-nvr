package com.ainvr.web.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpusAudioDecoderTest {

    @Test
    void initializesAndHandlesEmptyOrInvalidPacketsSafely() {
        try (OpusAudioDecoder decoder = new OpusAudioDecoder()) {
            assertTrue(decoder.isReady(), "FFmpeg Opus 解码器应可用");
            assertEquals(0, decoder.decode(new byte[0]).length);
            // 损坏/极短包由 FFmpeg 的 Opus 容错处理，不应抛异常
            decoder.decode(new byte[]{1, 2, 3});
        }
    }
}
