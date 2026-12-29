package com.ainvr.web;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

class ApiSessionContractTest {

    @Test
    void onlySuccessfulGateResponsesUpdateTheAccessToken() throws Exception {
        Process process;
        try {
            process = new ProcessBuilder("node", "src/test/resources/web/api-session.js")
                    .redirectErrorStream(true).start();
        } catch (IOException unavailable) {
            Assumptions.abort("node 不可用，跳过前端会话契约检查：" + unavailable.getMessage());
            return;
        }
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("前端会话契约检查超时");
        }
        assertEquals(0, process.exitValue(), new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }
}
