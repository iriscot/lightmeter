package org.iriscot.lightmeter;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Stage only the two executables compiled from this project's native sources. */
final class CaptureHelper {
    private CaptureHelper() {}

    static String prepare(Context context, boolean als) throws IOException {
        String asset = als ? "see_als" : "see_flicker";
        File file = new File(context.getFilesDir(), asset);
        try (InputStream input = context.getAssets().open(asset)) {
            Files.copy(input, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        String source = file.getAbsolutePath().replace("'", "'\\''");
        // Never overwrite or execute a predictable shared temporary file.
        return "umask 077; dir=$(mktemp -d /data/local/tmp/lightmeter_"
                + asset + ".XXXXXXXX) || exit 1; "
                + "trap 'rm -f \"$dir/helper\"; rmdir \"$dir\"' EXIT; "
                + "cp '" + source + "' \"$dir/helper\" && chmod 700 \"$dir/helper\" || exit 1; "
                + (als ? "export SEE_SENSOR=cct_back; " : "")
                + "\"$dir/helper\" --live 3600 & pid=$!; "
                + "trap 'kill \"$pid\" 2>/dev/null; exit 0' HUP INT TERM; wait \"$pid\"";
    }
}
