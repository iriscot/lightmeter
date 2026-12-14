package org.iriscot.lightmeter;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;

/**
 * Independent frequency estimator for TCS3408 SEE event 769.
 * Uses 2048 samples, nominal 2 kHz sampling, mean removal, Hann window,
 * radix-2 FFT and parabolic interpolation around the dominant peak.
 * The result is an estimate, not a calibrated photometric standard.
 */
public final class FlickerAnalyzer {
    public static final int FFT_SIZE = 2048;
    public static final double NOMINAL_SAMPLE_RATE_HZ = 2000.0;
    private static final int HOP_SIZE = 512;
    private static final int MAX_BIN = FFT_SIZE / 2 - 2;

    static final int MAX_PEAKS = 5;
    private static final double[] NO_PEAKS = new double[0];

    public static final class Result {
        // Ascending frequency order, including the dominant reading.
        public final double[] peaksHz;
        public final double frequencyHz;
        public final double prominenceDb;
        public final double modulationPercent;
        public final double dutyPercent;
        public final double mean;
        public final int samples;
        public final double[] spectrum;
        public final double[] waveform;
        public final boolean hasPeak;
        public final String quality;

        Result(double frequencyHz, double prominenceDb, double modulationPercent, double dutyPercent,
               double mean, int samples, double[] spectrum, double[] waveform, boolean hasPeak, String quality, double[] peaksHz) {
            this.peaksHz = peaksHz;
            this.frequencyHz = frequencyHz;
            this.prominenceDb = prominenceDb;
            this.modulationPercent = modulationPercent;
            this.dutyPercent = dutyPercent;
            this.mean = mean;
            this.samples = samples;
            this.spectrum = spectrum;
            this.waveform = waveform;
            this.hasPeak = hasPeak;
            this.quality = quality;
        }
    }

    private final ArrayDeque<Double> samples = new ArrayDeque<>(FFT_SIZE * 2);
    // Require a repeatable local maximum before reporting a frequency.
    static final double MIN_LOCAL_DB = 15.0;
    static final int MIN_PWM_SAMPLES = 8;
    private static final double BIN_HZ = NOMINAL_SAMPLE_RATE_HZ / FFT_SIZE;
    private double[] previousCandidates = NO_PEAKS;
    private int nextWindow = FFT_SIZE;
    private long lastTicks = Long.MIN_VALUE;
    private long lastArrivalNs;
    private int lastGain = -1;
    private long acceptedSamples;
    private long duplicateEvents;

