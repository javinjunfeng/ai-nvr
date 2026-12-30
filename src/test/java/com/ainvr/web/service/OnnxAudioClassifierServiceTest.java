package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.DataDir;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OnnxAudioClassifierServiceTest {

    @TempDir
    Path temp;

    @AfterEach
    void cleanup() {
        System.clearProperty("ainvr.data.dir");
        DataDir.resetForTest();
    }

    @Test
    void missingModelReturnsEmptyAndReportsNotReady() {
        System.setProperty("ainvr.data.dir", temp.toString());
        DataDir.resetForTest();
        AppSettingsStore settings = new AppSettingsStore(temp);
        AudioModelService models = new AudioModelService(settings);
        OnnxAudioClassifierService classifier = new OnnxAudioClassifierService(models, settings);
        assertTrue(classifier.classify(new short[24_000]).isEmpty());
        Map<String, Object> status = classifier.status();
        assertFalse((Boolean) status.get("ready"));
        assertFalse((Boolean) status.get("modelAvailable"));
        classifier.shutdown();
    }
}
