package com.techgenius.tvoslauncher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.StatFs;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * "Maintenance": one press force-quits every running app (except the protected list) and then clears
 * all app caches, through the launcher's existing local ADB link ({@link LocalAdb}). It needs the same
 * one-time ADB grant the launcher already asks for in Setup; nothing extra is requested.
 *
 * Only apps that are actually running are force-stopped: force-stop also cancels an app's alarms and
 * jobs, so stopping idle apps would do harm for no gain, and the count shown to the user stays honest.
 */
final class MaintenanceClean {
    private MaintenanceClean() { }

    private static final String PREFS = "maintenance";
    private static final String KEY_PROTECTED = "protected";
    private static final String KEY_SEEDED = "protected_seeded";
    private static final String KEY_LAST = "last_summary";
    private static volatile boolean running = false;

    interface Result {
        /** @param code "OK", "NOT_PAIRED", "ADB_UNAVAILABLE", "BUSY" or "ERROR". */
        void onDone(boolean ok, int stopped, long freedMb, String code);
    }

    static boolean isRunning() {
        return running;
    }

    private static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String lastSummary(Context c) {
        return prefs(c).getString(KEY_LAST, "");
    }

    // ---------------------------------------------------------------- protected list

    /** The user's protected apps. On first use it is seeded with the apps that must keep running. */
    static Set<String> getProtected(Context c) {
        SharedPreferences sp = prefs(c);
        if (!sp.getBoolean(KEY_SEEDED, false)) {
            sp.edit().putStringSet(KEY_PROTECTED, detectRoleApps(c)).putBoolean(KEY_SEEDED, true).apply();
        }
        return new HashSet<>(sp.getStringSet(KEY_PROTECTED, new HashSet<String>()));
    }

    static void setProtected(Context c, Set<String> pkgs) {
        prefs(c).edit().putStringSet(KEY_PROTECTED, new HashSet<>(pkgs)).putBoolean(KEY_SEEDED, true).apply();
    }

    /** Home launchers, the active keyboard, enabled accessibility services and notification listeners. */
    private static Set<String> detectRoleApps(Context c) {
        Set<String> out = new HashSet<>();
        PackageManager pm = c.getPackageManager();
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            for (ResolveInfo ri : pm.queryIntentActivities(home, 0)) {
                if (ri.activityInfo != null) out.add(ri.activityInfo.packageName);
            }
        } catch (Throwable ignored) { }
        addPackagesOfComponents(c, out, Settings.Secure.getString(c.getContentResolver(), "default_input_method"));
        addPackagesOfComponents(c, out, Settings.Secure.getString(c.getContentResolver(), "enabled_accessibility_services"));
        addPackagesOfComponents(c, out, Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners"));
        out.remove(c.getPackageName());
        return out;
    }

    private static void addPackagesOfComponents(Context c, Set<String> out, String colonSeparated) {
        if (colonSeparated == null || colonSeparated.isEmpty()) return;
        for (String s : colonSeparated.split(":")) {
            ComponentName cn = ComponentName.unflattenFromString(s.trim());
            if (cn != null) out.add(cn.getPackageName());
        }
    }

    /** Apps with a launcher icon plus every user-installed app, sorted for the editor. */
    static List<String[]> listCandidateApps(Context c) {
        PackageManager pm = c.getPackageManager();
        LinkedHashSet<String> pkgs = new LinkedHashSet<>(launcherPackages(pm));
        pkgs.addAll(userInstalledPackages(pm));
        pkgs.remove(c.getPackageName());
        List<String[]> rows = new ArrayList<>();
        for (String p : pkgs) {
            String label = p;
            try {
                CharSequence l = pm.getApplicationLabel(pm.getApplicationInfo(p, 0));
                if (l != null) label = l.toString();
            } catch (Throwable ignored) { }
            rows.add(new String[] { p, label });
        }
        java.util.Collections.sort(rows, (a, b) -> a[1].compareToIgnoreCase(b[1]));
        return rows;
    }

    private static Set<String> launcherPackages(PackageManager pm) {
        Set<String> out = new HashSet<>();
        String[] cats = { Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER };
        for (String cat : cats) {
            try {
                Intent i = new Intent(Intent.ACTION_MAIN).addCategory(cat);
                for (ResolveInfo ri : pm.queryIntentActivities(i, 0)) {
                    if (ri.activityInfo != null) out.add(ri.activityInfo.packageName);
                }
            } catch (Throwable ignored) { }
        }
        return out;
    }

