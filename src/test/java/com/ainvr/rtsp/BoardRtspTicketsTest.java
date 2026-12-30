package com.ainvr.rtsp;

import com.ainvr.hub.CameraConnector;
import com.ainvr.hub.StreamHub;
import com.ainvr.miss.MissCommands;
import com.ainvr.miss.MissPacket;
import com.ainvr.model.CameraDevice;
import com.ainvr.model.ShareBoard;
import com.ainvr.store.ShareBoardStore;
import com.ainvr.web.api.SharePageController;
import com.ainvr.web.service.DeviceCatalog;
import com.ainvr.web.service.ShareBoardService;
import com.ainvr.web.service.ShareEventService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BoardRtspTicketsTest {
    private final Clock clock = mock(Clock.class);
    private final ShareBoard board = new ShareBoard();
    private final StreamHub hub = mock(StreamHub.class);
    private final CameraConnector connector = mock(CameraConnector.class);
    private ShareBoardStore store;
    private BoardRtspTickets tickets;

    @BeforeEach
    void prepare(@TempDir Path temp) {
        store = new ShareBoardStore(temp);
        board.id = store.newId();
        board.shareToken = store.newSecret();
        board.layout = ShareBoard.LAYOUT_GRID4;
        board.cameras = Arrays.asList("d1", "d2", null, null);
        store.save(board);
        tickets = new BoardRtspTickets(store, clock);
    }

    @Test
    void boardExposesOnlyScopedAdmissionTickets() {
        DeviceCatalog catalog = mock(DeviceCatalog.class);
        var service = new ShareBoardService(store, catalog, ignored -> {});
        var server = new RtspServer(9554, hub, connector, "global-key");
        var page = new SharePageController(service, catalog, mock(ShareEventService.class), server, tickets);
        var response = page.board(board.shareToken, "localhost:9080");
        JsonNode result = new ObjectMapper().valueToTree(response.getBody());
        assertEquals("no-store", response.getHeaders().getCacheControl());
        assertFalse(result.toString().contains("global-key"));
        assertFalse(result.at("/rtsp").has("token"));
        assertFalse(result.at("/slots/2").has("rtspTicket"));
        String first = result.at("/slots/0/rtspTicket").asText();
        String second = result.at("/slots/1/rtspTicket").asText();
        assertNotEquals(first, second);
        assertNotEquals(board.shareToken, first);
        assertNotNull(tickets.authorize(first, "d1"));
        assertNull(tickets.authorize(first, "d2"));
        assertNull(tickets.issue(board.id, board.shareToken, "d3"));
        assertNull(tickets.issue(board.id, "other-board", "d1"));
    }

    @Test
    void sharedPageDisablesBrowserCaching() {
        DeviceCatalog catalog = mock(DeviceCatalog.class);
        var service = new ShareBoardService(store, catalog, ignored -> {});
        var server = new RtspServer(9554, hub, connector, "global-key");
        var page = new SharePageController(service, catalog, mock(ShareEventService.class), server, tickets);

        var response = page.page(board.shareToken);

        assertEquals("no-store, no-cache, must-revalidate", response.getHeaders().getFirst("Cache-Control"));
        assertEquals("no-cache", response.getHeaders().getFirst("Pragma"));

        var unavailable = page.page("invalid-token");
        assertEquals(410, unavailable.getStatusCode().value());
        assertEquals("no-store, no-cache, must-revalidate",
                unavailable.getHeaders().getFirst("Cache-Control"));
        assertEquals("no-cache", unavailable.getHeaders().getFirst("Pragma"));
    }

    @Test
    void renewalPreservesExistingTicketsUntilExpiry() {
        String old = tickets.issue(board.id, board.shareToken, "d1");
        assertEquals(old, tickets.issue(board.id, board.shareToken, "d1"));
        when(clock.millis()).thenReturn(95_000L);
        String renewed = tickets.issue(board.id, board.shareToken, "d1");
        assertNotEquals(old, renewed);
        assertNotNull(tickets.authorize(old, "d1"));
        when(clock.millis()).thenReturn(120_000L);
        assertNull(tickets.authorize(old, "d1"));
        assertNotNull(tickets.authorize(renewed, "d1"));
        board.enabled = false;
        assertNull(tickets.authorize(renewed, "d1"));
        board.enabled = true;
        board.expireAt = 120_000L;
        assertNull(tickets.authorize(renewed, "d1"));
        board.expireAt = null;
        board.shareToken = store.newSecret();
        assertNull(tickets.authorize(renewed, "d1"));
        String rotated = tickets.issue(board.id, board.shareToken, "d1");
        store.remove(board.id);
        assertNull(tickets.authorize(rotated, "d1"));
    }

    @Test
    void secondaryCameraTicketIsBoundToEncodedLensId() {
        board.cameras = List.of("d1#2");
        String ticket = "?ticket=" + tickets.issue(board.id, board.shareToken, "d1#2");
        var channel = new EmbeddedChannel(new RtspServerHandler(hub, connector, () -> "global-key", tickets));
        try {
            when(connector.findDevice("d1#2")).thenReturn(new CameraDevice("d1#2", "demo", "demo", "", "", true));
            assertStatus(channel, "SETUP", "d1/track0" + ticket, 401);
            assertStatus(channel, "SETUP", "d1%232/track0" + ticket, 200);
            assertStatus(channel, "PLAY", "d1%232/", 200);
            verify(connector).findDevice("d1#2");
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    void connectionBoundTicketSurvivesPlaybackUntilMembershipIsRevoked() {
        var channel = new EmbeddedChannel(new RtspServerHandler(hub, connector, () -> "global-key", tickets));
        try {
            String value = tickets.issue(board.id, board.shareToken, "d1");
            String ticket = "?ticket=" + value;
            assertStatus(channel, "DESCRIBE", "d2" + ticket, 401);
            assertStatus(channel, "DESCRIBE", "d1", 401);
            verifyNoInteractions(connector);
            when(connector.findDevice("d1")).thenReturn(new CameraDevice("d1", "demo", "demo", "", "", true));
            doAnswer(call -> {
                RtspStreamSink sink = call.getArgument(3);
                byte[] frame = HexFormat.of().parseHex("000000016742001ef40501ec800000000168ebecb22c000000016588840010");
                sink.onPacket(new MissPacket(MissCommands.CODEC_H264, 1, 0, 1000, frame), 0);
                return null;
            }).when(hub).subscribe(eq("d1"), anyString(), any(), any());
            assertStatus(channel, "DESCRIBE", "d1" + ticket, 200);
            assertStatus(channel, "SETUP", "d2/track0", 401);
            assertStatus(channel, "SETUP", "d1/track0", 200);
            assertStatus(channel, "PLAY", "d1/", 200);
            when(clock.millis()).thenReturn(125_000L);
            channel.advanceTimeBy(3, TimeUnit.SECONDS);
            channel.runScheduledPendingTasks();
            assertTrue(channel.isActive());
            assertNull(tickets.authorize(value, "d1"));
            board.cameras = List.of("d2");
            channel.advanceTimeBy(3, TimeUnit.SECONDS);
            channel.runScheduledPendingTasks();
            assertFalse(channel.isActive());
            verify(hub).unsubscribe(eq("d1"), any());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    private void assertStatus(EmbeddedChannel channel, String method, String path, int status) {
        RtspRequest request = new RtspRequest(method, "rtsp://localhost:9554/" + path);
        request.putHeader("CSeq", "5");
        channel.writeInbound(request);
        ByteBuf response = channel.readOutbound();
        try {
            String text = response.toString(StandardCharsets.US_ASCII);
            assertTrue(text.startsWith("RTSP/1.0 " + status + " "), text);
            assertTrue(text.contains("CSeq: 5\r\n"));
            assertFalse(text.contains("ticket="));
        } finally {
            response.release();
        }
    }
}
