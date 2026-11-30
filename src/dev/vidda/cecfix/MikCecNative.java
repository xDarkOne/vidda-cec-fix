package dev.vidda.cecfix;

public final class MikCecNative {
    public static final int LA_AUDIO_SYSTEM = 0x05;

    public static final int OP_STANDBY = 0x36;
    public static final int OP_USER_CONTROL_PRESSED = 0x44;
    public static final int OP_USER_CONTROL_RELEASED = 0x45;
    public static final int OP_SYSTEM_AUDIO_MODE_REQUEST = 0x70;
    public static final int OP_GIVE_DEVICE_POWER_STATUS = 0x8F;

    public static final int UI_POWER_OFF_FUNCTION = 0x6C;
    public static final int UI_POWER_ON_FUNCTION = 0x6D;

    // MediaTek MI_CEC TX status codes observed on MT9653:
    //   poll:    0x02 = ACK, 0x04 = NACK
    //   sendMsg: 0x80 = ACK (MI_CEC_TX_STATUS_SUCCESS), 0x02 = NACK/retry
    public static final int STATUS_ACK_POLL = 0x02;
    public static final int STATUS_ACK_TX = 0x80;

    private static final boolean LOADED;
    private static final String LOAD_ERROR;

    static {
        boolean ok = false;
        String err = null;
        try {
            System.loadLibrary("mikcec");
            ok = true;
        } catch (Throwable t) {
            err = t.toString();
        }
        LOADED = ok;
        LOAD_ERROR = err;
    }

    private MikCecNative() {
    }

    public static boolean isAvailable() {
        return LOADED;
    }

    public static String getLoadError() {
        return LOAD_ERROR;
    }

    public static int poll(int dstLa) {
        if (!LOADED) return -1;
        return nativePoll(dstLa);
    }

    public static boolean isDeviceAck(int status) {
        return status == STATUS_ACK_POLL || status == STATUS_ACK_TX;
    }

    public static int sendMsg(int dstLa, int opcode) {
        if (!LOADED) return -1;
        return nativeSendMsg(dstLa, opcode, 0, 0, 0, 0);
    }

    public static int sendMsg(int dstLa, int opcode, int op0) {
        if (!LOADED) return -1;
        return nativeSendMsg(dstLa, opcode, 1, op0, 0, 0);
    }

    public static int sendMsg(int dstLa, int opcode, int op0, int op1) {
        if (!LOADED) return -1;
        return nativeSendMsg(dstLa, opcode, 2, op0, op1, 0);
    }

    public static String formatStatus(int status) {
        if (status < 0) return "err(" + status + ")";
        return String.format("0x%02x", status);
    }

    private static native int nativePoll(int dstLa);

    private static native int nativeSendMsg(
            int dstLa, int opcode, int opLen, int op0, int op1, int op2);
}
