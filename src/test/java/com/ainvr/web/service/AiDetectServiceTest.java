package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.ainvr.store.DataDir;
import com.ainvr.store.EventStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * v2.1.0 A2 本地 AI 检测：模型加载 + 推理管线冒烟（真实跑一次 ONNX 推理）。
 * 断言只要求「管线可用、返回结构正确」，不依赖具体画面内容（合成图不一定检出目标）。
 *
 * <p>v2.1.1 起模型不再内置进 jar（改为按需下载到数据目录），本测试把仓库根
 * {@code models/} 下的模型文件复制到临时 DataDir，走真实加载路径。</p>
 */
class AiDetectServiceTest {

    @TempDir
    Path tmp;

    private static final Path REPO_MODEL =
            Path.of("models", "ssd_mobilenet_v1_10.onnx");

    @Test
    void cannotBindOutsideOrAmbiguousFacesToTrackedPeople() {
        var person = new LinkedHashMap<String, Object>(Map.of("type", "person", "box", List.of(0, 0, 1, 0.5)));
        var overlapping = new LinkedHashMap<String, Object>(Map.of("type", "person", "box", List.of(0, 0.2, 1, 0.8)));
        var outside = new FaceRecognitionService.FaceMatch(85, 20, 10, 10, 0.95f, 100, 100, true, "x", "甲", 0.81, 0.3);
        var inside = new FaceRecognitionService.FaceMatch(25, 20, 10, 10, 0.95f, 100, 100, true, "y", "乙", 0.85, 0.3);
        var second = new FaceRecognitionService.FaceMatch(5, 20, 10, 10, 0.95f, 100, 100, true, "z", "丙", 0.8, 0.3);
        List<Map<String, Object>> people = new ArrayList<>(List.of(person, overlapping));
        AiDetectService.mergeFaces(people, List.of(outside, inside), false);
        assertTrue(EventIdentities.list(people).isEmpty());
        AiDetectService.mergeFaces(List.of(person), List.of(inside, second), false);
        assertTrue(EventIdentities.list(people).isEmpty());
        AiDetectService.mergeFaces(people, List.of(outside), true);
        assertEquals(3, people.size());
        assertEquals("face", people.get(2).get("label"));
        assertEquals("甲", people.get(2).get("identityName"));
        assertTrue(EventIdentities.list(people.subList(0, 2)).isEmpty());
    }

    @Test
    void catMatchesUseTheirOwnBoxEvenWhenAnotherBoxIsInvalidOrSkipped() {
        Map<String, Object> invalid = Map.of("type", "pet", "label", "cat");
        var first = new LinkedHashMap<String, Object>(Map.of("type", "pet", "label", "cat", "box", List.of(0, 0, 1, 0.5)));
        var second = new LinkedHashMap<String, Object>(Map.of("type", "pet", "label", "cat", "box", List.of(0, 0.5, 1, 1)));
        var match = new CatRecognitionService.CatMatch(0, 0.5f, 1, 1, true, "cat1", "花花", 0.89, 0.1);
        AiDetectService.mergeCats(List.of(invalid, first, second), List.of(match));
        assertTrue(EventIdentities.list(List.of(invalid, first)).isEmpty());
        assertEquals("花花", second.get("identityName"));
    }

