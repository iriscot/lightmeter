package org.iriscot.lightmeter;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.HashMap;
import java.util.Map;

/** Root-authorized SEE subscription to cct_back (event 882 ALS / IR diagnostics). */
public final class SeeAlsCapture {
    public static final class Diagnostics {
        public final long ticks;
        // Event 882, as recovered from the Xiaomi DSP descriptor:
        // 1=CCT, 2..6=R/G/B/CLEAR/WIDEBAND, 7=IR proxy,
        // 8..9=unidentified float extensions, 10=Lux, 11=gain, 12=exposure (us).
        public final double cct, lux, red, green, blue, clear, wideband, irProxy;
        public final double extension8, extension9, gain, exposureUs;
        Diagnostics(long ticks, Map<Integer, Double> v) {
            this.ticks = ticks;
            cct = get(v, 1);
            red = get(v, 2);
            green = get(v, 3);
            blue = get(v, 4);
            clear = get(v, 5);
            wideband = get(v, 6);
            irProxy = get(v, 7);
            extension8 = get(v, 8);
            extension9 = get(v, 9);
            lux = get(v, 10);
            gain = get(v, 11);
            exposureUs = get(v, 12);
        }
        private static double get(Map<Integer, Double> values, int tag) {
            Double value = values.get(tag);
            return value == null ? Double.NaN : value;
        }
    }

    public interface Listener {
        void onStatus(String message, boolean running, boolean error);
        void onDiagnostics(Diagnostics diagnostics);
        void onRawRecord(String csvLine);
    }

    private final Context context;
    private final Listener listener;
    private volatile Process process;
    private volatile boolean running;
    private volatile boolean stopRequested;

    public SeeAlsCapture(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public synchronized boolean isRunning() { return running; }

    public synchronized void start() {
        if (running) return;
        running = true;
        stopRequested = false;
        notifyStatus("Starting ALS / IR diagnostics…", true, false);
        new Thread(this::startProcess, "tcs3408-see-als-start").start();
    }

    private void startProcess() {
        try {
            String command = CaptureHelper.prepare(context, true);
            Process p;
            synchronized (this) {
                if (stopRequested) {
                    finishCapture(0, null);
                    return;
                }
                p = new ProcessBuilder("su", "-c", command).start();
                process = p;
            }
            Thread stdout = new Thread(() -> readStdout(p), "tcs3408-see-als-stdout");
            Thread stderr = new Thread(() -> readStderr(p), "tcs3408-see-als-stderr");
            stdout.start();
            stderr.start();
            int exit = p.waitFor();
            stdout.join();
            stderr.join();
            finishCapture(exit, null);
        } catch (Exception e) {
            finishCapture(-1, e);
        }
    }

    private synchronized void finishCapture(int exit, Exception failure) {
        if (process != null && process.isAlive()) process.destroyForcibly();
        process = null;
        running = false;
        if (stopRequested || exit == 0) {
            notifyStatus("ALS / IR capture stopped.", false, false);
        } else if (failure != null) {
            notifyStatus("ALS / IR capture failed: " + failure.getMessage(), false, true);
        } else {
            notifyStatus("ALS / IR SEE helper exited with code " + exit + ". Check Magisk permission / QRTR.", false, true);
        }
    }

    private void readStdout(Process p) {
        long currentTicks = Long.MIN_VALUE;
        Map<Integer, Double> fields = new HashMap<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!stopRequested && (line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] parts = line.split(",", 7);
                if (parts.length < 7) continue;
                if (listener != null) listener.onRawRecord(line);
                if (!"cct_back".equals(parts[0]) || !"882".equals(parts[1])) continue;
                long ticks = Long.parseUnsignedLong(parts[2]);
                int tag = Integer.parseInt(parts[3]);
                double value = Double.parseDouble(parts[6]);
                if (currentTicks != Long.MIN_VALUE && ticks != currentTicks) {
                    if (listener != null) listener.onDiagnostics(new Diagnostics(currentTicks, fields));
                    fields.clear();
                }
                currentTicks = ticks;
                fields.put(tag, value);
                if (tag == 12) {
                    if (listener != null) listener.onDiagnostics(new Diagnostics(currentTicks, fields));
                    fields.clear();
                    currentTicks = Long.MIN_VALUE;
                }
            }
            if (!stopRequested && currentTicks != Long.MIN_VALUE && listener != null)
                listener.onDiagnostics(new Diagnostics(currentTicks, fields));
        } catch (Exception e) {
            notifyStatus("ALS event decode error: " + e.getMessage(), running, true);
        }
    }

    private void readStderr(Process p) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!stopRequested && (line = reader.readLine()) != null) {
                if (line.contains("SSC endpoint") || line.contains("ALS SUID") || line.contains("Capture totals"))
                    notifyStatus(line, running, false);
                else if (line.contains("error") || line.contains("failed") || line.contains("not discovered"))
                    notifyStatus(line, running, true);
            }
        } catch (Exception ignored) { }
    }

    public synchronized void stop() {
        if (!running || stopRequested) return;
        stopRequested = true;
        Process p = process;
        if (p != null) {
            p.destroy();
            new Thread(() -> {
                try {
                    if (!p.waitFor(1200, TimeUnit.MILLISECONDS)) p.destroyForcibly();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    p.destroyForcibly();
                }
            }, "tcs3408-see-als-stop").start();
        }
    }

    private void notifyStatus(String message, boolean isRunning, boolean error) {
        if (listener != null) listener.onStatus(message, isRunning, error);
    }
}
