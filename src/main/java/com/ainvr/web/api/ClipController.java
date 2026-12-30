package com.ainvr.web.api;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.ClipSettings;
import com.ainvr.web.service.EventClipService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 事件独立成片接口（v2.4.0）。
 *
 * <ul>
 *   <li>{@code GET /api/events/{id}/clip/status}：查询成片状态</li>
 *   <li>{@code POST /api/events/{id}/clip}：按需生成 / 重新生成</li>
 *   <li>{@code GET /api/events/{id}/clip}：播放 / 下载已就绪片段</li>
 *   <li>{@code DELETE /api/events/{id}/clip}：删除片段</li>
 *   <li>{@code GET/PUT /api/events/clip/config}：成片参数（开关/自动/前摇/后延/容量）</li>
 * </ul>
 */
@RestController
@RequestMapping("/api")
public class ClipController {

    private static final Logger log = LoggerFactory.getLogger(ClipController.class);

    private final EventClipService clipService;
    private final AppSettingsStore settingsStore;

    public ClipController(EventClipService clipService, AppSettingsStore settingsStore) {
        this.clipService = clipService;
        this.settingsStore = settingsStore;
    }

    @GetMapping("/events/{id}/clip/status")
    public Map<String, Object> status(@PathVariable long id) {
        return clipService.statusMap(id);
    }

    public record ClipRequest(Integer preSec, Integer postSec, Boolean force) {
    }

    @PostMapping("/events/{id}/clip")
    public Map<String, Object> create(@PathVariable long id,
                                      @RequestBody(required = false) ClipRequest req) {
        boolean force = req != null && Boolean.TRUE.equals(req.force());
        return clipService.requestClip(id, req == null ? null : req.preSec(),
                req == null ? null : req.postSec(), force);
    }

