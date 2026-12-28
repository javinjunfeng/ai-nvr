package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 连续视频导出（事件 + 自定义范围）与摄像头卡自动直播的功能契约测试。
 * 纯静态检查，确保前端入口/接口/样式与后端接口不会被后续改动意外移除。
 */
class ExportAndLiveCardsContractTest {

    private static final Path STATIC = Path.of("src/main/resources/static");

    @Test
    void playbackAndEventExportUiAndApiContractPresent() throws Exception {
        String js = Files.readString(STATIC.resolve("app.js"));
        String html = Files.readString(STATIC.resolve("index.html"));
        String css = Files.readString(STATIC.resolve("style.css"));

        assertTrue(js.contains("function exportEvVideo"), "缺少事件导出函数");
        assertTrue(js.contains("data-evact=\"export\""), "事件卡片缺少导出视频按钮");
        assertTrue(js.contains("api/events/' + id + '/export/plan"), "事件导出缺少预检调用");
        assertTrue(js.contains("api/events/' + id + '/export"), "事件导出缺少下载调用");
        assertTrue(js.contains("function exportPbRange"), "缺少自定义范围导出函数");
        assertTrue(js.contains("api/recordings/export/plan?did="), "自定义导出缺少预检调用");
        assertTrue(js.contains("api/recordings/export?did="), "自定义导出缺少下载调用");
        assertTrue(js.contains("$('btnPbExport').addEventListener('click', exportPbRange)"), "缺少导出按钮绑定");
        assertTrue(js.contains("btnEvSnapshotExport"), "快照弹层缺少导出按钮绑定");

        assertTrue(html.contains("id=\"pbExportBar\""), "回放页缺少导出工具条");
        assertTrue(html.contains("id=\"pbExpStart\"") && html.contains("id=\"pbExpEnd\""), "缺少导出起止时间输入");
        assertTrue(html.contains("id=\"btnPbExport\""), "缺少回放导出按钮");
        assertTrue(html.contains("id=\"btnEvSnapshotExport\""), "快照弹层缺少导出按钮");
        assertTrue(css.contains(".pb-export"), "缺少导出工具条样式");
    }

    @Test
    void cameraCardsAutoLiveContractPresent() throws Exception {
        String js = Files.readString(STATIC.resolve("app.js"));
        String html = Files.readString(STATIC.resolve("index.html"));
        String css = Files.readString(STATIC.resolve("style.css"));

        assertTrue(js.contains("function refreshCardLiveFrames"), "缺少摄像头卡实时画面轮询函数");
        assertTrue(js.contains("function startCardLive") && js.contains("function stopCardLive"),
                "缺少摄像头卡实时画面启停函数");
        assertTrue(js.contains("api/frame-stream/' + encodeURIComponent(did)"), "卡片应使用连续视频流 /api/frame-stream/{did}");
        assertTrue(js.contains("CARD_LIVE_INTERVAL_MS"), "缺少卡片流巡检间隔");
        assertTrue(js.contains("function stopCardStream"), "缺少卡片视频流断开逻辑");
        assertTrue(js.contains("dev.sleeping === true"), "实时画面应跳过休眠设备");
        assertTrue(js.contains("document.hidden"), "页面不可见时应停止实时请求");
        assertTrue(js.contains("if (name === 'cameras')"), "切页时应启停卡片实时画面");
        assertTrue(html.contains("id=\"setCardSnap\""), "外观设置应保留摄像头卡画面开关");
        assertTrue(html.contains("摄像头卡实时画面"), "设置项应说明实时画面能力");
        assertTrue(css.contains(".cam-media-tag"), "缺少卡顶实时标记样式");
    }
}
