package com.ainvr.store;

import java.util.List;
import java.util.Map;

public record PresenceSettings(boolean stationaryEnabled, boolean loiteringEnabled,
                               int stationarySec, int loiteringSec, int sampleSec, List<String> dids) {
    public static final PresenceSettings DEFAULTS = new PresenceSettings(false, false, 30, 120, 5, List.of());

    public PresenceSettings {
        if (sampleSec < 2 || sampleSec > 15) {
            throw new IllegalArgumentException("采样间隔需在 2～15 秒之间");
        }
        if (stationarySec < 10 || stationarySec > 86400 || loiteringSec < 10 || loiteringSec > 86400) {
            throw new IllegalArgumentException("静止和滞留时长需在 10～86400 秒之间");
        }
        if ((stationaryEnabled && stationarySec < 2 * sampleSec)
                || (loiteringEnabled && loiteringSec < 2 * sampleSec)) {
            throw new IllegalArgumentException("启用的检测时长至少为采样间隔的两倍");
        }
        if (dids == null || dids.stream().anyMatch(did -> did == null || did.isBlank())) {
            throw new IllegalArgumentException("摄像头列表无效");
        }
        dids = dids.stream().map(String::trim).distinct().toList();
    }

    public boolean enabled() {
        return stationaryEnabled || loiteringEnabled;
    }

    public boolean covers(String did) {
        return dids.isEmpty() || dids.contains(did);
    }

    public static PresenceSettings parse(Object value) {
        if (!(value instanceof Map<?, ?> data)
                || !(data.get("stationaryEnabled") instanceof Boolean stationary)
                || !(data.get("loiteringEnabled") instanceof Boolean loitering)
                || !(data.get("stationarySec") instanceof Integer stationaryDuration)
                || !(data.get("loiteringSec") instanceof Integer loiteringDuration)
                || !(data.get("sampleSec") instanceof Integer interval)
                || !(data.get("dids") instanceof List<?> devices)
                || !devices.stream().allMatch(String.class::isInstance)) {
            throw new IllegalArgumentException("请提供两个检测开关、整数秒数和摄像头列表");
        }
        return new PresenceSettings(stationary, loitering, stationaryDuration, loiteringDuration, interval,
                devices.stream().map(String.class::cast).toList());
    }
}
