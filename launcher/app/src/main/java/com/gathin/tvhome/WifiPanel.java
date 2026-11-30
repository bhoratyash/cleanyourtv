package com.gathin.tvhome;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The network pill's own Wi-Fi panel: the networks in range, listed where the Inputs menu opens, so joining
 * one never leaves Home. An open network connects on OK; a secured one asks for the password in a small
 * dialog with the TV's own keyboard.
 *
 * Joining from an app is only possible below Android 10: WifiManager.addNetwork is closed to apps from Q on,
 * so there the panel still lists the networks but hands the join to the system's Wi-Fi settings. Reading the
 * list (and the current network's name) needs the location permission, which build-and-install grants with
 * pm grant; without it the panel opens the settings instead of showing an empty list.
 */
final class WifiPanel {
    private WifiPanel() {
    }

    /**
     * How often the open panel re-reads the scan cache. Android's own background scans keep that cache current
     * (a fresh scan is throttled to a few a minute), so a tick only reads a short list: cheap enough to run
     * while the panel is up, and quick enough that a network that appears lands within a few seconds.
     */
    private static final long REFRESH_MS = 3000L;

    /** The panel under {@code anchor}, or Wi-Fi settings when the TV gives the app no list to show. */
    static void show(MainActivity activity, View anchor) {
        WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null || !canScan(activity)) {
            openSettings(activity);
            return;
        }

        View panel = activity.getLayoutInflater().inflate(R.layout.popup_inputs, null, false);
        LinearLayout rows = panel.findViewById(R.id.rows);
        final PopupWindow popup = new PopupWindow(panel, dp(activity, 300), ViewGroup.LayoutParams.WRAP_CONTENT, true);
        popup.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));   // Back dismisses it
        popup.setOutsideTouchable(true);
        popup.setAnimationStyle(0);
        popup.setElevation(0f);

        final Refresher refresher = new Refresher(activity, wm, rows, popup);
        if (!refresher.fill(true)) {
            openSettings(activity);
            return;
        }
        popup.setOnDismissListener(() -> refresher.stop());

        boolean rtl = activity.getResources().getBoolean(R.bool.rtl_menu_bar);
        popup.showAsDropDown(anchor, 0, dp(activity, 10), rtl ? Gravity.END : Gravity.START);
        refresher.focus(null);
        refresher.start();
    }

    /**
     * Keeps the open panel current: every few seconds it reads the scan cache again and rebuilds the rows, but
     * only when a name, its strength or the connected network actually changed, so focus stays where it was.
     */
    private static final class Refresher implements Runnable {
        private final Handler handler = new Handler(Looper.getMainLooper());
        private final MainActivity activity;
        private final WifiManager wm;
        private final LinearLayout rows;
        private final PopupWindow popup;
        /** The list as last drawn; a read that matches it changes nothing on screen. */
        private String shown = "";

        Refresher(MainActivity activity, WifiManager wm, LinearLayout rows, PopupWindow popup) {
            this.activity = activity;
            this.wm = wm;
            this.rows = rows;
            this.popup = popup;
        }

        void start() {
            handler.postDelayed(this, REFRESH_MS);
        }

        void stop() {
            handler.removeCallbacks(this);
        }

        @Override
        public void run() {
            if (!popup.isShowing()) return;
            fill(false);   // the cache only: asking for a scan every few seconds is throttled anyway
            handler.postDelayed(this, REFRESH_MS);
        }

        /** Builds the rows, asking for a fresh scan when {@code rescan}; false when the TV gave no list. */
        boolean fill(boolean rescan) {
            List<ScanResult> scan = scan(wm, rescan);
            if (scan.isEmpty()) return false;
            String current = currentSsid(activity, wm);
            List<ScanResult> networks = networksByStrength(scan, current);
            StringBuilder signature = new StringBuilder(current);
            for (ScanResult network : networks) signature.append('|').append(network.SSID).append(network.level);
            String now = signature.toString();
            if (now.equals(shown)) return true;
            shown = now;

            String focused = focusedSsid();
            rows.removeAllViews();
            for (ScanResult network : networks) {
                boolean secured = secured(network);
                boolean joined = network.SSID.equals(current);
                String status;
                int color = 0;
                if (joined) {
                    status = activity.getString(R.string.wifi_connected_strength, strengthPercent(network.level));
                    color = CONNECTED_GREEN;
                } else {
                    status = activity.getString(secured ? R.string.wifi_secured : R.string.wifi_open);
                }
                View row = addRow(activity, rows, signalIcon(network.level), network.SSID, status, color, () -> {
                    popup.dismiss();
                    if (joined) manage(activity, wm, network.SSID);
                    else if (secured && savedId(wm, network.SSID) < 0) askPassword(activity, wm, network.SSID);
                    else join(activity, wm, network.SSID, "");
                });
                row.setTag(network.SSID);
            }

            addRow(activity, rows, R.drawable.ic_swap_vert, activity.getString(R.string.wifi_scan_again), null, 0,
                    () -> {
                        shown = "";   // scan again: redraw even when the cache reads the same
                        fill(true);
                    });
            addRow(activity, rows, R.drawable.ic_settings, activity.getString(R.string.wifi_settings), null, 0,
                    () -> openSettings(activity));

            focus(focused);
            return true;
        }

        /** The name on the row that has focus, so a rebuild puts it back there. */
        private String focusedSsid() {
            for (int i = 0; i < rows.getChildCount(); i++) {
                View child = rows.getChildAt(i);
                if (child.isFocused() && child.getTag() instanceof String) return (String) child.getTag();
            }
            return null;
        }

        /** Focus on {@code ssid}'s row, else on the first row that takes focus. */
        void focus(String ssid) {
            View first = null;
            for (int i = 0; i < rows.getChildCount(); i++) {
                View child = rows.getChildAt(i);
                if (!child.isFocusable()) continue;
                if (first == null) first = child;
                if (ssid != null && ssid.equals(child.getTag())) {
                    child.requestFocus();
                    return;
                }
            }
            if (first != null && ssid == null) first.requestFocus();
        }
    }

    /** The colour of the "Connected" row's status, the green of a healthy setting. */
    private static final int CONNECTED_GREEN = Color.rgb(0x7B, 0xE3, 0xA0);

    /**
     * Network name to signal strength, strongest per name (a mesh repeats every node). The network the TV is on
     * comes first, so the row that says Connected is the one under the finger.
     */
    private static List<ScanResult> networksByStrength(List<ScanResult> scan, String current) {
        Map<String, ScanResult> best = new LinkedHashMap<>();
        for (ScanResult result : scan) {
            if (result.SSID == null || result.SSID.isEmpty()) continue;
            ScanResult kept = best.get(result.SSID);
            if (kept == null || result.level > kept.level) best.put(result.SSID, result);
        }
        List<ScanResult> list = new ArrayList<>(best.values());
        Collections.sort(list, (a, b) -> {
            boolean aJoined = a.SSID.equals(current), bJoined = b.SSID.equals(current);
            if (aJoined != bJoined) return aJoined ? -1 : 1;
            return Integer.compare(b.level, a.level);
        });
        return list;
    }

    /** Four bars for the row's icon, the way the TV's own Wi-Fi list draws strength. */
    private static int signalIcon(int level) {
        if (level >= -55) return R.drawable.ic_signal_4;
        if (level >= -66) return R.drawable.ic_signal_3;
        if (level >= -77) return R.drawable.ic_signal_2;
        return R.drawable.ic_signal_1;
    }

    /** dBm to the percentage the panel prints next to Connected: -50 dBm is full, -100 dBm is empty. */
    private static int strengthPercent(int level) {
        return Math.max(0, Math.min(100, 2 * (level + 100)));
    }

    private static boolean canScan(Activity activity) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED;
    }

    /** The scan results; {@code rescan} asks the firmware for a fresh scan first, which it may throttle away. */
    private static List<ScanResult> scan(WifiManager wm, boolean rescan) {
        List<ScanResult> results = null;
        try {
            if (rescan) wm.startScan();
            results = wm.getScanResults();
            // Some firmware answers the scan throttle with an empty list; the cached results are still right.
            if (results == null || results.isEmpty()) results = wm.getScanResults();
        } catch (RuntimeException e) {
            // No list for this app: the caller falls back to the settings screen.
        }
        return results == null ? Collections.emptyList() : results;
    }

    private static String currentSsid(Activity activity, WifiManager wm) {
        WifiInfo info = wm.getConnectionInfo();
        String ssid = info == null ? null : info.getSSID();
        if (ssid == null || ssid.isEmpty() || ssid.equals("<unknown ssid>")) return "";
        if (ssid.length() > 1 && ssid.startsWith("\"") && ssid.endsWith("\"")) ssid = ssid.substring(1, ssid.length() - 1);
        return ssid;
    }

    private static boolean secured(ScanResult network) {
        String caps = network.capabilities == null ? "" : network.capabilities.toUpperCase(Locale.ROOT);
        return caps.contains("WPA") || caps.contains("WEP") || caps.contains("SAE") || caps.contains("EAP");
    }

    /** OK on a secured network: type the password in a dialog over the panel, with the TV's own keyboard. */
    private static void askPassword(MainActivity activity, WifiManager wm, String ssid) {
        LinearLayout box = (LinearLayout) activity.getLayoutInflater()
                .inflate(R.layout.dialog_wifi_password, null, false);
        ((TextView) box.findViewById(R.id.wifiName)).setText(ssid);
        EditText input = box.findViewById(R.id.wifiPassword);
        android.app.Dialog dialog = new android.app.Dialog(activity);
        dialog.setContentView(box);
        dialog.setCanceledOnTouchOutside(true);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        box.findViewById(R.id.wifiJoin).setOnClickListener(v -> {
            String password = input.getText().toString();
            if (password.isEmpty()) {
                // Nothing typed: stay on the dialog, rather than trying a join that cannot work.
                Toast.makeText(activity, R.string.wifi_password_required, Toast.LENGTH_SHORT).show();
                input.requestFocus();
                return;
            }
            dialog.dismiss();
            join(activity, wm, ssid, password);
        });
        box.findViewById(R.id.wifiCancel).setOnClickListener(v -> dialog.dismiss());
        dialog.show();
        input.requestFocus();
    }

    /**
     * OK on the network the TV is on: the two things a saved network allows, in a dialog over the panel. A
     * network that was saved earlier is joined from its saved settings, so it never asks for a password again.
     */
    @SuppressWarnings("deprecation")
    private static void manage(MainActivity activity, WifiManager wm, String ssid) {
        LinearLayout box = (LinearLayout) activity.getLayoutInflater()
                .inflate(R.layout.dialog_wifi_network, null, false);
        ((TextView) box.findViewById(R.id.wifiName)).setText(ssid);
        android.app.Dialog dialog = new android.app.Dialog(activity);
        dialog.setContentView(box);
        dialog.setCanceledOnTouchOutside(true);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
        }
        box.findViewById(R.id.wifiDisconnect).setOnClickListener(v -> {
            dialog.dismiss();
            int id = connectedId(wm, ssid);
            try {
                if (id >= 0) wm.disableNetwork(id);   // keeps Android from joining it straight back
                wm.disconnect();
                Toast.makeText(activity, activity.getString(R.string.wifi_disconnected, ssid),
                        Toast.LENGTH_SHORT).show();
            } catch (RuntimeException e) {
                Toast.makeText(activity, R.string.wifi_change_failed, Toast.LENGTH_SHORT).show();
            }
        });
        box.findViewById(R.id.wifiForget).setOnClickListener(v -> {
            dialog.dismiss();
            int id = connectedId(wm, ssid);
            if (id < 0) {
                Toast.makeText(activity, R.string.wifi_change_failed, Toast.LENGTH_SHORT).show();
                return;
            }
            try {
                wm.disconnect();
                boolean forgotten = wm.removeNetwork(id);
                wm.saveConfiguration();
                Toast.makeText(activity, forgotten ? activity.getString(R.string.wifi_forgotten, ssid)
                                : activity.getString(R.string.wifi_change_failed),
                        Toast.LENGTH_SHORT).show();
            } catch (RuntimeException e) {
                Toast.makeText(activity, R.string.wifi_change_failed, Toast.LENGTH_SHORT).show();
            }
        });
        box.findViewById(R.id.wifiCancel).setOnClickListener(v -> dialog.dismiss());
        dialog.show();
        box.findViewById(R.id.wifiDisconnect).requestFocus();
    }

    /** The saved id of the network the TV is on, from the connection or from the saved list. */
    @SuppressWarnings("deprecation")
    private static int connectedId(WifiManager wm, String ssid) {
        try {
            WifiInfo info = wm.getConnectionInfo();
            if (info != null && ssid.equals(currentSsidRaw(info)) && info.getNetworkId() >= 0) {
                return info.getNetworkId();
            }
        } catch (RuntimeException e) {
            // Falls through to the saved list.
        }
        return savedId(wm, ssid);
    }

    private static String currentSsidRaw(WifiInfo info) {
        String ssid = info.getSSID();
        if (ssid == null) return "";
        if (ssid.length() > 1 && ssid.startsWith("\"") && ssid.endsWith("\"")) ssid = ssid.substring(1, ssid.length() - 1);
        return ssid;
    }

    /**
     * Joins the network through WifiManager: the only way an app may do it, and only below Android 10. From Q
     * on addNetwork is closed to apps without system rights, so the system's own Wi-Fi screen takes over.
     */
    @SuppressWarnings("deprecation")
    private static void join(Activity activity, WifiManager wm, String ssid, String password) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            openSettings(activity);
            return;
        }
        try {
            int id = password == null || password.isEmpty() ? savedId(wm, ssid) : -1;
            if (id < 0) {
                WifiConfiguration config = new WifiConfiguration();
                config.SSID = "\"" + ssid + "\"";
                if (password == null || password.isEmpty()) {
                    config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
                } else {
                    config.preSharedKey = "\"" + password + "\"";
                    config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
                    config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
                }
                id = wm.addNetwork(config);
            }
            if (id < 0) {
                // The network was saved before: find it again and switch to it.
                id = savedId(wm, ssid);
            }
            if (id < 0) {
                Toast.makeText(activity, R.string.wifi_join_failed, Toast.LENGTH_SHORT).show();
                openSettings(activity);
                return;
            }
            wm.disconnect();
            wm.enableNetwork(id, true);
            wm.reconnect();
            Toast.makeText(activity, activity.getString(R.string.wifi_joining, ssid), Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Toast.makeText(activity, R.string.wifi_join_failed, Toast.LENGTH_SHORT).show();
            openSettings(activity);
        }
    }

    @SuppressWarnings("deprecation")
    private static int savedId(WifiManager wm, String ssid) {
        try {
            List<WifiConfiguration> saved = wm.getConfiguredNetworks();
            if (saved == null) return -1;
            for (WifiConfiguration config : saved) {
                if (config.SSID != null && config.SSID.equals("\"" + ssid + "\"")) return config.networkId;
            }
        } catch (RuntimeException e) {
            // Treated as "not saved": the caller shows the failure.
        }
        return -1;
    }

    private static void openSettings(Activity activity) {
        try {
            activity.startActivity(SystemSettings.intent(activity, Settings.ACTION_WIFI_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            Toast.makeText(activity, R.string.not_available, Toast.LENGTH_SHORT).show();
        }
    }

    /** One network or action row; {@code statusColor} 0 keeps the row's own status colour. */
    private static View addRow(Activity activity, LinearLayout rows, int icon, String title, String status,
                               int statusColor, Runnable action) {
        View row = activity.getLayoutInflater().inflate(R.layout.item_input, rows, false);
        ((ImageView) row.findViewById(R.id.icon)).setImageResource(icon);
        ((TextView) row.findViewById(R.id.title)).setText(title);
        row.findViewById(R.id.dot).setVisibility(View.GONE);
        TextView hint = row.findViewById(R.id.status);
        if (status == null) hint.setVisibility(View.GONE);
        else {
            hint.setText(status);
            if (statusColor != 0) hint.setTextColor(statusColor);
        }
        row.setOnClickListener(v -> action.run());
        rows.addView(row);
        return row;
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
