package com.ainvr.web.api;

import com.ainvr.web.service.VideoExportService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 连续视频导出接口（事件告警回放导出 / 自定义时间范围导出）。
 *
 * <ul>
 *   <li>{@code GET /api/events/{id}/export/plan}：事件导出预检（返回匹配分段与范围）</li>
 *   <li>{@code GET /api/events/{id}/export}：事件导出单文件连续 MP4</li>
 *   <li>{@code GET /api/recordings/export/plan}：自定义范围导出预检</li>
 *   <li>{@code GET /api/recordings/export}：自定义范围导出单文件连续 MP4</li>
 * </ul>
 *
 * <p>导出为流拷贝合并（不重编码），支持多段首尾接续；文件在下载完成后自动删除。
 * 受全局访问门禁拦截保护（/api/**）。</p>
 */
@RestController
@RequestMapping("/api")
public class RecordingExportController {

    private static final Logger log = LoggerFactory.getLogger(RecordingExportController.class);
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final VideoExportService exportService;

    public RecordingExportController(VideoExportService exportService) {
        this.exportService = exportService;
    }

    @GetMapping("/events/{id}/export/plan")
    public Map<String, Object> eventPlan(@PathVariable long id,
                                         @RequestParam(name = "preSec", defaultValue = "5") int preSec,
                                         @RequestParam(name = "postSec", defaultValue = "30") int postSec) {
        return planJson(exportService.planEvent(id, preSec, postSec));
    }

    @GetMapping("/events/{id}/export")
    public ResponseEntity<StreamingResponseBody> eventExport(@PathVariable long id,
                                                             @RequestParam(name = "preSec", defaultValue = "5") int preSec,
                                                             @RequestParam(name = "postSec", defaultValue = "30") int postSec) {
        VideoExportService.ExportPlan plan = exportService.planEvent(id, preSec, postSec);
        File file = buildFile(plan);
        String filename = "ainvr-event-" + id + "-" + safeName(plan.did()) + "-"
                + FILE_TIME.format(LocalDateTime.now()) + ".mp4";
        return download(file, filename, plan);
    }

    @GetMapping("/recordings/export/plan")
    public Map<String, Object> rangePlan(@RequestParam("did") String did,
                                         @RequestParam("startMs") long startMs,
                                         @RequestParam("endMs") long endMs) {
        return planJson(exportService.planRange(did, startMs, endMs));
    }

    @GetMapping("/recordings/export")
    public ResponseEntity<StreamingResponseBody> rangeExport(@RequestParam("did") String did,
                                                             @RequestParam("startMs") long startMs,
                                                             @RequestParam("endMs") long endMs) {
        VideoExportService.ExportPlan plan = exportService.planRange(did, startMs, endMs);
        File file = buildFile(plan);
        String filename = "ainvr-" + safeName(plan.did()) + "-"
                + formatMs(plan.startMs()) + "-" + formatMs(plan.endMs()) + ".mp4";
        return download(file, filename, plan);
    }

    private File buildFile(VideoExportService.ExportPlan plan) {
        try {
            return exportService.createExportFile(plan);
        } catch (IOException e) {
            log.warn("连续视频导出失败 did={}：{}", plan.did(), e.toString());
            throw new ApiException(500, "导出失败：" + e.getMessage());
        }
    }

    private ResponseEntity<StreamingResponseBody> download(File file, String filename,
                                                           VideoExportService.ExportPlan plan) {
        StreamingResponseBody body = out -> {
            try (InputStream in = Files.newInputStream(file.toPath())) {
                in.transferTo(out);
                out.flush();
            } catch (IOException e) {
                // 客户端取消/关闭下载连接时无需报错
                log.warn("导出下载中断 {}：{}", filename, e.toString());
            } finally {
                exportService.deleteQuietly(file);
            }
        };
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("video/mp4"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                .contentLength(file.length())
                .header("X-aiNVR-Export-Segments", String.valueOf(plan.segments().size()))
                .header("X-aiNVR-Export-Duration-Ms",
                        String.valueOf(Math.max(0L, plan.clippedEndMs() - plan.clippedStartMs())))
                .body(body);
    }

    private static Map<String, Object> planJson(VideoExportService.ExportPlan plan) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("did", plan.did());
        m.put("startMs", plan.startMs());
        m.put("endMs", plan.endMs());
        m.put("clippedStartMs", plan.clippedStartMs());
        m.put("clippedEndMs", plan.clippedEndMs());
        m.put("durationMs", Math.max(0L, plan.endMs() - plan.startMs()));
        m.put("count", plan.segments().size());
        m.put("estimatedBytes", plan.estimatedBytes());
        List<Map<String, Object>> segs = new ArrayList<>();
        for (VideoExportService.ExportSegment s : plan.segments()) {
            Map<String, Object> sm = new LinkedHashMap<>();
            sm.put("name", s.name());
            sm.put("startMs", s.startMs());
            sm.put("durMs", s.durMs());
            sm.put("size", s.size());
            sm.put("recording", s.recording());
            segs.add(sm);
        }
        m.put("segments", segs);
        return m;
    }

    private static String formatMs(long ms) {
        return FILE_TIME.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault()));
    }

    private static String safeName(String did) {
        String s = did == null ? "camera" : did.trim();
        if (s.isEmpty()) {
            return "camera";
        }
        return s.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
