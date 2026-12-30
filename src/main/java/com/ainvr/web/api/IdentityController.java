package com.ainvr.web.api;

import com.ainvr.store.ClipStore;
import com.ainvr.store.EventStore;
import com.ainvr.store.IdentityStore;
import com.ainvr.store.IdentityStore.Identity;
import com.ainvr.store.IdentityStore.Sample;
import com.ainvr.web.service.AiDetectService;
import com.ainvr.web.service.CatRecognitionService;
import com.ainvr.web.service.FaceRecognitionService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 家庭成员身份库接口（v2.5.0）：身份的增删改查、从上传图片/事件快照注册人脸样本。
 */
@RestController
@RequestMapping("/api")
public class IdentityController {

    private final IdentityStore identities;
    private final EventStore events;
    private final FaceRecognitionService faceRecognition;
    private final CatRecognitionService catRecognition;
    private final AiDetectService aiDetectService;

    public IdentityController(IdentityStore identities, EventStore events,
                              FaceRecognitionService faceRecognition,
                              CatRecognitionService catRecognition,
                              AiDetectService aiDetectService) {
        this.identities = identities;
        this.events = events;
        this.faceRecognition = faceRecognition;
        this.catRecognition = catRecognition;
        this.aiDetectService = aiDetectService;
    }

