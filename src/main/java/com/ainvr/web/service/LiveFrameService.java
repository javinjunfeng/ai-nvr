package com.ainvr.web.service;

import com.ainvr.codec.LiveFrameDecoder;
import com.ainvr.hub.CameraConnector;
import com.ainvr.hub.StreamHub;
import com.ainvr.hub.StreamSink;
import com.ainvr.miss.MissPacket;
import com.ainvr.model.CameraDevice;
import com.ainvr.web.api.ApiException;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 「兼容画面模式」帧源：按摄像头和画质档位复用订阅、解码器与最新 JPEG，同设备共用上游。
 *
 * <p>为什么不用逐次 {@link SnapshotService#capture(String)}：后者每次请求都新建解码器并
 * 立刻退订，而 {@link StreamHub#unsubscribe} 在无消费者时会直接断开摄像头上游。若前端按
 * 500ms 轮询快照，就会变成每半秒重连一次 CS2 通道，正好触发历史上「命令通道溢出 / 15 秒
 * 自激重连」那类故障。因此这里保持订阅，空闲一段时间后才整体回收。</p>
 *
 * <p>节流与缩放由 {@link LiveFrameDecoder} 完成（默认 ≤5fps、宽 ≤1280），解码后输出 JPEG，
 * 浏览器只需 {@code <img>} 即可显示——不依赖 MSE、不依赖 HEVC 硬解，飞牛 App 的 Android
 * WebView、iOS WKWebView、PC 浏览器都能出画面。代价是无声音、帧率较低且解码消耗 CPU，
 * 因此仅作为 HLS 不可用时的兜底，并按需启停。</p>
 */
@Service
public class LiveFrameService {

    private static final Logger log = LoggerFactory.getLogger(LiveFrameService.class);

    public enum Quality {
        ULTRA(3840, 200L, 2),
        HIGH(1920, 200L, 2),
        STANDARD(1280, 200L, LiveFrameDecoder.DEFAULT_JPEG_SCALE),
        SMOOTH(640, 500L, 5);

        private final int maxWidth;
        private final long intervalMs;
        private final int jpegScale;

        Quality(int maxWidth, long intervalMs, int jpegScale) {
            this.maxWidth = maxWidth;
            this.intervalMs = intervalMs;
            this.jpegScale = jpegScale;
        }

        public long intervalMs() {
            return intervalMs;
        }
    }

    private record SourceKey(String did, Quality quality) {}

    /** 冷启动等首帧上限。 */
    private static final long FIRST_FRAME_TIMEOUT_MS = 20_000L;
    /** 无人取帧超过该时长即回收订阅与解码器。 */
    private static final long IDLE_RETIRE_MS = 20_000L;
    private static final long JANITOR_PERIOD_MS = 5_000L;

    private final StreamHub hub;
    private final CameraConnector connector;
    private final Map<SourceKey, Source> sources = new ConcurrentHashMap<>();
    private final ScheduledExecutorService janitor =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "invr-liveframe-janitor");
                t.setDaemon(true);
                return t;
            });

    public LiveFrameService(StreamHub hub, CameraConnector connector) {
        this.hub = hub;
        this.connector = connector;
        janitor.scheduleAtFixedRate(this::retireIdle, JANITOR_PERIOD_MS,
                JANITOR_PERIOD_MS, TimeUnit.MILLISECONDS);
    }

    /**
     * 取该摄像头当前最新画面。首次调用会建立订阅并等待首帧；之后直接返回缓存帧。
     *
     * @throws ApiException 设备不存在/离线、等待首帧超时或解码失败
     */
    public byte[] frame(String did) {
        return frame(did, Quality.STANDARD);
    }

    public byte[] frame(String did, Quality quality) {
        SourceKey key = new SourceKey(did, quality);
        Source source = sources.computeIfAbsent(key, this::create);
        source.lastAccess = System.currentTimeMillis();
        Sample sample = source.latest.get();
        if (sample != null) {
            return sample.jpeg();
        }
        try {
            return source.first.get(FIRST_FRAME_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 第四十八轮：失败路径补观测日志——此前 500/503 全静默，真机排障只能靠前端 breadcrumb
            log.warn("[{}] 兼容画面首帧等待超时（{}ms），回收帧源", did, FIRST_FRAME_TIMEOUT_MS);
            retire(key, source);
            throw new ApiException(503, "兼容画面取帧超时，请确认摄像头在线后重试");
        } catch (ExecutionException e) {
            retire(key, source);
            Throwable cause = e.getCause();
            log.warn("[{}] 兼容画面首帧失败：{}", did,
                    cause == null ? e.toString() : cause.toString());
            if (cause instanceof ApiException api) {
                throw api;
            }
            throw new ApiException(500, "兼容画面取帧失败："
                    + (cause == null ? e.toString() : cause.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ApiException(500, "兼容画面取帧被中断");
        }
    }

    record Sample(byte[] jpeg, long capturedAtMs, Object stream) {}

    Sample latestSample(String did) {
        SourceKey key = new SourceKey(did, Quality.STANDARD);
        Source source = sources.computeIfAbsent(key, this::create);
        source.lastAccess = System.currentTimeMillis();
        Sample sample = source.latest.get();
        if (sample == null && source.first.isCompletedExceptionally()) {
            retire(key, source);
        }
        return sample;
    }

    /** 当前是否有活跃帧源（供诊断/测试观察）。 */
    public int activeSources() {
        return sources.size();
    }

    private Source create(SourceKey key) {
        String did = key.did();
        Quality quality = key.quality();
        CameraDevice device = connector.findDevice(did);
        if (device == null) {
            throw ApiException.notFound("设备列表中未找到 did=" + did);
        }
        if (!device.online()) {
            throw new ApiException(503, "摄像头当前不在线，无法获取兼容画面");
        }

        Source source = new Source(new LiveFrameDecoder(quality.intervalMs, quality.maxWidth, quality.jpegScale));
        source.lastAccess = System.currentTimeMillis();
        StreamSink sink = new StreamSink() {
            private Object stream = new Object();

            @Override
            public void onReset(int generation) {
                stream = new Object();
                source.latest.set(null);
                if (source.first.isDone()) {
                    source.first = new CompletableFuture<>();
                }
                try {
                    source.decoder.reset();
                } catch (Throwable failure) {
                    source.first.completeExceptionally(failure);
                }
            }

            @Override
            public void onPacket(MissPacket packet, int generation) {
                if (source.retired.get()) {
                    return;
                }
                try {
                    byte[] jpeg = source.decoder.accept(packet);
                    if (jpeg != null) {
                        source.latest.set(new Sample(jpeg, System.currentTimeMillis(), stream));
                        if (!source.first.isDone()) {
                            source.first.complete(jpeg);
                        }
                    }
                } catch (Throwable failure) {
                    if (!source.first.isDone()) {
                        source.first.completeExceptionally(failure);
                    }
                    log.warn("[{}] 兼容画面解码异常（已跳过）：{}", did, failure.toString());
                }
            }
        };
        source.sink = sink;
        // subscribe 会同步回放当前 GOP，首个包即 IDR，通常当次调用内就能拿到首帧
        hub.subscribe(did, device.model(), connector.openerFor(device), sink);
        log.info("兼容画面帧源已建立 did={} quality={}（活跃帧源={}）", did, quality, sources.size() + 1);
        return source;
    }

    private void retireIdle() {
        long now = System.currentTimeMillis();
        for (Map.Entry<SourceKey, Source> entry : sources.entrySet()) {
            if (now - entry.getValue().lastAccess > IDLE_RETIRE_MS) {
                retire(entry.getKey(), entry.getValue());
            }
        }
    }

    private void retire(SourceKey key, Source source) {
        if (!source.retired.compareAndSet(false, true)) {
            return;
        }
        try {
            hub.unsubscribe(key.did(), source.sink);
        } catch (Throwable failure) {
            log.warn("[{}] 兼容画面退订异常：{}", key.did(), failure.toString());
        }
        source.decoder.close();
        sources.remove(key, source);
        log.info("兼容画面帧源已回收 did={} quality={}", key.did(), key.quality());
    }

    @PreDestroy
    public void shutdown() {
        janitor.shutdownNow();
        sources.forEach(this::retire);
    }

    private static final class Source {
        final LiveFrameDecoder decoder;
        final AtomicReference<Sample> latest = new AtomicReference<>();
        volatile CompletableFuture<byte[]> first = new CompletableFuture<>();
        final java.util.concurrent.atomic.AtomicBoolean retired = new java.util.concurrent.atomic.AtomicBoolean(false);
        volatile StreamSink sink;
        volatile long lastAccess;

        Source(LiveFrameDecoder decoder) {
            this.decoder = decoder;
        }
    }
}
