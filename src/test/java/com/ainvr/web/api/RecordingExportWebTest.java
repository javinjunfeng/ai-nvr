package com.ainvr.web.api;

import com.ainvr.web.service.VideoExportService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 连续视频导出 HTTP 接口：计划查询、流式单文件下载响应头、异常状态映射。
 */
class RecordingExportWebTest {

    @TempDir
    Path dir;

    private VideoExportService service;
    private MockMvc mvc;
    private File exportFile;

    @BeforeEach
    void setUp() throws Exception {
        service = mock(VideoExportService.class);
        mvc = MockMvcBuilders.standaloneSetup(new RecordingExportController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
        exportFile = dir.resolve("export.mp4").toFile();
        Files.writeString(exportFile.toPath(), "FAKE-MP4-DATA", StandardCharsets.UTF_8);
    }

    private VideoExportService.ExportPlan plan(String did, long start, long end) {
        return new VideoExportService.ExportPlan(did, start, end, start, end,
                List.of(new VideoExportService.ExportSegment("rec-d1-001-20261228-120000.mp4", start, 120_000, 100, false)),
                100);
    }

    @Test
    void rangePlanReturnsSegmentsAndClippedRange() throws Exception {
        when(service.planRange("d1", 1000L, 5000L)).thenReturn(plan("d1", 1000, 5000));
        mvc.perform(get("/api/recordings/export/plan")
                        .param("did", "d1").param("startMs", "1000").param("endMs", "5000"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.did").value("d1"))
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.durationMs").value(4000))
                .andExpect(jsonPath("$.segments[0].name").value("rec-d1-001-20261228-120000.mp4"));
    }

    @Test
    void eventPlanAndExportReturnSingleVideoAttachment() throws Exception {
        when(service.planEvent(7L, 5, 30)).thenReturn(plan("d1", 1000, 5000));
        when(service.createExportFile(any())).thenReturn(exportFile);
        doAnswer(inv -> {
            File f = inv.getArgument(0);
            Files.deleteIfExists(f.toPath());
            return null;
        }).when(service).deleteQuietly(any());

        mvc.perform(get("/api/events/7/export/plan"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.did").value("d1"))
                .andExpect(jsonPath("$.segments[0].recording").value(false));

        MvcResult async = mvc.perform(get("/api/events/7/export"))
                .andExpect(request().asyncStarted())
                .andReturn();
        MvcResult result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(async))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.parseMediaType("video/mp4")))
                .andExpect(header().string("X-aiNVR-Export-Segments", "1"))
                .andExpect(header().string("Cache-Control", "no-cache"))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("attachment")))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("ainvr-event-7-")))
                .andReturn();
        assertTrue(result.getResponse().getContentAsString().contains("FAKE-MP4-DATA"));
        assertFalse(exportFile.exists(), "下载完成后应删除导出临时文件");
        verify(service).deleteQuietly(any());
    }

    @Test
    void rangeExportReturnsAttachmentWithSafeFilename() throws Exception {
        when(service.planRange("d1#lens2", 1000L, 5000L)).thenReturn(plan("d1#lens2", 1000, 5000));
        when(service.createExportFile(any())).thenReturn(exportFile);
        doAnswer(inv -> {
            File f = inv.getArgument(0);
            Files.deleteIfExists(f.toPath());
            return null;
        }).when(service).deleteQuietly(any());

        MvcResult async = mvc.perform(get("/api/recordings/export")
                        .param("did", "d1#lens2").param("startMs", "1000").param("endMs", "5000"))
                .andExpect(request().asyncStarted())
                .andReturn();
        mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(async))
                .andExpect(status().isOk())
                .andExpect(header().string("X-aiNVR-Export-Segments", "1"))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("ainvr-d1_lens2-")));
    }

    @Test
    void missingRecordingMapsTo404JsonError() throws Exception {
        when(service.planRange("d1", 1000L, 5000L)).thenThrow(ApiException.notFound("该时间范围内没有找到录像"));
        mvc.perform(get("/api/recordings/export/plan")
                        .param("did", "d1").param("startMs", "1000").param("endMs", "5000"))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("该时间范围内没有找到录像"));
        assertEquals(1, 1);
    }
}
