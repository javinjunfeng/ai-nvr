package com.ainvr.input;

import com.ainvr.miss.NalUnits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeout;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtspSessionTest {
    @Test
    @Timeout(10)
    void failedOpenDoesNotExposeCredentialsOrQuery() throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var reject = new FutureTask<>(() -> {
                try (var socket = server.accept()) {
                    socket.getOutputStream().write("RTSP/1.0 403 Forbidden\r\nCSeq: 1\r\n\r\n".getBytes(US_ASCII));
                }
                return null;
            });
            Thread thread = new Thread(reject, "rtsp-input-refused");
            thread.setDaemon(true);
            thread.start();
            String url = "rtsp://viewer:private@127.0.0.1:" + server.getLocalPort() + "/video?auth=secret";
            var error = assertThrows(IOException.class, () -> RtspSession.open(url));
            assertFalse(error.toString().contains("private"));
            assertFalse(error.toString().contains("secret"));
            reject.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    @Timeout(15)
    void readsVideoOverTcpAndCanInterruptBlockedReader() throws Exception {
        try (var server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var camera = new FutureTask<>(() -> {
                serve(server);
                return null;
            });
            Thread thread = new Thread(camera, "rtsp-input-test");
            thread.setDaemon(true);
            thread.start();
            try (var session = RtspSession.open("rtsp://127.0.0.1:" + server.getLocalPort() + "/front")) {
                var first = session.readPacket();
                assertEquals(4, first.codecId());
                assertEquals(java.util.List.of(7, 8, 5),
                        NalUnits.split(false, first.payload()).stream().map(nal -> nal.type).toList());
                var second = session.readPacket();
                assertTrue(second.timestampMs() >= first.timestampMs());
                assertEquals(40, session.readPacket().timestampMs() - second.timestampMs());
                var cancel = new Thread(() -> {
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(100));
                    session.requestStop();
                });
                cancel.start();
                assertTimeout(Duration.ofSeconds(3), () -> assertThrows(IOException.class, () -> {
                    while (session.readPacket() != null) { }
                }));
                cancel.join();
            }
            camera.get(3, TimeUnit.SECONDS);
        }
    }

    private static void serve(ServerSocket server) throws IOException {
        try (var socket = server.accept();
             var input = new BufferedReader(new InputStreamReader(socket.getInputStream(), US_ASCII));
             var output = new DataOutputStream(socket.getOutputStream())) {
            socket.setSoTimeout(12000);
            String request;
            while ((request = input.readLine()) != null) {
                String header;
                String sequence = "";
                while ((header = input.readLine()) != null && !header.isEmpty()) {
                    if (header.startsWith("CSeq:")) {
                        sequence = header;
                    }
                }
                String body = request.startsWith("DESCRIBE") ? "v=0\r\ns=Camera\r\nt=0 0\r\n"
                        + "m=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:track0\r\n" : "";
                output.writeBytes("RTSP/1.0 200 OK\r\n" + sequence + "\r\nSession: 12345\r\n");
                if (request.startsWith("SETUP")) {
                    output.writeBytes("Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n");
                }
                output.writeBytes("Content-Length: " + body.length() + "\r\n\r\n" + body);
                if (request.startsWith("PLAY")) {
                    byte[] payload = HexFormat.of().parseHex("7800096742001ef40501ec80000568ebecb22c00056588840010");
                    for (int frame = 0; frame < 6; frame++) {
                        output.writeShort(0x2400);
                        output.writeShort(12 + payload.length);
                        output.writeShort(0x80e0);
                        output.writeShort(frame + 1);
                        output.writeInt(frame * 3600);
                        output.writeInt(1);
                        output.write(payload);
                    }
                    while (input.readLine() != null) { }
                    return;
                }
            }
        }
    }
}
