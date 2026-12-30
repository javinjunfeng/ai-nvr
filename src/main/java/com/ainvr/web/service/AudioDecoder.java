package com.ainvr.web.service;

import com.ainvr.miss.MissCommands;
import com.ainvr.miss.MissPacket;

import java.util.Arrays;

/** 将摄像头音频包标准化为 16kHz、16bit、单声道 PCM。 */
public final class AudioDecoder {
    private AudioDecoder() {}

    public static short[] decode(MissPacket packet) {
        return decode(packet, null);
    }

    /** 带 Opus 解码器的版本：摄像头音频为 Opus 时交给有状态解码器处理。 */
    public static short[] decode(MissPacket packet, OpusAudioDecoder opusDecoder) {
        if (packet == null || packet.payload() == null || packet.payload().length == 0) return new short[0];
        byte[] data = packet.payload();
        int codec = packet.codecId();
        if (codec == MissCommands.CODEC_PCM) return resamplePcm16(data, packet.sampleRate());
        if (codec == MissCommands.CODEC_PCMU) return resampleG711(data, false, packet.sampleRate());
        if (codec == MissCommands.CODEC_PCMA) return resampleG711(data, true, packet.sampleRate());
        if (codec == MissCommands.CODEC_OPUS) {
            return opusDecoder == null ? new short[0] : opusDecoder.decode(data);
        }
        return new short[0];
    }

    static short[] resamplePcm16(byte[] data, int sourceRate) {
        int count = data.length / 2;
        short[] input = new short[count];
        for (int i = 0; i < count; i++) {
            input[i] = (short) ((data[i * 2] & 0xff) | (data[i * 2 + 1] << 8));
        }
        return resample(input, sourceRate);
    }

    static short[] resampleG711(byte[] data, boolean alaw, int sourceRate) {
        short[] input = new short[data.length];
        for (int i = 0; i < data.length; i++) input[i] = alaw ? alawToLinear(data[i]) : ulawToLinear(data[i]);
        return resample(input, sourceRate);
    }

    static short[] resample(short[] input, int sourceRate) {
        if (input.length == 0) return input;
        if (sourceRate <= 0 || sourceRate == 16000) return input;
        int outputLength = Math.max(1, (int) Math.round(input.length * 16000.0 / sourceRate));
        short[] output = new short[outputLength];
        for (int i = 0; i < outputLength; i++) {
            double source = i * (sourceRate / 16000.0);
            int left = Math.min(input.length - 1, (int) source);
            int right = Math.min(input.length - 1, left + 1);
            double fraction = source - left;
            output[i] = (short) Math.round(input[left] * (1 - fraction) + input[right] * fraction);
        }
        return output;
    }

    static short ulawToLinear(byte value) {
        int u = (~value) & 0xff;
        int sign = u & 0x80;
        int exponent = (u >>> 4) & 7;
        int mantissa = u & 0x0f;
        int sample = ((mantissa << 3) + 0x84) << exponent;
        sample -= 0x84;
        return (short) (sign == 0 ? sample : -sample);
    }

    static short alawToLinear(byte value) {
        int a = (value ^ 0x55) & 0xff;
        int sign = a & 0x80;
        int exponent = (a >>> 4) & 7;
        int mantissa = a & 0x0f;
        int sample = exponent == 0 ? (mantissa << 4) + 8 : ((mantissa << 4) + 0x108) << (exponent - 1);
        return (short) (sign != 0 ? sample : -sample);
    }
}
