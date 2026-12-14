package org.iriscot.lightmeter;

import java.util.Arrays;

/** Small streaming filters for sensor values. */
final class SignalFilters {
    private SignalFilters() {}

    /**
     * Median-of-three rejects isolated spikes; a time-aware EMA then smooths
     * the remaining signal. The EMA coefficient is derived from elapsed time,
     * so its response does not depend on the sensor callback rate.
     */
    static final class Median3Ema {
        private final float timeConstantSeconds;
        private final float[] window = new float[3];
        private int next;
        private boolean initialized;
        private float output;
        private long lastTimestampNs;

        Median3Ema(float timeConstantSeconds) {
            if (!(timeConstantSeconds > 0f)) {
                throw new IllegalArgumentException("Time constant must be positive");
            }
            this.timeConstantSeconds = timeConstantSeconds;
        }

        float update(float value, long timestampNs) {
            if (!Float.isFinite(value)) return initialized ? output : Float.NaN;

            if (!initialized || timestampNs <= lastTimestampNs
                    || timestampNs - lastTimestampNs > 2_500_000_000L) {
                Arrays.fill(window, value);
                next = 0;
                output = value;
                lastTimestampNs = timestampNs;
                initialized = true;
                return output;
            }

            window[next] = value;
            next = (next + 1) % window.length;
            float median = median3(window[0], window[1], window[2]);

            double dt = (timestampNs - lastTimestampNs) / 1_000_000_000.0;
            double alpha = 1.0 - Math.exp(-dt / timeConstantSeconds);
            output += (float) alpha * (median - output);
            lastTimestampNs = timestampNs;
            return output;
        }

        void reset() {
            initialized = false;
            next = 0;
            lastTimestampNs = 0L;
        }

        private static float median3(float a, float b, float c) {
            if (a > b) { float t = a; a = b; b = t; }
            if (b > c) { float t = b; b = c; c = t; }
            if (a > b) { float t = a; a = b; b = t; }
            return b;
        }
    }

    /** Median-only filter for quantized/event-like values such as the vendor flicker code. */
    static final class Median3 {
        private final float[] window = new float[3];
        private int next;
        private boolean initialized;
        private long lastTimestampNs;

        float update(float value, long timestampNs) {
            if (!Float.isFinite(value)) return initialized ? median3(window[0], window[1], window[2]) : Float.NaN;
            if (!initialized || timestampNs <= lastTimestampNs
                    || timestampNs - lastTimestampNs > 2_500_000_000L) {
                Arrays.fill(window, value);
                initialized = true;
                next = 0;
                lastTimestampNs = timestampNs;
                return value;
            }
            window[next] = value;
            next = (next + 1) % window.length;
            lastTimestampNs = timestampNs;
            return median3(window[0], window[1], window[2]);
        }

        void reset() {
            initialized = false;
            next = 0;
            lastTimestampNs = 0L;
        }

        private static float median3(float a, float b, float c) {
            if (a > b) { float t = a; a = b; b = t; }
            if (b > c) { float t = b; b = c; c = t; }
            if (a > b) { float t = a; a = b; b = t; }
            return b;
        }
    }


    /** Median-of-five plus time-aware EMA for noisier derived metrics. */
    static final class Median5Ema {
        private final float timeConstantSeconds;
        private final float[] window = new float[5];
        private int count;
        private int next;
        private boolean initialized;
        private float output;
        private long lastTimestampNs;

        Median5Ema(float timeConstantSeconds) {
            if (!(timeConstantSeconds > 0f)) {
                throw new IllegalArgumentException("Time constant must be positive");
            }
            this.timeConstantSeconds = timeConstantSeconds;
        }

        float update(float value, long timestampNs) {
            if (!Float.isFinite(value)) return initialized ? output : Float.NaN;

            if (!initialized || timestampNs <= lastTimestampNs
                    || timestampNs - lastTimestampNs > 2_500_000_000L) {
                Arrays.fill(window, value);
                count = window.length;
                next = 0;
                output = value;
                lastTimestampNs = timestampNs;
                initialized = true;
                return output;
            }

            window[next] = value;
            next = (next + 1) % window.length;
            if (count < window.length) count++;
            float median = median(window, count);

            double dt = (timestampNs - lastTimestampNs) / 1_000_000_000.0;
            double alpha = 1.0 - Math.exp(-dt / timeConstantSeconds);
            output += (float) alpha * (median - output);
            lastTimestampNs = timestampNs;
            return output;
        }

        void reset() {
            initialized = false;
            count = 0;
            next = 0;
            lastTimestampNs = 0L;
        }

        private static float median(float[] source, int length) {
            float[] copy = Arrays.copyOf(source, Math.max(1, length));
            Arrays.sort(copy);
            return copy[copy.length / 2];
        }
    }

}
