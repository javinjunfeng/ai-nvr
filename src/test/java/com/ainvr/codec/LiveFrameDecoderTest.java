package com.ainvr.codec;

import com.ainvr.hub.CameraConnector;
import com.ainvr.hub.StreamHub;
import com.ainvr.hub.StreamSink;
import com.ainvr.miss.MissPacket;
import com.ainvr.model.CameraDevice;
import com.ainvr.web.service.LiveFrameService;
import com.ainvr.web.service.LiveFrameService.Quality;
import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.javacpp.BytePointer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_MJPEG;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_alloc_context3;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_decoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_encoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_free_context;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_open2;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_packet;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_send_frame;
import static org.bytedeco.ffmpeg.global.avutil.AV_PICTURE_TYPE_I;
import static org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_YUV420P;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_alloc;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_free;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_get_buffer;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_make_writable;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link LiveFrameDecoder} 多帧回归测试（v2.3.5 热修）：
 * 复用 MJPEG 编码器上下文时，若输出帧 pts 恒为 0，FFmpeg 会在第二帧报
 * “Invalid pts (0) &lt;= last (0)” 并拒绝送帧，导致兼容画面/卡片流只出首帧后卡死。
 * 本测试连续喂入多帧 H.264，要求节流窗口之后仍持续产出 JPEG。
 */
class LiveFrameDecoderTest {

    private static final int WIDTH = 160;
    private static final int HEIGHT = 96;

    @BeforeAll
    static void requireNativeFfmpeg() {
        boolean natives;
        try {
            natives = org.bytedeco.ffmpeg.global.avcodec.avcodec_version() > 0
                    && avcodec_find_decoder(AV_CODEC_ID_HEVC) != null
                    && avcodec_find_encoder(AV_CODEC_ID_MJPEG) != null;
        } catch (LinkageError | Exception e) {
            natives = false;
        }
        assumeTrue(natives, "本机未加载 FFmpeg 原生库，跳过兼容画面多帧测试");
    }

    private static LiveFrameService sharedSource(StreamHub hub, int width, int height) {
        List<byte[]> packets = encodeH264AnnexB(width, height, 1);
        assumeTrue(!packets.isEmpty(), "本机无可用 H.264 编码器");
        MissPacket packet = new MissPacket(4, 0, 0, 0, packets.get(0));
        CameraConnector connector = Mockito.mock(CameraConnector.class);
        Mockito.when(connector.findDevice("camera"))
                .thenReturn(new CameraDevice("camera", "前门", "test", null, null, true));
        Mockito.doAnswer(invocation -> {
            StreamSink sink = invocation.getArgument(3);
            sink.onReset(1);
            sink.onPacket(packet, 1);
            return null;
        }).when(hub).subscribe(Mockito.eq("camera"), Mockito.eq("test"), Mockito.any(), Mockito.any());
        return new LiveFrameService(hub, connector);
    }

