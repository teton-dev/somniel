package dev.teton.somniel;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Crash reports for failures too early for somniel.log and the native crash handler: an exception anywhere in Java
 * (from the first line of onCreate on), and a native crash or ANR whose Android record (ApplicationExitInfo) carries a
 * trace: the tombstone of a crash in a library load, a GPU driver or before the handler was installed. Both are written
 * to Download/somniel_logs, where a user can find them without adb (a crash on every launch otherwise leaves only
 * files in app storage that the user cannot reach; Android 11+ file managers do not show Android/data).
 *
 * Deliberately standalone (Android classes only, its own MediaStore write): it runs before everything else in
 * onCreate, so it must not depend on code that may be what is failing.
 */
final class StartupCrash {
    private static final String TAG = "Somniel";
    private static final String DIR = Environment.DIRECTORY_DOWNLOADS + "/somniel_logs";
    private static final long MAX_AGE_MS = 24L * 3600 * 1000; // older exit records are not this problem
    private static final int MAX_TRACE_BYTES = 4 << 20;
    private static boolean installed;

    private StartupCrash() {}

    /** First thing in onCreate, before super.onCreate (which loads the native libraries). Once per process. */
    static synchronized void install(Activity act) {
        if (installed) return;
        installed = true;
        final Context app = act.getApplicationContext();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                String body = "Uncaught exception on thread \"" + t.getName() + "\":\n" + Log.getStackTraceString(e);
                write(app, "somniel_java_crash", header(app, "The app stopped with a Java exception.") + body);
            } catch (Throwable ignored) {
                // the crash itself must still reach Android's handler below
            }
            if (prev != null) prev.uncaughtException(t, e);
        });
        try {
            exportPreviousTrace(act);
        } catch (Throwable e) {
            Log.w(TAG, "previous exit trace not exported: " + e);
        }
    }

    /**
     * The previous run of this process ended in a native crash or an ANR and Android kept its trace (Android 12+ for
     * tombstones): saves it once. Synchronous: when every launch crashes, the next one may not live long enough for a
     * background thread.
     */
    private static void exportPreviousTrace(Activity act) throws Exception {
        if (Build.VERSION.SDK_INT < 31) return;
        ActivityManager am = (ActivityManager) act.getSystemService(Context.ACTIVITY_SERVICE);
        if (am == null) return;
        SharedPreferences prefs = act.getSharedPreferences("startup_crash", Context.MODE_PRIVATE);
        long seen = prefs.getLong("exit_seen", 0);
        for (ApplicationExitInfo x : am.getHistoricalProcessExitReasons(act.getPackageName(), 0, 8)) {
            if (!act.getPackageName().equals(x.getProcessName())) continue; // the :restart helper has its own records
            long ts = x.getTimestamp();
            if (ts <= seen) return; // newest first: this one and all older were handled
            prefs.edit().putLong("exit_seen", ts).commit();
            int r = x.getReason();
            boolean nativeCrash = r == ApplicationExitInfo.REASON_CRASH_NATIVE;
            if ((!nativeCrash && r != ApplicationExitInfo.REASON_ANR) || System.currentTimeMillis() - ts > MAX_AGE_MS) return;
            byte[] trace;
            try (InputStream in = x.getTraceInputStream()) {
                if (in == null) return;
                trace = readUpTo(in, MAX_TRACE_BYTES);
            }
            String when = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(ts));
            StringBuilder sb = new StringBuilder(header(act, "The previous run " + (nativeCrash ? "crashed" : "stopped responding")
                    + " at " + when + ". Android's record: " + (nativeCrash ? "CRASH_NATIVE" : "ANR") + ", status " + x.getStatus()
                    + (x.getDescription() != null ? ", " + x.getDescription() : "")));
            if (nativeCrash) {
                // a protobuf tombstone (system/core/debuggerd/proto/tombstone.proto): the readable strings first
                // (signal, libraries, function names), then all of it for protoc
                sb.append("Strings in the tombstone:\n");
                appendStrings(sb, trace);
                sb.append("\nTombstone (protobuf, base64; decode with protoc --decode_raw or tombstone.proto):\n")
                  .append(Base64.encodeToString(trace, Base64.DEFAULT));
            } else {
                sb.append(new String(trace, StandardCharsets.UTF_8));
            }
            String name = write(act, nativeCrash ? "somniel_native_crash" : "somniel_anr", sb.toString());
            final String msg = "The last run " + (nativeCrash ? "crashed" : "stopped responding") + ". A report was saved to "
                    + DIR + "/" + name + ": please attach it to your bug report.";
            Log.i(TAG, msg);
            new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(act, msg, Toast.LENGTH_LONG).show());
            return;
        }
    }

    private static byte[] readUpTo(InputStream in, int max) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1 << 16];
        for (int n; out.size() < max && (n = in.read(buf, 0, Math.min(buf.length, max - out.size()))) > 0; )
            out.write(buf, 0, n);
        return out.toByteArray();
    }

    /** Runs of 6 or more printable ASCII characters, one per line, consecutive repeats skipped. */
    private static void appendStrings(StringBuilder sb, byte[] b) {
        int start = -1, lines = 0;
        String last = null;
        for (int i = 0; i <= b.length && lines < 2000; i++) {
            boolean p = i < b.length && b[i] >= 0x20 && b[i] < 0x7f;
            if (p && start < 0) start = i;
            if (!p && start >= 0) {
                if (i - start >= 6) {
                    String s = new String(b, start, i - start, StandardCharsets.US_ASCII);
                    if (!s.equals(last)) { sb.append(s).append('\n'); lines++; }
                    last = s;
                }
                start = -1;
            }
        }
    }

    private static String header(Context ctx, String reason) {
        StringBuilder sb = new StringBuilder("Somniel crash report\n").append(reason).append('\n');
        try {
            sb.append("App: ").append(ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName).append('\n');
        } catch (Exception ignored) {
            // version unknown: the rest still helps
        }
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" (").append(Build.HARDWARE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) sb.append("SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append("), build ")
          .append(Build.DISPLAY).append("\n----\n");
        return sb.toString();
    }

    /** Writes text to Download/somniel_logs/<prefix>_<time>.txt through MediaStore (no permission on Android 10+). */
    private static String write(Context ctx, String prefix, String text) throws Exception {
        String name = prefix + "_" + new SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(new Date()) + ".txt";
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, DIR);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Files.getContentUri("external"), v);
        if (uri == null) throw new java.io.IOException("could not create " + DIR + "/" + name);
        try {
            try (OutputStream os = cr.openOutputStream(uri, "w")) {
                if (os == null) throw new java.io.IOException("could not write " + name);
                os.write(text.getBytes(StandardCharsets.UTF_8));
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } catch (Exception e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) { /* best effort */ }
            throw e;
        }
        Log.i(TAG, "crash report saved to " + DIR + "/" + name);
        return name;
    }
}
