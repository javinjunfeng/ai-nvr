package com.ainvr.web.api;

import com.ainvr.web.service.AudioCaptionService;
import com.ainvr.web.service.AudioCaptionService.CaptionCue;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 音频字幕查询、导出和实时 SSE 推送接口。 */
@RestController
@RequestMapping("/api/audio")
public class AudioCaptionController {

    private final AudioCaptionService captions;

    public AudioCaptionController(AudioCaptionService captions) {
        this.captions = captions;
    }

    @GetMapping("/captions")
    public Map<String, Object> list(@RequestParam String did,
                                    @RequestParam(required = false) Long fromMs,
                                    @RequestParam(required = false) Long toMs,
                                    @RequestParam(defaultValue = "500") int limit) {
        List<CaptionCue> items = captions.query(did, fromMs, toMs, limit);
        return Map.of("did", did, "items", items.stream().map(CaptionCue::asMap).toList(),
                "total", items.size());
    }

    @GetMapping("/captions.vtt")
    public ResponseEntity<byte[]> vtt(@RequestParam String did,
                                      @RequestParam(required = false) Long fromMs,
                                      @RequestParam(required = false) Long toMs,
                                      @RequestParam(defaultValue = "5000") int limit) {
        return text(captions.webVtt(did, fromMs, toMs, limit), "text/vtt", "captions.vtt");
    }

    @GetMapping("/captions.srt")
    public ResponseEntity<byte[]> srt(@RequestParam String did,
                                      @RequestParam(required = false) Long fromMs,
                                      @RequestParam(required = false) Long toMs,
                                      @RequestParam(defaultValue = "5000") int limit) {
        return text(captions.srt(did, fromMs, toMs, limit), "application/x-subrip", "captions.srt");
    }

    @GetMapping(value = "/stream/{did}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@PathVariable String did) {
        SseEmitter emitter = captions.subscribe(did);
        if (emitter == null) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "did 不能为空");
        }
        return emitter;
    }

    private static ResponseEntity<byte[]> text(String body, String type, String name) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, type + ";charset=UTF-8")
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + name + "\"")
                .cacheControl(org.springframework.http.CacheControl.noCache())
                .body(body.getBytes(StandardCharsets.UTF_8));
    }
}
