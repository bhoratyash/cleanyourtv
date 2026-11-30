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

    /** The panel under {@code anchor}, or Wi-Fi settings when the TV gives the app no list to show. */
    static void show(MainActivity activity, View anchor) {
        WifiManager wm = (WifiManager) activity.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null || !canScan(activity)) {
            openSettings(activity);
            return;
        }
        List<ScanResult> scan = scan(wm);
        if (scan.isEmpty()) {
            // Some firmware answers the scan throttle with an empty list; the cached results are still right.
            scan = wm.getScanResults();
        }
        if (scan == null || scan.isEmpty()) {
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

        String current = currentSsid(activity, wm);
        addHeader(activity, rows, activity.getString(R.string.wifi_panel_title), current);

        for (ScanResult network : networksByStrength(scan)) {
            boolean secured = secured(network);
            boolean joined = network.SSID.equals(current);
            addRow(activity, rows, secured ? R.drawable.ic_lock : R.drawable.ic_wifi, network.SSID,
                    joined ? activity.getString(R.string.wifi_connected)
                            : activity.getString(secured ? R.string.wifi_secured : R.string.wifi_open),
                    () -> {
                        popup.dismiss();
                        if (secured) askPassword(activity, wm, network.SSID);
                        else join(activity, wm, network.SSID, "");
                    });
        }

        addRow(activity, rows, R.drawable.ic_swap_vert, activity.getString(R.string.wifi_scan_again), null, () -> {
            popup.dismiss();
            activity.getWindow().getDecorView().post(() -> show(activity, anchor));
        });
        addRow(activity, rows, R.drawable.ic_settings, activity.getString(R.string.wifi_settings), null,
                () -> openSettings(activity));

        boolean rtl = activity.getResources().getBoolean(R.bool.rtl_menu_bar);
        popup.showAsDropDown(anchor, 0, dp(activity, 10), rtl ? Gravity.END : Gravity.START);
        for (int i = 0; i < rows.getChildCount(); i++) {
            View child = rows.getChildAt(i);
            if (child.isFocusable()) {
                child.requestFocus();
                break;
            }
        }
    }

    /** Network name to signal strength, strongest per name (a mesh repeats every node). */
    private static List<ScanResult> networksByStrength(List<ScanResult> scan) {
        Map<String, ScanResult> best = new LinkedHashMap<>();
        for (ScanResult result : scan) {
            if (result.SSID == null || result.SSID.isEmpty()) continue;
            ScanResult kept = best.get(result.SSID);
            if (kept == null || result.level > kept.level) best.put(result.SSID, result);
        }
        List<ScanResult> list = new ArrayList<>(best.values());
        Collections.sort(list, (a, b) -> Integer.compare(b.level, a.level));
        return list;
    }

    private static boolean canScan(Activity activity) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M
                || activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        == PackageManager.PERMISSION_GRANTED;
    }

    private static List<ScanResult> scan(WifiManager wm) {
        List<ScanResult> results = null;
        try {
            wm.startScan();   // throttled by the firmware; the cached list is then what we show
            results = wm.getScanResults();
        } catch (SecurityException | RuntimeException e) {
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
            dialog.dismiss();
            join(activity, wm, ssid, input.getText().toString());
        });
        box.findViewById(R.id.wifiCancel).setOnClickListener(v -> dialog.dismiss());
        dialog.show();
        input.requestFocus();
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
        WifiConfiguration config = new WifiConfiguration();
        config.SSID = "\"" + ssid + "\"";
        if (password == null || password.isEmpty()) {
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        } else {
            config.preSharedKey = "\"" + password + "\"";
            config.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.WPA_PSK);
            config.allowedAuthAlgorithms.set(WifiConfiguration.AuthAlgorithm.OPEN);
        }
        try {
            int id = wm.addNetwork(config);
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
        } catch (SecurityException | RuntimeException e) {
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
        } catch (SecurityException | RuntimeException e) {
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

    private static void addHeader(Activity activity, LinearLayout rows, String title, String subtitle) {
        View row = activity.getLayoutInflater().inflate(R.layout.item_input, rows, false);
        ((ImageView) row.findViewById(R.id.icon)).setImageResource(R.drawable.ic_wifi);
        ((TextView) row.findViewById(R.id.title)).setText(title);
        row.findViewById(R.id.dot).setVisibility(View.GONE);
        TextView status = row.findViewById(R.id.status);
        if (subtitle.isEmpty()) status.setVisibility(View.GONE);
        else status.setText(subtitle);
        row.setFocusable(false);
        row.setClickable(false);
        rows.addView(row);
    }

    private static void addRow(Activity activity, LinearLayout rows, int icon, String title, String status,
                               Runnable action) {
        View row = activity.getLayoutInflater().inflate(R.layout.item_input, rows, false);
        ((ImageView) row.findViewById(R.id.icon)).setImageResource(icon);
        ((TextView) row.findViewById(R.id.title)).setText(title);
        row.findViewById(R.id.dot).setVisibility(View.GONE);
        TextView hint = row.findViewById(R.id.status);
        if (status == null) hint.setVisibility(View.GONE);
        else hint.setText(status);
        row.setOnClickListener(v -> action.run());
        rows.addView(row);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