    public synchronized Result acceptCsvLine(String line) {
        if (line == null || line.isEmpty()) return null;
        String[] p = line.split(",");
        if (p.length < 7 || !"769".equals(p[0])) return null;
        try {
            long ticks = Long.parseUnsignedLong(p[1]);
            int gain = Integer.parseInt(p[3]);
            int count = Integer.parseInt(p[5]);
            if (count < 1 || count > 120 || p.length != 6 + count || gain <= 0) return null;
            if (ticks == lastTicks) {
                duplicateEvents++;
                return null;
            }
            long now = System.nanoTime();
            boolean gainChanged = lastGain > 0 && gain != lastGain;
            boolean gap = lastTicks != Long.MIN_VALUE && (now - lastArrivalNs > 200_000_000L
                    || Long.compareUnsigned(ticks, lastTicks) < 0);
            if (gainChanged || gap) {
                samples.clear();
                previousCandidates = NO_PEAKS;
                // Reacquire strong lamp signals quickly without joining different gains.
                nextWindow = gainChanged ? HOP_SIZE : FFT_SIZE;
            }
            lastTicks = ticks;
            lastGain = gain;
            lastArrivalNs = now;

            double scale = 512.0 / gain;
            for (int i = 0; i < count; i++) {
                int raw = Integer.parseInt(p[6 + i]);
                if (raw < 0 || raw > 65535) return null;
                samples.addLast(raw * scale);
                acceptedSamples++;
            }
            if (samples.size() < nextWindow) {
                if (!gainChanged && !gap) return null;
                return new Result(Double.NaN, 0, Double.NaN, Double.NaN, Double.NaN,
                        0, new double[0], new double[0], false, gainChanged ? "GAIN" : "CHECKING", NO_PEAKS);
            }

            // During recovery, analyze disjoint 512-sample blocks until the full
            // 2048-sample window is available. Preserve the spectrum's bin spacing.
            boolean shortWindow = nextWindow < FFT_SIZE;
            int length = shortWindow ? HOP_SIZE : FFT_SIZE;
            double[] window = new double[length];
            int i = 0;
            for (double value : samples) {
                if (i >= nextWindow) break;
                int index = i++ - (nextWindow - length);
                if (index >= 0) window[index] = value;
            }
            if (shortWindow) nextWindow += HOP_SIZE;
            else for (int n = 0; n < HOP_SIZE; n++) samples.removeFirst();
            return analyze(window, 65535 * scale);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    public synchronized long getAcceptedSamples() { return acceptedSamples; }
    public synchronized long getDuplicateEvents() { return duplicateEvents; }
    public synchronized void reset() {
        samples.clear();
        previousCandidates = NO_PEAKS;
        nextWindow = FFT_SIZE;
        lastTicks = Long.MIN_VALUE;
        lastArrivalNs = 0;
        lastGain = -1;
        acceptedSamples = 0;
        duplicateEvents = 0;
    }

    private Result analyze(double[] input, double ceiling) {
        boolean shortWindow = input.length < FFT_SIZE;
        int clipped = 0;
        for (double value : input) if (value >= ceiling) clipped++;
        boolean saturated = clipped >= input.length * 0.02;
        double mean = 0;
        for (double v : input) mean += v;
        mean /= input.length;

        double[] re = new double[FFT_SIZE];
        double[] im = new double[FFT_SIZE];
        for (int i = 0; i < input.length; i++) {
            double hann = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (input.length - 1));
            re[i] = (input[i] - mean) * hann;
        }
        fft(re, im);

        int bins = FFT_SIZE / 2;
        double[] power = new double[bins];
        double[] spectrum = new double[bins];
        for (int k = 0; k < bins; k++) {
            power[k] = re[k] * re[k] + im[k] * im[k];
            spectrum[k] = Math.sqrt(power[k]);
        }

        double slowPower = 0;
        for (int k = 1; k < 5; k++) slowPower += power[k];
        List<Integer> maxima = new ArrayList<>();
        for (int k = shortWindow ? 32 : 5; k <= MAX_BIN; k++) {
            if (power[k] <= 1e-18 || power[k] <= power[k - 1] || power[k] < power[k + 1]) continue;
            if (k < 16 && linePower(power, k) <= slowPower) continue;
            maxima.add(k);
        }
        maxima.sort((a, b) -> Double.compare(linePower(power, b), linePower(power, a)));

        // Suppress Hann sidelobes and small spurs. Short gain-recovery windows
        // are zero padded, so their effective resolution is four times coarser.
        double separation = 4 * NOMINAL_SAMPLE_RATE_HZ / input.length;
        double minimumPower = maxima.isEmpty() ? 0 : linePower(power, maxima.get(0)) / 250;
        double[] candidates = new double[MAX_PEAKS];
        double[] peaks = new double[MAX_PEAKS];
        int count = 0;
        int stable = 0;
        double frequency = Double.NaN;
        double prominence = 0;
        for (int bin : maxima) {
            if (linePower(power, bin) < minimumPower || count == MAX_PEAKS) break;
            double hz = interpolate(power, bin);
            if (hz < 5 || near(candidates, count, hz, separation)) continue;
            double db = localProminence(power, bin);
            if (db < (shortWindow ? 25 : MIN_LOCAL_DB)) continue;
            candidates[count++] = hz;
            if (!near(previousCandidates, previousCandidates.length, hz, BIN_HZ)) continue;
            if (stable == 0) {
                frequency = hz;
                prominence = db;
            }
            peaks[stable++] = hz;
        }
        previousCandidates = Arrays.copyOf(candidates, count);
        peaks = Arrays.copyOf(peaks, stable);
        Arrays.sort(peaks);
        boolean confirmed = stable > 0;
        double modulation = Double.NaN;
        double duty = Double.NaN;
        if (confirmed && !saturated) {
            double period = NOMINAL_SAMPLE_RATE_HZ / frequency;
            modulation = modulationDepth(input, period);
            if (period >= MIN_PWM_SAMPLES) duty = estimateDuty(input, period);
        }
        return new Result(confirmed ? frequency : Double.NaN, prominence, modulation, duty,
                mean, input.length, spectrum, preview(input, mean), confirmed,
                saturated ? "CLIPPED" : confirmed ? "STABLE" : count > 0 ? "CHECKING" : "NO STABLE PEAK", peaks);
    }

    private static boolean near(double[] frequencies, int count, double hz, double tolerance) {
        for (int i = 0; i < count; i++) {
            if (Math.abs(frequencies[i] - hz) <= tolerance) return true;
        }
        return false;
    }

    private static double linePower(double[] power, int bin) {
        return power[bin - 1] + power[bin] + power[bin + 1];
    }

    private static double interpolate(double[] power, int peak) {
        double alpha = Math.log(Math.max(1e-30, power[peak - 1]));
        double beta = Math.log(Math.max(1e-30, power[peak]));
        double gamma = Math.log(Math.max(1e-30, power[peak + 1]));
        double denom = alpha - 2.0 * beta + gamma;
        double delta = Math.abs(denom) < 1e-12 ? 0.0 : 0.5 * (alpha - gamma) / denom;
        delta = Math.max(-0.5, Math.min(0.5, delta));
        return (peak + delta) * BIN_HZ;
    }

    private static double localProminence(double[] power, int peak) {

        // A rising noise floor can make high bins look strong against the global median.
        int first = Math.max(1, peak - 32);
        int last = Math.min(power.length - 1, peak + 32);
        double[] background = new double[last - first + 1];
        int n = 0;
        for (int k = first; k <= last; k++) {
            if (Math.abs(k - peak) > 3) background[n++] = power[k];
        }
        Arrays.sort(background, 0, n);
        return 10.0 * Math.log10(power[peak] / Math.max(1e-30, background[n / 2]));
    }

    // Take the median depth across short blocks to limit the effect of drift and outliers.
    private static double modulationDepth(double[] input, double period) {
        int length = Math.max(64, (int) Math.ceil(period));
        double[] depths = new double[input.length / length];
        double[] block = new double[length];
        int trim = length / 100;
        for (int i = 0; i < depths.length; i++) {
            System.arraycopy(input, i * length, block, 0, length);
            Arrays.sort(block);
            double low = block[trim];
            double high = block[length - 1 - trim];
            depths[i] = high > 0 ? 100 * (high - low) / (high + low) : 0;
        }
        Arrays.sort(depths);
        return (depths[(depths.length - 1) / 2] + depths[depths.length / 2]) / 2;
    }

    // Only classify a two-level waveform with repeatable edges. Count complete
    // cycles in the original FIFO samples, before the graph is downsampled.
    private static double estimateDuty(double[] input, double period) {
        double[] sorted = input.clone();
        Arrays.sort(sorted);
        double low = sorted[input.length / 100];
        double high = sorted[input.length - 1 - input.length / 100];
        double span = high - low;
        if (span <= 0) return Double.NaN;

        int plateauSamples = 0;
        int rise = -1;
        int fall = -1;
        int cycles = 0;
        int highSamples = 0;
        int totalSamples = 0;
        double threshold = low + span / 2;
        for (int i = 0; i < input.length; i++) {
            if (Math.min(Math.abs(input[i] - low), Math.abs(input[i] - high)) <= 0.12 * span) {
                plateauSamples++;
            }
            if (i == 0) continue;
            if (input[i - 1] >= threshold && input[i] < threshold) fall = i;
            if (input[i - 1] >= threshold || input[i] < threshold) continue;
            if (rise >= 0) {
                int length = i - rise;
                int width = fall - rise;
                if (Math.abs(length - period) > Math.max(1.5, 0.05 * period)
                        || width < 2 || length - width < 2) return Double.NaN;
                cycles++;
                highSamples += width;
                totalSamples += length;
            }
            rise = i;
        }
        if (cycles < 3 || plateauSamples < 0.8 * input.length) return Double.NaN;
        return 100.0 * highSamples / totalSamples;
    }

    private static double[] preview(double[] input, double mean) {
        int out = 256;
        double[] preview = new double[out];
        for (int i = 0; i < out; i++) {
            int start = i * input.length / out;
            int end = Math.max(start + 1, (i + 1) * input.length / out);
            double sum = 0;
            for (int j = start; j < end; j++) sum += input[j] - mean;
            preview[i] = sum / (end - start);
        }
        return preview;
    }

    private static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double tr = re[i]; re[i] = re[j]; re[j] = tr;
                double ti = im[i]; im[i] = im[j]; im[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double angle = -2.0 * Math.PI / len;
            double wLenRe = Math.cos(angle), wLenIm = Math.sin(angle);
            for (int i = 0; i < n; i += len) {
                double wRe = 1.0, wIm = 0.0;
                for (int j = 0; j < len / 2; j++) {
                    int u = i + j, v = u + len / 2;
                    double vRe = re[v] * wRe - im[v] * wIm;
                    double vIm = re[v] * wIm + im[v] * wRe;
                    re[v] = re[u] - vRe;
                    im[v] = im[u] - vIm;
                    re[u] += vRe;
                    im[u] += vIm;
                    double nextRe = wRe * wLenRe - wIm * wLenIm;
                    wIm = wRe * wLenIm + wIm * wLenRe;
                    wRe = nextRe;
                }
            }
        }
    }
}
