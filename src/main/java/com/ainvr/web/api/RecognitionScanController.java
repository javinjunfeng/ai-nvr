package com.ainvr.web.api;

import com.ainvr.store.EventStore;
import com.ainvr.web.service.RecognitionScanService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Base64;
import java.util.Map;

/**
 * 身份识别手动/外部触发接口（v2.5.0 P3）：
 *
 * <ul>
 *   <li>{@code POST /api/ai/recognition/scan/{did}}：对指定摄像头取一帧做识别，
 *       默认写入一条事件（createEvent 可关）；highRes=true 使用全分辨率截帧；</li>
 *   <li>{@code POST /api/ai/recognition/scan}：外部传入图片或指定 did 触发识别。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/ai/recognition")
public class RecognitionScanController {

    private final RecognitionScanService scanService;

    public RecognitionScanController(RecognitionScanService scanService) {
        this.scanService = scanService;
    }

    public record ScanRequest(Boolean createEvent, Boolean highRes, String did,
                              String deviceName, String imageBase64) {
    }

    @PostMapping("/scan/{did}")
    public Map<String, Object> scanDevice(@PathVariable String did,
                                          @RequestBody(required = false) ScanRequest req) {
        boolean createEvent = req == null || req.createEvent() == null || req.createEvent();
        boolean highRes = req == null || req.highRes() == null || req.highRes();
        return scanService.scanDevice(did, createEvent, highRes);
    }

    @PostMapping("/scan")
    public Map<String, Object> scan(@RequestBody(required = false) ScanRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请提供 did 或 imageBase64");
        }
        boolean createEvent = req.createEvent() == null || req.createEvent();
        if (req.imageBase64() != null && !req.imageBase64().isBlank()) {
            byte[] jpeg = decodeBase64(req.imageBase64());
            return scanService.scanImage(jpeg, req.did(), req.deviceName(), createEvent, false);
        }
        if (req.did() != null && !req.did().isBlank()) {
            boolean highRes = req.highRes() == null || req.highRes();
            return scanService.scanDevice(req.did(), createEvent, highRes);
        }
        throw ApiException.badRequest("请提供 did 或 imageBase64");
    }

    private static byte[] decodeBase64(String raw) {
        String s = raw.trim();
        int comma = s.indexOf(',');
        if (s.startsWith("data:") && comma > 0) {
            s = s.substring(comma + 1);
        }
        try {
            byte[] out = Base64.getMimeDecoder().decode(s);
            if (out.length == 0) {
                throw new IllegalArgumentException("empty");
            }
            return out;
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("图片 Base64 内容无效");
        }
    }
}
