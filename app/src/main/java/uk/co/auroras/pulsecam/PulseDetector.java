package uk.co.auroras.pulsecam;

import java.util.Arrays;

/**
 * Turns a stream of fingertip brightness samples (PPG signal) into heart rate.
 *
 * 1. Band-pass: subtract a slow moving average (removes drift from finger pressure / exposure),
 *    then lightly smooth (removes sensor noise). Inverted, because more blood = darker image.
 * 2. BPM: autocorrelation of the last 8 s of signal, searching periods between 0.33 s and 1.6 s
 *    (180 to ~38 BPM). Robust to the small second bump in each beat (dicrotic notch).
 * 3. The reported value is the median of the last few estimates, so it doesn't jump around.
 */
final class PulseDetector {

    private static final int MAX = 600;              // ~20 s of samples at 30 fps
    private static final double WARMUP_S = 1.5;      // let the filters settle
    private static final double WINDOW_S = 8.0;      // autocorrelation window
    private static final double MIN_DATA_S = 5.0;    // data needed before first estimate
    private static final double MIN_PERIOD = 60.0 / 200;   // search a bit beyond 180 so 180 is not an edge
    private static final double MAX_PERIOD = 60.0 / 38;
    private static final double MIN_QUALITY = 0.5;   // minimum normalised autocorrelation
    private static final int ESTIMATES_KEPT = 5;

    private final double[] wave = new double[MAX];
    private final double[] times = new double[MAX];
    private int count, head;

    private boolean started;
    private double startT, lastT, baseline, smooth, nextEstimateT;
    private double prev1, prev2, prevT1, lastBeat = -10;
    private long beatSerial;

    private final double[] estimates = new double[ESTIMATES_KEPT];
    private int estimateCount;
    private int bpm;

    synchronized void reset() {
        count = 0; head = 0;
        started = false;
        baseline = smooth = prev1 = prev2 = prevT1 = 0;
        lastBeat = -10;
        estimateCount = 0;
        bpm = 0;
    }

    /** @param t time in seconds, @param x average red brightness of the frame */
    synchronized void add(double t, double x) {
        if (!started) {
            started = true; startT = t; lastT = t; baseline = x;
            nextEstimateT = t + WARMUP_S + MIN_DATA_S;
            return;
        }
        double dt = t - lastT;
        if (dt <= 0) return;
        if (dt > 0.5) {            // big gap in frames: start again
            reset();
            add(t, x);
            return;
        }
        lastT = t;

        baseline += dt / (0.6 + dt) * (x - baseline);
        smooth += dt / (0.06 + dt) * ((x - baseline) - smooth);
        double y = -smooth;

        if (t - startT < WARMUP_S) return;

        wave[head] = y;
        times[head] = t;
        head = (head + 1) % MAX;
        if (count < MAX) count++;

        if (t >= nextEstimateT) {
            nextEstimateT = t + 0.5;
            estimate();
        }
        detectBeat(t, y);
        prev2 = prev1; prev1 = y; prevT1 = t;
    }

