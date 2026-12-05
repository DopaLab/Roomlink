package app.roomlink.receiver;

final class PlaybackTiming {
    private long lastPtsUs = Long.MIN_VALUE, lastTargetNs;

    // Spread early frames across their media timestamps. A late frame plays immediately.
    long videoOnly(long now, long ptsUs, int fps) {
        long delta = ptsUs - lastPtsUs;
        long interval = 1_000_000_000L / fps;
        long target = now;
        if (lastPtsUs != Long.MIN_VALUE && delta > 0 && delta < 150_000L)
            target = Math.max(now, Math.min(lastTargetNs + delta * 1000L, now + interval));
        lastPtsUs = ptsUs;
        lastTargetNs = target;
        return target;
    }

    static long pictureTime(long nowNs, long soundNs, int pictureAdjustmentMs, boolean tvSound) {
        if (!tvSound || Math.abs(soundNs - nowNs) > 350_000_000L) soundNs = nowNs;
        int adjustment = tvSound ? pictureAdjustmentMs : Math.max(0, pictureAdjustmentMs);
        return Math.max(nowNs, Math.min(soundNs + adjustment * 1_000_000L, nowNs + 150_000_000L));
    }
}
