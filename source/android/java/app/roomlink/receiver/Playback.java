package app.roomlink.receiver;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.view.Surface;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;

final class Playback implements AutoCloseable {
    private static final String AVC = "video/avc";
    static final int[][] MODES = {{960, 540, 30}, {1280, 720, 30}, {1920, 1080, 30}, {1920, 1080, 60}};
    private final Surface surface;
    private final int[] mode;
    private final boolean sound;
    private final Runnable rendered;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private boolean audioFailed, hasFrame;
    private int recoveries;
    private final PlaybackTiming timing = new PlaybackTiming();
    private MediaCodec video;
    private MediaCodec aac;
    private AudioOutput audioOutput;
    private final Offset offset;
    interface Offset { int milliseconds(); }

    private byte[] sps, pps;
    private final java.util.List<String> decoders;

    Playback(Surface surface, int modeIndex, boolean sound, Runnable rendered, Offset offset) throws IOException {
        this.surface = surface;
        this.mode = MODES[modeIndex];
        this.sound = sound;
        this.rendered = rendered;
        this.offset = offset;
        decoders = decodersFor(mode);
        if (decoders.isEmpty()) throw new IOException("This TV cannot decode the selected quality.");
    }

    static int supportedModes() {
        int mask = 0;
        for (int index = 0; index < MODES.length; index++)
            if (!decodersFor(MODES[index]).isEmpty()) mask |= 1 << index;
        return mask;
    }

    private static java.util.List<String> decodersFor(int[] mode) {
        java.util.List<String> hardware = new java.util.ArrayList<>();
        java.util.List<String> software = new java.util.ArrayList<>();
        for (MediaCodecInfo decoder : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (decoder.isEncoder()) continue;
            String name = decoder.getName();
            String simple = name.toLowerCase(java.util.Locale.ROOT);
            boolean sw = Build.VERSION.SDK_INT >= 29 ? !decoder.isHardwareAccelerated()
                    : simple.startsWith("omx.google.") || simple.startsWith("c2.android.") || simple.startsWith("omx.ffmpeg.");
            if (sw && mode[1] > 720) continue;
            try {
                MediaCodecInfo.CodecCapabilities caps = decoder.getCapabilitiesForType(AVC);
                MediaCodecInfo.VideoCapabilities sizes = caps.getVideoCapabilities();
                if (sizes != null && sizes.areSizeAndRateSupported(mode[0], mode[1], mode[2]))
                    (sw ? software : hardware).add(name);
            } catch (IllegalArgumentException ignored) { }
        }
        hardware.addAll(software);
        return hardware;
    }

    void play(DataInputStream in) throws IOException {
        final long startup = System.nanoTime();
        new MpegTs(sound, (picture, data, length, pts) -> {
            if (!hasFrame && System.nanoTime() - startup > 20_000_000_000L)
                throw new IOException(video == null
                        ? "No usable H.264 keyframe arrived. Try Compatibility mode on the PC."
                        : "The TV decoder started without showing a frame. Retry in safe mode.");
            if (picture) frame(data, length, pts);
            else if (!audioFailed) {
                try {
                    sound(data, length, pts);
                    if (aac != null) drainAudio();
                } catch (IOException | RuntimeException err) {
                    audioFailed = true;
                    releaseAudio();
                }
            }
        }).read(in);
    }

    private void frame(byte[] data, int length, long pts) throws IOException {
        if (video == null) {
            boolean idr = false;
            int start = startCode(data, 0, length);
            while (start >= 0) {
                int header = start + (data[start + 2] == 1 ? 3 : 4);
                if (header >= length) break;
                int following = startCode(data, header + 1, length);
                int type = data[header] & 31;
                if (type == 7 || type == 8) {
                    int end = following < 0 ? length : following;
                    byte[] config = new byte[end - header + 4];
                    config[3] = 1;
                    System.arraycopy(data, header, config, 4, end - header);
                    if (type == 7) sps = config;
                    else pps = config;
                }
                if (type == 5) idr = true;
                start = following;
            }
            if (!idr || sps == null || pps == null) return;
            startDecoder();
        }
        try {
            for (int attempt = 0; attempt < 16; attempt++) {
                if (append(video, data, 0, length, pts, 8000)) {
                    drainVideo();
                    return;
                }
                drainVideo();
            }
            resetDecoder("The TV decoder fell behind. Try safe mode.");
        } catch (MediaCodec.CodecException error) {
            resetDecoder("The TV decoder could not play this stream. Try safe mode.");
        }
    }

