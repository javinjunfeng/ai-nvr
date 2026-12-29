package com.ainvr.store;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** 录像与归档目录命名工具：统一摄像头名/日期目录的规范化规则。 */
public final class DirNames {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private DirNames() {
    }

    /** 文件系统/共享目录兼容的摄像头目录名：非法字符替换为下划线，空名回落 did，再空回落 unknown。 */
    public static String device(String deviceName, String did) {
        String s = deviceName == null ? "" : deviceName.trim();
        if (s.isEmpty()) {
            s = did == null ? "" : did.trim();
        }
        if (s.isEmpty()) {
            return "unknown";
        }
        return s.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_");
    }

    /** 日期目录名 yyyy-MM-dd。 */
    public static String date(LocalDateTime time) {
        return DATE.format(time);
    }
}
