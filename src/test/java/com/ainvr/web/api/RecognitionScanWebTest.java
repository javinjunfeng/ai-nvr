package com.ainvr.web.api;

import com.ainvr.web.service.RecognitionScanService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** P3 手动/外部触发识别接口。 */
class RecognitionScanWebTest {

    private RecognitionScanService scanService;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        scanService = Mockito.mock(RecognitionScanService.class);
        mvc = MockMvcBuilders.standaloneSetup(new RecognitionScanController(scanService))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void scanDeviceEndpointPassesFlags() throws Exception {
        Mockito.when(scanService.scanDevice("d1", false, false, false))
                .thenReturn(Map.of("ok", true, "did", "d1"));
        mvc.perform(post("/api/ai/recognition/scan/d1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"createEvent\":false,\"highRes\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.eventId").doesNotExist())
                .andExpect(jsonPath("$.imageBase64").doesNotExist());
        Mockito.verify(scanService).scanDevice("d1", false, false, false);
    }

    @Test
    void cameraPreviewAcceptsQueryWithoutBodyAndDoesNotSave() throws Exception {
        Mockito.when(scanService.scanDevice("d1", false, true, true))
                .thenReturn(Map.of("ok", true, "imageBase64", "/9j/2Q=="));
        mvc.perform(post("/api/ai/recognition/scan/d1?createEvent=false&includeImage=true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.imageBase64").value("/9j/2Q=="));
        mvc.perform(post("/api/ai/recognition/scan/d1"))
                .andExpect(status().isOk());
        Mockito.verify(scanService).scanDevice("d1", true, true, false);
    }

    @Test
    void uploadRejectsBadBase64AndHonorsPreviewOverride() throws Exception {
        mvc.perform(post("/api/ai/recognition/scan?createEvent=false")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"imageBase64\":\"data:image/jpeg;base64,/9j/2Q==\",\"createEvent\":true}"))
                .andExpect(status().isOk());
        Mockito.verify(scanService).scanImage(any(byte[].class), eq(null), eq(null), eq(false), eq(false));
        mvc.perform(post("/api/ai/recognition/scan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"imageBase64\":\"YWJj!!!\"}"))
                .andExpect(status().isBadRequest());
        Mockito.verifyNoMoreInteractions(scanService);
    }

    @Test
    void scanEndpointAcceptsBase64Image() throws Exception {
        byte[] jpeg = "abc".getBytes(StandardCharsets.UTF_8);
        String b64 = Base64.getEncoder().encodeToString(jpeg);
        Mockito.when(scanService.scanImage(any(byte[].class), eq("ext-1"), eq("外部"),
                eq(true), eq(false)))
                .thenReturn(Map.of("ok", true, "did", "ext-1"));
        mvc.perform(post("/api/ai/recognition/scan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"did\":\"ext-1\",\"deviceName\":\"外部\",\"imageBase64\":\"" + b64 + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.did").value("ext-1"));
        Mockito.verify(scanService).scanImage(any(byte[].class), eq("ext-1"), eq("外部"),
                eq(true), eq(false));

        mvc.perform(post("/api/ai/recognition/scan")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }
}
