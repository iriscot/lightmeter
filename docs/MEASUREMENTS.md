# Sensor data and analysis

## Measurement sources

### Android SensorManager

- `xiaomi.sensor.back_cct_strm` — observed payload `[lux, CCT Kelvin, CLEAR, RED, GREEN, BLUE, WIDEBAND, ...]`.
- `xiaomi.sensor.back_cct` — on-change payload observed as `[CCT Kelvin, lux, ...]`.
- `xiaomi.sensor.flicker` — Xiaomi vendor code, filtered with median-of-three and deliberately not labelled as Hz.
- Android ambient-light fallback, if exposed.

The current Xiaomi firmware reports the CCT stream PhysicalConfig at 10 Hz, and live captures confirm approximately 10 Hz delivery. Requests for 200 and 2000 Hz did not change that. This is a property of the observed firmware path, not proof of a universal TCS3408 hardware limit.

### Qualcomm SEE (Magisk root required for these extra streams)

The app bundles two ARM64 command-line helpers and launches them through `su` after the user grants Magisk permission:

- `see_flicker` subscribes to the `flicker` SUID and receives event 769 RAW FIFO chunks plus event 1025 DSP frequency.
- `see_als` subscribes to `cct_back` and receives event 882 diagnostics: CCT, RGB/Clear/WIDEBAND counts, firmware-derived IR proxy, two unidentified extension fields, Lux, gain and exposure.

The app does not change Registry, DRI, SELinux policy or sensor configuration. ADB is only needed to install the APK (or transfer/install it manually); no ADB, Termux or shell commands are needed during normal use. The app requests root on launch and starts both SEE streams after authorization. Flicker and IR provide a shared capture control for stopping or retrying access.

## Independent Flicker analysis

Event 769 samples are gain-normalized using floating-point arithmetic and analyzed in the app with:

- 2048-sample window and 512-sample hop;
- nominal 2000 Hz sample rate;
- mean removal and Hann window;
- radix-2 FFT and parabolic peak interpolation;
- local peak prominence against the neighboring noise floor;
- modulation estimated as 100 × (high − low) / (high + low), taking the median across short blocks.

The displayed frequency is an independent estimate, not a factory-calibrated result. The sample clock is nominal and the firmware does not expose per-sample timestamps. The app preserves event boundaries, resets analysis on gain changes, timestamp reversals and long delivery gaps, and ignores repeated event timestamps. A local maximum must exceed the local median by at least 15 dB and recur within one FFT bin in two successive windows. Below bin 16 its three-bin power must also exceed the power in bins 1–4. These are heuristic checks. No stable detection can also mean that modulation is too weak to resolve.

## Filtering and interface

- Lux: median-of-three + time-aware EMA (0.45 s).
- CCT: median-of-three + time-aware EMA (0.70 s).
- CLEAR / RED / GREEN / BLUE / WIDEBAND: median-of-three + time-aware EMA (0.35 s per channel).
- Android Flicker vendor code: timestamp-aware median-of-three only; no EMA that would invent intermediate codes.

The four measurement tabs are Meter, RGB, Flicker and IR. Diagnostics and CSV exports are available from the top menu. Vendor flicker is retained in diagnostics and CSV.

### RGB Vectorscope

The RGB tab maps filtered TCS3408 R/G/B counts into a normalized opponent plane:

```text
x = (2R - G - B) / (2(R + G + B))
y = sqrt(3) (G - B) / (2(R + G + B))
```

The neutral point is at the centre; the six hue directions are labelled R/Y/G/C/B/M. A triangle connects the relative R, G and B primaries. Freeze holds the scope and channel readings together, and Clear trace removes the plotted points. This is a relative RGB-derived channel scope, **not CIE 1931 xy or a calibrated chromaticity diagram**. It does not imply spectral power distribution or CRI/TM-30 data.

Use **Set white** under a steady neutral reference. RGB balances the three channel gains from the last ten samples and saves them until **Reset white**. Changing the reference clears the trace and channel history. Diagnostics and measurement CSV preserve sensor values.

