package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.IdentityStore;
import com.ainvr.store.RecognitionSettings;
import com.ainvr.web.api.ApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 人脸识别服务：默认关闭、模型缺失状态与无模型注册报错。 */
class FaceRecognitionServiceTest {

    @TempDir
    Path dir;

    @Test
    void disabledByDefaultAndReportsMissingModels() {
        AppSettingsStore settings = new AppSettingsStore(dir);
        IdentityStore identities = new IdentityStore(dir);
        FaceRecognitionService svc = new FaceRecognitionService(identities, settings,
                dir.resolve("models-empty"));
        try {
            assertFalse(settings.recognitionSettings().enabled());
            Map<String, Object> st = svc.status();
            assertFalse((Boolean) st.get("enabled"));
            assertFalse((Boolean) st.get("yunetReady"));
            assertFalse((Boolean) st.get("sfaceReady"));
            assertTrue((Boolean) st.get("enabled") == false);

            IdentityStore.Identity p = identities.create("爸爸", "person");
            ApiException ex = assertThrows(ApiException.class,
                    () -> svc.enroll(p.id(), new byte[]{1, 2, 3}, "upload"));
            assertTrue(ex.getMessage().contains("模型未就绪"));
            assertTrue(svc.recognize(new byte[]{1, 2, 3}).isEmpty());
        } finally {
            svc.shutdown();
        }
    }

    @Test
    void settingsClampAndPersist() {
        AppSettingsStore settings = new AppSettingsStore(dir);
        settings.saveRecognitionSettings(new RecognitionSettings(true, 0.99, 0.5, 999));
        RecognitionSettings r = new AppSettingsStore(dir).recognitionSettings();
        assertTrue(r.enabled());
        assertTrue(r.threshold() <= 0.90);
        assertTrue(r.margin() <= 0.30);
        assertTrue(r.minFacePx() <= 240);
    }

    @Test
    void customModelUrlsOverrideDefaultsInStatusAndPersist() {
        AppSettingsStore settings = new AppSettingsStore(dir);
        RecognitionSettings custom = new RecognitionSettings(true, true, true,
                0.55, 0.05, 32, 0.60, 0.05, 48, 30,
                "https://mirror.example/yunet.onnx",
                "https://mirror.example/sface.onnx",
                "https://mirror.example/cat.onnx");
        settings.saveRecognitionSettings(custom);
        RecognitionSettings reloaded = new AppSettingsStore(dir).recognitionSettings();
        assertTrue("https://mirror.example/yunet.onnx".equals(reloaded.yunetUrl()));
        assertTrue("https://mirror.example/sface.onnx".equals(reloaded.sfaceUrl()));
        assertTrue("https://mirror.example/cat.onnx".equals(reloaded.catModelUrl()));
        assertTrue(reloaded.periodicSec() == 30);

        IdentityStore identities = new IdentityStore(dir);
        FaceRecognitionService face = new FaceRecognitionService(identities, settings,
                dir.resolve("models-empty"));
        try {
            Map<String, Object> st = face.status();
            assertTrue("https://mirror.example/yunet.onnx".equals(st.get("yunetUrl")));
            assertTrue("https://mirror.example/sface.onnx".equals(st.get("sfaceUrl")));
            assertTrue("https://mirror.example/yunet.onnx".equals(face.effectiveYunetUrl()));
            assertTrue("https://mirror.example/sface.onnx".equals(face.effectiveSfaceUrl()));
        } finally {
            face.shutdown();
        }
        CatRecognitionService cat = new CatRecognitionService(identities, settings,
                dir.resolve("models-empty"));
        try {
            Map<String, Object> st = cat.status();
            assertTrue("https://mirror.example/cat.onnx".equals(st.get("catModelUrl")));
            assertTrue("https://mirror.example/cat.onnx".equals(cat.effectiveModelUrl()));
        } finally {
            cat.shutdown();
        }
    }
}
