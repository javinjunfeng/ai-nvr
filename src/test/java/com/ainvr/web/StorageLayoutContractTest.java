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
}
