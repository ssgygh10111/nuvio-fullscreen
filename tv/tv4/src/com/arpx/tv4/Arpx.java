package com.arpx.tv4;

import android.app.Application;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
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

    private static Application currentApp() {
        try {
            return (Application) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }
}
