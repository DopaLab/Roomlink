package app.roomlink.receiver;

import java.io.DataInputStream;
import java.io.IOException;

final class MpegTs {
    static final int MAX_PICTURE = 1024 * 1024;
    interface Frames { void accept(boolean video, byte[] data, int length, long pts) throws IOException; }
    private final Frames frames;
    private final boolean sound;
    private final Pes picture = new Pes(MAX_PICTURE);
    private final Pes audio = new Pes(8192);
    private final byte[] ts = new byte[188 * 88];
    MpegTs(boolean sound, Frames frames) {
        this.sound = sound;
        this.frames = frames;
    }

    void read(DataInputStream in) throws IOException {
        int carry = 0;
        while (true) {
            int count = in.read(ts, carry, ts.length - carry);
            if (count < 0) throw new java.io.EOFException();
            int end = carry + count;
            int pos = 0;
            while (pos + 188 <= end) {
                parse(pos);
                pos += 188;
            }
            carry = end - pos;
            if (carry > 0 && pos > 0) System.arraycopy(ts, pos, ts, 0, carry);
        }
    }

    private void parse(int pos) throws IOException {
        if ((ts[pos] & 255) != 0x47) throw new IOException("The PC sent an invalid video packet.");
        if ((ts[pos + 1] & 128) != 0 || (ts[pos + 3] & 16) == 0) return;
        int pid = ((ts[pos + 1] & 31) << 8) | (ts[pos + 2] & 255);
        if (pid != 256 && (!sound || pid != 257)) return;
        boolean start = (ts[pos + 1] & 64) != 0;
        int offset = (ts[pos + 3] & 32) == 0 ? 4 : 5 + (ts[pos + 4] & 255);
        if (offset > 188) throw new IOException("Invalid transport packet.");
        if (offset < 188) push(pid == 256, start, pos + offset, pos + 188);
    }

    private void push(boolean isVideo, boolean start, int offset, int end) throws IOException {
        Pes current = isVideo ? picture : audio;
        if (start) {
            deliver(isVideo, current);
            if (offset + 14 > end || ts[offset] != 0 || ts[offset + 1] != 0 ||
                    ts[offset + 2] != 1 || (ts[offset + 7] & 128) == 0)
                throw new IOException("The PC sent an unsupported stream header.");
            int head = ts[offset + 8] & 255;
            int length = (ts[offset + 4] & 255) * 256 + (ts[offset + 5] & 255);
            long t = ((long)(ts[offset + 9] & 14) << 29) |
                    ((long)(ts[offset + 10] & 255) << 22) |
                    ((long)(ts[offset + 11] & 254) << 14) |
                    ((long)(ts[offset + 12] & 255) << 7) | ((ts[offset + 13] & 254) >> 1);
            current.pts = t * 100 / 9;
            current.remaining = length == 0 ? -1 : length - 3 - head;
            if (head < 5 || current.remaining < -1 || offset + 9 + head > end)
                throw new IOException("Invalid stream timestamps.");
            current.collecting = true;
            offset += 9 + head;
        }
        if (!current.collecting) return;
        int copy = end - offset;
        if (current.remaining >= 0) copy = Math.min(copy, current.remaining);
        current.append(ts, offset, copy);
        if (current.remaining >= 0) {
            current.remaining -= copy;
            if (current.remaining == 0) deliver(isVideo, current);
        }
    }

    private void deliver(boolean isVideo, Pes pes) throws IOException {
        if (pes.used > 0) {
            frames.accept(isVideo, pes.data, pes.used, pes.pts);
        }
        pes.used = 0;
        pes.collecting = false;
    }

    private static final class Pes {
        final byte[] data;
        int used, remaining;
        long pts;
        boolean collecting;
        Pes(int capacity) { data = new byte[capacity]; }
        void append(byte[] source, int offset, int count) throws IOException {
            if (used + count > data.length) throw new IOException("The PC sent an oversized media frame.");
            System.arraycopy(source, offset, data, used, count);
            used += count;
        }
    }
}
