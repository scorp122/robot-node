package com.robotnode.core.mavlink;

/**
 * MAVLink framing: v1 and v2 parsing (signed v2 frames are accepted, the signature is ignored) and
 * v2 or v1 encoding. Only messages listed in {@link MavMsg} are decoded; others are skipped.
 */
public final class MavCodec {
    public static final int STX_V1 = 0xFE;
    public static final int STX_V2 = 0xFD;

    private MavCodec() {
    }

    /** One received message. The payload is zero-extended to the message's full length. */
    public static final class Packet {
        public final int msgId;
        public final int sysId;
        public final int compId;
        public final int seq;
        public final boolean v2;
        public final byte[] payload;

        Packet(int msgId, int sysId, int compId, int seq, boolean v2, byte[] payload) {
            this.msgId = msgId;
            this.sysId = sysId;
            this.compId = compId;
            this.seq = seq;
            this.v2 = v2;
            this.payload = payload;
        }
    }

    /** CRC-16/MCRF4XX ("X.25") as used by MAVLink. */
    static int crcAccumulate(int b, int crc) {
        int tmp = (b ^ crc) & 0xff;
        tmp = (tmp ^ (tmp << 4)) & 0xff;
        return ((crc >>> 8) ^ (tmp << 8) ^ (tmp << 3) ^ (tmp >>> 4)) & 0xffff;
    }

    static int crc(byte[] buf, int off, int len, int crcExtra) {
        int c = 0xffff;
        for (int i = off; i < off + len; i++) {
            c = crcAccumulate(buf[i] & 0xff, c);
        }
        return crcAccumulate(crcExtra & 0xff, c);
    }

    /** Builds frames with a running sequence number. Thread-safe. */
    public static final class Encoder {
        private final int sysId;
        private final int compId;
        private int seq;
        private volatile boolean v1;

        public Encoder(int sysId, int compId) {
            this.sysId = sysId;
            this.compId = compId;
        }

        /** Use MAVLink 1 framing (for vehicles that only speak v1). */
        public void setV1(boolean v1) {
            this.v1 = v1;
        }

        public boolean isV1() {
            return v1;
        }

        public synchronized byte[] frame(int msgId, byte[] payload) {
            int extra = MavMsg.crcExtra(msgId);
            if (extra < 0) {
                throw new IllegalArgumentException("unknown message " + msgId);
            }
            byte[] f;
            if (v1 && msgId < 256) {
                int len = Math.min(payload.length, MavMsg.baseLength(msgId));
                f = new byte[6 + len + 2];
                f[0] = (byte) STX_V1;
                f[1] = (byte) len;
                f[2] = (byte) seq;
                f[3] = (byte) sysId;
                f[4] = (byte) compId;
                f[5] = (byte) msgId;
                System.arraycopy(payload, 0, f, 6, len);
                int c = crc(f, 1, 5 + len, extra);
                f[6 + len] = (byte) c;
                f[7 + len] = (byte) (c >>> 8);
            } else {
                int len = payload.length;
                while (len > 1 && payload[len - 1] == 0) {   // MAVLink 2 drops trailing zero bytes
                    len--;
                }
                f = new byte[10 + len + 2];
                f[0] = (byte) STX_V2;
                f[1] = (byte) len;
                f[4] = (byte) seq;
                f[5] = (byte) sysId;
                f[6] = (byte) compId;
                f[7] = (byte) msgId;
                f[8] = (byte) (msgId >>> 8);
                f[9] = (byte) (msgId >>> 16);
                System.arraycopy(payload, 0, f, 10, len);
                int c = crc(f, 1, 9 + len, extra);
                f[10 + len] = (byte) c;
                f[11 + len] = (byte) (c >>> 8);
            }
            seq = (seq + 1) & 0xff;
            return f;
        }
    }

    /** Streaming parser: feed it bytes in any chunking, get whole messages back. Not thread-safe. */
    public static final class Parser {
        public interface Listener {
            void onPacket(Packet p);
        }

        private byte[] buf = new byte[1024];
        private int start;
        private int end;
        public long packets;
        public long v2Packets;
        public long crcErrors;
        public long unknown;
        public long droppedBytes;

        public void feed(byte[] data, int off, int len, Listener listener) {
            if (end + len > buf.length) {
                System.arraycopy(buf, start, buf, 0, end - start);
                end -= start;
                start = 0;
                if (end + len > buf.length) {
                    byte[] bigger = new byte[Math.max(buf.length * 2, end + len)];
                    System.arraycopy(buf, 0, bigger, 0, end);
                    buf = bigger;
                }
            }
            System.arraycopy(data, off, buf, end, len);
            end += len;
            parse(listener);
            if (start == end) {
                start = 0;
                end = 0;
            }
        }

        private void parse(Listener listener) {
            while (end - start > 0) {
                int stx = buf[start] & 0xff;
                if (stx != STX_V1 && stx != STX_V2) {
                    start++;
                    droppedBytes++;
                    continue;
                }
                boolean v2 = stx == STX_V2;
                int header = v2 ? 10 : 6;
                if (end - start < header) {
                    return;
                }
                int len = buf[start + 1] & 0xff;
                int incompat = v2 ? buf[start + 2] & 0xff : 0;
                if ((incompat & ~0x01) != 0) {   // unknown incompatibility flag: cannot parse, resync
                    start++;
                    droppedBytes++;
                    continue;
                }
                int total = header + len + 2 + ((incompat & 0x01) != 0 ? 13 : 0);
                if (end - start < total) {
                    return;
                }
                int msgId = v2 ? (buf[start + 7] & 0xff) | (buf[start + 8] & 0xff) << 8 | (buf[start + 9] & 0xff) << 16
                        : buf[start + 5] & 0xff;
                int extra = MavMsg.crcExtra(msgId);
                if (extra < 0) {   // a message we don't decode: skip the whole frame
                    unknown++;
                    start += total;
                    continue;
                }
                int c = crc(buf, start + 1, header - 1 + len, extra);
                int rx = (buf[start + header + len] & 0xff) | (buf[start + header + len + 1] & 0xff) << 8;
                if (c != rx) {
                    crcErrors++;
                    start++;
                    droppedBytes++;
                    continue;
                }
                byte[] payload = new byte[Math.max(len, MavMsg.fullLength(msgId))];
                System.arraycopy(buf, start + header, payload, 0, len);
                int seq = buf[start + (v2 ? 4 : 2)] & 0xff;
                int sys = buf[start + (v2 ? 5 : 3)] & 0xff;
                int comp = buf[start + (v2 ? 6 : 4)] & 0xff;
                start += total;
                packets++;
                if (v2) {
                    v2Packets++;
                }
                listener.onPacket(new Packet(msgId, sys, comp, seq, v2, payload));
            }
        }
    }
}
