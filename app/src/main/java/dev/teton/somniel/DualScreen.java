package dev.teton.somniel;

import android.app.Activity;
import android.app.Presentation;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.io.File;

/**
 * The second display (an AYN Thor's bottom screen). One Presentation there holds up to two layers:
 * - the dual-screen companion: when a companion package is installed (dsmod/dualscreen in the data folder) and the
 *   user has it on, a SurfaceView that the native side (dsmod.cpp) renders into and takes touches from;
 * - the sidebar, full screen, while it is open (Sidebar hosts itself here through {@link #hostSidebar}).
 * The Presentation exists only while one of them wants it and the activity is visible: on Home or an app switch it is
 * dismissed so the second display is released, and shown again when the game comes back. Home on the second display
 * releases it too (to its launcher) while the game goes on. Without a second display
 * nothing is created and nothing changes.
 */
final class DualScreen {
    private static final String TAG = "somniel-ds";

    static native void nativeSurface(Surface s);
    static native void nativeTouch(int action, float nx, float ny);

    private final SomnielActivity act;
    private final android.content.SharedPreferences prefs;
    private final DisplayManager dm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final DisplayManager.DisplayListener displays = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { sync(); }
        @Override public void onDisplayRemoved(int id) {
            if (pres != null && pres.getDisplay().getDisplayId() == id) dismiss();
            sync();
        }
        @Override public void onDisplayChanged(int id) { }
    };
    private Pres pres;
    private boolean started;  // the companion host is built in and not turned off by the dsmod_off flag file
    private boolean visible;  // the activity is started (between onStart and onStop)
    private boolean released; // Home was pressed on the second display: it belongs to its launcher until the user
                              // comes back (onStart, opening the sidebar, turning the companion on)
    /**
     * Home on the second display starts that display's launcher, which sits under the Presentation, and the activity
     * stays started (the game is still on the main screen), so no lifecycle call says so. The system's
     * CLOSE_SYSTEM_DIALOGS broadcast with reason "homekey" does, for Home on either display (on the main one the
     * activity also stops, which releases the second display anyway, and onStart takes it back).
     */
    private final android.content.BroadcastReceiver homeKey = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context c, android.content.Intent i) {
            if (!"homekey".equals(i.getStringExtra("reason")) || pres == null) return;
            Log.i(TAG, "Home pressed: giving the second display back to its launcher");
            released = true;
            if (sidebar != null) dismiss(); // the sidebar closes (its lost callback), like on Home on the main screen
            sync();
        }
    };
    private View sidebar;     // the sidebar's view while it is hosted here
    private Runnable sidebarLost;

    DualScreen(SomnielActivity a) {
        act = a;
        dm = (DisplayManager) a.getSystemService(Context.DISPLAY_SERVICE);
        prefs = a.getSharedPreferences("sidebar", Context.MODE_PRIVATE);
        dm.registerDisplayListener(displays, ui);
        android.content.IntentFilter f = new android.content.IntentFilter(android.content.Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        if (android.os.Build.VERSION.SDK_INT >= 33) a.registerReceiver(homeKey, f, Context.RECEIVER_EXPORTED); // a system broadcast
        else a.registerReceiver(homeKey, f);
    }

    /** The user's choice (sidebar). On by default: with a second display and a package, the companion just appears. */
    boolean enabled() { return prefs.getBoolean("dualscreen_enabled", true); }

    void setEnabled(boolean on) {
        prefs.edit().putBoolean("dualscreen_enabled", on).commit();
        if (on) { released = false; start(); }
        sync();
    }

    /** True when the device has a presentation display besides the main one (an AYN Thor's bottom screen). */
    boolean hasSecondDisplay() { return findDisplay() != null; }

    /** The bundled package (assets/dsmod: the Fire Emblem Engage companion 1.0.0 by igawa6, GPL-3.0; source in
     *  third_party/eden_duo_companions). Bump when the assets change so installed copies are replaced. */
    private static final String BUNDLED = "fee-1.0.0";

    /**
     * At start, before the game boots (the load plan is applied while main is loaded): on a device with a second
     * display, copies the bundled package to the data folder's dsmod/ when it is missing or an older bundled copy. A
     * package the user put there themselves (no .bundled stamp) is left alone. Single-screen devices get nothing, so
     * the game code is not patched there.
     */
    static void installBundled(Activity a) {
        File ext = a.getExternalFilesDir(null);
        if (ext == null) return;
        DisplayManager dm = (DisplayManager) a.getSystemService(Context.DISPLAY_SERVICE);
        boolean second = false;
        for (Display d : dm.getDisplays())
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY && (d.getFlags() & Display.FLAG_PRESENTATION) != 0) second = true;
        for (Display d : dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION))
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY) second = true;
        if (!second) return;
        File dir = new File(ext, "dsmod"), stamp = new File(dir, ".bundled");
        boolean present = new File(dir, "dualscreen/manifest.json").isFile();
        String have = null;
        try { if (stamp.isFile()) have = new String(java.nio.file.Files.readAllBytes(stamp.toPath()), "UTF-8").trim(); }
        catch (java.io.IOException ignored) { }
        if (present && (have == null || have.equals(BUNDLED))) return; // the user's own package, or already current
        File tmp = new File(ext, "dsmod.tmp");
        try {
            SaveImporter.deleteTree(tmp);
            copyAssets(a.getAssets(), "dsmod", tmp);
            java.nio.file.Files.write(new File(tmp, ".bundled").toPath(), BUNDLED.getBytes("UTF-8"));
            SaveImporter.deleteTree(dir);
            if (!tmp.renameTo(dir)) throw new java.io.IOException("rename failed");
            Log.i(TAG, "installed the bundled companion package " + BUNDLED);
        } catch (java.io.IOException e) {
            Log.w(TAG, "could not install the bundled companion package: " + e);
            SaveImporter.deleteTree(tmp);
        }
    }

    private static void copyAssets(android.content.res.AssetManager am, String path, File out) throws java.io.IOException {
        String[] kids = am.list(path);
        if (kids == null || kids.length == 0) { // a file
            File p = out.getParentFile();
            if (p != null && !p.isDirectory() && !p.mkdirs()) throw new java.io.IOException("mkdir " + p);
            try (java.io.InputStream in = am.open(path); java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                byte[] buf = new byte[1 << 16];
                for (int r; (r = in.read(buf)) > 0; ) os.write(buf, 0, r);
            }
            return;
        }
        if (!out.isDirectory() && !out.mkdirs()) throw new java.io.IOException("mkdir " + out);
        for (String k : kids) copyAssets(am, path + "/" + k, new File(out, k));
    }

    /** Is a companion package for the game installed (data folder dsmod/dualscreen)? */
    boolean hasPackage() {
        File ext = act.getExternalFilesDir(null);
        return ext != null && new File(ext, "dsmod/dualscreen/manifest.json").isFile();
    }

    /** At create: probes for the native companion host; the Presentation itself follows {@link #onStart}. */
    void start() {
        if (started) return;
        File ext = act.getExternalFilesDir(null);
        if (ext == null || new File(ext, "dsmod_off").exists()) { Log.i(TAG, "dsmod_off: no companion"); return; }
        try {
            nativeSurface(null); // probe: this build has the dual-screen host
        } catch (UnsatisfiedLinkError e) {
            Log.i(TAG, "dual-screen support not built in");
            return;
        }
        started = true;
        sync();
    }

    /** Activity onStart: the game is visible again, so the second display shows the companion again. */
    void onStart() { visible = true; released = false; sync(); }

    /** Activity onStop (Home, recents, another app): releases the second display. */
    void onStop() { visible = false; sync(); }

    /** Activity onDestroy. */
    void destroy() {
        visible = false;
        dm.unregisterDisplayListener(displays);
        act.unregisterReceiver(homeKey);
        sync();
    }

    /**
     * Shows the sidebar's view full screen on the second display. Returns the Presentation's window (the sidebar sends
     * keys and opens its dialogs there), or null when there is no second display or the activity is not visible: the
     * sidebar then stays on the main screen. onLost runs if the display goes away while the sidebar is shown on it.
     */
    android.view.Window hostSidebar(View v, Runnable onLost) {
        Display d = findDisplay();
        if (!visible || d == null || !builtIn(d)) return null;
        sidebar = v;
        released = false; // the user asked for the second display again
        sync(); // with no sidebarLost yet: a failure here is reported by the null return, not the callback
        if (pres == null) { sidebar = null; return null; }
        sidebarLost = onLost;
        return pres.getWindow();
    }

    /** The sidebar closed: takes its view off the second display (the companion comes back). */
    void unhostSidebar() {
        if (sidebar == null) return;
        if (pres != null) pres.setSidebar(null);
        sidebar = null;
        sidebarLost = null;
        sync();
    }

    /** The Presentation's context while the sidebar is hosted (its dialogs open on the same display), else null. */
    Context sidebarContext() { return sidebar != null && pres != null ? pres.getContext() : null; }

    private boolean companionWanted() { return started && !released && enabled() && hasPackage(); }

    /** Makes the Presentation match what is wanted: shown with the right layers, or gone. */
    private void sync() {
        boolean want = visible && (companionWanted() || sidebar != null);
        if (!want) { dismiss(); return; }
        if (pres == null || !pres.isShowing()) {
            Display d = findDisplay();
            if (d == null) { dismiss(); return; }
            try {
                pres = new Pres(act, d);
                pres.show();
                Log.i(TAG, "second display in use: " + d.getDisplayId() + " \"" + d.getName() + "\"");
            } catch (RuntimeException e) {
                Log.w(TAG, "cannot use the second display: " + e);
                pres = null;
                dismiss();
                return;
            }
        }
        // the companion renders only while the sidebar does not cover it (a GONE SurfaceView's surface is destroyed,
        // so the native loop idles)
        pres.setCompanion(companionWanted() && sidebar == null);
        pres.setSidebar(sidebar);
    }

    private void dismiss() {
        if (pres != null) {
            pres.setSidebar(null);
            try { pres.dismiss(); } catch (RuntimeException ignored) { }
            pres = null;
            Log.i(TAG, "second display released");
        }
        if (started) nativeSurface(null);
        if (sidebar != null) { // the sidebar lost its display: it goes back to the main screen
            Runnable lost = sidebarLost;
            sidebar = null;
            sidebarLost = null;
            if (lost != null) lost.run();
        }
    }

    /**
     * A screen built into the device (the Thor's and the Pocket Duo's second screens report type INTERNAL), not a TV or
     * monitor on HDMI / USB-C, or a cast: the sidebar moves only to a built-in one. Display.getType() is hidden; where
     * it cannot be read the display is taken as built in.
     */
    private static boolean builtIn(Display d) {
        try {
            return (Integer) Display.class.getMethod("getType").invoke(d) == 1; // Display.TYPE_INTERNAL
        } catch (ReflectiveOperationException | RuntimeException e) {
            return true;
        }
    }

    /** The panel for a presentation: not the default display, flagged for presentations (the Thor's "Screen-2"). */
    private Display findDisplay() {
        Display best = null;
        for (Display d : dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)) {
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY && d.getState() != Display.STATE_OFF) best = d;
        }
        if (best == null) {
            for (Display d : dm.getDisplays()) {
                if (d.getDisplayId() == Display.DEFAULT_DISPLAY) continue;
                if ((d.getFlags() & Display.FLAG_PRESENTATION) != 0) { best = d; break; }
            }
        }
        return best;
    }

    /**
     * The window on the second display. A Presentation is a Dialog, whose own Back would dismiss it: Back (gesture or
     * key) and every other key go to the activity instead, so they mean the same on either screen (open or step back
     * in the sidebar; controller input for the game).
     */
    private static final class Pres extends Presentation {
        private final SomnielActivity act;
        private final FrameLayout box;
        private SurfaceView companion;

        Pres(SomnielActivity a, Display d) {
            super(a, d);
            act = a;
            box = new FrameLayout(a);
            box.setBackgroundColor(0xFF000000);
        }

        @Override protected void onCreate(Bundle b) {
            super.onCreate(b);
            setContentView(box);
        }

        void setCompanion(boolean on) {
            if (on && companion == null) {
                companion = new SurfaceView(act);
                companion.getHolder().addCallback(new SurfaceHolder.Callback() {
                    @Override public void surfaceCreated(SurfaceHolder h) { nativeSurface(h.getSurface()); }
                    @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) { nativeSurface(h.getSurface()); }
                    @Override public void surfaceDestroyed(SurfaceHolder h) { nativeSurface(null); }
                });
                companion.setOnTouchListener((v, e) -> {
                    int a = e.getActionMasked();
                    if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE || a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL)
                        nativeTouch(a, e.getX() / Math.max(1, v.getWidth()), e.getY() / Math.max(1, v.getHeight()));
                    return true;
                });
                box.addView(companion, 0, new FrameLayout.LayoutParams(-1, -1));
            }
            if (companion != null) companion.setVisibility(on ? View.VISIBLE : View.GONE);
        }

        void setSidebar(View v) {
            for (int i = box.getChildCount() - 1; i >= 0; i--) {
                View c = box.getChildAt(i);
                if (c != companion && c != v) box.removeViewAt(i);
            }
            if (v != null && v.getParent() != box) {
                if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
                box.addView(v, new FrameLayout.LayoutParams(-1, -1));
            }
        }

        @Override public boolean dispatchKeyEvent(KeyEvent e) { return act.dispatchKeyEvent(e); }
        @Override public boolean dispatchGenericMotionEvent(MotionEvent e) { return act.dispatchGenericMotionEvent(e); }
        @SuppressWarnings("deprecation")
        @Override public void onBackPressed() { act.onBackPressed(); }
    }
}