    @Test
    void ultraCapsWideSourcesAt3840PreservingAspectRatio() throws Exception {
        LiveFrameService service = sharedSource(Mockito.mock(StreamHub.class), 4096, 512);
        try {
            assertSize(service.frame("camera", Quality.ULTRA), 3840, 480);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void sharedProfilesUseOneCachePerCameraAndQuality() throws Exception {
        StreamHub hub = Mockito.mock(StreamHub.class);
        LiveFrameService service = sharedSource(hub, 2048, 1152);
        try {
            byte[] standard = service.frame("camera");
            byte[] ultra = service.frame("camera", Quality.ULTRA);
            byte[] high = service.frame("camera", Quality.HIGH);
            byte[] smooth = service.frame("camera", Quality.SMOOTH);
            assertSize(standard, 1280, 720);
            assertSize(ultra, 2048, 1152);
            assertSize(high, 1920, 1080);
            assertSize(smooth, 640, 360);
            assertSame(standard, service.frame("camera", Quality.STANDARD));
            assertSame(ultra, service.frame("camera", Quality.ULTRA));
            assertSame(high, service.frame("camera", Quality.HIGH));
            assertSame(smooth, service.frame("camera", Quality.SMOOTH));
            assertEquals(4, service.activeSources());
            assertEquals(200L, Quality.ULTRA.intervalMs());
            assertEquals(500L, Quality.SMOOTH.intervalMs());
        } finally {
            service.shutdown();
        }
        assertEquals(0, service.activeSources());
        Mockito.verify(hub, Mockito.times(4)).unsubscribe(Mockito.eq("camera"), Mockito.any());
    }

    @Test
    void smoothCompressesWithoutUpscalingSmallSources() throws Exception {
        List<byte[]> packets = encodeH264AnnexB(WIDTH, HEIGHT, 1);
        assumeTrue(!packets.isEmpty(), "本机无可用 H.264 编码器");
        MissPacket packet = new MissPacket(4, 0, 0, 0, packets.get(0));
        LiveFrameDecoder high = new LiveFrameDecoder(200, 1920, 2);
        LiveFrameDecoder smooth = new LiveFrameDecoder(500, 640, 5);
        try {
            byte[] full = high.accept(packet);
            byte[] compressed = smooth.accept(packet);
            assertSize(full, WIDTH, HEIGHT);
            assertSize(compressed, WIDTH, HEIGHT);
            assertTrue(compressed.length < full.length);
        } finally {
            high.close();
            smooth.close();
        }
    }

    private static void assertSize(byte[] jpeg, int width, int height) throws Exception {
        assertNotNull(jpeg);
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(jpeg));
        assertEquals(width, image.getWidth());
        assertEquals(height, image.getHeight());
    }

    @Test
    void producesJpegForMultipleFramesAfterEncoderReuse() throws Exception {
        List<byte[]> packets = encodeH264AnnexB(WIDTH, HEIGHT, 4);
        assumeTrue(packets.size() >= 3, "本机无可用 H.264 编码器，跳过合成多帧测试");

        LiveFrameDecoder decoder = new LiveFrameDecoder(20, 0);
        try {
            int jpegCount = 0;
            int seq = 0;
            for (byte[] payload : packets) {
                MissPacket pkt = new MissPacket(4, seq++, 0, seq * 40L, payload);
                byte[] jpeg = decoder.accept(pkt);
                if (jpeg != null) {
                    jpegCount++;
                    assertTrue((jpeg[0] & 0xFF) == 0xFF && (jpeg[1] & 0xFF) == 0xD8, "缺少 JPEG SOI 头");
                    assertTrue((jpeg[jpeg.length - 2] & 0xFF) == 0xFF
                            && (jpeg[jpeg.length - 1] & 0xFF) == 0xD9, "缺少 JPEG EOI 尾");
                }
                Thread.sleep(30);
            }
            assertTrue(jpegCount >= 2, "复用编码器应连续产出多帧 JPEG，实际=" + jpegCount);
        } finally {
            decoder.close();
        }
    }

    /** 用默认 H.264 编码器合成若干 I 帧 Annex-B 包（每帧内容不同）。 */
    private static List<byte[]> encodeH264AnnexB(int width, int height, int frames) {
        AVCodec codec = avcodec_find_encoder(AV_CODEC_ID_H264);
        if (codec == null) {
            return List.of();
        }
        AVCodecContext ctx = avcodec_alloc_context3(codec);
        AVFrame frame = av_frame_alloc();
        AVPacket pkt = av_packet_alloc();
        List<byte[]> out = new ArrayList<>();
        try {
            ctx.width(width);
            ctx.height(height);
            ctx.pix_fmt(AV_PIX_FMT_YUV420P);
            ctx.time_base(new AVRational().num(1).den(25));
            ctx.framerate(new AVRational().num(25).den(1));
            int rc = avcodec_open2(ctx, codec, (AVDictionary) null);
            if (rc < 0) {
                return List.of();
            }
            frame.width(width);
            frame.height(height);
            frame.format(AV_PIX_FMT_YUV420P);
            rc = av_frame_get_buffer(frame, 32);
            if (rc < 0) {
                return List.of();
            }
            for (int i = 0; i < frames; i++) {
                assertTrue(av_frame_make_writable(frame) >= 0);
                fillTestFrame(frame, width, height, i);
                frame.pts(i);
                frame.key_frame(1);
                frame.pict_type(AV_PICTURE_TYPE_I);
                if (avcodec_send_frame(ctx, frame) < 0) {
                    return List.of();
                }
                drain(ctx, pkt, out);
            }
            avcodec_send_frame(ctx, null);
            drain(ctx, pkt, out);
            return out;
        } finally {
            av_packet_free(pkt);
            av_frame_free(frame);
            avcodec_free_context(ctx);
        }
    }

    private static void drain(AVCodecContext ctx, AVPacket pkt, List<byte[]> out) {
        while (avcodec_receive_packet(ctx, pkt) >= 0) {
            byte[] copy = new byte[pkt.size()];
            pkt.data().get(copy);
            out.add(copy);
            av_packet_unref(pkt);
        }
    }

    private static void fillTestFrame(AVFrame frame, int width, int height, int index) {
        BytePointer yPlane = frame.data(0);
        int yStride = frame.linesize(0);
        for (int row = 0; row < height; row++) {
            byte[] line = new byte[width];
            for (int x = 0; x < width; x++) {
                line[x] = (byte) (((x * 7 + row * 13 + index * 31) % 251) ^ (x & 1) * 90);
            }
            yPlane.position((long) row * yStride);
            yPlane.put(line, 0, width);
        }
        byte[] chromaLine = new byte[width / 2];
        Arrays.fill(chromaLine, (byte) 128);
        BytePointer uPlane = frame.data(1);
        BytePointer vPlane = frame.data(2);
        int cStride = frame.linesize(1);
        for (int row = 0; row < height / 2; row++) {
            uPlane.position((long) row * cStride);
            uPlane.put(chromaLine, 0, width / 2);
            vPlane.position((long) row * cStride);
            vPlane.put(chromaLine, 0, width / 2);
        }
    }
}
