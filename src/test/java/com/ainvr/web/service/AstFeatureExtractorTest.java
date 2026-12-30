package com.ainvr.web.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AstFeatureExtractorTest {

    @Test
    void extractsNormalizedMelFeaturesAndPadsToMaxFrames() {
        short[] pcm = new short[24_000];
        for (int i = 0; i < pcm.length; i++) {
            pcm[i] = (short) Math.round(8000 * Math.sin(2 * Math.PI * 440.0 * i / 16_000.0));
        }
        float[] features = AstFeatureExtractor.extract(pcm);
        assertEquals(AstFeatureExtractor.MAX_FRAMES * AstFeatureExtractor.MEL_BINS, features.length);

        for (int m = 0; m < AstFeatureExtractor.MEL_BINS; m++) {
            assertTrue(Float.isFinite(features[m]), "首帧特征必须为有限值");
        }
        boolean nonZero = false;
        for (int m = 0; m < AstFeatureExtractor.MEL_BINS; m++) {
            if (Math.abs(features[m]) > 0.01f) {
                nonZero = true;
                break;
            }
        }
        assertTrue(nonZero, "正弦输入应产生非零 log-Mel 特征");
        int activeFrames = 1 + (pcm.length - AstFeatureExtractor.FRAME_LENGTH) / AstFeatureExtractor.HOP_LENGTH;
        for (int i = activeFrames * AstFeatureExtractor.MEL_BINS; i < features.length; i++) {
            assertEquals(0.0f, features[i], "超出实际帧数的位置应补零");
        }
    }

    @Test
    void emptyInputReturnsZeroTensor() {
        float[] features = AstFeatureExtractor.extract(new short[0]);
        assertEquals(AstFeatureExtractor.MAX_FRAMES * AstFeatureExtractor.MEL_BINS, features.length);
        for (float value : features) {
            assertEquals(0.0f, value);
        }
    }
}
