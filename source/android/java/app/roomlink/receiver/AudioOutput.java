package app.roomlink.receiver;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTimestamp;
import android.media.AudioTrack;

import java.io.IOException;
import java.nio.ByteBuffer;

final class AudioOutput implements AutoCloseable {
    private static final int RATE = 48000, FRAME_BYTES = 4;
    private static final long MS = 1_000_000L;
    private final AudioTrack track;
    private final AudioTimestamp stamp = new AudioTimestamp();
    private final ByteBuffer pending = ByteBuffer.allocateDirect(16384);
    private long pendingPts, pendingSinceNs, writtenFrames, nextPoll, presentationNs, presentedFrame;
    private long originUs = Long.MIN_VALUE;
    private boolean hardwareClock;

    AudioOutput() throws IOException {
        int minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("TV audio output is unavailable.");
        track = new AudioTrack(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build(), new AudioFormat.Builder()
                .setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build(),
                Math.max(minimum, 6144), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
        pending.limit(0);
        try { track.play(); }
        catch (RuntimeException failure) { track.release(); throw failure; }
    }

    void submit(ByteBuffer pcm, long pts) throws IOException {
        pump();
        if (pending.hasRemaining()) return;
        pts += push(pcm, pts) * 1_000_000L / RATE;
        if (pcm.hasRemaining() && pcm.remaining() <= pending.capacity()) {
            pending.clear();
            pending.put(pcm).flip();
            pendingPts = pts;
            pendingSinceNs = System.nanoTime();
        }
    }

    void pump() throws IOException {
        if (!pending.hasRemaining()) return;
        if (System.nanoTime() - pendingSinceNs > 150 * MS) pending.position(pending.limit());
        else pendingPts += push(pending, pendingPts) * 1_000_000L / RATE;
    }

    private long push(ByteBuffer bytes, long pts) throws IOException {
        int written = track.write(bytes, bytes.remaining(), AudioTrack.WRITE_NON_BLOCKING);
        if (written < 0) throw new IOException("TV audio playback stopped.");
        long frames = written / FRAME_BYTES;
        if (frames > 0) {
            long anchor = pts - writtenFrames * 1_000_000L / RATE;
            if (originUs == Long.MIN_VALUE || Math.abs(anchor - originUs) > 30000)
                originUs = anchor;
            writtenFrames += frames;
        }
        return frames;
    }

    long renderTime(long mediaPtsUs, long now) {
        if (originUs == Long.MIN_VALUE) return now;
        if (now >= nextPoll) {
            if (track.getTimestamp(stamp) && stamp.framePosition > 0 && stamp.nanoTime <= now + 100 * MS
                    && now - stamp.nanoTime < 5000 * MS) {
                hardwareClock = true;
                presentedFrame = stamp.framePosition;
                presentationNs = stamp.nanoTime;
            } else {
                hardwareClock = false;
                long head = track.getPlaybackHeadPosition() & 0xffffffffL;
                if (head > 0) {
                    presentedFrame = head;
                    presentationNs = now;
                }
            }
            nextPoll = now + (hardwareClock ? 10000 : 100) * MS;
        }
        if (presentationNs == 0) return now;
        long correspondingPts = originUs + presentedFrame * 1_000_000L / RATE;
        return presentationNs + (mediaPtsUs - correspondingPts) * 1000L;
    }

    @Override public void close() { track.release(); }
}
