package com.robotnode.core.link;

import java.io.Closeable;
import java.io.IOException;

/** A byte pipe to the flight controller (USB serial, UDP or TCP). */
public interface ByteLink extends Closeable {
    /** Blocks until bytes arrive; returns the count, 0 on a harmless timeout, or -1 at end of stream. */
    int read(byte[] buf) throws IOException;

    void write(byte[] data) throws IOException;

    /** Short human-readable description, e.g. "USB CP2102 @57600". */
    String describe();

    /** Opens links; FlightLink calls it again after a link drops. */
    interface Factory {
        ByteLink open() throws IOException;

        String describe();
    }
}
