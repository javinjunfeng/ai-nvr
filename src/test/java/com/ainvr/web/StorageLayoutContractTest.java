package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** v2.5.5 录像/归档目录布局：摄像头名/日期 前端说明契约。 */
class StorageLayoutContractTest {

    private static final Path STATIC = Path.of("src/main/resources/static");

    @Test
    void recordingAndArchiveLayoutDocsPresent() throws Exception {
        String html = Files.readString(STATIC.resolve("index.html"));
        assertTrue(html.contains("录像存储路径/摄像头名称/yyyy-MM-dd/"),
                "录像存储目录说明应体现 摄像头名称/日期 分目录");
        assertTrue(html.contains("归档目录/摄像头名/日期/")
                        && html.contains("归档目录/摄像头名/yyyy-MM-dd/"),
                "归档目录说明应体现 摄像头名/日期 分目录");
        assertTrue(html.contains("成片目录/摄像头名称/yyyy-MM-dd/"),
                "事件成片目录说明应体现 摄像头名称/日期 分目录");
    }

    @Test
    void shareBoardOffersDirectLinkAndPublicBaseSetting() throws Exception {
        String html = Files.readString(STATIC.resolve("index.html"));
        String js = Files.readString(STATIC.resolve("app.js"));
        assertTrue(html.contains("id=\"setSharePublicBase\""), "缺少共享链接公开访问地址设置");
        assertTrue(js.contains("function publicShareUrl(") && js.contains("function directShareUrl("));
        assertTrue(js.contains("data-bact=\"copy-direct-link\""), "共享看板卡片缺少直连链接复制按钮");
        assertTrue(js.contains("invalid token"), "共享链接说明应提示 fnOS 网关需要登录态");
    }

    @Test
    void monitorDataRootSettingAndUnifiedLayoutArePresent() throws Exception {
        String html = Files.readString(STATIC.resolve("index.html"));
        assertTrue(html.contains("id=\"setMonitorRootInput\""), "缺少监控数据根目录设置");
        assertTrue(html.contains("根目录/字幕"), "缺少字幕目录说明");
        assertTrue(html.contains("id=\"btnPbCaptions\""), "回放页缺少字幕下载入口");
    }
}
