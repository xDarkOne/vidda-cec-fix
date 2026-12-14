package dev.vidda.cecfix;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class HisenseTvBridge {
    private static final String TV_SERVICE_PKG = "com.jamdeo.tv.service";
    private static final String SYSTEM_SERVICE_CLS = "com.jamdeo.tv.service.SystemService";
    private static final String SYSTEM_DESCRIPTOR = "com.jamdeo.tv.service.ISystemRemoteService";
    private static final int TRANSACTION_INVOKE_TV_METHOD = 64; // 0x40 from com.jamdeo.flow.jar

    public static final int CEC_INDEX_MASTER = 1;

    private final Context appContext;
    private volatile IBinder systemBinder;
    private volatile CountDownLatch bindLatch;
    private boolean bound = false;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {
            systemBinder = service;
            CountDownLatch latch = bindLatch;
            if (latch != null) {
                latch.countDown();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            systemBinder = null;
        }
    };

    public HisenseTvBridge(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public synchronized boolean ensureConnected(long timeoutMs) {
        IBinder b = systemBinder;
        if (b != null && b.isBinderAlive()) {
            return true;
        }
        unbind();
        bindLatch = new CountDownLatch(1);
        Intent intent = new Intent();
        intent.setComponent(new ComponentName(TV_SERVICE_PKG, SYSTEM_SERVICE_CLS));
        try {
            bound = appContext.bindService(intent, conn, Context.BIND_AUTO_CREATE);
            if (!bound) {
                return false;
            }
            return bindLatch.await(timeoutMs, TimeUnit.MILLISECONDS) && systemBinder != null;
        } catch (Throwable t) {
            return false;
        }
    }

    public synchronized void unbind() {
        if (bound) {
            try {
                appContext.unbindService(conn);
            } catch (Throwable ignored) {
            }
            bound = false;
        }
        systemBinder = null;
    }

    public String invokeTvMethod(String key, String jsonValue) throws Exception {
        if (!ensureConnected(5000)) {
            throw new IllegalStateException("Failed to bind to " + TV_SERVICE_PKG + "/" + SYSTEM_SERVICE_CLS);
        }
        IBinder remote = systemBinder;
        if (remote == null) {
            throw new IllegalStateException("SystemService binder is null");
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(SYSTEM_DESCRIPTOR);
            data.writeString(key);
            data.writeString(jsonValue != null ? jsonValue : "");
            boolean ok = remote.transact(TRANSACTION_INVOKE_TV_METHOD, data, reply, 0);
            if (!ok) {
                throw new IllegalStateException("Binder transact returned false");
            }
            reply.readException();
            return reply.readString();
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    public String getCecEnableInfoRaw() throws Exception {
        return invokeTvMethod("hsTVgetCecEnableInfo", "");
    }

    public int getCecEnableBitmask() throws Exception {
        String raw = getCecEnableInfoRaw();
        if (raw == null || raw.isEmpty()) {
            return -1;
        }
        JSONObject obj = new JSONObject(raw);
        if (obj.optInt("ret", -1) != 0) {
            return -1;
        }
        return obj.optInt("data", -1);
    }

    public String setCecEnableInfo(int cecIndex, int cecInfo) throws Exception {
        JSONObject obj = new JSONObject();
        obj.put("cecindex", cecIndex);
        obj.put("cecinfo", cecInfo);
        return invokeTvMethod("hsTVsetCecEnableInfo", obj.toString());
    }

    private volatile Object jamdeoAudioManager;

    public synchronized Object getJamdeoAudioManager() throws Exception {
        if (jamdeoAudioManager == null) {
            Class<?> tvMgrCls = Class.forName("com.jamdeo.tv.TvManager");
            Object tvMgr = tvMgrCls.getMethod("getInstance").invoke(null);
            jamdeoAudioManager = tvMgrCls.getMethod("getAudioManager", Context.class).invoke(tvMgr, appContext);
            // Wait briefly for AudioManager internal service binding
            Method isConn = jamdeoAudioManager.getClass().getMethod("isConnected");
            for (int i = 0; i < 30; i++) {
                if (Boolean.TRUE.equals(isConn.invoke(jamdeoAudioManager))) break;
                Thread.sleep(100);
            }
        }
        return jamdeoAudioManager;
    }

    public String dumpAudioStatus() {
        try {
            Object am = getJamdeoAudioManager();
            Class<?> c = am.getClass();
            Object connected = c.getMethod("isConnected").invoke(am);
            Object outDev = c.getMethod("getAudioOutputDevice").invoke(am);
            Object arcStatus = c.getMethod("getHdmiARCStatus").invoke(am);
            Object arcEnable = c.getMethod("getHdmiArcEnable").invoke(am);
            Object spdifMode = c.getMethod("getSpdifOutMode").invoke(am);
            Object mute = c.getMethod("getMuteFlag").invoke(am);
            Object vol = c.getMethod("getVolume").invoke(am);
            Object atmos = c.getMethod("getDolbyAtmosEnable").invoke(am);
            return "connected=" + connected
                    + " outDev=" + outDev
                    + " arcStatus=" + arcStatus
                    + " arcEnable=" + arcEnable
                    + " spdifMode=" + spdifMode
                    + " mute=" + mute
                    + " vol=" + vol
                    + " atmos=" + atmos;
        } catch (Throwable t) {
            return "audioStatusErr=" + t;
        }
    }

    public Object callAudioInt(String method, int arg) throws Exception {
        Object am = getJamdeoAudioManager();
        return am.getClass().getMethod(method, int.class).invoke(am, arg);
    }

    public Object callAudioBool(String method, boolean arg) throws Exception {
        Object am = getJamdeoAudioManager();
        return am.getClass().getMethod(method, boolean.class).invoke(am, arg);
    }

    /**
     * Returns Hisense AudioManager output device id (2 = HDMI ARC on MT9653), or -1 on error.
     */
    public int getAudioOutputDevice() {
        try {
            Object am = getJamdeoAudioManager();
            Object outDev = am.getClass().getMethod("getAudioOutputDevice").invoke(am);
            if (outDev instanceof Number) {
                return ((Number) outDev).intValue();
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /**
     * Returns Hisense SPDIF/ARC output mode (0=Auto, 1=PCM, 2=Off, 4=PassThrough), or -1 on error.
     */
    public int getSpdifOutMode() {
        try {
            Object am = getJamdeoAudioManager();
            Object mode = am.getClass().getMethod("getSpdifOutMode").invoke(am);
            if (mode instanceof Number) {
                return ((Number) mode).intValue();
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /**
     * Re-applies Hisense SPDIF/ARC output mode so hstvos re-reads ARC Short Audio Descriptors
     * (Dolby Digital / DTS) into EDID after a CEC OFF->ON reset.
     */
    public boolean setSpdifOutMode(int mode) {
        try {
            Object res = callAudioInt("setSpdifOutMode", mode);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static long readMiCecIrqCount() {
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader("/proc/interrupts"));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.contains("MI_CEC")) {
                    String[] parts = line.trim().split("\\s+");
                    long sum = 0;
                    for (int i = 1; i < parts.length; i++) {
                        try {
                            sum += Long.parseLong(parts[i]);
                        } catch (NumberFormatException e) {
                            break;
                        }
                    }
                    return sum;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
        return -1;
    }
}
