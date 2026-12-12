package com.duelsync;

import net.minecraft.client.Minecraft;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * Everything DuelSync does, with timestamps, in .minecraft/logs/duelsync-debug.log
 * (the previous log is kept as duelsync-debug.old.log). Send these files when something goes wrong.
 */
public final class DebugLog {
    private static final long MAX_BYTES = 3_000_000;
    private static final SimpleDateFormat TIME = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS");
    private static PrintWriter out;
    private static File file;

    private DebugLog() {}

    public static File file() {
        if (file == null) {
            File dir = new File(Minecraft.getMinecraft().mcDataDir, "logs");
            dir.mkdirs();
            file = new File(dir, "duelsync-debug.log");
        }
        return file;
    }

    public static synchronized void write(String line) {
        try {
            if (out == null) {
                File f = file();
                if (f.length() > MAX_BYTES) {
                    File old = new File(f.getParentFile(), "duelsync-debug.old.log");
                    old.delete();
                    f.renameTo(old);
                }
                out = new PrintWriter(new OutputStreamWriter(new FileOutputStream(f, true), StandardCharsets.UTF_8), true);
            }
            out.println(TIME.format(new Date()) + " [" + Thread.currentThread().getName() + "] " + line);
            if (file.length() > MAX_BYTES) {
                out.close();
                out = null;
            }
        } catch (Exception ignored) {
        }
    }
}