### Channel analysis

Below the vectorscope, RGB shows filtered channel counts and ratios to CLEAR. The expandable history shows R, G, B and WIDEBAND on a shared scale with a 100% CLEAR reference. Ratios are useful for comparing relative channel balance over time, but the sensor channels have different spectral responsivities and are not directly interchangeable physical units.

### Flicker frequency

When multiple peaks persist across two windows, the row above the spectrum lists up to five of the strongest in ascending order. Amber marks the dominant peak. Harmonics may come from the same source. The display suppresses nearby maxima within four resolution bins and peaks more than about 24 dB below the strongest line.

The Flicker tab displays the independent 2048-sample RAW FFT estimate, waveform, spectrum and frequency history. A matched reference at 50/60/100/120/240 Hz appears beside the measured frequency. A family is assigned only when the peak prominence is at least 10 dB and the frequency is within a 2% (minimum 2 Hz) tolerance. This is a UI heuristic, not a standards-based classification. Freeze pauses the displayed result while acquisition continues.

The Xiaomi vendor DSP value (including the repeated 7.812 Hz bin-1 result) is intentionally not shown as a confirmed frequency. It remains in Diagnostics as an unconfirmed raw code because the firmware does not expose a confidence field.

During gain recovery, the first three windows use 512 samples with zero padding. They require 25 dB prominence and start looking near 31 Hz. A full window spans 1.024 seconds. The five bars start at 15 dB and add one bar per 5 dB. They indicate peak prominence relative to local noise.

PWM detection checks for two plateaus and repeatable edges. At least eight samples per cycle and at least two samples in each state are needed. Duty cycle counts the fraction of time above the midpoint over complete pulses. Above about 250 Hz, the app leaves duty unresolved. When at least 2% of samples hit 65535, the app warns about clipping and hides modulation and duty. Hardware may saturate earlier.

### IR diagnostics

The IR tab shows the firmware-derived dimensionless IR index and its history. Diagnostics includes the raw index, CLEAR, gain and exposure. The WIDEBAND/CLEAR ratio is available in Diagnostics. The app reads the firmware estimate from event 882, field 7. Its absolute spectral calibration is unknown. WIDEBAND has a broad spectral response and should not be treated as an isolated IR photodiode measurement.

## Exports

- **Export measurements as CSV** — filtered Android SensorManager measurements plus raw values.
- **Export RAW flicker capture** — event 769 FIFO chunks, preserving chunk boundaries and gain metadata.
- **Export ALS / IR diagnostics** — event 768 configuration and event 882 diagnostic fields, retaining unidentified fields 8 and 9 without assigning them a meaning.

Android SensorManager listeners pause when the Activity is backgrounded. SEE helper capture is controlled by the explicit Start/Stop button and can continue while the Activity is temporarily paused (for example, while Magisk authorization is shown). Stop capture before force-closing the app. This version does not install a persistent foreground service.

## Limitations

- CCT stream is approximately 10 Hz on the currently tested Xiaomi firmware; the app does not claim 200 Hz or 2 kHz colour sampling.
- Flicker RAW uses a nominal 2 kHz sample rate. Frequency accuracy depends on the actual ADC clock and continuity of FIFO chunks.
- Event 769 has no per-sample timestamps or monotonic sample counter. Modulation and peak prominence are engineering estimates, not IEC/IEEE compliance metrics.
- Event 882 fields 8 and 9 are retained in the CSV but not assigned a semantic label. Event 882 tag mapping is corrected in 1.4: tags 2–6 are R/G/B/CLEAR/WIDEBAND; tag 7 is IR proxy; tag 10 is Lux; tags 11–12 are gain and exposure.
- The current Android app does not have a verified CIE xy feed. The previous UI incorrectly treated event 882 fields 8 and 9 as xy; 1.4 removes that interpretation and uses an explicitly non-CIE RGB opponent vectorscope.
- Sensor payloads and SEE event schemas are Xiaomi/firmware-specific and are not public stable APIs.
