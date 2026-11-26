package com.udarmolota.xdroid360;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * The launcher's own short history for bug reports: what was picked (format, title, the found
 * default.xex and whether the profile accepts it), builds started, failed, finished and deleted.
 * Every report carries it, so it still tells what happened after a failed build was deleted, or
 * when a vendor's log spam pushed the launcher's lines out of logcat. The last {@link #KEEP}
 * lines stay, in the app's files.
 */
final class EventLog {
    static final int KEEP = 50;
    private static final Object LOCK = new Object();

    private EventLog() {
    }

    static File file(Context context) {
        return new File(context.getFilesDir(), "events.log");
    }

    /** Appends one line (and to logcat); never throws. */
    static void add(Context context, String line) {
        android.util.Log.i("XDroid360", "event: " + line);
        String stamp = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
        synchronized (LOCK) {
            try {
                File f = file(context.getApplicationContext());
                List<String> lines = f.isFile() ? new ArrayList<>(Files.readAllLines(f.toPath(), StandardCharsets.UTF_8))
                        : new ArrayList<>();
                lines.add(stamp + " " + line.replace('\n', ' '));
                if (lines.size() > KEEP) lines = lines.subList(lines.size() - KEEP, lines.size());
                Files.write(f.toPath(), String.join("\n", lines).concat("\n").getBytes(StandardCharsets.UTF_8));
            } catch (IOException | RuntimeException e) {
                android.util.Log.w("XDroid360", "event log: " + e);
            }
        }
    }

    /** The log's text, or "" when there is none. */
    static byte[] read(Context context) {
        synchronized (LOCK) {
            try {
                File f = file(context.getApplicationContext());
                return f.isFile() ? Files.readAllBytes(f.toPath()) : new byte[0];
            } catch (IOException e) {
                return new byte[0];
            }
        }
    }
}
