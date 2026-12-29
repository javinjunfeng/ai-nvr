package com.ainvr.hub;

import com.ainvr.miss.MissPacket;

import java.io.Closeable;
import java.io.IOException;

public interface MediaSession extends Closeable {
    String protocol();

    MissPacket readPacket() throws IOException;

    default void requestStop() throws IOException {
        close();
    }
}
