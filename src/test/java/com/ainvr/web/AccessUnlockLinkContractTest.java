package com.ainvr.web;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** v2.5.1 一键解锁链接失效前端契约（纯静态检查）。 */
class AccessUnlockLinkContractTest {

    private static final Path STATIC = Path.of("src/main/resources/static");

    @Test
    void invalidateUnlockLinkUiAndApiContractPresent() throws Exception {
        String js = Files.readString(STATIC.resolve("app.js"));
        String html = Files.readString(STATIC.resolve("index.html"));
        assertTrue(html.contains("id=\"btnInvalidateLink\""), "设置页缺少一键失效解锁链接按钮");
        assertTrue(html.contains("一键失效"), "设置页缺少失效说明");
        assertTrue(js.contains("function invalidateUnlockLink"), "缺少失效解锁链接逻辑");
        assertTrue(js.contains("api/access/unlock-link/invalidate"), "缺少失效解锁链接接口调用");
    }
}
