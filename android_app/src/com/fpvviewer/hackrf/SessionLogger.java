package com.fpvviewer.hackrf;

import android.content.Context;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Rotating UTC session log writer for after-action debrief and diagnostics.
 */
public final class SessionLogger {
    private static final long MAX_BYTES = 512 * 1024;
    private final File logDir;
    private final File currentLog;
    private final File backupLog;
    private final SimpleDateFormat utcFmt;

    public SessionLogger(Context context) {
        File base = context.getExternalFilesDir(null);
        if (base == null) base = context.getFilesDir();
        this.logDir = new File(base, "logs");
        this.logDir.mkdirs();
        this.currentLog = new File(logDir, "fpv_session.log");
        this.backupLog = new File(logDir, "fpv_session.log.1");
        this.utcFmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        this.utcFmt.setTimeZone(TimeZone.getTimeZone("UTC"));
    }

    public synchronized String append(String message) {
        String ts;
        synchronized (utcFmt) {
            ts = utcFmt.format(new Date());
        }
        String line = "[" + ts + "] " + message + "\n";
        try {
            if (currentLog.exists() && currentLog.length() > MAX_BYTES) {
                if (backupLog.exists()) backupLog.delete();
                currentLog.renameTo(backupLog);
            }
            try (FileWriter fw = new FileWriter(currentLog, true)) {
                fw.write(line);
            }
        } catch (IOException ignored) {}
        return line;
    }

    public File getLogFile() {
        return currentLog;
    }

    public synchronized void clear() {
        if (currentLog.exists()) currentLog.delete();
        if (backupLog.exists()) backupLog.delete();
    }
}
