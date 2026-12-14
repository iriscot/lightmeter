# Privacy and root access

Lightmeter uses Android sensor events for the Meter and RGB screens. There are no accounts, analytics libraries, advertising services or network permissions. The app stores the RGB reference and automatic capture preference in private Android preferences. Clearing app data removes them.

The rolling export buffers hold at most 2,000 Android measurement rows, 1,200 raw flicker rows and 4,000 ALS diagnostic fields in memory. They can span several capture sessions in the same activity. Export uses Android's document picker. The storage provider you choose may sync files externally. Files you export survive removal of the app.

## What runs with root

Automatic capture is on by default. After checking the effective user ID through the root manager, the app starts two ARM64 programs compiled from [the native sources](../app/src/main/cpp). They read compatible sensor events over Qualcomm QRTR. They do not download code. Each helper is staged through app-private storage and a separate temporary directory under /data/local/tmp. The launcher attempts cleanup when the process exits. Forced termination can leave temporary files.

Android sensor listeners pause when the app loses focus. Root capture can continue in the background, including while you use the document picker. Each helper requests a one-hour run. Use **Stop capture** before leaving the app to end both streams. Turning off automatic capture only changes future launches. Revoke authorization in your root manager to remove the app's root access.
