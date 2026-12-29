package com.ainvr.input;

import com.ainvr.miss.NalUnits;

import java.io.ByteArrayOutputStream;

final class VideoAccessUnits {
    private static final byte[] START = {0, 0, 0, 1};
    private final boolean hevc;
    private final byte[][] parameters;
    private boolean started;

    VideoAccessUnits(boolean hevc) {
        this.hevc = hevc;
        parameters = new byte[hevc ? 3 : 2][];
    }

    byte[] accept(byte[] data) {
        boolean key = NalUnits.containsIdr(hevc, data);
        if (started && !key && !startsWithConfig(data)) {
            return data;
        }
        var nals = NalUnits.split(hevc, data);
        for (var nal : nals) {
            int index = nal.type - (hevc ? 32 : 7);
            if (index >= 0 && index < parameters.length) {
                parameters[index] = nal.data;
            }
        }
        if (!key) {
            return null;
        }
        var complete = new ByteArrayOutputStream(data.length + 256);
        for (byte[] parameter : parameters) {
            if (parameter == null) {
                return null;
            }
            complete.writeBytes(START);
            complete.writeBytes(parameter);
        }
        for (var nal : nals) {
            int index = nal.type - (hevc ? 32 : 7);
            if (index < 0 || index >= parameters.length) {
                complete.writeBytes(START);
                complete.writeBytes(nal.data);
            }
        }
        started = true;
        return complete.toByteArray();
    }

    private boolean startsWithConfig(byte[] data) {
        int offset = data.length > 2 && data[2] == 1 ? 3 : 4;
        if (data.length <= offset) {
            return false;
        }
        int type = hevc ? NalUnits.h265Type(data[offset]) : NalUnits.h264Type(data[offset]);
        return hevc ? type >= 32 && type <= 34 : type == 7 || type == 8;
    }
}