    /** Beat events, used only for the on-screen "pulse" animation. */
    private void detectBeat(double t, double y) {
        if (count < 3 || !(prev1 > prev2 && prev1 >= y)) return;
        // Must be in the upper part of the last ~1.5 s of signal
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            int idx = (head - 1 - i + MAX) % MAX;
            if (t - times[idx] > 1.5) break;
            lo = Math.min(lo, wave[idx]);
            hi = Math.max(hi, wave[idx]);
        }
        if (prev1 < lo + 0.6 * (hi - lo)) return;
        double minGap = bpm > 0 ? 0.6 * 60.0 / bpm : MIN_PERIOD;
        if (prevT1 - lastBeat < minGap) return;
        lastBeat = prevT1;
        beatSerial++;
    }

    private void estimate() {
        // Collect the last WINDOW_S seconds
        int n = 0;
        for (int i = 0; i < count; i++) {
            int idx = (head - 1 - i + MAX) % MAX;
            if (lastT - times[idx] > WINDOW_S) break;
            n++;
        }
        if (n < 30) return;
        int first = (head - n + MAX) % MAX;
        double span = lastT - times[first];
        if (span < MIN_DATA_S * 0.9) return;
        double fs = (n - 1) / span;

        double[] s = new double[n];
        // Remove a straight-line trend from the window (leftover slow drift)
        double sx = 0, sy = 0, sxx = 0, sxy = 0;
        for (int i = 0; i < n; i++) {
            s[i] = wave[(first + i) % MAX];
            sx += i; sy += s[i]; sxx += (double) i * i; sxy += i * s[i];
        }
        double slope = (n * sxy - sx * sy) / (n * sxx - sx * sx);
        double icpt = (sy - slope * sx) / n;
        double energy = 0;
        for (int i = 0; i < n; i++) { s[i] -= icpt + slope * i; energy += s[i] * s[i]; }
        if (energy <= 1e-9) return;

        int minLag = Math.max(2, (int) Math.floor(MIN_PERIOD * fs));
        int maxLag = Math.min(n / 2, (int) Math.ceil(MAX_PERIOD * fs));
        if (maxLag <= minLag + 2) return;
        double[] r = new double[maxLag + 2];
        for (int lag = minLag - 1; lag <= maxLag + 1; lag++) {
            double acc = 0;
            for (int i = 0; i + lag < n; i++) acc += s[i] * s[i + lag];
            r[lag] = acc / energy * n / (n - lag);   // normalised, corrected for overlap
        }
        double best = -1;
        int bestLag = -1;
        for (int lag = minLag; lag <= maxLag; lag++) {
            if (r[lag] > best) { best = r[lag]; bestLag = lag; }
        }
        if (best < MIN_QUALITY) return;
        // The strongest lag must be a real peak, not just the edge of the search range
        // (an edge maximum means there is no clear rhythm, e.g. noise reading as ~180 BPM)
        if (bestLag <= minLag || bestLag >= maxLag
                || r[bestLag] < r[bestLag - 1] || r[bestLag] < r[bestLag + 1]) return;
        // Prefer a shorter lag that is nearly as strong, but only if the strongest lag is a
        // whole multiple of it (i.e. it really is the fundamental, not a noise/notch artefact)
        int pick = bestLag;
        for (int lag = minLag; lag < bestLag; lag++) {
            if (r[lag] >= r[lag - 1] && r[lag] >= r[lag + 1] && r[lag] >= 0.7 * best) {
                double k = Math.round(bestLag / (double) lag);
                if (k < 2 || k > 5 || Math.abs(bestLag - k * lag) > 0.1 * bestLag) continue;
                // A true fundamental has a clear dip between it and its multiple
                double dip = Double.MAX_VALUE;
                for (int j = lag + 1; j < bestLag; j++) dip = Math.min(dip, r[j]);
                if (dip < r[lag] - 0.15) { pick = lag; break; }
            }
        }
        if (pick <= minLag - 1 || pick >= maxLag + 1) return;
        // Parabolic interpolation for sub-sample precision
        double a = r[pick - 1], b = r[pick], c = r[pick + 1];
        double denom = a - 2 * b + c;
        double offset = denom != 0 ? 0.5 * (a - c) / denom : 0;
        double period = (pick + Math.max(-0.5, Math.min(0.5, offset))) / fs;

        double value = 60.0 / period;
        if (value < 38 || value > 180) return;
        System.arraycopy(estimates, 0, estimates, 1, ESTIMATES_KEPT - 1);
        estimates[0] = value;
        if (estimateCount < ESTIMATES_KEPT) estimateCount++;
        if (estimateCount >= 3) {
            double[] e = Arrays.copyOf(estimates, estimateCount);
            Arrays.sort(e);
            bpm = (int) Math.round(e[e.length / 2]);
        }
    }

    synchronized int getBpm() { return bpm; }

    /** Size of the pulse wave over the last 2 s, a rough signal-strength measure. */
    synchronized double getAmplitude() {
        double lo = Double.MAX_VALUE, hi = -Double.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            int idx = (head - 1 - i + MAX) % MAX;
            if (lastT - times[idx] > 2.0) break;
            lo = Math.min(lo, wave[idx]);
            hi = Math.max(hi, wave[idx]);
        }
        return hi > lo ? hi - lo : 0;
    }

    synchronized long getBeatSerial() { return beatSerial; }

    /** 0..1 progress towards the first reading. */
    synchronized float getProgress() {
        if (bpm > 0) return 1f;
        if (!started) return 0f;
        double needed = WARMUP_S + MIN_DATA_S + 1.0;   // first estimate + two more at 0.5 s steps
        return (float) Math.min(0.95, (lastT - startT) / needed);
    }

    /** Copies up to out.length of the latest filtered samples, oldest first. Returns how many. */
    synchronized int copyWave(float[] out) {
        int n = Math.min(out.length, count);
        for (int i = 0; i < n; i++) {
            out[i] = (float) wave[(head - n + i + MAX) % MAX];
        }
        return n;
    }
}
