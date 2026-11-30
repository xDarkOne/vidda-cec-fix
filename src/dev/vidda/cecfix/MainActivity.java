package dev.vidda.cecfix;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private TextView statusView;
    private TextView logView;
    private Button btnToggleEnabled;
    private Button btnToggleColdBoot;

    private final BroadcastReceiver logReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUi();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        Intent svc = new Intent(this, CecFixService.class);
        svc.setAction(CecFixService.ACTION_START);
        startForegroundService(svc);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#121418"));
        root.setPadding(48, 36, 48, 36);

        TextView title = new TextView(this);
        title.setText("Vidda C2 Ultra — HDMI CEC / ARC Auto-Fix v" + CecFixService.VERSION);
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setTypeface(null, Typeface.BOLD);
        root.addView(title);

        statusView = new TextView(this);
        statusView.setTextColor(Color.parseColor("#9AD1FF"));
        statusView.setTextSize(16);
        statusView.setPadding(0, 12, 0, 20);
        root.addView(statusView);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_VERTICAL);

        Button btnFixNow = makeButton("Reset HDMI CEC Now");
        btnFixNow.setOnClickListener(v -> sendServiceAction(CecFixService.ACTION_FIX_NOW));
        btnRow.addView(btnFixNow);

        Button btnCycleSb = makeButton("Restart Soundbar");
        btnCycleSb.setOnClickListener(v -> sendServiceAction(CecFixService.ACTION_CYCLE_SOUNDBAR));
        btnRow.addView(btnCycleSb);

        btnToggleEnabled = makeButton("Auto-Fix: ON");
        btnToggleEnabled.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(CecFixService.PREFS_NAME, MODE_PRIVATE);
            boolean next = !p.getBoolean(CecFixService.KEY_ENABLED, true);
            Intent i = new Intent(this, CecFixService.class);
            i.setAction(CecFixService.ACTION_CONFIG);
            i.putExtra(CecFixService.KEY_ENABLED, next);
            startForegroundService(i);
            refreshUi();
        });
        btnRow.addView(btnToggleEnabled);

        btnToggleColdBoot = makeButton("Cold Boot Cycle: ON");
        btnToggleColdBoot.setOnClickListener(v -> {
            SharedPreferences p = getSharedPreferences(CecFixService.PREFS_NAME, MODE_PRIVATE);
            boolean next = !p.getBoolean(CecFixService.KEY_COLD_BOOT_CYCLE, true);
            Intent i = new Intent(this, CecFixService.class);
            i.setAction(CecFixService.ACTION_CONFIG);
            i.putExtra(CecFixService.KEY_COLD_BOOT_CYCLE, next);
            startForegroundService(i);
            refreshUi();
        });
        btnRow.addView(btnToggleColdBoot);

        Button btnRefresh = makeButton("Check Status");
        btnRefresh.setOnClickListener(v -> sendServiceAction(CecFixService.ACTION_STATUS));
        btnRow.addView(btnRefresh);

        root.addView(btnRow);

        ScrollView scroll = new ScrollView(this);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        sp.topMargin = 20;
        scroll.setLayoutParams(sp);

        logView = new TextView(this);
        logView.setTextColor(Color.parseColor("#D8DEE9"));
        logView.setTextSize(13);
        logView.setTypeface(Typeface.MONOSPACE);
        scroll.addView(logView);
        root.addView(scroll);

        setContentView(root);
        btnFixNow.requestFocus();

        sendServiceAction(CecFixService.ACTION_STATUS);
        refreshUi();
    }

    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = 16;
        b.setLayoutParams(lp);
        return b;
    }

    private void sendServiceAction(String action) {
        Intent i = new Intent(this, CecFixService.class);
        i.setAction(action);
        startForegroundService(i);
    }

    @Override
    protected void onResume() {
        super.onResume();
        registerReceiver(logReceiver, new IntentFilter(CecFixService.ACTION_LOG_UPDATED));
        refreshUi();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            unregisterReceiver(logReceiver);
        } catch (Throwable ignored) {
        }
    }

    private void refreshUi() {
        SharedPreferences p = getSharedPreferences(CecFixService.PREFS_NAME, MODE_PRIVATE);
        boolean enabled = p.getBoolean(CecFixService.KEY_ENABLED, true);
        boolean coldBootCycle = p.getBoolean(CecFixService.KEY_COLD_BOOT_CYCLE, true);
        boolean wakeNudge = p.getBoolean(CecFixService.KEY_WAKE_NUDGE, true);
        int preDelay = p.getInt(CecFixService.KEY_PRE_DELAY_MS, CecFixService.DEFAULT_PRE_DELAY_MS);
        int offMs = p.getInt(CecFixService.KEY_TOGGLE_OFF_MS, CecFixService.DEFAULT_TOGGLE_OFF_MS);

        btnToggleEnabled.setText("Auto-Fix: " + (enabled ? "ON" : "OFF"));
        btnToggleColdBoot.setText("Cold Boot Cycle: " + (coldBootCycle ? "ON" : "OFF"));
        statusView.setText("Auto-Fix: " + (enabled ? "ON" : "OFF")
                + "  |  Cold-Boot: " + (coldBootCycle ? "ON" : "OFF")
                + "  |  STR Wake Nudge: " + (wakeNudge ? "ON" : "OFF")
                + "  |  MI_CEC JNI: " + (MikCecNative.isAvailable() ? "OK" : "N/A")
                + "  |  Pre: " + preDelay + "ms, OFF: " + offMs + "ms");

        File f = CecFixService.getLogFile(this);
        if (!f.exists()) {
            logView.setText("(No logs yet)");
            return;
        }
        try {
            List<String> lines = new ArrayList<>();
            BufferedReader br = new BufferedReader(new FileReader(f));
            String l;
            while ((l = br.readLine()) != null) {
                lines.add(l);
            }
            br.close();
            StringBuilder sb = new StringBuilder();
            for (int i = lines.size() - 1; i >= Math.max(0, lines.size() - 40); i--) {
                sb.append(lines.get(i)).append('\n');
            }
            logView.setText(sb.toString());
        } catch (Throwable t) {
            logView.setText("Log read error: " + t);
        }
    }
}
