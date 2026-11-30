package dev.vidda.cecfix;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class CecFixService extends Service {
    public static final String VERSION = "2.2";

    public static final String ACTION_START = "dev.vidda.cecfix.ACTION_START";
    public static final String ACTION_STATUS = "dev.vidda.cecfix.ACTION_STATUS";
    public static final String ACTION_FIX_NOW = "dev.vidda.cecfix.ACTION_FIX_NOW";
    public static final String ACTION_CYCLE_SOUNDBAR = "dev.vidda.cecfix.ACTION_CYCLE_SOUNDBAR";
    public static final String ACTION_INVOKE = "dev.vidda.cecfix.ACTION_INVOKE";
    public static final String ACTION_AUDIO_CMD = "dev.vidda.cecfix.ACTION_AUDIO_CMD";
    public static final String ACTION_CONFIG = "dev.vidda.cecfix.ACTION_CONFIG";
    public static final String ACTION_LOG_UPDATED = "dev.vidda.cecfix.LOG_UPDATED";

    public static final String PREFS_NAME = "cecfix_prefs";
    public static final String KEY_ENABLED = "enabled";
    public static final String KEY_COLD_BOOT_CYCLE = "cold_boot_cycle";
    public static final String KEY_PRE_DELAY_MS = "pre_delay_ms";
    public static final String KEY_TOGGLE_OFF_MS = "toggle_off_ms";
    public static final String KEY_SOUNDBAR_STANDBY_MS = "soundbar_standby_ms";
    private static final String KEY_LAST_BOOT_ID = "last_boot_id";

    public static final int DEFAULT_PRE_DELAY_MS = 2000;
    public static final int DEFAULT_TOGGLE_OFF_MS = 4000;
    public static final int DEFAULT_SOUNDBAR_STANDBY_MS = 6000;

    private static final String CHANNEL_ID = "vidda_cec_fix_channel";
    private static final int NOTIF_ID = 1001;
    private static final int COOLDOWN_AFTER_FIX_MS = 12000;
    private static final int COLD_BOOT_MAX_UPTIME_SEC = 180;
    private static final int COLD_BOOT_SETTLE_MS = 3000;

    private HisenseTvBridge tvBridge;
    private ExecutorService worker;
    private Thread monitorThread;
    private volatile boolean running = false;
    private volatile boolean fixInProgress = false;

    @Override
    public void onCreate() {
        super.onCreate();
        tvBridge = new HisenseTvBridge(this);
        worker = Executors.newSingleThreadExecutor();
        startAsForeground();
        startStormMonitor();
        log("Service v" + VERSION + " created in :daemon (MI_CEC storm monitor active)");
    }

    private void startAsForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Vidda CEC Fix",
                    NotificationManager.IMPORTANCE_MIN
            );
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("Vidda CEC Fix")
                .setContentText("Monitoring MI_CEC for HDMI-ARC handshake errors")
                .setSmallIcon(android.R.drawable.ic_lock_silent_mode_off)
                .setOngoing(true)
                .build();
        startForeground(NOTIF_ID, notif);
    }

    private static String getSystemProperty(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object val = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
            return val != null ? val.toString() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static String readFirstLine(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line = br.readLine();
            return line != null ? line.trim() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private static String readBootId() {
        return readFirstLine("/proc/sys/kernel/random/boot_id");
    }

    private static long readUptimeSeconds() {
        String line = readFirstLine("/proc/uptime");
        if (line.isEmpty()) return -1;
        try {
            String first = line.split("\\s+")[0];
            return (long) Double.parseDouble(first);
        } catch (Throwable t) {
            return -1;
        }
    }

    private void maybeRunColdBootRecovery() {
        String bootId = readBootId();
        long uptimeSec = readUptimeSeconds();
        if (bootId.isEmpty()) {
            log("Cold boot check skipped: boot_id unavailable");
            return;
        }
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        String lastBootId = prefs.getString(KEY_LAST_BOOT_ID, "");
        if (bootId.equals(lastBootId)) {
            return;
        }
        // Record immediately so we never repeat cold-boot recovery on service restart
        prefs.edit().putString(KEY_LAST_BOOT_ID, bootId).commit();

        if (uptimeSec < 0 || uptimeSec >= COLD_BOOT_MAX_UPTIME_SEC) {
            log("New boot_id recorded (" + bootId.substring(0, Math.min(8, bootId.length()))
                    + ", uptime=" + uptimeSec + "s >= " + COLD_BOOT_MAX_UPTIME_SEC + "s) — not a fresh cold boot");
            return;
        }
        if (!prefs.getBoolean(KEY_ENABLED, true) || !prefs.getBoolean(KEY_COLD_BOOT_CYCLE, true)) {
            log("Cold boot detected (uptime=" + uptimeSec + "s) but cold-boot soundbar cycle is disabled");
            return;
        }
        if (!MikCecNative.isAvailable()) {
            log("Cold boot detected (uptime=" + uptimeSec + "s) but libmikcec unavailable: "
                    + MikCecNative.getLoadError());
            return;
        }

        log("COLD BOOT DETECTED (uptime=" + uptimeSec + "s, boot="
                + bootId.substring(0, Math.min(8, bootId.length()))
                + ") -> settling " + COLD_BOOT_SETTLE_MS + "ms before soundbar CEC cycle");
        try {
            Thread.sleep(COLD_BOOT_SETTLE_MS);
            int mask = -1;
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    mask = tvBridge.getCecEnableBitmask();
                    if (mask >= 0) break;
                } catch (Throwable t) {
                    log("Cold boot CEC mask read attempt " + attempt + " failed: " + t);
                }
                Thread.sleep(2000);
            }
            if (mask < 0 || (mask & HisenseTvBridge.CEC_INDEX_MASTER) == 0) {
                log("Cold boot recovery skipped: Master HDMI CEC OFF or unreadable (mask=" + mask + ")");
                return;
            }
            int pollStatus = MikCecNative.poll(MikCecNative.LA_AUDIO_SYSTEM);
            if (!MikCecNative.isDeviceAck(pollStatus)) {
                log("Cold boot recovery skipped: Audio System LA 5 not responding (poll="
                        + MikCecNative.formatStatus(pollStatus) + ")");
                return;
            }
            powerCycleSoundbar("cold_boot", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            log("Cold boot recovery error: " + t);
        }
    }

    private void startStormMonitor() {
        running = true;
        monitorThread = new Thread(() -> {
            // On cold boot, wait until Android & TVServices finish booting before touching CEC
            // (On STR wake-up, sys.boot_completed is already "1", so this adds zero delay.)
            while (running && !"1".equals(getSystemProperty("sys.boot_completed"))) {
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
            if (!running) return;
            maybeRunColdBootRecovery();
            if (!running) return;
            long prev = HisenseTvBridge.readMiCecIrqCount();
            log("Monitor started: initial miCecIrq=" + prev + " mikCec=" + MikCecNative.isAvailable());
            while (running) {
                try {
                    Thread.sleep(1000);
                    if (!running) break;
                    long now = HisenseTvBridge.readMiCecIrqCount();
                    if (prev < 0 || now < 0) {
                        prev = now;
                        continue;
                    }
                    long d1 = now - prev;
                    prev = now;
                    if (d1 < 0) {
                        continue;
                    }
                    if (fixInProgress) {
                        continue;
                    }
                    if (d1 >= 3) {
                        // Confirm sustained storm on next second to avoid single-burst false positives
                        Thread.sleep(1000);
                        if (!running) break;
                        long now2 = HisenseTvBridge.readMiCecIrqCount();
                        long d2 = now2 - prev;
                        prev = now2;
                        if (d2 >= 2 && !fixInProgress) {
                            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                            if (!prefs.getBoolean(KEY_ENABLED, true)) {
                                log("MI_CEC storm detected (d1=" + d1 + ", d2=" + d2 + ") but auto-fix is disabled");
                                Thread.sleep(5000);
                                prev = HisenseTvBridge.readMiCecIrqCount();
                                continue;
                            }
                            int preDelay = prefs.getInt(KEY_PRE_DELAY_MS, DEFAULT_PRE_DELAY_MS);
                            log("MI_CEC STORM DETECTED (d1=" + d1 + "/s, d2=" + d2 + "/s, irq=" + now2
                                    + ") -> resetting CEC in " + preDelay + "ms");
                            performCecFix("storm", preDelay);
                            Thread.sleep(COOLDOWN_AFTER_FIX_MS);
                            prev = HisenseTvBridge.readMiCecIrqCount();
                            log("Monitor resumed after cooldown: irq=" + prev);
                        }
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Throwable t) {
                    log("Monitor error: " + t);
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        }, "MiCecStormMonitor");
        monitorThread.start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            String action = intent.getAction();
            if (ACTION_STATUS.equals(action)) {
                worker.execute(this::runStatusCheck);
            } else if (ACTION_FIX_NOW.equals(action)) {
                worker.execute(() -> performCecFix("manual", 0));
            } else if (ACTION_CYCLE_SOUNDBAR.equals(action)) {
                worker.execute(() -> {
                    SharedPreferences p = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
                    boolean autoOn = p.getBoolean(KEY_ENABLED, true);
                    powerCycleSoundbar("manual", !autoOn);
                });
            } else if (ACTION_INVOKE.equals(action)) {
                final String key = intent.getStringExtra("key");
                final String json = intent.getStringExtra("json");
                worker.execute(() -> runGenericInvoke(key, json));
            } else if (ACTION_AUDIO_CMD.equals(action)) {
                final String method = intent.getStringExtra("method");
                final String type = intent.getStringExtra("type");
                final int intArg = intent.getIntExtra("intArg", 0);
                final boolean boolArg = intent.getBooleanExtra("boolArg", false);
                worker.execute(() -> runAudioCmd(method, type, intArg, boolArg));
            } else if (ACTION_CONFIG.equals(action)) {
                applyConfig(intent);
            }
        }
        return START_STICKY;
    }

    private void applyConfig(Intent intent) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit();
        if (intent.hasExtra(KEY_ENABLED)) {
            ed.putBoolean(KEY_ENABLED, intent.getBooleanExtra(KEY_ENABLED, true));
        }
        if (intent.hasExtra(KEY_COLD_BOOT_CYCLE)) {
            ed.putBoolean(KEY_COLD_BOOT_CYCLE, intent.getBooleanExtra(KEY_COLD_BOOT_CYCLE, true));
        }
        if (intent.hasExtra(KEY_PRE_DELAY_MS)) {
            ed.putInt(KEY_PRE_DELAY_MS, intent.getIntExtra(KEY_PRE_DELAY_MS, DEFAULT_PRE_DELAY_MS));
        }
        if (intent.hasExtra(KEY_TOGGLE_OFF_MS)) {
            ed.putInt(KEY_TOGGLE_OFF_MS, intent.getIntExtra(KEY_TOGGLE_OFF_MS, DEFAULT_TOGGLE_OFF_MS));
        }
        if (intent.hasExtra(KEY_SOUNDBAR_STANDBY_MS)) {
            ed.putInt(KEY_SOUNDBAR_STANDBY_MS, intent.getIntExtra(KEY_SOUNDBAR_STANDBY_MS, DEFAULT_SOUNDBAR_STANDBY_MS));
        }
        ed.apply();
        log("Config updated: enabled=" + prefs.getBoolean(KEY_ENABLED, true)
                + " coldBootCycle=" + prefs.getBoolean(KEY_COLD_BOOT_CYCLE, true)
                + " preDelayMs=" + prefs.getInt(KEY_PRE_DELAY_MS, DEFAULT_PRE_DELAY_MS)
                + " toggleOffMs=" + prefs.getInt(KEY_TOGGLE_OFF_MS, DEFAULT_TOGGLE_OFF_MS)
                + " standbyMs=" + prefs.getInt(KEY_SOUNDBAR_STANDBY_MS, DEFAULT_SOUNDBAR_STANDBY_MS));
    }

    private void runGenericInvoke(String key, String json) {
        try {
            String res = tvBridge.invokeTvMethod(key, json != null ? json : "");
            log("INVOKE " + key + "(" + (json != null ? json : "") + ") => " + res);
        } catch (Throwable t) {
            log("INVOKE ERROR " + key + ": " + t);
        }
    }

    private void runAudioCmd(String method, String type, int intArg, boolean boolArg) {
        try {
            Object res = "bool".equals(type)
                    ? tvBridge.callAudioBool(method, boolArg)
                    : tvBridge.callAudioInt(method, intArg);
            log("AUDIO_CMD " + method + " => " + res + " | now: " + tvBridge.dumpAudioStatus());
        } catch (Throwable t) {
            log("AUDIO_CMD ERROR " + method + ": " + t);
        }
    }

    private void runStatusCheck() {
        try {
            long irq1 = HisenseTvBridge.readMiCecIrqCount();
            String raw = tvBridge.getCecEnableInfoRaw();
            int mask = tvBridge.getCecEnableBitmask();
            String audioSt = tvBridge.dumpAudioStatus();
            Thread.sleep(1500);
            long irq2 = HisenseTvBridge.readMiCecIrqCount();
            long delta = (irq1 >= 0 && irq2 >= 0) ? (irq2 - irq1) : -1;
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            String cecPollStr = MikCecNative.isAvailable()
                    ? MikCecNative.formatStatus(MikCecNative.poll(MikCecNative.LA_AUDIO_SYSTEM))
                    : "unavail";
            log("STATUS: cecRaw=" + raw
                    + " masterOn=" + ((mask > 0) && ((mask & 1) != 0))
                    + " miCecIrq=" + irq2 + " (delta1.5s=" + delta + ")"
                    + " la5Poll=" + cecPollStr
                    + " audio=[" + audioSt + "]"
                    + " enabled=" + prefs.getBoolean(KEY_ENABLED, true)
                    + " coldBootCycle=" + prefs.getBoolean(KEY_COLD_BOOT_CYCLE, true)
                    + " preDelayMs=" + prefs.getInt(KEY_PRE_DELAY_MS, DEFAULT_PRE_DELAY_MS)
                    + " offMs=" + prefs.getInt(KEY_TOGGLE_OFF_MS, DEFAULT_TOGGLE_OFF_MS));
        } catch (Throwable t) {
            log("STATUS ERROR: " + t);
        }
    }

    private synchronized void powerCycleSoundbar(String reason, boolean forceCecResetAfter) {
        if (!MikCecNative.isAvailable()) {
            log("SOUNDBAR_CYCLE[" + reason + "]: libmikcec unavailable: " + MikCecNative.getLoadError());
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        PowerManager.WakeLock wl = null;
        if (pm != null) {
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vidda:cecfix_cycle");
            wl.acquire(35000L);
        }
        fixInProgress = true;
        try {
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            int standbyMs = prefs.getInt(KEY_SOUNDBAR_STANDBY_MS, DEFAULT_SOUNDBAR_STANDBY_MS);

            int stStandby = MikCecNative.sendMsg(MikCecNative.LA_AUDIO_SYSTEM, MikCecNative.OP_STANDBY);
            log("SOUNDBAR_CYCLE[" + reason + "]: CEC Standby(0x36) -> "
                    + MikCecNative.formatStatus(stStandby) + ", sleeping " + standbyMs + "ms");
            Thread.sleep(standbyMs);

            int stSam = MikCecNative.sendMsg(
                    MikCecNative.LA_AUDIO_SYSTEM, MikCecNative.OP_SYSTEM_AUDIO_MODE_REQUEST, 0x00, 0x00);
            Thread.sleep(200);
            int stPwrOn = MikCecNative.sendMsg(
                    MikCecNative.LA_AUDIO_SYSTEM, MikCecNative.OP_USER_CONTROL_PRESSED, MikCecNative.UI_POWER_ON_FUNCTION);
            Thread.sleep(100);
            int stRel = MikCecNative.sendMsg(
                    MikCecNative.LA_AUDIO_SYSTEM, MikCecNative.OP_USER_CONTROL_RELEASED);
            log("SOUNDBAR_CYCLE[" + reason + "]: CEC Wake sent (sam="
                    + MikCecNative.formatStatus(stSam)
                    + ", pwrOn=" + MikCecNative.formatStatus(stPwrOn)
                    + ", rel=" + MikCecNative.formatStatus(stRel)
                    + ") -> waiting for ARC handshake");
        } catch (Throwable t) {
            log("SOUNDBAR_CYCLE[" + reason + "] ERROR: " + t);
        } finally {
            fixInProgress = false;
            if (wl != null && wl.isHeld()) {
                try {
                    wl.release();
                } catch (Throwable ignored) {
                }
            }
        }
        if (forceCecResetAfter) {
            performCecFix(reason + "_after_cycle", 3000);
        }
    }

    private synchronized void performCecFix(String reason, int delayMs) {
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        PowerManager.WakeLock wl = null;
        if (pm != null) {
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vidda:cecfix");
            wl.acquire(30000L);
        }
        fixInProgress = true;
        try {
            if (delayMs > 0) {
                Thread.sleep(delayMs);
            }
            SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
            int toggleOffMs = prefs.getInt(KEY_TOGGLE_OFF_MS, DEFAULT_TOGGLE_OFF_MS);

            int mask = tvBridge.getCecEnableBitmask();
            if (mask < 0) {
                log("FIX[" + reason + "]: failed to read CEC mask, aborting");
                return;
            }
            if ((mask & HisenseTvBridge.CEC_INDEX_MASTER) == 0) {
                log("FIX[" + reason + "]: Master HDMI CEC is OFF (mask=" + mask + "), skipping");
                return;
            }

            log("FIX[" + reason + "]: resetting HDMI CEC (mask=" + mask + ") -> OFF");
            String offRes = tvBridge.setCecEnableInfo(HisenseTvBridge.CEC_INDEX_MASTER, 0);
            log("FIX[" + reason + "]: CEC OFF result=" + offRes + ", sleeping " + toggleOffMs + "ms");

            Thread.sleep(toggleOffMs);

            String onRes = tvBridge.setCecEnableInfo(HisenseTvBridge.CEC_INDEX_MASTER, 1);
            log("FIX[" + reason + "]: CEC ON result=" + onRes);

            Thread.sleep(2000);
            long irqAfter1 = HisenseTvBridge.readMiCecIrqCount();
            Thread.sleep(1500);
            long irqAfter2 = HisenseTvBridge.readMiCecIrqCount();
            long deltaAfter = (irqAfter1 >= 0 && irqAfter2 >= 0) ? (irqAfter2 - irqAfter1) : -1;
            String afterRaw = tvBridge.getCecEnableInfoRaw();
            log("FIX[" + reason + "]: DONE! cecAfter=" + afterRaw + " irqDeltaAfter=" + deltaAfter);
        } catch (Throwable t) {
            log("FIX[" + reason + "] ERROR: " + t);
        } finally {
            fixInProgress = false;
            if (wl != null && wl.isHeld()) {
                try {
                    wl.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static File getLogFile(Context context) {
        File dir = context.getExternalFilesDir(null);
        if (dir == null) {
            dir = context.getFilesDir();
        }
        return new File(dir, "status.log");
    }

    public synchronized void log(String msg) {
        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(new Date());
        String line = ts + " | " + msg;
        File f = getLogFile(this);
        try {
            List<String> lines = new ArrayList<>();
            if (f.exists()) {
                BufferedReader br = new BufferedReader(new FileReader(f));
                String l;
                while ((l = br.readLine()) != null) {
                    lines.add(l);
                }
                br.close();
            }
            lines.add(line);
            int start = Math.max(0, lines.size() - 200);
            FileWriter fw = new FileWriter(f, false);
            for (int i = start; i < lines.size(); i++) {
                fw.write(lines.get(i));
                fw.write('\n');
            }
            fw.close();
        } catch (Throwable ignored) {
        }
        Intent upd = new Intent(ACTION_LOG_UPDATED);
        upd.setPackage(getPackageName());
        sendBroadcast(upd);
    }

    @Override
    public void onDestroy() {
        running = false;
        if (monitorThread != null) {
            monitorThread.interrupt();
        }
        if (tvBridge != null) {
            tvBridge.unbind();
        }
        if (worker != null) {
            worker.shutdownNow();
        }
        super.onDestroy();
    }

    @Override
    protected void dump(FileDescriptor fd, PrintWriter writer, String[] args) {
        SharedPreferences prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE);
        writer.println("ViddaCecFix Service v" + VERSION + " Dump (process :daemon):");
        writer.println("  enabled=" + prefs.getBoolean(KEY_ENABLED, true)
                + " coldBootCycle=" + prefs.getBoolean(KEY_COLD_BOOT_CYCLE, true)
                + " mikCecAvail=" + MikCecNative.isAvailable()
                + " preDelayMs=" + prefs.getInt(KEY_PRE_DELAY_MS, DEFAULT_PRE_DELAY_MS)
                + " toggleOffMs=" + prefs.getInt(KEY_TOGGLE_OFF_MS, DEFAULT_TOGGLE_OFF_MS)
                + " standbyMs=" + prefs.getInt(KEY_SOUNDBAR_STANDBY_MS, DEFAULT_SOUNDBAR_STANDBY_MS)
                + " monitorAlive=" + (monitorThread != null && monitorThread.isAlive()));
        writer.println("--- LOG ---");
        File f = getLogFile(this);
        if (!f.exists()) {
            writer.println("(empty)");
            return;
        }
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            String l;
            while ((l = br.readLine()) != null) {
                writer.println(l);
            }
        } catch (Throwable t) {
            writer.println("read error: " + t);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