    @GetMapping("/events/{id}/clip")
    public ResponseEntity<StreamingResponseBody> download(@PathVariable long id,
                                                          @RequestHeader(value = HttpHeaders.RANGE,
                                                                  required = false) String range) {
        File file = clipService.readyFile(id);
        if (file == null) {
            throw ApiException.notFound("事件片段尚未生成或已过期，请先生成");
        }
        long length = file.length();
        String filename = "ainvr-event-" + id + "-clip.mp4";
        ByteRange byteRange = parseRange(range, length);
        if (byteRange == null && range != null && !range.isBlank()) {
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE)
                    .header(HttpHeaders.CONTENT_RANGE, "bytes */" + length)
                    .header(HttpHeaders.ACCEPT_RANGES, "bytes")
                    .build();
        }
        long start = byteRange == null ? 0 : byteRange.start();
        long end = byteRange == null ? Math.max(0, length - 1) : byteRange.end();
        long contentLength = length == 0 ? 0 : end - start + 1;
        StreamingResponseBody body = out -> {
            try (java.io.InputStream in = Files.newInputStream(file.toPath())) {
                skipFully(in, start);
                byte[] buffer = new byte[64 * 1024];
                long remaining = contentLength;
                while (remaining > 0) {
                    int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (read < 0) break;
                    out.write(buffer, 0, read);
                    remaining -= read;
                }
                out.flush();
            } catch (IOException e) {
                log.debug("事件片段下载中断 id={}：{}", id, e.toString());
            }
        };
        ResponseEntity.BodyBuilder response = byteRange == null
                ? ResponseEntity.ok()
                : ResponseEntity.status(HttpStatus.PARTIAL_CONTENT);
        response.header(HttpHeaders.ACCEPT_RANGES, "bytes")
                .contentType(MediaType.parseMediaType("video/mp4"))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "inline; filename*=UTF-8''" + URLEncoder.encode(filename, StandardCharsets.UTF_8))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentLength(contentLength);
        if (byteRange != null) {
            response.header(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + end + "/" + length);
        }
        return response
                .body(body);
    }

    private static void skipFully(java.io.InputStream in, long bytes) throws IOException {
        long remaining = bytes;
        while (remaining > 0) {
            long skipped = in.skip(remaining);
            if (skipped > 0) {
                remaining -= skipped;
                continue;
            }
            if (in.read() < 0) break;
            remaining--;
        }
    }

    private static ByteRange parseRange(String header, long length) {
        if (header == null || header.isBlank()) return null;
        if (length <= 0 || !header.startsWith("bytes=")) return null;
        String value = header.substring("bytes=".length()).split(",", 2)[0].trim();
        int dash = value.indexOf('-');
        if (dash < 0) return null;
        try {
            String first = value.substring(0, dash).trim();
            String last = value.substring(dash + 1).trim();
            long start;
            long end;
            if (first.isEmpty()) {
                long suffix = Long.parseLong(last);
                if (suffix <= 0) return null;
                start = Math.max(0, length - suffix);
                end = length - 1;
            } else {
                start = Long.parseLong(first);
                end = last.isEmpty() ? length - 1 : Long.parseLong(last);
                if (start < 0 || start >= length || end < start) return null;
                end = Math.min(end, length - 1);
            }
            return new ByteRange(start, end);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private record ByteRange(long start, long end) {}

    @DeleteMapping("/events/{id}/clip")
    public Map<String, Object> delete(@PathVariable long id) {
        boolean deleted = clipService.deleteClip(id);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("deleted", deleted);
        return m;
    }

    @GetMapping("/events/clip/config")
    public ClipSettings config() {
        return settingsStore.clipSettings();
    }

    public record ClipConfigRequest(Boolean enabled, Boolean auto, Integer preSec,
                                    Integer postSec, Integer maxTotalMB, String dir) {
    }

    @PutMapping("/events/clip/config")
    public ClipSettings updateConfig(@RequestBody(required = false) ClipConfigRequest req) {
        ClipSettings cur = settingsStore.clipSettings();
        String dir = req == null || req.dir() == null ? cur.dir() : validateDir(req.dir());
        ClipSettings next = new ClipSettings(
                req == null || req.enabled() == null ? cur.enabled() : req.enabled(),
                req == null || req.auto() == null ? cur.auto() : req.auto(),
                req == null || req.preSec() == null ? cur.preSec() : req.preSec(),
                req == null || req.postSec() == null ? cur.postSec() : req.postSec(),
                req == null || req.maxTotalMB() == null ? cur.maxTotalMB() : req.maxTotalMB(),
                dir);
        if (req != null && req.preSec() != null && (req.preSec() < 0 || req.preSec() > 60)) {
            throw ApiException.badRequest("preSec 必须在 0..60 秒之间");
        }
        if (req != null && req.postSec() != null && (req.postSec() < 5 || req.postSec() > 120)) {
            throw ApiException.badRequest("postSec 必须在 5..120 秒之间");
        }
        if (req != null && req.maxTotalMB() != null
                && (req.maxTotalMB() < 100 || req.maxTotalMB() > 102400)) {
            throw ApiException.badRequest("maxTotalMB 必须在 100..102400 MB 之间");
        }
        settingsStore.saveClipSettings(next);
        return settingsStore.clipSettings();
    }

    /** 校验独立成片目录：空白表示使用默认目录；否则必须是可创建/可写的绝对路径。 */
    private static String validateDir(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        java.nio.file.Path p;
        try {
            p = java.nio.file.Paths.get(s);
        } catch (Exception e) {
            throw ApiException.badRequest("成片目录路径无效：" + e.getMessage());
        }
        if (!p.isAbsolute()) {
            throw ApiException.badRequest("成片目录必须是绝对路径（如 /vol3/clips）");
        }
        p = p.normalize();
        try {
            if (java.nio.file.Files.exists(p) && !java.nio.file.Files.isDirectory(p)) {
                throw ApiException.badRequest("成片目录路径已被文件占用：" + p);
            }
            java.nio.file.Files.createDirectories(p);
            if (!java.nio.file.Files.isWritable(p)) {
                throw ApiException.badRequest("成片目录不可写：" + p);
            }
        } catch (ApiException e) {
            throw e;
        } catch (Exception e) {
            throw ApiException.badRequest("成片目录无法创建或不可写：" + p + "（" + e.getMessage() + "）");
        }
        return p.toString();
    }
}
