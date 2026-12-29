package com.ainvr.hub;

import java.io.IOException;

/**
 * 上游连接开启器：每次（重）连接时由 {@link CameraStream} 调用。
 *
 * <p>每次重新协商并建立可不断 {@code readPacket()} 的 {@link MediaSession}。</p>
 *
 * <p>连接的关闭由 {@link CameraStream} 负责，实现方不要在返回后自行关闭。</p>
 */
@FunctionalInterface
public interface MissOpener {

    /**
     * 建立一条全新的上游取流连接并开始推流。
     *
     * @return 已开始取流的会话
     * @throws IOException 协商/握手/登录/启动任一步骤失败（调用方据此退避重试）
     */
    MediaSession open() throws IOException;

    /**
     * 本次连接一个媒体包都没收到（设备接受会话却拒绝推流）时由 {@link CameraStream} 回调。
     * 支持自适应降级的实现可据此在下一次 {@link #open()} 中调整取流档位。
     */
    default void noteNoFrame() {
    }

    /** 本次连接已正常出帧，重置降级状态。 */
    default void noteFrame() {
    }

    /**
     * 设备状态发生变化（重新上线 / IP 变化 / 用户改档位）时清空一切失败计数。
     * 否则刚恢复的设备会沿用之前累积的自动降级档位，明明可以高清却仍以最低档取流。
     */
    default void resetFailures() {
        noteFrame();
    }
}
