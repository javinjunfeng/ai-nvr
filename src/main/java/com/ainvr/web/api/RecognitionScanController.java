package com.ainvr.web.api;

import com.ainvr.web.service.RecognitionScanService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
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
                                          @RequestParam(name = "createEvent", defaultValue = "true") boolean createEvent,
                                          @RequestParam(name = "includeImage", defaultValue = "false") boolean includeImage,
                                          @RequestBody(required = false) ScanRequest req) {
        boolean save = createEvent && (req == null || !Boolean.FALSE.equals(req.createEvent()));
        boolean highRes = req == null || !Boolean.FALSE.equals(req.highRes());
        return scanService.scanDevice(did, save, highRes, includeImage);
    }

    @PostMapping("/scan")
    public Map<String, Object> scan(@RequestParam(name = "createEvent", defaultValue = "true") boolean createEvent,
                                    @RequestParam(name = "includeImage", defaultValue = "false") boolean includeImage,
                                    @RequestBody(required = false) ScanRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请提供 did 或 imageBase64");
        }
        if (req.imageBase64() != null && !req.imageBase64().isBlank()) {
            byte[] jpeg = decodeBase64(req.imageBase64());
            boolean save = createEvent && !Boolean.FALSE.equals(req.createEvent());
            return scanService.scanImage(jpeg, req.did(), req.deviceName(), save, false);
        }
        if (req.did() != null && !req.did().isBlank()) {
            return scanDevice(req.did(), createEvent, includeImage, req);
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
            byte[] out = Base64.getDecoder().decode(s.replaceAll("\\s+", ""));
            if (out.length == 0) {
                throw new IllegalArgumentException("empty");
            }
            return out;
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("图片 Base64 内容无效");
        }
    }
}
