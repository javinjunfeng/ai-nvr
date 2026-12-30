package com.ainvr.web.service;

import org.bytedeco.ffmpeg.avcodec.AVCodec;
import org.bytedeco.ffmpeg.avcodec.AVCodecContext;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avutil.AVFrame;
import org.bytedeco.javacpp.FloatPointer;
import org.bytedeco.javacpp.Pointer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;

import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_OPUS;
import static org.bytedeco.ffmpeg.global.avcodec.av_new_packet;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_alloc_context3;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_find_decoder;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_free_context;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_open2;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_receive_frame;
import static org.bytedeco.ffmpeg.global.avcodec.avcodec_send_packet;
import static org.bytedeco.ffmpeg.global.avutil.AV_CH_LAYOUT_STEREO;
import static org.bytedeco.ffmpeg.global.avutil.AV_LOG_ERROR;
import static org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_FLTP;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_alloc;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_free;
import static org.bytedeco.ffmpeg.global.avutil.av_frame_unref;
import static org.bytedeco.ffmpeg.global.avutil.av_log_set_level;

/**
 * 摄像头 Opus 音频包（通常 48kHz 立体声、40ms/包）解码为 16kHz 单声道 PCM。
 *
 * <p>小米部分机型（如 chuangmi.camera.81ac1、isa.camera.cw501）直播音频为裸 Opus 包，
 * 无法走 PCM/G.711 分支。这里复用 bytedeco FFmpeg 的 Opus 解码器，按 3:1 抽取到 16kHz，
 * 并保持跨包解码器状态；解码失败时返回空数组，不影响视频主链路。</p>
 */
final class OpusAudioDecoder implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(OpusAudioDecoder.class);
    private static final int OPUS_RATE = 48_000;
    private static final int TARGET_RATE = 16_000;
    private static final int DECIMATION = OPUS_RATE / TARGET_RATE;

    private final AVCodecContext context;
    private final AVFrame frame;
    private final AVPacket packet;
    private final boolean ready;

    OpusAudioDecoder() {
        AVCodecContext ctx = null;
        AVFrame f = null;
        AVPacket p = null;
        boolean ok = false;
        try {
            av_log_set_level(AV_LOG_ERROR);
            AVCodec codec = avcodec_find_decoder(AV_CODEC_ID_OPUS);
            if (codec == null) {
                throw new IllegalStateException("未找到 Opus 解码器");
            }
            ctx = avcodec_alloc_context3(codec);
            ctx.sample_rate(OPUS_RATE);
            ctx.sample_fmt(AV_SAMPLE_FMT_FLTP);
            ctx.channels(2);
            ctx.channel_layout(AV_CH_LAYOUT_STEREO);
            if (avcodec_open2(ctx, codec, (org.bytedeco.ffmpeg.avutil.AVDictionary) null) < 0) {
                throw new IllegalStateException("Opus 解码器打开失败");
            }
            f = av_frame_alloc();
            p = av_packet_alloc();
            ok = true;
        } catch (Throwable error) {
            log.warn("Opus 音频解码器初始化失败：{}", error.toString());
            if (ctx != null) {
                avcodec_free_context(ctx);
                ctx = null;
            }
            if (f != null) {
                av_frame_free(f);
                f = null;
            }
            if (p != null) {
                av_packet_free(p);
                p = null;
            }
        }
        this.context = ctx;
        this.frame = f;
        this.packet = p;
        this.ready = ok;
    }

    boolean isReady() {
        return ready;
    }

    synchronized short[] decode(byte[] opus) {
        if (!ready || opus == null || opus.length == 0) {
            return new short[0];
        }
        try {
            av_new_packet(packet, opus.length);
            packet.data().put(opus, 0, opus.length);
            int sent = avcodec_send_packet(context, packet);
            av_packet_unref(packet);
            if (sent < 0) {
                return new short[0];
            }
            short[] out = new short[2048];
            int count = 0;
            while (avcodec_receive_frame(context, frame) == 0) {
                int samples = frame.nb_samples();
                Pointer p0 = frame.data().get(0);
                Pointer p1 = frame.data().get(1);
                if (p0 == null || p0.isNull() || samples <= 0) {
                    av_frame_unref(frame);
                    continue;
                }
                FloatPointer left = new FloatPointer(p0);
                FloatPointer right = p1 == null || p1.isNull() ? null : new FloatPointer(p1);
                for (int i = 0; i < samples; i += DECIMATION) {
                    float value = left.get(i);
                    if (right != null) {
                        value = (value + right.get(i)) * 0.5f;
                    }
                    int v = Math.round(value * 32767.0f);
                    if (v > 32767) v = 32767;
                    if (v < -32768) v = -32768;
                    if (count >= out.length) {
                        out = Arrays.copyOf(out, out.length * 2);
                    }
                    out[count++] = (short) v;
                }
                av_frame_unref(frame);
            }
            return Arrays.copyOf(out, count);
        } catch (Throwable error) {
            log.debug("Opus 解码失败：{}", error.toString());
            return new short[0];
        }
    }

    @Override
    public synchronized void close() {
        try {
            if (context != null) {
                avcodec_free_context(context);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (frame != null) {
                av_frame_free(frame);
            }
        } catch (Throwable ignored) {
        }
        try {
            if (packet != null) {
                av_packet_free(packet);
            }
        } catch (Throwable ignored) {
        }
    }
}
