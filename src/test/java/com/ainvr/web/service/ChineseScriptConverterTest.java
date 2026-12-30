package com.ainvr.web.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChineseScriptConverterTest {

    @Test
    void convertsTraditionalChineseToSimplified() {
        assertEquals("谢谢你，今天天气不错", ChineseScriptConverter.toSimplified("謝謝你，今天天氣不錯"));
        assertEquals("hello 世界", ChineseScriptConverter.toSimplified("hello 世界"));
    }
}
