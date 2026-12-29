package com.ainvr.web.api;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.EventStore;
import com.ainvr.store.IdentityStore;
import com.ainvr.store.IdentityStore.Identity;
import com.ainvr.store.IdentityStore.Sample;
import com.ainvr.web.service.AiDetectService;
import com.ainvr.web.service.CatRecognitionService;
import com.ainvr.web.service.FaceRecognitionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 身份库接口 + 人脸识别配置接口：默认关闭、开关/阈值校验、事件快照注册样本。 */
class IdentityRecognitionWebTest {

    private static final byte[] JPEG = "FAKE-JPEG".getBytes(StandardCharsets.UTF_8);

    @TempDir
    Path dir;

    private IdentityStore identities;
    private EventStore events;
    private FaceRecognitionService face;
    private CatRecognitionService cat;
    private AiDetectService aiDetect;
    private AppSettingsStore settings;
    private MockMvc identityMvc;
    private MockMvc recognitionMvc;

    @BeforeEach
    void setUp() {
        identities = new IdentityStore(dir);
        events = new EventStore(dir);
        settings = new AppSettingsStore(dir);
        face = Mockito.mock(FaceRecognitionService.class);
        FaceRecognitionService.EnrollResult[] ok = new FaceRecognitionService.EnrollResult[1];
        Mockito.when(face.enroll(anyString(), any(byte[].class), anyString())).thenAnswer(inv -> {
            String id = inv.getArgument(0);
            Sample s = identities.addSample(id, new float[]{1, 0, 0}, new byte[]{9, 8, 7}, "test")
                    .orElseThrow();
            return new FaceRecognitionService.EnrollResult(s, 1, 0.91f);
        });
        Mockito.when(face.status()).thenAnswer(inv -> Map.of(
                "enabled", settings.recognitionSettings().enabled(),
                "threshold", settings.recognitionSettings().threshold(),
                "margin", settings.recognitionSettings().margin(),
                "minFacePx", settings.recognitionSettings().minFacePx(),
                "yunetUrl", settings.recognitionSettings().yunetUrl(),
                "sfaceUrl", settings.recognitionSettings().sfaceUrl(),
                "yunetReady", false, "sfaceReady", false,
                "downloading", false, "modelsDir", dir.resolve("models").toString()));
        Mockito.when(face.startModelDownload(Mockito.anyBoolean())).thenReturn(false);
        Mockito.when(face.startYunetDownload(Mockito.anyBoolean())).thenReturn(false);
        Mockito.when(face.startSfaceDownload(Mockito.anyBoolean())).thenReturn(false);
        cat = Mockito.mock(CatRecognitionService.class);
        Mockito.when(cat.status()).thenAnswer(inv -> Map.of(
                "catReady", false, "catDownloading", false,
                "catModelUrl", settings.recognitionSettings().catModelUrl(),
                "catDownloadProgress", 0));
        Mockito.when(cat.startModelDownload(Mockito.anyBoolean())).thenReturn(false);
        aiDetect = Mockito.mock(AiDetectService.class);
        identityMvc = MockMvcBuilders.standaloneSetup(
                        new IdentityController(identities, events, face, cat, aiDetect))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        recognitionMvc = MockMvcBuilders.standaloneSetup(
                        new RecognitionController(face, cat, settings))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void recognitionConfigDefaultsOffAndValidates() throws Exception {
        recognitionMvc.perform(get("/api/ai/recognition/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.periodicSec").value(0))
                .andExpect(jsonPath("$.threshold").value(0.55));

        recognitionMvc.perform(put("/api/ai/recognition/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"threshold\":0.62,\"margin\":0.08}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.threshold").value(0.62))
                .andExpect(jsonPath("$.margin").value(0.08));
        assertTrue(new AppSettingsStore(dir).recognitionSettings().enabled());

        recognitionMvc.perform(put("/api/ai/recognition/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"threshold\":0.99}"))
                .andExpect(status().isBadRequest());

        recognitionMvc.perform(put("/api/ai/recognition/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"periodicSec\":30}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.periodicSec").value(30));
        assertTrue(new AppSettingsStore(dir).recognitionSettings().periodicSec() == 30);
        recognitionMvc.perform(put("/api/ai/recognition/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"periodicSec\":4000}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void recognitionConfigAcceptsCustomModelUrlsAndForceDownload() throws Exception {
        recognitionMvc.perform(put("/api/ai/recognition/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"yunetUrl\":\"https://mirror.example.com/yunet.onnx\","
                                + "\"sfaceUrl\":\"https://mirror.example.com/sface.onnx\","
                                + "\"catModelUrl\":\"https://mirror.example.com/cat.onnx\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.yunetUrl").value("https://mirror.example.com/yunet.onnx"))
                .andExpect(jsonPath("$.sfaceUrl").value("https://mirror.example.com/sface.onnx"))
                .andExpect(jsonPath("$.catModelUrl").value("https://mirror.example.com/cat.onnx"));
        com.ainvr.store.RecognitionSettings saved = new AppSettingsStore(dir).recognitionSettings();
        assertTrue("https://mirror.example.com/yunet.onnx".equals(saved.yunetUrl()));
        assertTrue("https://mirror.example.com/sface.onnx".equals(saved.sfaceUrl()));
        assertTrue("https://mirror.example.com/cat.onnx".equals(saved.catModelUrl()));

        recognitionMvc.perform(put("/api/ai/recognition/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"yunetUrl\":\"ftp://bad.example/yunet.onnx\"}"))
                .andExpect(status().isBadRequest());
        recognitionMvc.perform(put("/api/ai/recognition/config")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"catModelUrl\":\"not a url\"}"))
                .andExpect(status().isBadRequest());

        recognitionMvc.perform(post("/api/ai/recognition/download-models")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"force\":true}"))
                .andExpect(status().isOk());
        Mockito.verify(face).startModelDownload(true);
        Mockito.verify(cat).startModelDownload(true);
    }

    @Test
    void downloadSingleModelEndpointsAreSeparate() throws Exception {
        Mockito.when(face.startYunetDownload(true)).thenReturn(true);
        Mockito.when(face.startSfaceDownload(false)).thenReturn(true);
        Mockito.when(cat.startModelDownload(true)).thenReturn(true);

        recognitionMvc.perform(post("/api/ai/recognition/download-models/yunet")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"force\":true}"))
                .andExpect(status().isOk());
        Mockito.verify(face).startYunetDownload(true);
        Mockito.verify(face, Mockito.never()).startSfaceDownload(true);

        recognitionMvc.perform(post("/api/ai/recognition/download-models/sface"))
                .andExpect(status().isOk());
        Mockito.verify(face).startSfaceDownload(false);

        recognitionMvc.perform(post("/api/ai/recognition/download-models/cat")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"force\":true}"))
                .andExpect(status().isOk());
        Mockito.verify(cat).startModelDownload(true);

