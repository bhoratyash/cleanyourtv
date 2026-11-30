package com.gathin.tvhome;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.io.BufferedReader;
import java.io.FileReader;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The Clean pill: asks Android to release the background processes of the apps the owner installed, then
 * reports how much RAM came back.
 *
 * Only background processes are killed, never a foreground app or a system one: Android stops the very same
 * processes by itself when RAM runs short, so nothing in use can be lost and nothing on screen is closed.
 * Android's own caches are not touched — clearing those needs system rights, and freeing them is what the
 * next launch of the app does anyway.
 */
final class MemoryClean {
    private MemoryClean() {
    }

    /** {freed MB, used MB after, total MB}, or null when /proc/meminfo cannot be read on this TV. */
    static long[] free(Context context) {
        long[] before = stats();
        ActivityManager manager = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
        if (manager != null) {
            PackageManager packages = context.getPackageManager();
            String self = context.getPackageName();
            for (ApplicationInfo app : packages.getInstalledApplications(0)) {
                // System apps hold the TV together (the input service, the tuner); only the owner's apps go.
                if ((app.flags & ApplicationInfo.FLAG_SYSTEM) != 0 || app.packageName.equals(self)) continue;
                try {
                    manager.killBackgroundProcesses(app.packageName);
                } catch (SecurityException | RuntimeException e) {
                    // Nothing to do about one stubborn app; the rest are still freed.
                }
            }
        }
        // Our own garbage first, so the figure below is not mostly our allocations.
        Runtime.getRuntime().gc();
        long[] after = stats();
        if (before == null || after == null) return null;
        return new long[]{Math.max(0, before[0] - after[0]), after[0], after[1]};
    }

    /** RAM usage as {used, total} in MB, the same figures show_stats prints (MemInfo.usedOfTotalMb). */
    private static long[] stats() {
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new FileReader("/proc/meminfo"))) {
            for (String line; (line = reader.readLine()) != null; ) lines.add(line);
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return MemInfo.usedOfTotalMb(lines);
    }
}
