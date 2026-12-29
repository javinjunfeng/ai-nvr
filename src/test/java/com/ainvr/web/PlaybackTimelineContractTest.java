package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** v2.5.6 回放底部事件/录像时间轴：保留左右滑动平移、取消局部缩放档位与手势；保留项 0=不限制 前端契约。 */
class PlaybackTimelineContractTest {

    private static final Path STATIC = Path.of("src/main/resources/static");

    @Test
    void playbackTimelineSwipeAndRetentionZeroContractPresent() throws Exception {
        String js = Files.readString(STATIC.resolve("app.js"));
        String html = Files.readString(STATIC.resolve("index.html"));
        String css = Files.readString(STATIC.resolve("style.css"));

        assertTrue(html.contains("data-zoom=\"1440\"") && html.contains("data-zoom=\"360\"")
                && html.contains("data-zoom=\"60\""), "缺少全天/6小时/1小时档位");
        assertFalse(html.contains("data-zoom=\"15\"") || html.contains("data-zoom=\"5\""),
                "应取消 15分钟/5分钟局部放大档位");
        assertFalse(html.contains("id=\"pbZoomIn\"") || html.contains("id=\"pbZoomOut\""),
                "应取消时间轴放大/缩小按钮");
        assertTrue(html.contains("id=\"tlHint\"") && html.contains("左右拖动/滑动"), "缺少时间轴左右滑动说明");
        assertTrue(!html.contains("滚轮") && !html.contains("双指") && !html.contains("局部放大"),
                "时间轴提示不应再提及局部放大");

        assertTrue(js.contains("pointerdown") && js.contains("setPointerCapture"),
                "缺少时间轴左右拖动/滑动平移逻辑");
        assertTrue(js.contains("tlSuppressClick") && js.contains("pbPan("), "缺少滑动后的点击抑制或全天切换逻辑");
        assertFalse(js.contains("pbZoomAt"), "应取消按指针位置局部缩放逻辑");
        assertFalse(js.contains("addEventListener('wheel'"), "应取消滚轮局部缩放逻辑");
        assertFalse(js.contains("touches.length === 2"), "应取消双指捏合缩放逻辑");
        assertFalse(js.contains("pbZoomIn") || js.contains("pbZoomOut"), "应取消放大/缩小按钮监听");
        assertTrue(css.contains("touch-action: pan-y"), "时间轴需支持横向手势同时保留竖向页面滚动");

        assertTrue(html.contains("id=\"setEventRetention\"") && html.contains("填 0 表示不限制"),
                "事件保留天数/最大条数需说明 0 为不限制");
        assertTrue(html.contains("id=\"setEventMax\" min=\"0\""), "最大条数输入应允许 0");
        assertTrue(js.contains("numOr('setEventMax', 2000)"), "最大条数保存需兼容 0 值");
    }
}
