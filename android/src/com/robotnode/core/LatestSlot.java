package com.robotnode.core;

/** Holds only the newest item; readers wait for something newer than what they saw. */
public final class LatestSlot<T> {
    public static final class Entry<T> {
        public final long seq;
        public final T item;

        Entry(long seq, T item) {
            this.seq = seq;
            this.item = item;
        }
    }

    private long seq;
    private T item;

    public synchronized void put(T value) {
        item = value;
        seq++;
        notifyAll();
    }

    /** The newest entry after lastSeq, or null on timeout. */
    public synchronized Entry<T> awaitNewer(long lastSeq, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        while (seq <= lastSeq || item == null) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) {
                return null;
            }
            wait(left);
        }
        return new Entry<T>(seq, item);
    }

    public synchronized Entry<T> peek() {
        return item == null ? null : new Entry<T>(seq, item);
    }

    public synchronized void wakeAll() {
        notifyAll();
    }
}
