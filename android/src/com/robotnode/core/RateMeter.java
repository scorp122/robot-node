package com.robotnode.core;

import java.util.ArrayDeque;

/** Events (or bytes) per second over a sliding window. Thread-safe. */
public final class RateMeter {
    private final long windowNs;
    private final ArrayDeque<long[]> events = new ArrayDeque<long[]>();
    private final long start = System.nanoTime();
    private double total;

    public RateMeter() {
        this(3.0);
    }

    public RateMeter(double windowSeconds) {
        this.windowNs = (long) (windowSeconds * 1e9);
    }

    public void tick() {
        tick(1);
    }

    public synchronized void tick(long amount) {
        long now = System.nanoTime();
        events.addLast(new long[]{now, amount});
        total += amount;
        prune(now);
    }

    private void prune(long now) {
        long cutoff = now - windowNs;
        while (!events.isEmpty() && events.peekFirst()[0] < cutoff) {
            total -= events.removeFirst()[1];
        }
    }

    public synchronized double rate() {
        long now = System.nanoTime();
        prune(now);
        double elapsed = Math.min(windowNs, now - start) / 1e9;
        return elapsed > 0.05 ? total / elapsed : 0.0;
    }
}
