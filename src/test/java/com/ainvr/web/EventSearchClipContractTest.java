package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** v2.4.0 事件检索与事件独立成片前端契约（纯静态检查）。 */
class EventSearchClipContractTest {

    private static final Path STATIC = Path.of("src/main/resources/static");

    @Test
    void eventSearchAndClipUiContractPresent() throws Exception {
        String js = Files.readString(STATIC.resolve("app.js"));
        String html = Files.readString(STATIC.resolve("index.html"));
        String css = Files.readString(STATIC.resolve("style.css"));

        // 事件检索 UI
        assertTrue(html.contains("id=\"evFilterQ\""), "缺少事件关键词搜索框");
        assertTrue(html.contains("id=\"evTypeChips\""), "缺少事件类型多选 chips");
        assertTrue(html.contains("id=\"evFilterRange\""), "缺少时间范围筛选");
        assertTrue(html.contains("id=\"evFilterFrom\"") && html.contains("id=\"evFilterTo\""),
                "缺少自定义起止日期");
        assertTrue(html.contains("id=\"evFilterClip\""), "缺少有片段筛选");
        assertTrue(html.contains("id=\"evFilterSort\""), "缺少事件排序");
        assertTrue(html.contains("id=\"evSummary\""), "缺少筛选结果摘要");
        assertTrue(js.contains("function evRangeBounds"), "缺少时间范围换算函数");
        assertTrue(js.contains("q=") && js.contains("types=") && js.contains("hasClip="),
                "事件查询需携带关键词/多类型/片段条件");
        assertTrue(js.contains("updateEvSummary"), "缺少 facets 结果摘要渲染");
        assertTrue(js.contains("data-evtype="), "类型 chips 缺少 data-evtype 标记");

        // 事件独立成片 UI
        assertTrue(html.contains("id=\"evClipModal\"") && html.contains("id=\"evClipVideo\""),
                "缺少事件片段播放弹层");
        assertTrue(html.contains("id=\"setClipEnabled\"") && html.contains("id=\"btnSaveClip\""),
                "设置页缺少事件成片开关/保存按钮");
        assertTrue(html.contains("id=\"setClipDir\""), "设置页缺少独立成片存储目录输入");
        assertTrue(html.contains("id=\"btnBrowseClipDir\"") && html.contains("id=\"btnTestClipDir\""),
                "设置页缺少成片目录浏览/校验按钮");
        assertTrue(js.contains("browseDirFlow('clip')") && js.contains("function verifyClipDir"),
                "缺少成片目录浏览选择与可写校验逻辑");
        assertTrue(js.contains("if (state.clipConfigLoaded)") && js.contains("saveClipSettings(true)"),
                "保存侦测设置时应联动保存事件独立成片配置");
        assertTrue(html.contains("保存成片设置（含开关与目录）"), "成片保存按钮需明确包含开关与目录");
        assertTrue(js.contains("dirTarget === 'clip'"), "目录选择弹窗未支持成片目录目标");
        assertTrue(js.contains("function evClipActions"), "缺少事件卡片片段操作按钮");
        assertTrue(js.contains("data-evact=\"clipplay\""), "缺少播放片段按钮标记");
        assertTrue(js.contains("function generateEvClip") && js.contains("function playEvClip"),
                "缺少片段生成/播放逻辑");
        assertTrue(js.contains("api/events/' + id + '/clip"), "缺少事件成片接口调用");
        assertTrue(js.contains("api/events/' + id + '/clip/status"), "缺少片段状态轮询接口");
        assertTrue(js.contains("api/events/clip/config"), "缺少事件成片配置接口调用");
        assertTrue(js.contains("maybePollEvClips"), "缺少片段生成中的状态轮询");

        assertTrue(css.contains(".ev-type-chips"), "缺少类型 chips 样式");
        assertTrue(css.contains(".ev-snapshot-modal video"), "缺少事件片段 video 样式");
    }
}
