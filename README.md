# Lightmeter

Lightmeter is an offline Android app for comparing light sources. It was developed for the Xiaomi 13 with HyperOS and the TCS3408. Android 8 or later is required. Other phones may expose only the standard light sensor.

## Start measuring

| Tab | What to look for | Requirements |
| --- | --- | --- |
| Meter | Illuminance in lux and colour temperature rounded to 100 K | Android light sensor for lux, compatible Xiaomi data for CCT |
| RGB | Colour trace, channel counts and ratios to CLEAR | Xiaomi rear CCT stream |
| Flicker | Frequency, waveform, spectrum, modulation and estimated PWM duty cycle | ARM64, root and compatible Qualcomm SEE interface |
| IR | Relative infrared index and history | ARM64, root and Xiaomi event 882 |

On first launch the app requests root through `su`. You can decline and still use available Android sensors. To disable the prompt on future launches, open **Menu → Diagnostics → Start root capture on launch** and switch it off. Start capture on either Flicker or IR to start both streams. Stop capture ends both.

For RGB comparisons, hold the sensor under steady neutral light for two seconds and tap **Set white**. Use **Reset white** to remove the correction. The reference affects the RGB display. The CSV keeps the original channel measurements.

On Flicker, amber marks the strongest peak. Several peaks may be harmonics of one lamp. If the signal clips, move farther from the source. Freeze holds the display while acquisition continues. A missing frequency means the detector could not confirm a stable peak.

Open **Menu → Export** to save CSV files. The app has no network permission. See [Privacy and root access](docs/PRIVACY.md).

## Build and contribute

- [Build offline and verify the unsigned APK](docs/BUILD.md)
- [F-Droid submission and release checks](docs/FDROID.md)
- [Sensor data, filtering and limitations](docs/MEASUREMENTS.md)
- [Changes](CHANGELOG.md)

Run `./scripts/test.sh` with OpenJDK 21 to test signal analysis. For device issues, include the model, Android and firmware versions, app version, affected tab and whether root was granted. Review any CSV before sharing it.

[Source and issues](https://github.com/iriscot/lightmeter) · [MIT license](LICENSE)
