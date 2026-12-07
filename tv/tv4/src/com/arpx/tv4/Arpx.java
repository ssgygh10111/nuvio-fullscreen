package com.arpx.tv4;

import android.app.ActivityManager;
import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.res.Configuration;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Debug;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.io.BufferedReader;
import java.io.FileReader;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * TV 4 (ARPX) additions to the official NuvioTV app.
 *
 *  1) onAppCreate: once per install of this version, writes the recommended player settings into every
 *     profile's player_settings DataStore file, before the app opens it (the user can change them later):
 *     custom network on, parallel connections on, 4 connections, 8 MB chunks, native (off-heap) memory off,
 *     HTTP/2 off, no automatic switch to libmpv.
 *  2) afterPlayerRelease: called after every ExoPlayer.release(): asks the app to drop its in-memory caches
 *     (images etc. via onTrimMemory) and runs the garbage collector, so memory goes back down after a video.
 *  3) Memory watch (background thread, lowest priority), never touches the player or forces a GC while a
 *     video is open:
 *     - low-RAM guard: when the TV says free memory is getting low while a player is open, the app's caches
 *       (images) are dropped through onTrimMemory, at most once a minute;
 *     - every 20 minutes of an open player, the same cache drop;
 *     - a memory log, Download/ARPX-memory.txt: total RAM once per start, then one line a minute
 *       (free RAM, Nuvio's memory, video open or not) plus every event above and every memory warning
 *       the TV sends, so a freeze or reboot can be traced afterwards.
 */
public final class Arpx {
    private static final String TAG = "ArpxTV4";
    private static final int DEFAULTS_VERSION = 1;
    private static final int MAX_PROFILES = 16;

    private Arpx() {}

    // ------------------------------------------------------------------ defaults

    public static void onAppCreate(Context ctx) {
        try {
            SharedPreferences sp = ctx.getSharedPreferences("arpx_tv4", Context.MODE_PRIVATE);
            if (sp.getInt("defaults_version", 0) >= DEFAULTS_VERSION) return;
            File dir = new File(ctx.getFilesDir(), "datastore");
            if (!dir.exists()) dir.mkdirs();
            for (int p = 1; p <= MAX_PROFILES; p++) {
                String name = p == 1 ? "player_settings" : "player_settings_p" + p;
                File f = new File(dir, name + ".preferences_pb");
                if (p > 1 && !f.exists()) continue;          // profile never used on this TV
                applyDefaults(f);
            }
            sp.edit().putInt("defaults_version", DEFAULTS_VERSION).apply();
            Log.i(TAG, "recommended player settings applied");
        } catch (Throwable t) {
            Log.w(TAG, "defaults not applied", t);
        } finally {
            startWatch(ctx);
        }
    }

    private static void applyDefaults(File f) throws Exception {
        Map<String, byte[]> values = new LinkedHashMap<>();
        values.put("parallel_network_enabled", boolValue(true));
        values.put("use_parallel_connections", boolValue(true));
        values.put("parallel_connection_count", intValue(4));
        values.put("parallel_chunk_size_kb", intValue(8 * 1024));
        values.put("nuvio_performance_mode_enabled", boolValue(false));
        values.put("enable_http2", boolValue(false));
        values.put("auto_switch_internal_player_on_error", boolValue(false));

        byte[] old = f.exists() ? readAll(f) : new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // keep every existing entry except the ones we set
        int i = 0;
        while (i < old.length) {
            long tag = 0; int shift = 0; int b;
            do { b = old[i++] & 0xff; tag |= (long) (b & 0x7f) << shift; shift += 7; } while ((b & 0x80) != 0);
            int wire = (int) (tag & 7);
            if (wire != 2) throw new IllegalStateException("unexpected wire type " + wire);
            long len = 0; shift = 0;
            do { b = old[i++] & 0xff; len |= (long) (b & 0x7f) << shift; shift += 7; } while ((b & 0x80) != 0);
            int start = i, end = i + (int) len;
            i = end;
            if ((tag >>> 3) == 1 && values.containsKey(entryKey(old, start, end))) continue;
            writeVarint(out, tag);
            writeVarint(out, len);
            out.write(old, start, end - start);
        }
        for (Map.Entry<String, byte[]> e : values.entrySet()) {
            ByteArrayOutputStream entry = new ByteArrayOutputStream();
            byte[] k = e.getKey().getBytes(StandardCharsets.UTF_8);
            entry.write(0x0a); writeVarint(entry, k.length); entry.write(k);       // key = 1
            entry.write(0x12); writeVarint(entry, e.getValue().length); entry.write(e.getValue()); // value = 2
            byte[] eb = entry.toByteArray();
            out.write(0x0a); writeVarint(out, eb.length); out.write(eb);          // preferences = 1
        }
        File tmp = new File(f.getPath() + ".arpx");
        try (FileOutputStream fo = new FileOutputStream(tmp)) { fo.write(out.toByteArray()); fo.getFD().sync(); }
        if (!tmp.renameTo(f)) {
            try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(out.toByteArray()); }
            tmp.delete();
        }
    }

    private static String entryKey(byte[] buf, int start, int end) {
        int i = start;
        while (i < end) {
            int tag = buf[i++] & 0xff;
            long len = 0; int shift = 0; int b;
            if ((tag & 7) == 2) {
                do { b = buf[i++] & 0xff; len |= (long) (b & 0x7f) << shift; shift += 7; } while ((b & 0x80) != 0);
                if ((tag >>> 3) == 1) return new String(buf, i, (int) len, StandardCharsets.UTF_8);
                i += (int) len;
            } else {
                return "";
            }
        }
        return "";
    }

    private static byte[] boolValue(boolean v) { return new byte[]{0x08, (byte) (v ? 1 : 0)}; }   // Value.boolean = 1

    private static byte[] intValue(int v) {                                                            // Value.integer = 3
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0x18);
        writeVarint(o, v & 0xffffffffL);
        return o.toByteArray();
    }

    private static void writeVarint(ByteArrayOutputStream o, long v) {
        while ((v & ~0x7fL) != 0) { o.write((int) ((v & 0x7f) | 0x80)); v >>>= 7; }
        o.write((int) v);
    }

    private static byte[] readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int r;
            while ((r = in.read(buf)) > 0) o.write(buf, 0, r);
            return o.toByteArray();
        }
    }

    // ------------------------------------------------------------------ memory

    private static long lastCleanup;

    public static void afterPlayerRelease() {
        lastPlayerRelease = SystemClock.elapsedRealtime();
        event("video closed");
        try {
            long now = System.currentTimeMillis();
            if (now - lastCleanup < 3000) return;
            lastCleanup = now;
            final Application app = currentApp();
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        if (app != null) app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN);
                    } catch (Throwable ignored) {}
                    new Thread(new Runnable() {
                        @Override public void run() {
                            try {
                                Runtime rt = Runtime.getRuntime();
                                long before = rt.totalMemory() - rt.freeMemory();
                                rt.gc();
                                System.runFinalization();
                                rt.gc();
                                long after = rt.totalMemory() - rt.freeMemory();
                                Log.i(TAG, "memory after video: " + (before >> 20) + " MB -> " + (after >> 20) + " MB");
                            } catch (Throwable ignored) {}
                        }
                    }, "arpx-gc").start();
                }
            }, 1500);
        } catch (Throwable t) {
            Log.w(TAG, "cleanup failed", t);
        }
    }

    // ------------------------------------------------------------------ memory watch + log

    private static final long MB = 1024L * 1024L;
    private static final long CLEAN_EVERY_MS = 20L * 60L * 1000L;
    private static final long LOG_MAX_BYTES = 512L * 1024L;

    private static volatile long lastPlayerCreate;
    private static volatile long lastPlayerRelease;
    private static volatile long lastCacheDrop;
    private static volatile boolean selfTrim;
    private static Context appCtx;
    private static Handler watchHandler;
    private static Uri logUri;
    private static File logFile;
    private static final Object logLock = new Object();

    /** Called at the end of the ExoPlayerImpl constructor. */
    public static void onPlayerCreated() {
        lastPlayerCreate = SystemClock.elapsedRealtime();
        event("video opened");
    }

    private static boolean playerOpen() {
        return lastPlayerCreate != 0 && lastPlayerCreate > lastPlayerRelease;
    }

    private static void startWatch(Context ctx) {
        try {
            if (watchHandler != null) return;
            appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            HandlerThread ht = new HandlerThread("arpx-memwatch", Process.THREAD_PRIORITY_LOWEST);
            ht.start();
            watchHandler = new Handler(ht.getLooper());
            appCtx.registerComponentCallbacks(new ComponentCallbacks2() {
                @Override public void onTrimMemory(int level) {
                    if (!selfTrim) event("TV memory warning: " + trimName(level));
                }
                @Override public void onConfigurationChanged(Configuration c) {}
                @Override public void onLowMemory() { if (!selfTrim) event("TV memory warning: LOW MEMORY"); }
            });
            watchHandler.post(new Runnable() { @Override public void run() { header(); } });
            watchHandler.postDelayed(new Runnable() {
                long lastLine;
                @Override public void run() {
                    long next = 60_000L;
                    try {
                        long now = SystemClock.elapsedRealtime();
                        ActivityManager.MemoryInfo mi = memInfo();
                        boolean open = playerOpen();
                        boolean low = mi != null && (mi.lowMemory || mi.availMem < mi.threshold + mi.threshold / 2);
                        if (open) next = low ? 15_000L : 30_000L;
                        if (now - lastLine >= 60_000L || low) {
                            lastLine = now;
                            line(sample(mi, open, low));
                        }
                        if (open && low && now - lastCacheDrop > 60_000L) {
                            dropCaches("RAM low -> cleared cache");
                        } else if (open && now - lastPlayerCreate >= CLEAN_EVERY_MS
                                && now - lastCacheDrop >= CLEAN_EVERY_MS) {
                            dropCaches("20 min -> cleared cache");
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "watch", t);
                    }
                    watchHandler.postDelayed(this, next);
                }
            }, 20_000L);
        } catch (Throwable t) {
            Log.w(TAG, "watch not started", t);
        }
    }

    /** Drops in-memory caches (images...) through the app's own trim callbacks. No forced GC. */
    private static void dropCaches(final String why) {
        lastCacheDrop = SystemClock.elapsedRealtime();
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try {
                    Application app = currentApp();
                    if (app == null) return;
                    selfTrim = true;
                    try { app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND); } finally { selfTrim = false; }
                    event(why);
                } catch (Throwable ignored) {}
            }
        });
    }

    private static ActivityManager.MemoryInfo memInfo() {
        try {
            ActivityManager am = (ActivityManager) appCtx.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            return mi;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String sample(ActivityManager.MemoryInfo mi, boolean open, boolean low) {
        Runtime rt = Runtime.getRuntime();
        StringBuilder b = new StringBuilder();
        b.append(open ? "video ON " : "video off");
        if (mi != null) b.append(" | free RAM ").append(mi.availMem / MB).append(" MB");
        b.append(" | Nuvio ").append(rssMb()).append(" MB");
        b.append(" (java ").append((rt.totalMemory() - rt.freeMemory()) / MB);
        b.append(", native ").append(Debug.getNativeHeapAllocatedSize() / MB).append(")");
        if (low) b.append(" | LOW");
        return b.toString();
    }

    private static long rssMb() {
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/status"))) {
            String l;
            while ((l = r.readLine()) != null) {
                if (l.startsWith("VmRSS:")) return Long.parseLong(l.replaceAll("[^0-9]", "")) / 1024L;
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static void header() {
        ActivityManager.MemoryInfo mi = memInfo();
        long upMin = SystemClock.elapsedRealtime() / 60_000L;
        StringBuilder b = new StringBuilder("\n===== Nuvio started");
        b.append(" | ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL);
        b.append(" | Android ").append(Build.VERSION.RELEASE);
        if (mi != null) {
            b.append(" | total RAM ").append(mi.totalMem / MB).append(" MB");
            b.append(" | TV low-memory line ").append(mi.threshold / MB).append(" MB");
        }
        b.append(" | app limit ").append(Runtime.getRuntime().maxMemory() / MB).append(" MB");
        b.append(" | TV on for ").append(upMin).append(" min");
        line(b.toString());
    }

    private static void event(final String what) {
        Handler h = watchHandler;
        if (h == null) return;
        h.post(new Runnable() { @Override public void run() { line(">> " + what); } });
    }

    private static void line(String text) {
        synchronized (logLock) {
            try {
                String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
                byte[] data = (ts + "  " + text + "\n").getBytes(StandardCharsets.UTF_8);
                OutputStream os = openLog();
                if (os == null) return;
                try { os.write(data); } finally { os.close(); }
            } catch (Throwable t) {
                Log.w(TAG, "log write", t);
            }
        }
    }

    private static OutputStream openLog() throws Exception {
        String name = "ARPX-memory.txt";
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = appCtx.getContentResolver();
            Uri col = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
            if (logUri == null) {
                long size = 0;
                try (Cursor c = cr.query(col, new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE},
                        MediaStore.MediaColumns.DISPLAY_NAME + "=?", new String[]{name}, null)) {
                    if (c != null && c.moveToFirst()) {
                        logUri = Uri.withAppendedPath(col, String.valueOf(c.getLong(0)));
                        size = c.getLong(1);
                    }
                }
                if (logUri == null) {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/");
                    logUri = cr.insert(col, v);
                    if (logUri == null) return null;
                } else if (size > LOG_MAX_BYTES) {
                    OutputStream t = cr.openOutputStream(logUri, "wt");
                    if (t != null) t.close();
                }
            }
            try {
                android.os.ParcelFileDescriptor pfd = cr.openFileDescriptor(logUri, "rw");
                if (pfd == null) return null;
                FileOutputStream fos = new android.os.ParcelFileDescriptor.AutoCloseOutputStream(pfd);
                fos.getChannel().position(fos.getChannel().size());   // append
                return fos;
            } catch (Throwable t) {
                logUri = null;           // file was deleted by hand: make a new one next time
                throw t;
            }
        }
        if (logFile == null) {
            File dir = appCtx.getExternalFilesDir(null);
            if (dir == null) dir = appCtx.getFilesDir();
            logFile = new File(dir, name);
            if (logFile.length() > LOG_MAX_BYTES) logFile.delete();
        }
        return new FileOutputStream(logFile, true);
    }

    private static String trimName(int level) {
        switch (level) {
            case 5: return "running moderate (5)";
            case 10: return "running LOW (10)";
            case 15: return "running CRITICAL (15)";
            case 20: return "ui hidden (20)";
            case 40: return "background (40)";
            case 60: return "moderate (60)";
            case 80: return "complete (80)";
            default: return "level " + level;
        }
    }

    private static Application currentApp() {
        try {
            return (Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }
}