    private static Set<String> userInstalledPackages(PackageManager pm) {
        Set<String> out = new HashSet<>();
        try {
            for (ApplicationInfo ai : pm.getInstalledApplications(0)) {
                if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) == 0) out.add(ai.packageName);
            }
        } catch (Throwable ignored) { }
        return out;
    }

    // ---------------------------------------------------------------- the clean

    /** Force-quits all unprotected apps, then clears every app cache. Result is delivered on the main thread. */
    static void run(final Context ctx, final Result cb) {
        final Context c = ctx.getApplicationContext();
        if (running) {
            post(cb, false, 0, 0, "BUSY");
            return;
        }
        running = true;
        new Thread(() -> {
            // True only when this run switched ADB on itself (Secure Mode); then it is switched off again.
            boolean weEnabledAdb = false;
            try {
                if (!LocalAdb.isPaired(c)) {
                    post(cb, false, 0, 0, "NOT_PAIRED");
                    return;
                }
                if (!LocalAdb.isAdbPortCurrentlyOpen(c)) {
                    // Secure Mode keeps ADB off; switch it on just for this run, but only if it was off.
                    if (LocalAdb.getAdbMode(c) == LocalAdb.ADB_MODE_SECURE_CLOSE && LocalAdb.hasWriteSecureSettings(c)
                            && !LocalAdb.isAdbSettingEnabled(c)) {
                        final CountDownLatch latch = new CountDownLatch(1);
                        final boolean[] switched = {false};
                        LocalAdb.enableAdbPort(c, (ok, msg) -> {
                            switched[0] = ok;
                            latch.countDown();
                        });
                        latch.await(8, TimeUnit.SECONDS);
                        weEnabledAdb = switched[0];
                    }
                    if (!LocalAdb.isAdbPortCurrentlyOpen(c)) {
                        post(cb, false, 0, 0, "ADB_UNAVAILABLE");
                        return;
                    }
                }

                final Set<String> keep = getProtected(c);
                keep.add(c.getPackageName());
                PackageManager pm = c.getPackageManager();
                LinkedHashSet<String> targets = new LinkedHashSet<>(launcherPackages(pm));
                targets.addAll(userInstalledPackages(pm));
                targets.removeAll(keep);
                for (java.util.Iterator<String> it = targets.iterator(); it.hasNext(); ) {
                    if (isCoreSystemPackage(it.next())) it.remove();
                }

                // Keep only apps with a live process. If the process list can't be read, stop nothing
                // rather than guess: the cache clear below still runs.
                targets.retainAll(runningPackages(c));

                long before = freeBytes();
                int stopped = 0;
                if (!targets.isEmpty()) {
                    StringBuilder sb = new StringBuilder();
                    for (String p : targets) {
                        if (sb.length() > 0) sb.append("; ");
                        sb.append("am force-stop ").append(p);
                    }
                    LocalAdb.execShellOutputLong(c, sb.toString(), 60000);
                    stopped = targets.size();
                }
                // A huge "desired free space" makes the system clear every app's cache.
                try {
                    LocalAdb.execShellOutputLong(c, "pm trim-caches 999G", 90000);
                } catch (Exception ignored) {
                    // Some builds report an error once they run out of caches to delete; the clear still happened.
                }
                try {
                    Thread.sleep(600L);
                } catch (InterruptedException ignored) { }
                long freedMb = Math.max(0L, freeBytes() - before) / (1024L * 1024L);

                try {
                    RecentAppsOverlay.markPackagesCleaned(c, targets, null);
                } catch (Throwable ignored) { }
                prefs(c).edit().putString(KEY_LAST, stopped + "|" + freedMb).apply();
                post(cb, true, stopped, freedMb, "OK");
            } catch (Throwable t) {
                post(cb, false, 0, 0, "ERROR");
            } finally {
                if (weEnabledAdb) {
                    // Put ADB back exactly as it was (off). Not closeAdbPort(): that also re-grants
                    // permissions and rewrites the ADB mode, which this feature has no business doing.
                    try {
                        Settings.Global.putInt(c.getContentResolver(), Settings.Global.ADB_ENABLED, 0);
                    } catch (Throwable ignored) { }
                }
                running = false;
            }
        }, "maintenance-clean").start();
    }

    /**
     * Package names with a live process, from {@code ps}. Both forms are asked for: toybox (Android 8+)
     * needs {@code -A} to list every process, toolbox (Android 7) lists them all with plain {@code ps}.
     * The process name is the last column; "pkg:service" processes count as their package.
     */
    private static Set<String> runningPackages(Context c) {
        Set<String> out = new HashSet<>();
        String ps;
        try {
            ps = LocalAdb.execShellOutputLong(c, "ps -A 2>/dev/null; ps 2>/dev/null", 20000);
        } catch (Exception e) {
            return out;
        }
        if (ps == null) return out;
        for (String line : ps.split("\n")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            String[] cols = t.split("\\s+");
            String name = cols[cols.length - 1];
            int colon = name.indexOf(':');
            if (colon > 0) name = name.substring(0, colon);
            if (name.indexOf('.') > 0) out.add(name);
        }
        return out;
    }

    private static boolean isCoreSystemPackage(String pkg) {
        return pkg == null || pkg.isEmpty()
                || pkg.equals("android")
                || pkg.equals("com.android.systemui")
                || pkg.equals("com.google.android.gms")
                || pkg.equals("com.google.android.gsf")
                || pkg.equals("com.android.shell")
                || pkg.startsWith("com.android.providers.");
    }

    private static long freeBytes() {
        try {
            return new StatFs(Environment.getDataDirectory().getPath()).getAvailableBytes();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void post(final Result cb, final boolean ok, final int stopped, final long mb, final String code) {
        if (cb == null) return;
        new Handler(Looper.getMainLooper()).post(() -> cb.onDone(ok, stopped, mb, code));
    }
}
