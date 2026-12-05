package app.roomlink.receiver;

import java.io.*;
import java.util.Arrays;

public final class TransportTest {
    public static void main(String[] args) throws IOException {
        // Each TS packet carries one length-delimited video PES and a distinct payload.
        byte[] stream = new byte[188 * 200];
        for (int pos = 0; pos < stream.length; pos += 188) {
            byte[] header = {0x47, 0x41, 0, 0x10, 0, 0, 1, (byte)0xe0, 0, (byte)178,
                    (byte)0x80, (byte)0x80, 5, 0x21, 0, 1, 0, 1};
            System.arraycopy(header, 0, stream, pos, header.length);
            Arrays.fill(stream, pos + header.length, pos + 188, (byte)(pos / 188));
        }
        for (int chunk : new int[] {1, 187, 188, 189, 1316, 16384, stream.length}) {
            int[] frames = {0};
            InputStream pieces = new ByteArrayInputStream(stream) {
                @Override public int read(byte[] b, int off, int len) {
                    return super.read(b, off, Math.min(chunk, len));
                }
            };
            try {
                new MpegTs(false, (video, data, length, pts) -> {
                    if (!video || length != 170 || pts != 0) throw new AssertionError("PES header");
                    for (int i = 0; i < length; i++)
                        if (data[i] != (byte)frames[0]) throw new AssertionError("Payload");
                    frames[0]++;
                }).read(new DataInputStream(pieces));
            } catch (EOFException expected) { }
            if (frames[0] != 200) throw new AssertionError("Lost frame with chunk " + chunk);
        }
        byte[] sample = new byte[96 * 1024 + 1];
        sample[sample.length - 1] = 5;
        DataInputStream input = new DataInputStream(new ByteArrayInputStream(sample));
        ByteArrayOutputStream ack = new ByteArrayOutputStream();
        Lan.acknowledgeLinkCheck(input, new DataOutputStream(ack));
        if (!Arrays.equals(ack.toByteArray(), new byte[] {'B'}) || input.readUnsignedByte() != 5)
            throw new AssertionError("Link check consumed the stream setup header");
        PlaybackTiming timing = new PlaybackTiming();
        long now = 1000000000L;
        if (timing.videoOnly(now, 0, 30) != now ||
                timing.videoOnly(now, 33333, 30) != now + 33333000 ||
                timing.videoOnly(now, 66666, 30) > now + 33333333 ||
                timing.videoOnly(now + 250000000, 99999, 30) != now + 250000000)
            throw new AssertionError("Burst or late frame pacing");
        System.out.println("Passed all fragmentation and pacing cases.");
    }
}
