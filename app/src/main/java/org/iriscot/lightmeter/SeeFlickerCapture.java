package org.iriscot.lightmeter;

import android.content.Context;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Root-authorized bridge to the verified Qualcomm SEE QRTR Flicker helper. */
public final class SeeFlickerCapture {
    public interface Listener {
        void onStatus(String message, boolean running, boolean error);
        void onRawRecord(String csvLine);
        void onAnalysis(FlickerAnalyzer.Result result);
        void onDspFrequency(double frequencyHz, int status);
    }

    private final Context context;
    private final Listener listener;
    private final FlickerAnalyzer analyzer = new FlickerAnalyzer();
    private volatile Process process;
    private volatile boolean running;
    private volatile boolean stopRequested;

    public SeeFlickerCapture(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public synchronized boolean isRunning() { return running; }

    public synchronized void start() {
        if (running) return;
        running = true;
        stopRequested = false;
        analyzer.reset();
        notifyStatus("Preparing Flicker RAW capture…", true, false);
        new Thread(this::startProcess, "tcs3408-see-flicker-start").start();
    }

    private void startProcess() {
        try {
            String command = CaptureHelper.prepare(context, false);
            Process p;
            synchronized (this) {
                if (stopRequested) {
                    finishCapture(0, null);
                    return;
                }
                p = new ProcessBuilder("su", "-c", command).start();
                process = p;
            }
            Thread stdout = new Thread(() -> readStdout(p), "tcs3408-see-flicker-stdout");
            Thread stderr = new Thread(() -> readStderr(p), "tcs3408-see-flicker-stderr");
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
            notifyStatus("Flicker capture stopped.", false, false);
        } else if (failure != null) {
            notifyStatus("Flicker capture failed: " + failure.getMessage(), false, true);
        } else {
            notifyStatus("Flicker SEE helper exited with code " + exit + ". Check Magisk permission / QRTR.", false, true);
        }
    }

    private void readStdout(Process p) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!stopRequested && (line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                if (line.startsWith("769,")) {
                    FlickerAnalyzer.Result result = analyzer.acceptCsvLine(line);
                    if (listener != null) {
                        listener.onRawRecord(line);
                        if (result != null) listener.onAnalysis(result);
                    }
                } else if (line.startsWith("1025,")) {
                    String[] fields = line.split(",");
                    if (fields.length >= 4 && listener != null) {
                        listener.onDspFrequency(Double.parseDouble(fields[2]), Integer.parseInt(fields[3]));
                    }
                }
            }
        } catch (Exception e) {
            notifyStatus("Flicker SEE output error: " + e.getMessage(), running, true);
        }
    }

    private void readStderr(Process p) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getErrorStream(), StandardCharsets.UTF_8))) {
            String line;
            while (!stopRequested && (line = reader.readLine()) != null) {
                if (line.contains("SSC endpoint") || line.contains("flicker SUID") || line.contains("Capture totals"))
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
            }, "tcs3408-see-flicker-stop").start();
        }
    }

    private void notifyStatus(String message, boolean isRunning, boolean error) {
        if (listener != null) listener.onStatus(message, isRunning, error);
    }
}