        recognitionMvc.perform(post("/api/ai/recognition/download-models/unknown"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void createIdentityAndEnrollFromEventSnapshot() throws Exception {
        String body = identityMvc.perform(post("/api/identities")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"爸爸\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.name").value("爸爸"))
                .andExpect(jsonPath("$.sampleCount").value(0))
                .andReturn().getResponse().getContentAsString();
        String id = body.replaceAll(".*\"id\":\"([^\"]+)\".*", "$1");

        long eventId = events.add("d1", "客厅", "motion", "info", "检测到画面变化",
                0.5, JPEG, List.of()).id();
        identityMvc.perform(post("/api/identities/" + id + "/samples")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventId\":" + eventId + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.faceCount").value(1))
                .andExpect(jsonPath("$.identity.sampleCount").value(1))
                .andExpect(jsonPath("$.identity.samples[0].thumbUrl").exists());

        identityMvc.perform(get("/api/identities"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.list[0].sampleCount").value(1));

        String sampleId = identities.get(id).orElseThrow().samples().get(0).id();
        identityMvc.perform(get("/api/identities/" + id + "/samples/" + sampleId + "/thumb"))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.IMAGE_JPEG))
                .andExpect(content().bytes(new byte[]{9, 8, 7}));

        identityMvc.perform(delete("/api/identities/" + id + "/samples/" + sampleId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.identity.sampleCount").value(0));
        identityMvc.perform(delete("/api/identities/" + id))
                .andExpect(status().isOk());
    }

    @Test
    void enrollRejectsMissingEventSnapshot() throws Exception {
        Identity id = identities.create("妈妈", "person");
        identityMvc.perform(post("/api/identities/" + id.id() + "/samples")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventId\":999}"))
                .andExpect(status().isNotFound());
    }
}
