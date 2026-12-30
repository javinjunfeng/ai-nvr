package com.ainvr.web.service;

import com.ainvr.store.AppSettingsStore;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubtitleTranslationServiceTest {

    @TempDir
    Path temp;

    private HttpServer server;

    @AfterEach
    void cleanup() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void callsLocalOpenAiCompatibleEndpointAndSimplifiesResult() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            byte[] response = "{\"choices\":[{\"message\":{\"content\":\"謝謝你，今天天氣不錯\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
        AppSettingsStore settings = new AppSettingsStore(temp);
        settings.saveSubtitleTranslation(true, url, "qwen2.5:3b", "", "");
        SubtitleTranslationService service = new SubtitleTranslationService(settings);

        assertEquals("谢谢你，今天天气不错", service.translate("唔該晒"));
        assertTrue(((Number) service.status().get("successCount")).longValue() >= 1);
    }

    @Test
    void returnsOriginalTextWhenEndpointFails() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
        AppSettingsStore settings = new AppSettingsStore(temp);
        settings.saveSubtitleTranslation(true, url, "qwen2.5:3b", "", "");
        SubtitleTranslationService service = new SubtitleTranslationService(settings);

        assertEquals("唔該晒", service.translate("唔該晒"));
    }
}
