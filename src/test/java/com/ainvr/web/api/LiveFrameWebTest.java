package com.ainvr.web.api;

import com.ainvr.model.ShareBoard;
import com.ainvr.web.service.LiveFrameService;
import com.ainvr.web.service.LiveFrameService.Quality;
import com.ainvr.web.service.SessionHolder;
import com.ainvr.web.service.ShareBoardService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * v1.2.3 兼容画面帧端点的 HTTP 层验证：登录态端点、免鉴权共享端点、令牌/did 双重授权、
 * 无缓存响应头与原始字节透传。不启动 Spring 上下文、不接触 native 解码器（帧服务用 mock）。
 */
class LiveFrameWebTest {

    private static final String DID = "1072813513";
    private static final byte[] JPEG = "FAKE-JPEG-BYTES".getBytes(StandardCharsets.UTF_8);

    private MockMvc mvc;
    private SessionHolder session;
    private LiveFrameService frames;
    private ShareBoardService boards;

    @BeforeEach
    void setUp() {
        frames = Mockito.mock(LiveFrameService.class);
        Mockito.when(frames.frame(DID)).thenReturn(JPEG);
        session = Mockito.mock(SessionHolder.class);
        Mockito.when(session.isLoggedIn()).thenReturn(true);

        boards = Mockito.mock(ShareBoardService.class);
        ShareBoard b = new ShareBoard();
        b.cameras = List.of(DID);
        Mockito.when(boards.resolveByToken("good-token")).thenReturn(b);
        Mockito.when(boards.resolveByToken("bad-token")).thenReturn(null);

        mvc = MockMvcBuilders.standaloneSetup(new LiveFrameController(frames, session, boards))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void loggedInFrameEndpointReturnsJpegWithNoStore() throws Exception {
        byte[] body = mvc.perform(get("/api/frame/" + DID))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/jpeg"))
                .andExpect(header().string("Cache-Control", "no-store, no-cache, must-revalidate"))
                .andReturn().getResponse().getContentAsByteArray();
        assertArrayEquals(JPEG, body);
    }

    @Test
    void loggedOutFrameEndpointIsGone() throws Exception {
        Mockito.when(session.isLoggedIn()).thenReturn(false);
        mvc.perform(get("/api/frame/" + DID)).andExpect(status().isGone());
    }

    @Test
    void sharedFrameEndpointNeedsNoLoginButValidToken() throws Exception {
        byte[] body = mvc.perform(get("/share/good-token/frame/" + DID))
                .andExpect(status().isOk())
                .andExpect(content().contentType("image/jpeg"))
                .andReturn().getResponse().getContentAsByteArray();
        assertArrayEquals(JPEG, body);
    }

    @Test
    void sharedFrameRejectsInvalidToken() throws Exception {
        mvc.perform(get("/share/bad-token/frame/" + DID)).andExpect(status().isGone());
    }

    @Test
    void sharedFrameRejectsDidOutsideBoard() throws Exception {
        mvc.perform(get("/share/good-token/frame/999999999")).andExpect(status().isGone());
    }

    @Test
    void sharedQualitySelectsBoundedProfilesWithoutChangingPrivateFrames() throws Exception {
        Mockito.when(frames.frame(DID, Quality.ULTRA)).thenReturn(new byte[]{3});
        Mockito.when(frames.frame(DID, Quality.HIGH)).thenReturn(new byte[]{1});
        Mockito.when(frames.frame(DID, Quality.SMOOTH)).thenReturn(new byte[]{2});
        String url = "/share/good-token/frame/" + DID;
        mvc.perform(get(url).param("quality", "ultra")).andExpect(content().bytes(new byte[]{3}));
        mvc.perform(get(url).param("quality", "high")).andExpect(content().bytes(new byte[]{1}));
        mvc.perform(get(url).param("quality", "smooth")).andExpect(content().bytes(new byte[]{2}));
        mvc.perform(get(url).param("quality", "standard")).andExpect(content().bytes(JPEG));
        mvc.perform(get("/api/frame/" + DID).param("quality", "smooth")).andExpect(content().bytes(JPEG));
    }

    @Test
    void rejectsUnsupportedQualityOnlyAfterAuthorization() throws Exception {
        for (String endpoint : List.of("frame", "frame-stream")) {
            mvc.perform(get("/share/good-token/" + endpoint + "/" + DID).param("quality", "4096"))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(get("/share/bad-token/frame/" + DID).param("quality", "invalid"))
                .andExpect(status().isGone());
        mvc.perform(get("/share/bad-token/frame-stream/" + DID).param("quality", "invalid"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/share/good-token/frame-stream/other").param("quality", "high"))
                .andExpect(status().isNotFound());
        Mockito.verifyNoInteractions(frames);
    }

    @Test
    void sharedFrameRechecksGrantAfterWaitingForFirstFrame() throws Exception {
        ShareBoard board = boards.resolveByToken("good-token");
        Mockito.when(boards.resolveByToken("good-token")).thenReturn(board).thenReturn(null);
        mvc.perform(get("/share/good-token/frame/" + DID)).andExpect(status().isGone())
                .andExpect(content().bytes(new byte[0]));
    }

    @ParameterizedTest
    @EnumSource(value = Quality.class, names = {"ULTRA", "SMOOTH"})
    void sharedStreamStopsBeforeWritingFrameAfterRevocation(Quality quality) throws Exception {
        ShareBoard board = boards.resolveByToken("good-token");
        Mockito.when(boards.resolveByToken("good-token")).thenReturn(board, board).thenReturn(null);
        Mockito.when(frames.frame(DID, quality)).thenReturn(JPEG, JPEG.clone())
                .thenThrow(new ApiException(503, "测试流结束"));
        MvcResult result = mvc.perform(get("/share/good-token/frame-stream/" + DID)
                        .param("quality", quality.name().toLowerCase(Locale.ROOT)))
                .andReturn();
        String body = mvc.perform(asyncDispatch(result)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andReturn().getResponse().getContentAsString();
        assertEquals("--ainvrframe\r\nContent-Type: image/jpeg\r\nContent-Length: " + JPEG.length
                + "\r\n\r\nFAKE-JPEG-BYTES\r\n", body);
        Mockito.verify(frames, Mockito.times(2)).frame(DID, quality);
    }
}
