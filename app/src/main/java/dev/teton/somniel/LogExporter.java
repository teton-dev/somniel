package dev.teton.somniel;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Copies somniel.log into the shared Download/somniel_logs folder so a
 * user can send it without adb. MediaStore creates the folder when it is missing and needs no storage permission
 * (Android 10+). The native side calls {@link #exportLog} (som_export_log in debug_log.c) when something went wrong:
 * audio could not start, the renderer stalled. At launch, {@link #previousFault} and {@link #saveFault} save the log of
 * a last run that crashed or froze, without asking. A log that cannot go to Downloads is kept in app storage
 * ({@link #PENDING_DIR}) until the sidebar's "Save diagnostic log" exports it.
 */
final class LogExporter {
    static final String DIR = Environment.DIRECTORY_DOWNLOADS + "/somniel_logs";

    private LogExporter() {}

    /** Called from native code on a background thread: saves the log, then shows a toast with where it went. */
    static void exportLog(final Activity act, final String srcPath, final String prefix, final String reason) {
        toast(act, saveOrKeep(act, new String[][] {{null, srcPath}}, prefix, reason));
    }

    private static void toast(final Activity act, final String msg) {
        android.util.Log.i("Somniel", msg);
        act.runOnUiThread(() -> Toast.makeText(act, msg, Toast.LENGTH_LONG).show());
    }

    /** Logs that could not be written to Downloads wait here (app storage) until the sidebar exports them. */
    static final String PENDING_DIR = "pending_logs";
    private static final int PENDING_MAX = 5; // oldest dropped beyond this: each can be a few MB

    /**
     * Saves to Download/somniel_logs; when that fails (no shared storage, MediaStore refused), writes the same file to
     * app storage instead so it is not lost, and the sidebar's "Save diagnostic log" exports it later. Returns the
     * message for the user.
     */
    static String saveOrKeep(Context ctx, String[][] sections, String prefix, String reason) {
        String name = fileName(prefix);
        try {
            publish(ctx, name, os -> compose(ctx, os, sections, reason));
            return "A diagnostic log was saved to " + DIR + "/" + name + ": please send it with your report.";
        } catch (Exception e) {
            android.util.Log.w("Somniel", "log export to " + DIR + " failed, keeping it in app storage: " + e);
            File dir = new File(ctx.getFilesDir(), PENDING_DIR);
            File out = new File(dir, name);
            try {
                if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir " + dir);
                try (OutputStream os = new java.io.FileOutputStream(out)) { compose(ctx, os, sections, reason); }
                File[] old = dir.listFiles();
                if (old != null && old.length > PENDING_MAX) {
                    java.util.Arrays.sort(old, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
                    for (int i = 0; i < old.length - PENDING_MAX; i++) old[i].delete();
                }
                return "A diagnostic log could not be saved to Downloads (" + e.getMessage() + "). It was kept in the "
                        + "app: use \"Save diagnostic log\" in the sidebar to save it later.";
            } catch (Exception e2) {
                out.delete();
                return "Saving a diagnostic log failed: " + e.getMessage();
            }
        }
    }

    /** Logs kept in app storage by {@link #saveOrKeep} that are still waiting to be exported. */
    static int pendingCount(Context ctx) {
        File[] fs = new File(ctx.getFilesDir(), PENDING_DIR).listFiles();
        return fs == null ? 0 : fs.length;
    }

    /** Moves the kept logs to Download/somniel_logs (each deleted once written). Returns how many moved; throws on the first failure. */
    private static int exportPending(Context ctx) throws IOException {
        File[] fs = new File(ctx.getFilesDir(), PENDING_DIR).listFiles();
        if (fs == null) return 0;
        int n = 0;
        for (File f : fs) {
            publish(ctx, f.getName(), os -> copy(f, os));
            if (!f.delete()) android.util.Log.w("Somniel", "could not delete the exported " + f);
            n++;
        }
        return n;
    }

    /** The log of the current run. */
    static String logPath(Context ctx) {
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null && new File(ext, "log_external").exists()) return new File(ext, "somniel.log").getPath();
        return new File(ctx.getFilesDir(), "somniel.log").getPath();
    }

    static final String PREV_LOG = "somniel.prev.log";
    private static boolean rotated;
    private static String prevNote = "";

    /**
     * At launch, before the native side opens somniel.log for writing (which empties it): renames the last run's log to
     * somniel.prev.log, so it survives any kind of ending (a crash the handler missed, a low-memory kill, a freeze the
     * user swiped away) and the sidebar's export can include it. Once per process: a recreated activity must not move
     * the log the running game is writing.
     */
    static synchronized void rotateLog(Context ctx) {
        if (rotated) return;
        rotated = true;
        for (File dir : new File[] {ctx.getFilesDir(), ctx.getExternalFilesDir(null)}) {
            if (dir == null) continue;
            File cur = new File(dir, "somniel.log");
            if (!cur.isFile()) continue;
            File prev = new File(dir, PREV_LOG);
            if (prev.exists() && !prev.delete()) continue;
            if (!cur.renameTo(prev)) android.util.Log.w("Somniel", "could not keep the previous log " + cur);
        }
        // note now whether the previous run left a crash marker: the stash and telemetry may delete them later
        File prev = prevLog(ctx);
        if (prev == null) return;
        StringBuilder sb = new StringBuilder();
        File ext = ctx.getExternalFilesDir(null);
        String asked = "";
        try {
            File mark = new File(ctx.getFilesDir(), "fault_asked");
            if (mark.isFile()) asked = new String(java.nio.file.Files.readAllBytes(mark.toPath()), StandardCharsets.UTF_8);
        } catch (Exception ignored) {}
        for (String n : new String[] {"crash_report.txt", "fault_stall.txt"}) {
            for (File dir : new File[] {ctx.getFilesDir(), ext}) {
                File f = dir == null ? null : new File(dir, n);
                // from that run, by previousFault's rule: fault_stall.txt is deleted once handled, and an older
                // crash_report.txt (kept while telemetry is off) has the mtime recorded as "crash <mtime>"
                String mt = Long.toString(f == null ? 0 : f.lastModified());
                boolean handled = asked.trim().equals(mt) || asked.contains("crash " + mt + "\n");
                if (f != null && f.isFile() && (n.startsWith("fault") || !handled)) {
                    sb.append(sb.length() > 0 ? ", " : "").append(n);
                    break;
                }
            }
        }
        prevNote = sb.length() > 0 ? "fault marker found: " + sb
                : "no fault marker (quit, swiped away, killed by Android, or a crash the handler did not catch)";
    }

    /** The previous run's log kept by {@link #rotateLog} (the newer one if both log dirs have one), or null. */
    static File prevLog(Context ctx) {
        File best = null;
        for (File dir : new File[] {ctx.getFilesDir(), ctx.getExternalFilesDir(null)}) {
            File f = dir == null ? null : new File(dir, PREV_LOG);
            if (f != null && f.isFile() && (best == null || f.lastModified() > best.lastModified())) best = f;
        }
        return best;
    }

    /** The sidebar's "Save diagnostic log": the previous run's log (a crash is usually reported after a relaunch), then this run's. */
    static void exportManual(final Activity act) {
        File prev = prevLog(act);
        String prevTitle = prev == null ? null : "==== Previous run: log last written "
                + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date(prev.lastModified()))
                + "; " + prevNote + " ====";
        String[][] sections = prev == null
                ? new String[][] {{"==== This run (no log of a previous run was kept) ====", logPath(act)}}
                : new String[][] {{prevTitle, prev.getPath()}, {"==== This run ====", logPath(act)}};
        String msg;
        try {
            int kept = exportPending(act); // crash logs that could not be saved when they happened
            String name = fileName("somniel_manual");
            publish(act, name, os -> compose(act, os, sections, "Saved by the user from the sidebar (previous run and this run)"));
            msg = "A diagnostic log was saved to " + DIR + "/" + name
                    + (kept > 0 ? " (and " + kept + " earlier crash log" + (kept == 1 ? "" : "s") + ")" : "")
                    + ": please send it with your report.";
        } catch (Exception e) {
            msg = "Saving a diagnostic log failed: " + e.getMessage();
        }
        toast(act, msg);
    }

    /** A fault of the previous run: what to call the saved file, and the reason line for its header. */
    static final class Fault {
        final String prefix, reason;
        Fault(String prefix, String reason) { this.prefix = prefix; this.reason = reason; }
    }

    /**
     * At launch, after {@link #rotateLog}: did the last run end in a fault (a crash or a freeze, not a quit, a
     * swipe-away or Android reclaiming memory)? The evidence:
     * - fault_stall.txt, left by the renderer watchdog while frames were stuck for 8 s (it removes the file when frames
     *   resume, so a long load is not a fault);
     * - crash_report.txt from the crash handler, confirmed on Android 11+ by the reason Android recorded for the
     *   process's exit (a crash marker alone was what made launches after a normal exit offer a crash log);
     * - Android's exit reason alone when it says crash or ANR (a crash the handler did not see).
     * Returns null when there was none, or it was already handled at an earlier launch.
     */
    static Fault previousFault(Context ctx) {
        try {
            new File(ctx.getFilesDir(), "fault_log.txt").delete(); // left by the old ask-to-save prompt
            // what earlier launches already handled: "crash <mtime of crash_report.txt>" and "exit <timestamp>" lines
            // (an older build wrote the crash mtime alone)
            File mark = new File(ctx.getFilesDir(), "fault_asked");
            String doneCrash = "", doneExit = "";
            if (mark.isFile()) {
                for (String l : new String(java.nio.file.Files.readAllBytes(mark.toPath()), StandardCharsets.UTF_8).split("\n")) {
                    l = l.trim();
                    if (l.startsWith("exit ")) doneExit = l.substring(5);
                    else if (l.startsWith("crash ")) doneCrash = l.substring(6);
                    else if (!l.isEmpty()) doneCrash = l;
                }
            }
            File ext = ctx.getExternalFilesDir(null);
            StringBuilder sb = new StringBuilder();
            boolean stall = false, crashMark = false;
            long crashTime = 0;
            for (String n : new String[] {"crash_report.txt", "fault_stall.txt"}) {
                File f = new File(ctx.getFilesDir(), n);
                if (!f.isFile() && ext != null) f = new File(ext, n);
                if (!f.isFile()) continue;
                boolean isStall = n.startsWith("fault");
                // telemetry deletes crash_report.txt only when it is on (and never the one in the external dir): a
                // report already handled at an earlier launch is not this run's
                if (!isStall && Long.toString(f.lastModified()).equals(doneCrash)) continue;
                byte[] b = new byte[(int) Math.min(f.length(), 8192)];
                try (InputStream is = new FileInputStream(f)) { int r = is.read(b); if (r > 0) sb.append(n).append(":\n").append(new String(b, 0, r, StandardCharsets.UTF_8)).append('\n'); }
                if (isStall) { stall = true; f.delete(); } // ours only; telemetry owns crash_report.txt
                else { crashMark = true; crashTime = f.lastModified(); }
            }
            String exit = null; // Android's record of how the previous run's process ended (Android 11+)
            boolean exitCrash = false, exitAnr = false;
            long exitTime = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                android.app.ActivityManager am = (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                // newest first; the :restart helper process has its own records
                for (android.app.ApplicationExitInfo x : am.getHistoricalProcessExitReasons(ctx.getPackageName(), 0, 8)) {
                    if (!ctx.getPackageName().equals(x.getProcessName())) continue;
                    exitTime = x.getTimestamp();
                    if (Long.toString(exitTime).equals(doneExit)) break; // no newer exit: nothing to judge by
                    int r = x.getReason(), st = x.getStatus();
                    // seen on device: a real crash is CRASH_NATIVE with status 11; quits, swipe-aways, installs and
                    // Restart are USER_REQUESTED or SIGNALED with status 9. A fault signal reported as SIGNALED counts too.
                    exitCrash = r == android.app.ApplicationExitInfo.REASON_CRASH
                            || r == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE
                            || (r == android.app.ApplicationExitInfo.REASON_SIGNALED
                                && (st == 4 || st == 5 || st == 6 || st == 7 || st == 8 || st == 11));
                    exitAnr = r == android.app.ApplicationExitInfo.REASON_ANR;
                    exit = "Android's exit reason: " + exitReasonName(r) + " (status " + st + ")"
                            + (x.getDescription() != null ? ": " + x.getDescription() : "");
                    break;
                }
                if (crashMark && exit != null && !exitCrash) {
                    // the handler saw a signal that was then recovered from, and the run ended some other way
                    android.util.Log.i("Somniel", "crash marker ignored, the last run did not crash: " + exit);
                    crashMark = false;
                    sb.setLength(0);
                    if (stall) sb.append("fault_stall.txt: the renderer had stalled\n");
                }
            }
            java.nio.file.Files.write(mark.toPath(), ((crashTime != 0 ? "crash " + crashTime : "crash " + doneCrash)
                    + "\nexit " + (exitTime != 0 ? exitTime : doneExit) + "\n").getBytes(StandardCharsets.UTF_8));
            if (!stall && !crashMark && !exitCrash && !exitAnr) return null;
            if (exit != null) sb.append(exit).append('\n');
            boolean crashed = crashMark || exitCrash;
            return new Fault(crashed ? "somniel_crash" : "somniel_freeze",
                    "The previous run " + (crashed ? "crashed" : "stopped responding") + ".\n" + sb);
        } catch (Exception e) {
            android.util.Log.w("Somniel", "fault check failed: " + e);
            return null;
        }
    }

    private static String exitReasonName(int r) {
        switch (r) {
            case android.app.ApplicationExitInfo.REASON_CRASH: return "CRASH";
            case android.app.ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVE";
            case android.app.ApplicationExitInfo.REASON_ANR: return "ANR";
            case android.app.ApplicationExitInfo.REASON_SIGNALED: return "SIGNALED";
            case android.app.ApplicationExitInfo.REASON_USER_REQUESTED: return "USER_REQUESTED";
            case android.app.ApplicationExitInfo.REASON_LOW_MEMORY: return "LOW_MEMORY";
            case android.app.ApplicationExitInfo.REASON_EXIT_SELF: return "EXIT_SELF";
            default: return "reason " + r;
        }
    }

    /**
     * Saves the previous run's log for a fault found by {@link #previousFault}, without asking: to Download/somniel_logs,
     * or into app storage when that is not possible (the sidebar's "Save diagnostic log" exports it later). Runs on its
     * own thread; somniel.prev.log stays in place until the next launch.
     */
    static void saveFault(final Activity act, final Fault f) {
        new Thread(() -> {
            File log = prevLog(act);
            String path = log != null ? log.getPath() : new File(act.getFilesDir(), PREV_LOG).getPath();
            toast(act, saveOrKeep(act, new String[][] {{null, path}}, f.prefix, f.reason));
        }, "fault-log").start();
    }

    private interface Body { void write(OutputStream os) throws IOException; }

    private static String fileName(String prefix) {
        return prefix + "_" + new SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(new Date()) + ".txt";
    }

    /** The export's content: a header (device, audio outputs, reason), then each file after its title line (null: none). */
    private static void compose(Context ctx, OutputStream os, String[][] sections, String reason) throws IOException {
        os.write(header(ctx, reason).getBytes(StandardCharsets.UTF_8));
        for (String[] s : sections) {
            if (s[0] != null) os.write(("\n" + s[0] + "\n").getBytes(StandardCharsets.UTF_8));
            File src = new File(s[1]);
            if (src.isFile()) copy(src, os);
            else os.write(("(no log at " + s[1] + ")\n").getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void copy(File src, OutputStream os) throws IOException {
        byte[] buf = new byte[1 << 16];
        try (InputStream is = new FileInputStream(src)) {
            for (int r; (r = is.read(buf)) > 0; ) os.write(buf, 0, r);
        }
    }

    /** Writes one file named name to Download/somniel_logs through MediaStore (no storage permission on Android 10+). */
    private static void publish(Context ctx, String name, Body body) throws IOException {
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, DIR);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri;
        try {
            uri = cr.insert(MediaStore.Files.getContentUri("external"), v); // Documents/ is not a Downloads-collection path
        } catch (RuntimeException e) { // SecurityException, IllegalArgumentException: shared storage not available
            throw new IOException(String.valueOf(e.getMessage()), e);
        }
        if (uri == null) throw new IOException("could not create " + DIR + "/" + name);
        try {
            try (OutputStream os = cr.openOutputStream(uri, "w")) {
                if (os == null) throw new IOException("could not write " + name);
                body.write(os);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            cr.update(uri, done, null, null);
        } catch (IOException | RuntimeException e) {
            try { cr.delete(uri, null, null); } catch (Exception ignored) {}
            throw e instanceof IOException ? (IOException) e : new IOException(String.valueOf(e.getMessage()), e);
        }
    }

    private static String header(Context ctx, String reason) {
        StringBuilder sb = new StringBuilder();
        sb.append("Somniel log export\n").append(reason).append('\n');
        try {
            sb.append("App: ").append(ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName).append('\n');
        } catch (Exception ignored) {}
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" (").append(Build.HARDWARE).append(")\n");
        if (Build.VERSION.SDK_INT >= 31) sb.append("SoC: ").append(Build.SOC_MANUFACTURER).append(' ').append(Build.SOC_MODEL).append('\n');
        sb.append("Android: ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am != null) {
            sb.append("Audio: output rate ").append(am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE))
              .append(", frames/buffer ").append(am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER))
              .append(", music volume ").append(am.getStreamVolume(AudioManager.STREAM_MUSIC)).append('/')
              .append(am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).append(", mode ").append(am.getMode()).append('\n');
            for (AudioDeviceInfo d : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS))
                sb.append("  output id ").append(d.getId()).append(" type ").append(d.getType()).append(" \"")
                  .append(d.getProductName()).append("\"\n");
        }
        sb.append("----\n");
        return sb.toString();
    }
}
