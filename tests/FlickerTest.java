package org.iriscot.lightmeter;

import java.util.Random;

/** Exercise the real event-769 decoder with deterministic synthetic FIFO chunks. */
public final class FlickerTest {
    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }

    private static FlickerAnalyzer.Result feed(FlickerAnalyzer analyzer, int event, int gain,
                                                java.util.function.IntUnaryOperator signal) {
        StringBuilder csv = new StringBuilder("769," + event + ",0," + gain + ",0,120");
        for (int i = 0; i < 120; i++) csv.append(',').append(signal.applyAsInt(event * 120 + i));
        return analyzer.acceptCsvLine(csv.toString());
    }

    public static void main(String[] args) {
        FlickerAnalyzer analyzer = new FlickerAnalyzer();
        Random random = new Random(817);
        int windows = 0;
        for (int i = 0; i < 100; i++) {
            FlickerAnalyzer.Result r = feed(analyzer, i, 512,
                    t -> 10000 + (int) (120 * Math.sin(0.005 * t) + random.nextGaussian()));
            if (r != null) {
                windows++;
                check(!r.hasPeak, "False detection in slow drift");
            }
        }
        check(windows > 10, "No analysis windows");
        analyzer.reset();
        FlickerAnalyzer.Result last = null;
        for (int i = 0; i < 40; i++) {
            FlickerAnalyzer.Result r = feed(analyzer, i, 512, t -> (int) (10000
                    + 2000 * Math.cos(2 * Math.PI * 120 * t / 2000)
                    + 1000 * Math.cos(2 * Math.PI * 100 * t / 2000)));
            if (r != null) last = r;
        }
        check(last != null && last.hasPeak && Math.abs(last.frequencyHz - 120) < 0.1, "Dominant peak");
        check(last.peaksHz.length == 2 && Math.abs(last.peaksHz[0] - 100) < 0.1, "Second peak");
        check(feed(analyzer, 39, 512, t -> 0) == null && analyzer.getDuplicateEvents() == 1, "Duplicate");
        for (int i = 40; i < 75; i++) {
            FlickerAnalyzer.Result r = feed(analyzer, i, 256, t -> t % 20 < 5 ? 1600 : 400);
            if (r != null) last = r;
        }
        check(last.hasPeak && Math.abs(last.frequencyHz - 100) < 0.1, "Gain recovery");
        check(Math.abs(last.dutyPercent - 25) < 0.1, "Pulse width");
        check(Math.abs(last.modulationPercent - 60) < 0.1, "Modulation");
        System.out.println("Flicker tests passed");
    }
}
