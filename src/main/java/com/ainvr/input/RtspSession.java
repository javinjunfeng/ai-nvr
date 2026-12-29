package com.ainvr.input;

import com.ainvr.hub.MediaSession;
import com.ainvr.miss.MissCommands;
import com.ainvr.miss.MissPacket;
import org.bytedeco.ffmpeg.avcodec.AVPacket;
import org.bytedeco.ffmpeg.avformat.AVFormatContext;
import org.bytedeco.ffmpeg.avformat.AVIOInterruptCB;
import org.bytedeco.ffmpeg.avutil.AVDictionary;
import org.bytedeco.ffmpeg.avutil.AVRational;
import org.bytedeco.javacpp.Pointer;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_H264;
import static org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_HEVC;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_alloc;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_free;
import static org.bytedeco.ffmpeg.global.avcodec.av_packet_unref;
import static org.bytedeco.ffmpeg.global.avformat.av_find_input_format;
import static org.bytedeco.ffmpeg.global.avformat.av_read_frame;
import static org.bytedeco.ffmpeg.global.avformat.avformat_alloc_context;
import static org.bytedeco.ffmpeg.global.avformat.avformat_close_input;
import static org.bytedeco.ffmpeg.global.avformat.avformat_open_input;
import static org.bytedeco.ffmpeg.global.avutil.AVMEDIA_TYPE_VIDEO;
import static org.bytedeco.ffmpeg.global.avutil.AV_NOPTS_VALUE;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_free;
import static org.bytedeco.ffmpeg.global.avutil.av_dict_set;
import static org.bytedeco.ffmpeg.global.avutil.av_rescale_q;

final class RtspSession implements MediaSession {
    private static final long TIMEOUT = TimeUnit.SECONDS.toNanos(10);
    private static final int MAX_PACKET = 16 * 1024 * 1024;
    private static final AVRational MILLIS = new AVRational().num(1).den(1000);
    private static final ConcurrentHashMap<Long, RtspSession> ACTIVE = new ConcurrentHashMap<>();
    private static final AVIOInterruptCB.Callback_Pointer INTERRUPT = new AVIOInterruptCB.Callback_Pointer() {
        @Override
        public int call(Pointer opaque) {
            RtspSession session = opaque == null ? null : ACTIVE.get(opaque.address());
            return session == null || session.interrupted() ? 1 : 0;
        }
    };

    private final Thread reader = Thread.currentThread();
    private final AVFormatContext context = avformat_alloc_context();
    private final long contextId = context == null ? 0 : context.address();
    private volatile long deadline;
    private volatile boolean stopped;
    private AVPacket packet;
    private int videoIndex;
    private int codec;
    private int sequence;
    private long lastMillis;
    private long lastArrival;
    private AVRational timeBase;
    private VideoAccessUnits units;

    private RtspSession() {
    }

    static RtspSession open(String address) throws IOException {
        RtspSession session = new RtspSession();
        if (session.context == null || session.context.isNull()) {
            throw new IOException("RTSP 上下文分配失败");
        }
        boolean opened = false;
        try {
            session.connect(address);
            opened = true;
            return session;
        } finally {
            if (!opened) {
                session.close();
            }
        }
    }

    private void connect(String address) throws IOException {
        deadline = System.nanoTime() + TIMEOUT;
        ACTIVE.put(contextId, this);
        context.interrupt_callback().callback(INTERRUPT).opaque(context);
        AVDictionary options = new AVDictionary(null);
        try {
            av_dict_set(options, "rtsp_transport", "tcp", 0);
            av_dict_set(options, "allowed_media_types", "video", 0);
            av_dict_set(options, "timeout", "5000000", 0);
            int status = avformat_open_input(context, address, av_find_input_format("rtsp"), options);
            if (status < 0) {
                throw new IOException("RTSP 连接失败，错误码 " + status);
            }
        } finally {
            av_dict_free(options);
        }
        for (int index = 0; index < context.nb_streams(); index++) {
            var stream = context.streams(index);
            var params = stream.codecpar();
            if (params.codec_type() != AVMEDIA_TYPE_VIDEO
                    || (params.codec_id() != AV_CODEC_ID_H264 && params.codec_id() != AV_CODEC_ID_HEVC)) {
                continue;
            }
            videoIndex = index;
            timeBase = stream.time_base();
            boolean hevc = params.codec_id() == AV_CODEC_ID_HEVC;
            codec = hevc ? MissCommands.CODEC_H265 : MissCommands.CODEC_H264;
            units = new VideoAccessUnits(hevc);
            if (params.extradata_size() > 0 && params.extradata_size() <= MAX_PACKET) {
                byte[] config = new byte[params.extradata_size()];
                params.extradata().get(config);
                units.accept(config);
            }
            packet = av_packet_alloc();
            if (packet == null || packet.isNull()) {
                throw new IOException("RTSP 视频包分配失败");
            }
            return;
        }
        throw new IOException("RTSP 未提供 H.264 或 H.265 视频流");
    }

    @Override
    public String protocol() {
        return "RTSP/TCP";
    }

    @Override
    public synchronized MissPacket readPacket() throws IOException {
        deadline = System.nanoTime() + TIMEOUT;
        while (!interrupted()) {
            int status = av_read_frame(context, packet);
            if (status < 0) {
                throw new IOException("RTSP 取流中断，错误码 " + status);
            }
            try {
                if (packet.stream_index() != videoIndex || packet.size() <= 0 || packet.size() > MAX_PACKET) {
                    continue;
                }
                byte[] payload = new byte[packet.size()];
                packet.data().get(payload);
                byte[] video = units.accept(payload);
                if (video == null) {
                    continue;
                }
                long pts = packet.pts() == AV_NOPTS_VALUE ? packet.dts() : packet.pts();
                long now = System.nanoTime();
                long elapsed = sequence == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(now - lastArrival);
                lastMillis = pts == AV_NOPTS_VALUE ? lastMillis + elapsed : av_rescale_q(pts, timeBase, MILLIS);
                lastArrival = now;
                return new MissPacket(codec, ++sequence, 0, lastMillis, video);
            } finally {
                av_packet_unref(packet);
            }
        }
        throw new IOException("RTSP 读取已停止或等待可解码画面超时");
    }

    private boolean interrupted() {
        return stopped || reader.isInterrupted() || System.nanoTime() - deadline >= 0;
    }

    @Override
    public void requestStop() {
        stopped = true;
    }

    @Override
    public void close() {
        requestStop();
        synchronized (this) {
            try {
                if (packet != null && !packet.isNull()) {
                    av_packet_free(packet);
                }
                if (!context.isNull()) {
                    avformat_close_input(context);
                }
            } finally {
                ACTIVE.remove(contextId, this);
            }
        }
    }
}