    private void startDecoder() throws IOException {
        for (String name : decoders) {
            boolean lowLatency = Build.VERSION.SDK_INT >= 30;
            for (int attempt = lowLatency ? 0 : 1; attempt < 2; attempt++) {
                MediaCodec candidate = null;
                try {
                    candidate = MediaCodec.createByCodecName(name);
                    MediaFormat format = MediaFormat.createVideoFormat(AVC, mode[0], mode[1]);
                    format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MpegTs.MAX_PICTURE);
                    format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
                    format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
                    if (attempt == 0 && candidate.getCodecInfo().getCapabilitiesForType(AVC)
                            .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
                        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                    candidate.configure(format, surface, null, 0);
                    candidate.start();
                    video = candidate;
                    return;
                } catch (IOException | RuntimeException error) {
                    if (candidate != null) try { candidate.release(); } catch (RuntimeException ignored) { }
                }
            }
        }
        throw new IOException("No TV decoder could start at " + mode[1] + "p. Retry in safe mode.");
    }

    private void resetDecoder(String reason) throws IOException {
        try { video.release(); } catch (RuntimeException ignored) { }
        video = null;
        if (++recoveries >= 3) throw new IOException(reason);
    }

    private static int startCode(byte[] data, int from, int length) {
        for (int i = from; i + 2 < length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 &&
                    (data[i + 2] == 1 || (i + 3 < length && data[i + 2] == 0 && data[i + 3] == 1))) return i;
        }
        return -1;
    }

    private void drainVideo() {
        if (video == null) return;
        for (int pass = 0; pass < 8; pass++) {
            int index = video.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED)
                continue;
            if (index < 0) return;
            long now = System.nanoTime();
            long soundTime = audioOutput == null ? timing.videoOnly(now, info.presentationTimeUs, mode[2])
                    : audioOutput.renderTime(info.presentationTimeUs, now);
            long target = PlaybackTiming.pictureTime(now, soundTime, audioOutput == null
                    ? Math.max(0, offset.milliseconds()) : offset.milliseconds(), true);
            if (target <= now) video.releaseOutputBuffer(index, true);
            else video.releaseOutputBuffer(index, target);
            if (!hasFrame) {
                hasFrame = true;
                rendered.run();
            }
        }
    }

    private void sound(byte[] bytes, int length, long pts) throws IOException {
        if (aac == null) {
            MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", 48000, 2);
            format.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[] {0x11, (byte)0x90}));
            aac = MediaCodec.createDecoderByType("audio/mp4a-latm");
            aac.configure(format, null, null, 0);
            aac.start();
        }
        int offset = 0;
        while (offset + 7 <= length) {
            if ((bytes[offset] & 255) != 255 || (bytes[offset + 1] & 240) != 240)
                throw new IOException("Invalid TV audio frame.");
            int size = ((bytes[offset + 3] & 3) << 11) | ((bytes[offset + 4] & 255) << 3) |
                    ((bytes[offset + 5] & 224) >> 5);
            int head = (bytes[offset + 1] & 1) == 1 ? 7 : 9;
            if (size <= head || offset + size > length) throw new IOException("Incomplete TV audio frame.");
            drainAudio();
            append(aac, bytes, offset + head, size - head, pts, 1000);
            pts += 21333;
            offset += size;
        }
    }

    private void drainAudio() throws IOException {
        if (audioOutput != null) audioOutput.pump();
        while (true) {
            int index = aac.dequeueOutputBuffer(info, 0);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (audioOutput != null) audioOutput.close();
                audioOutput = new AudioOutput();
                continue;
            }
            if (index < 0) return;
            try {
                ByteBuffer decoded = aac.getOutputBuffer(index);
                if (audioOutput != null && decoded != null && info.size > 0) {
                    decoded.position(info.offset);
                    decoded.limit(info.offset + info.size);
                    audioOutput.submit(decoded, info.presentationTimeUs);
                }
            } finally {
                aac.releaseOutputBuffer(index, false);
            }
        }
    }

    private static boolean append(MediaCodec codec, byte[] data, int offset, int length,
                               long pts, int timeout) throws IOException {
        int index = codec.dequeueInputBuffer(timeout);
        if (index < 0) return false;
        ByteBuffer target = codec.getInputBuffer(index);
        if (target == null || target.capacity() < length) throw new IOException("The TV decoder cannot hold this frame.");
        target.clear();
        target.put(data, offset, length);
        codec.queueInputBuffer(index, 0, length, pts, 0);
        return true;
    }

    private void releaseAudio() {
        if (audioOutput != null) {
            try { audioOutput.close(); } catch (RuntimeException ignored) { }
            audioOutput = null;
        }
        if (aac != null) {
            try { aac.release(); } catch (RuntimeException ignored) { }
            aac = null;
        }
    }

    @Override public void close() {
        releaseAudio();
        if (video != null) {
            try { video.release(); } catch (RuntimeException ignored) { }
        }
    }
}
