package dev.teton.somniel;

import android.app.Activity;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Built-in touch controls: the Engage Touch Mod's subsdk8 (third_party/engagetouch, CC BY 4.0), built from its source
 * with Somniel's changes (third_party/engagetouch/somniel-changes.patch) and shipped in the APK's assets. Before the game boots, {@link #install} copies it to the data folder's engagetouch/subsdk8, where
 * spike.c loads it when no other subsdk8 is installed. The flag file engagetouch_off (the sidebar toggle) keeps it from
 * loading; it is the only record of the choice, so the native side and the sidebar can never disagree. Its own
 * settings are a Touchscreen page it adds to the game's Settings, saved by the mod to sd/engagetouch/settings.txt.
 */
final class TouchMod {
    private static final String TAG = "somniel-touchmod";
    private static final String ASSET = "engagetouch/subsdk8";

    private TouchMod() { }

    /** Copies the bundled module when the data folder has none, or one older than the installed APK. */
    static void install(Activity a) {
        File ext = a.getExternalFilesDir(null);
        if (ext == null) return;
        File out = new File(ext, ASSET);
        try {
            long apk = 0;
            try { apk = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).lastUpdateTime; }
            catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
            if (out.isFile() && out.length() > 0 && out.lastModified() >= apk) return;
            File dir = out.getParentFile(), tmp = new File(dir, "subsdk8.tmp");
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("mkdir " + dir);
            try (InputStream in = a.getAssets().open(ASSET); OutputStream os = new FileOutputStream(tmp)) {
                byte[] buf = new byte[1 << 16];
                for (int r; (r = in.read(buf)) > 0; ) os.write(buf, 0, r);
            }
            if (!tmp.renameTo(out)) throw new IOException("rename to " + out);
            Log.i(TAG, "installed the built-in touch controls module");
        } catch (IOException e) {
            Log.w(TAG, "could not install the built-in touch controls module: " + e);
        }
    }

    private static File offFlag(Activity a) {
        File ext = a.getExternalFilesDir(null);
        return ext == null ? null : new File(ext, "engagetouch_off");
    }

    static boolean enabled(Activity a) {
        File f = offFlag(a);
        return f == null || !f.exists();
    }

    /** Takes effect at the next game start (the module is loaded once, at boot). */
    static void setEnabled(Activity a, boolean on) {
        File f = offFlag(a);
        if (f == null) return;
        try {
            if (on) { if (f.exists() && !f.delete()) throw new IOException("delete " + f); }
            else if (!f.exists() && !f.createNewFile()) throw new IOException("create " + f);
        } catch (IOException e) {
            Log.w(TAG, "could not change the touch controls setting: " + e);
        }
    }
}