    @GetMapping("/identities")
    public Map<String, Object> list() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Identity id : identities.list()) {
            list.add(present(id));
        }
        Map<String, Object> model = new LinkedHashMap<>(faceRecognition.status());
        model.putAll(catRecognition.status());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("list", list);
        m.put("total", list.size());
        m.put("model", model);
        return m;
    }

    public record CreateRequest(String name, String kind) {
    }

    @PostMapping("/identities")
    public Map<String, Object> create(@RequestBody(required = false) CreateRequest req) {
        try {
            Identity id = identities.create(req == null ? null : req.name(),
                    req == null ? null : req.kind());
            return present(id);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    public record UpdateRequest(String name, Boolean enabled, Double threshold) {
    }

    @PutMapping("/identities/{id}")
    public Map<String, Object> update(@PathVariable String id,
                                      @RequestBody(required = false) UpdateRequest req) {
        try {
            Identity updated = identities.update(id,
                            req == null ? null : req.name(),
                            req == null ? null : req.enabled(),
                            req == null ? null : req.threshold())
                    .orElseThrow(() -> ApiException.notFound("身份不存在：" + id));
            return present(updated);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    @DeleteMapping("/identities/{id}")
    public Map<String, Object> delete(@PathVariable String id) {
        if (!identities.delete(id)) {
            throw ApiException.notFound("身份不存在：" + id);
        }
        return Map.of("deleted", id);
    }

    public record SampleRequest(String imageBase64, Long eventId) {
    }

    /** 添加识别样本：优先使用 eventId 对应的事件快照，否则解码 imageBase64。 */
    @PostMapping("/identities/{id}/samples")
    public Map<String, Object> addSample(@PathVariable String id,
                                         @RequestBody(required = false) SampleRequest req) {
        if (identities.get(id).isEmpty()) {
            throw ApiException.notFound("身份不存在：" + id);
        }
        if (req == null) {
            throw ApiException.badRequest("缺少样本图片来源");
        }
        byte[] jpeg;
        String source;
        EventStore.AlarmEvent event = null;
        if (req.eventId() != null) {
            event = events.find(req.eventId()).orElse(null);
            try {
                jpeg = events.snapshot(req.eventId());
            } catch (Exception e) {
                throw new ApiException(500, "读取事件快照失败：" + e.getMessage());
            }
            if (jpeg == null || jpeg.length == 0) {
                throw ApiException.notFound("该事件没有可用快照：id=" + req.eventId());
            }
            source = "event#" + req.eventId();
        } else if (req.imageBase64() != null && !req.imageBase64().isBlank()) {
            jpeg = decodeBase64Image(req.imageBase64());
            source = "upload";
        } else {
            throw ApiException.badRequest("请提供 imageBase64 或 eventId");
        }
        Identity ident = identities.get(id).orElseThrow(
                () -> ApiException.notFound("身份不存在：" + id));
        if ("cat".equals(ident.kind())) {
            return addCatSample(ident, jpeg, source);
        }
        FaceRecognitionService.EnrollResult r;
        try {
            r = faceRecognition.enroll(id, jpeg, source);
        } catch (ApiException fullFrameError) {
            // 监控远景中的人脸在整帧缩放到 640 后可能只剩几像素：
            // 先按人员框裁剪放大再试一次，仍失败才把原始错误返回给前端。
            r = null;
            List<Map<String, Object>> detections = event == null || event.detections() == null
                    ? List.of() : event.detections();
            if (detections.stream().noneMatch(d -> "person".equals(d.get("type")))) {
                try {
                    detections = aiDetectService.detectObjects(jpeg);
                } catch (Exception ignored) {
                    detections = List.of();
                }
            }
            for (Map<String, Object> detection : detections) {
                if (!"person".equals(detection.get("type"))) {
                    continue;
                }
                float[] box = boxOf(detection);
                if (box == null) {
                    continue;
                }
                try {
                    r = faceRecognition.enrollRegion(id, jpeg, box, source + "-region");
                    break;
                } catch (ApiException ignored) {
                    // 继续尝试画面中的下一个人
                }
            }
            if (r == null) {
                throw fullFrameError;
            }
        }
        return sampleResult(id, r);
    }

    private Map<String, Object> sampleResult(String identityId, FaceRecognitionService.EnrollResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("sampleId", r.sample().id());
        m.put("faceCount", r.faceCount());
        m.put("faceScore", Math.round(r.faceScore() * 1000) / 1000.0);
        m.put("identity", present(identities.get(identityId).orElseThrow()));
        return m;
    }

    private static float[] boxOf(Map<String, Object> detection) {
        Object boxObj = detection.get("box");
        if (!(boxObj instanceof List<?> box) || box.size() != 4) {
            return null;
        }
        try {
            return new float[]{
                    ((Number) box.get(0)).floatValue(), ((Number) box.get(1)).floatValue(),
                    ((Number) box.get(2)).floatValue(), ((Number) box.get(3)).floatValue()};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 猫样本注册：先用粗目标检测定位最大猫框，再交给猫特征模型注册。 */
    private Map<String, Object> addCatSample(Identity ident, byte[] jpeg, String source) {
        List<Map<String, Object>> dets;
        try {
            dets = aiDetectService.detectObjects(jpeg);
        } catch (Exception e) {
            throw ApiException.badRequest("目标检测失败：" + e.getMessage());
        }
        float[] bestBox = null;
        double bestArea = 0;
        for (Map<String, Object> d : dets) {
            if (!"pet".equals(d.get("type")) || !"cat".equals(d.get("label"))) {
                continue;
            }
            Object boxObj = d.get("box");
            if (!(boxObj instanceof List<?> box) || box.size() != 4) {
                continue;
            }
            float top = ((Number) box.get(0)).floatValue();
            float left = ((Number) box.get(1)).floatValue();
            float bottom = ((Number) box.get(2)).floatValue();
            float right = ((Number) box.get(3)).floatValue();
            double area = Math.max(0, bottom - top) * Math.max(0, right - left);
            if (area > bestArea) {
                bestArea = area;
                bestBox = new float[]{top, left, bottom, right};
            }
        }
        if (bestBox == null) {
            throw ApiException.badRequest("未检测到可用猫（请确保画面中有清晰的猫，且已下载 AI 目标检测模型）");
        }
        CatRecognitionService.EnrollResult r =
                catRecognition.enroll(ident.id(), jpeg, bestBox, source);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        m.put("sampleId", r.sample().id());
        m.put("faceCount", 1);
        m.put("faceScore", r.boxScore());
        m.put("identity", present(identities.get(ident.id()).orElseThrow()));
        return m;
    }

    @DeleteMapping("/identities/{id}/samples/{sampleId}")
    public Map<String, Object> removeSample(@PathVariable String id,
                                            @PathVariable String sampleId) {
        if (!identities.removeSample(id, sampleId)) {
            throw ApiException.notFound("样本不存在");
        }
        return Map.of("deleted", sampleId, "identity", present(identities.get(id).orElse(null)));
    }

    @GetMapping("/identities/{id}/samples/{sampleId}/thumb")
    public ResponseEntity<byte[]> thumb(@PathVariable String id, @PathVariable String sampleId) {
        byte[] jpeg = identities.sampleThumb(id, sampleId);
        if (jpeg == null) {
            throw ApiException.notFound("样本缩略图不存在");
        }
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentLength(jpeg.length)
                .body(jpeg);
    }

    private Map<String, Object> present(Identity id) {
        if (id == null) {
            return null;
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id.id());
        m.put("name", id.name());
        m.put("kind", id.kind());
        m.put("enabled", id.enabled());
        m.put("threshold", id.threshold());
        m.put("createdAt", id.createdAt());
        m.put("updatedAt", id.updatedAt());
        List<Map<String, Object>> samples = new ArrayList<>();
        for (Sample s : id.samples()) {
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", s.id());
            one.put("source", s.source());
            one.put("createdAt", s.createdAt());
            one.put("thumbUrl", "/api/identities/" + id.id() + "/samples/" + s.id() + "/thumb");
            samples.add(one);
        }
        m.put("sampleCount", samples.size());
        m.put("samples", samples);
        return m;
    }

    private static byte[] decodeBase64Image(String raw) {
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
