package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** v2.5.4 回放底部事件/录像时间轴：左右滑动、局部缩放与保留项 0=不限制 前端契约。 */
class PlaybackTimelineContractTest {

    private static final Path STATIC = Path.of("src/main/resources/static");

    @Test
    void playbackTimelineSwipeZoomAndRetentionZeroContractPresent() throws Exception {
        String js = Files.readString(STATIC.resolve("app.js"));
        String html = Files.readString(STATIC.resolve("index.html"));
        String css = Files.readString(STATIC.resolve("style.css"));

        assertTrue(html.contains("data-zoom=\"15\"") && html.contains("data-zoom=\"5\""),
                "缺少更细粒度的局部放大档位（15分钟/5分钟）");
        assertTrue(html.contains("id=\"pbZoomIn\"") && html.contains("id=\"pbZoomOut\""),
                "缺少时间轴放大/缩小按钮");
        assertTrue(html.contains("id=\"tlHint\""), "缺少时间轴滑动/缩放手势说明");
        assertTrue(js.contains("function pbZoomAt") && js.contains("pbZoomAt(factor, t)"),
                "缺少按指针位置局部缩放逻辑");
        assertTrue(js.contains("pointerdown") && js.contains("setPointerCapture"),
                "缺少时间轴左右拖动/滑动平移逻辑");
        assertTrue(js.contains("addEventListener('wheel'") && js.contains("touches.length === 2"),
                "缺少滚轮/双指局部缩放逻辑");
        assertTrue(css.contains("touch-action: pan-y"), "时间轴需支持横向手势同时保留竖向页面滚动");

        assertTrue(html.contains("id=\"setEventRetention\"") && html.contains("填 0 表示不限制"),
                "事件保留天数/最大条数需说明 0 为不限制");
        assertTrue(html.contains("id=\"setEventMax\" min=\"0\""), "最大条数输入应允许 0");
        assertTrue(js.contains("numOr('setEventMax', 2000)"), "最大条数保存需兼容 0 值");
    }
}
