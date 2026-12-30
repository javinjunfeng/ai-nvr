package com.ainvr.web.api;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.web.service.EventClipService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 事件成片接口：状态/请求/下载/删除与成片配置。 */
class ClipWebTest {

    @TempDir
    Path dir;

    private EventClipService clipService;
    private AppSettingsStore settings;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        clipService = Mockito.mock(EventClipService.class);
        settings = new AppSettingsStore(dir);
        mvc = MockMvcBuilders.standaloneSetup(new ClipController(clipService, settings))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void configDefaultsAndValidatedUpdate() throws Exception {
        mvc.perform(get("/api/events/clip/config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.preSec").value(15))
                .andExpect(jsonPath("$.postSec").value(30))
                .andExpect(jsonPath("$.maxTotalMB").value(2048));

        mvc.perform(put("/api/events/clip/config").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true,\"preSec\":10,\"postSec\":45,\"maxTotalMB\":512,\"auto\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.preSec").value(10))
                .andExpect(jsonPath("$.postSec").value(45))
                .andExpect(jsonPath("$.maxTotalMB").value(512))
                .andExpect(jsonPath("$.auto").value(false));
        assertEquals(10, new AppSettingsStore(dir).clipSettings().preSec());

        mvc.perform(put("/api/events/clip/config").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"preSec\":99}"))
                .andExpect(status().isBadRequest());

        // 独立成片存储目录：接受绝对路径，拒绝相对路径
        Path custom = dir.resolve("custom-clips");
        mvc.perform(put("/api/events/clip/config").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dir\":\"" + custom.toString().replace("\\", "\\\\") + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dir").value(custom.toString()));
        assertEquals(custom.toString(), new AppSettingsStore(dir).clipSettings().dir());
        assertTrue(Files.isDirectory(custom), "保存后应自动创建成片目录");
        mvc.perform(put("/api/events/clip/config").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dir\":\"relative/clips\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(put("/api/events/clip/config").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"dir\":\"\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dir").value(""));
    }

    @Test
    void statusPostAndDownloadEndpoints() throws Exception {
        Mockito.when(clipService.statusMap(7L)).thenReturn(Map.of(
                "eventId", 7, "status", "READY", "clipUrl", "/api/events/7/clip",
                "durationMs", 45_000L));
        mvc.perform(get("/api/events/7/clip/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("READY"));
        mvc.perform(post("/api/events/7/clip").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"force\":true}"))
                .andExpect(status().isOk());
        Mockito.verify(clipService).requestClip(7L, null, null, true);

        Mockito.when(clipService.readyFile(7L)).thenReturn(null);
        mvc.perform(get("/api/events/7/clip")).andExpect(status().isNotFound());

        Path file = dir.resolve("clip.mp4");
        Files.write(file, new byte[]{9, 8, 7});
        Mockito.when(clipService.readyFile(7L)).thenReturn(file.toFile());
        MvcResult asyncResult = mvc.perform(get("/api/events/7/clip"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(asyncResult))
                .andExpect(status().isOk())
                .andExpect(content().contentType("video/mp4"))
                .andExpect(content().bytes(new byte[]{9, 8, 7}));

        MvcResult rangeResult = mvc.perform(get("/api/events/7/clip")
                        .header("Range", "bytes=1-2"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(rangeResult))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Accept-Ranges", "bytes"))
                .andExpect(header().string("Content-Range", "bytes 1-2/3"))
                .andExpect(content().bytes(new byte[]{8, 7}));

        MvcResult suffixResult = mvc.perform(get("/api/events/7/clip")
                        .header("Range", "bytes=-2"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(asyncDispatch(suffixResult))
                .andExpect(status().isPartialContent())
                .andExpect(header().string("Content-Range", "bytes 1-2/3"))
                .andExpect(content().bytes(new byte[]{8, 7}));

        mvc.perform(get("/api/events/7/clip").header("Range", "bytes=9-10"))
                .andExpect(status().isRequestedRangeNotSatisfiable())
                .andExpect(header().string("Content-Range", "bytes */3"));
    }

    private static void assertEquals(Object expected, Object actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }
}
