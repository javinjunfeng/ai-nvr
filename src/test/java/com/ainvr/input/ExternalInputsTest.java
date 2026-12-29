package com.ainvr.input;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExternalInputsTest {
    @Test
    void bindsInputsWithoutExposingAddressesOrSecrets() {
        assertTrue(new ExternalInputs(new MockEnvironment()).devices().isEmpty());
        var env = new MockEnvironment().withProperty("ainvr.inputs[0].id", "front_1")
                .withProperty("ainvr.inputs[0].name", "前门")
                .withProperty("ainvr.inputs[0].url", "rtsp://192.168.1.10:554/a?key=secret")
                .withProperty("ainvr.inputs[0].username", "viewer")
                .withProperty("ainvr.inputs[0].password", "secret")
                .withProperty("ainvr.inputs[1].id", "rear")
                .withProperty("ainvr.inputs[1].url", "https://camera.local/onvif/media_service");
        var inputs = new ExternalInputs(env);
        var front = inputs.devices().get(0);
        assertEquals("ext-front_1", front.did());
        assertTrue(ExternalInputs.isExternal(front.did()));
        assertFalse(ExternalInputs.isExternal("12345#2"));
        assertEquals("前门", front.name());
        assertEquals("192.168.1.10", front.localIp());
        assertEquals("RTSP", front.model());
        assertEquals("ONVIF", inputs.devices().get(1).model());
        assertFalse(inputs.devices().toString().contains("secret"));
        assertNotNull(inputs.openerFor(front));
        env.setProperty("ainvr.inputs[1].id", "front_1");
        assertThrows(IllegalArgumentException.class, () -> new ExternalInputs(env));
        env.setProperty("ainvr.inputs[1].id", "../camera");
        assertThrows(IllegalArgumentException.class, () -> new ExternalInputs(env));
    }

    @Test
    void rejectsInvalidAddressesWithoutEchoingCredentials() {
        for (String address : List.of("rtsp://admin:secret@host/a", "rtsp://secret with spaces/a",
                "file:///secret", "ftp://host/secret", "rtsp://host:65536/secret")) {
            var input = new ExternalInputs.Input("cam", null, address, null, null, null);
            var error = assertThrows(IllegalArgumentException.class, input::endpoint);
            assertFalse(error.toString().contains("secret"));
        }
    }

    @Test
    void onvifDiscoversProfileAndRefusesForeignHostsAndDtd() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = Collections.synchronizedList(new ArrayList<String>());
        var answer = new AtomicReference<>("<Uri>rtsp://127.0.0.1:554/live</Uri>");
        server.createContext("/media", exchange -> {
            try (exchange) {
                String request = new String(exchange.getRequestBody().readAllBytes(), UTF_8);
                requests.add(request);
                String result = request.contains("GetProfiles")
                        ? "<trt:Profiles xmlns:trt='urn:test' token='main&amp;1'/>" : answer.get();
                byte[] response = result.getBytes(UTF_8);
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/media";
            var input = new ExternalInputs.Input("cam", null, url, "viewer", "secret", null);
            assertEquals(URI.create("rtsp://127.0.0.1:554/live"), OnvifMedia.resolve(input.endpoint(), input));
            assertEquals(2, requests.size());
            assertTrue(requests.get(0).contains("#PasswordDigest"));
            assertFalse(requests.toString().contains("secret"));
            assertTrue(requests.get(1).contains("<trt:ProfileToken>main&amp;1</trt:ProfileToken>"));
            var fixed = new ExternalInputs.Input("cam", null, url, null, null, "secondary");
            answer.set("<Uri>rtsp://other.example/live</Uri>");
            assertThrows(IOException.class, () -> OnvifMedia.resolve(fixed.endpoint(), fixed));
            assertEquals(3, requests.size());
            answer.set("<!DOCTYPE Uri><Uri>rtsp://127.0.0.1/live</Uri>");
            assertThrows(IOException.class, () -> OnvifMedia.resolve(fixed.endpoint(), fixed));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void prefixesIdrWithSdpOrInBandParametersExactlyOnce() {
        var hex = HexFormat.of();
        for (boolean hevc : List.of(false, true)) {
            var units = new VideoAccessUnits(hevc);
            String config = hevc ? "000000014001000000014201000000014401" : "0000000167420000000168eb";
            String key = hevc ? "000000012601" : "000000016588";
            byte[] frame = hex.parseHex(config + key);
            assertNull(units.accept(hex.parseHex(key)));
            assertNull(units.accept(hex.parseHex(config)));
            assertArrayEquals(frame, units.accept(hex.parseHex(key)));
            assertArrayEquals(frame, units.accept(frame));
            assertArrayEquals(frame, units.accept(hex.parseHex(key)));
        }
    }
}