    @Test
    void mergesReplacePendingWorkAndStaleResultsAreIgnoredUnderLoad() throws Exception {
        EventStore events = new EventStore(tmp);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        List<Integer> frames = new ArrayList<>();
        AiDetectService service = new AiDetectService(new AppSettingsStore(tmp), events) {
            @Override
            public List<Map<String, Object>> detect(byte[] jpeg) throws IOException {
                int frame = jpeg[0];
                frames.add(frame);
                if (frame == 1) {
                    started.countDown();
                    try {
                        if (!resume.await(10, TimeUnit.SECONDS)) {
                            throw new IOException("等待合并超时");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
                return List.of(Map.of("type", frame == 1 ? "person" : "pet"));
            }
        };
        service.register();
        try {
            events.addOrMergeMotion("cam", "门口", "运动", 1, new byte[]{1}, 60_000);
            assertTrue(started.await(5, TimeUnit.SECONDS));
            for (int frame = 2; frame <= 30; frame++) {
                events.addOrMergeMotion("cam", "门口", "运动", 1, new byte[]{(byte) frame}, 60_000);
            }
            assertEquals(1, service.status().get("pending"));
            for (int index = 0; index < 16; index++) {
                events.add("other", "客厅", "motion", "info", "运动", 1, new byte[]{99}, List.of());
            }
            assertEquals(16, service.status().get("pending"));
            events.addOrMergeMotion("cam", "门口", "运动", 1, new byte[]{31}, 60_000);
            events.delete(2);
            events.refine(3, "vehicle", List.of());
        } finally {
            resume.countDown();
            service.shutdown();
        }
        assertEquals(15, frames.size());
        assertEquals(List.of(1, 31), frames.subList(0, 2));
        assertEquals("pet", events.find(1).orElseThrow().type());
        assertEquals("vehicle", events.find(3).orElseThrow().type());
        assertEquals("motion", events.find(17).orElseThrow().type());
    }

    @Test
    void refinementChecksSnapshotVersionAndPreservesHandledFlag() {
        EventStore events = new EventStore(tmp);
        var initial = events.addOrMergeMotion("cam", "门口", "运动", 1, new byte[]{1}, 60_000);
        var merged = events.addOrMergeMotion("cam", "门口", "运动", 1, new byte[]{2}, 60_000);
        assertTrue(events.refineIfCurrent(initial.id(), initial.repeat(), "person", List.of()).isEmpty());
        events.markHandled(merged.id(), true);
        assertTrue(events.refineIfCurrent(merged.id(), merged.repeat(), "pet", List.of()).orElseThrow().handled());
        assertEquals("pet", new EventStore(tmp).find(merged.id()).orElseThrow().type());
    }

    @Test
    void retriesFaceRecognitionWithHighResolutionSnapshotWhenLowResolutionMisses() throws Exception {
        AppSettingsStore settings = new AppSettingsStore(tmp);
        settings.saveRecognitionSettings(new com.ainvr.store.RecognitionSettings(true, 0.55, 0.05, 16));
        EventStore events = new EventStore(tmp.resolve("events"));
        FaceRecognitionService faces = Mockito.mock(FaceRecognitionService.class);
        SnapshotService snapshots = Mockito.mock(SnapshotService.class);
        byte[] lowResolution = {1};
        byte[] highResolution = {2};
        when(faces.recognize(any())).thenReturn(List.of());
        when(snapshots.capture("cam")).thenReturn(highResolution);

        AiDetectService service = new AiDetectService(settings, events, faces, null, snapshots) {
            @Override
            public List<Map<String, Object>> detect(byte[] jpeg) {
                return List.of(new LinkedHashMap<>(Map.of("type", "person", "score", 0.8)));
            }

            @Override
            public List<Map<String, Object>> detectAndRecognize(byte[] jpeg) {
                if (jpeg == highResolution) {
                    Map<String, Object> identified = new LinkedHashMap<>();
                    identified.put("type", "person");
                    identified.put("score", 0.95);
                    identified.put("identityKind", "person");
                    identified.put("identityId", "child");
                    identified.put("identityName", "宝宝");
                    return List.of(identified);
                }
                return List.of();
            }
        };
        service.register();
        try {
            EventStore.AlarmEvent created = events.addOrMergeMotion(
                    "cam", "客厅", "运动", 0.8, lowResolution, 0);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            EventStore.AlarmEvent refined;
            do {
                refined = events.find(created.id()).orElseThrow();
                if (!"motion".equals(refined.type())) {
                    break;
                }
                Thread.sleep(20);
            } while (System.nanoTime() < deadline);

            assertEquals("person", refined.type());
            assertEquals("宝宝", refined.detections().get(0).get("identityName"));
            verify(snapshots).capture("cam");
        } finally {
            service.shutdown();
        }
    }

    /** 把模型放到临时数据目录并让 DataDir 指向它（测试结束自动清理）。 */
    private void prepareModelInDataDir() throws Exception {
        assertTrue(java.nio.file.Files.isRegularFile(REPO_MODEL),
                "仓库根 models/ 下缺少模型文件（推理冒烟需要）");
        Path dataDir = tmp.resolve("data");
        java.nio.file.Files.createDirectories(dataDir.resolve("models"));
        java.nio.file.Files.copy(REPO_MODEL, dataDir.resolve("models")
                .resolve("ssd_mobilenet_v1_10.onnx"));
        System.setProperty("ainvr.data.dir", dataDir.toString());
        DataDir.resetForTest();
    }

    private static byte[] jpegOf(BufferedImage img) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "jpg", out);
        return out.toByteArray();
    }

    @Test
    void detectRunsOnBuiltInModelAndReturnsWellFormedDetections() throws Exception {
        prepareModelInDataDir();
        try {
            AppSettingsStore settings = new AppSettingsStore(tmp);
            EventStore events = new EventStore(tmp.resolve("events"));
            AiDetectService svc = new AiDetectService(settings, events);

            // 合成 640x360 图像（纯色渐变 + 矩形），不预设检出结果，仅验证管线
            BufferedImage img = new BufferedImage(640, 360, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = img.createGraphics();
            for (int x = 0; x < 640; x++) {
                g.setColor(new Color(x % 255, (x * 2) % 255, (x * 3) % 255));
                g.drawLine(x, 0, x, 360);
            }
            g.setColor(Color.WHITE);
            g.fillRect(200, 100, 120, 200);
            g.dispose();

            List<Map<String, Object>> dets = svc.detect(jpegOf(img));
            assertNotNull(dets);
            for (Map<String, Object> d : dets) {
                // 结构校验：type 限于 person/vehicle/pet，分数与框坐标在合理范围
                assertTrue(d.get("type") instanceof String t
                        && List.of("person", "vehicle", "pet").contains(t));
                double score = (Double) d.get("score");
                assertTrue(score >= 0.5);
                @SuppressWarnings("unchecked")
                List<Number> box = (List<Number>) d.get("box");
                assertEquals(4, box.size());
                for (Number v : box) {
                    assertTrue(v.doubleValue() >= 0.0 && v.doubleValue() <= 1.0);
                }
            }
        } finally {
            System.clearProperty("ainvr.data.dir");
            DataDir.resetForTest();
        }
    }

    @Test
    void disabledSettingsSkipDetection() throws Exception {
        AppSettingsStore settings = new AppSettingsStore(tmp);
        settings.saveAi(false, null);
        EventStore events = new EventStore(tmp.resolve("events"));
        AiDetectService svc = new AiDetectService(settings, events);

        BufferedImage img = new BufferedImage(64, 64, BufferedImage.TYPE_INT_RGB);
        List<Map<String, Object>> dets = svc.detect(jpegOf(img));
        assertEquals(List.of(), dets);
    }

    @Test
    void statusReportsConfiguration() {
        AppSettingsStore settings = new AppSettingsStore(tmp);
        EventStore events = new EventStore(tmp.resolve("events"));
        AiDetectService svc = new AiDetectService(settings, events);
        Map<String, Object> st = svc.status();
        assertEquals(true, st.get("enabled"));
        assertEquals(0.5, ((Number) st.get("minScore")).doubleValue(), 1e-9);
        // v2.1.1 模型状态字段：状态取值合法（旧构建残留内置模型时可为 ready），并给出默认下载地址
        assertTrue(List.of("missing", "ready").contains(st.get("modelState")),
                "modelState 取值异常：" + st.get("modelState"));
        assertNotNull(st.get("defaultModelUrl"));
        assertNotNull(st.get("modelPath"));
    }
}
