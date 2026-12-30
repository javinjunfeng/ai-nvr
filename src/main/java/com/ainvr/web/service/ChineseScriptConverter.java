package com.ainvr.web.service;

/** 中文字幕繁简转换：Whisper 中文输出有时为繁体，统一转为简体中文。 */
final class ChineseScriptConverter {

    private ChineseScriptConverter() {
    }

    static String toSimplified(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        try {
            return com.github.houbb.opencc4j.util.ZhConverterUtil.toSimple(text);
        } catch (Throwable ignored) {
            return text;
        }
    }
}
