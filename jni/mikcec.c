/*
 * Minimal freestanding ARM64 JNI bridge to MediaTek /dev/mik!cec.
 *
 * Uses raw Linux aarch64 syscalls (openat, ioctl, close) so it compiles cleanly
 * with standard clang + lld without requiring the Android NDK.
 *
 * MediaTek MI3 ioctl ABI (reverse-engineered from /vendor/lib64/libmi3.so):
 *   - All ioctls wrap the user buffer pointer inside a 16-byte envelope:
 *       struct mi_wrap { uint16_t size; uint16_t pad1; uint32_t pad2; uint64_t ptr; };
 *   - MI_CEC_GetHandle:     cmd = 0xc0042708, payload = uint32_t handle
 *   - MI_CEC_SendTxPolling: cmd = 0xc00c2705, payload = { handle, dst_la, out_status }
 *   - MI_CEC_SendTxMsg:     cmd = 0xc0242704, payload = { handle, src_la, dst_la, opcode,
 *                                                         operands[14], op_len, pad, out_status }
 */

typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned int u32;
typedef unsigned long u64;
typedef long i64;
typedef int jint;

#define SYS_ioctl   29
#define SYS_openat  56
#define SYS_close   57

#define AT_FDCWD   (-100)
#define O_RDWR     2

#define IOCTL_MI_CEC_GET_HANDLE      0xc0042708U
#define IOCTL_MI_CEC_SEND_TX_MSG     0xc0242704U
#define IOCTL_MI_CEC_SEND_TX_POLLING 0xc00c2705U

struct mi_wrap {
    u16 size;
    u16 pad1;
    u32 pad2;
    u64 ptr;
};

struct mi_cec_poll {
    u32 handle;
    u32 dst_la;
    u32 status;
};

struct mi_cec_tx {
    u32 handle;
    u32 src_la;
    u32 dst_la;
    u32 opcode;
    u8 operands[14];
    u8 operand_len;
    u8 pad;
    u32 status;
};

static inline i64 sc3(i64 num, i64 a0, i64 a1, i64 a2) {
    register i64 x8 __asm__("x8") = num;
    register i64 x0 __asm__("x0") = a0;
    register i64 x1 __asm__("x1") = a1;
    register i64 x2 __asm__("x2") = a2;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x8) : "memory");
    return x0;
}

static inline i64 sc4(i64 num, i64 a0, i64 a1, i64 a2, i64 a3) {
    register i64 x8 __asm__("x8") = num;
    register i64 x0 __asm__("x0") = a0;
    register i64 x1 __asm__("x1") = a1;
    register i64 x2 __asm__("x2") = a2;
    register i64 x3 __asm__("x3") = a3;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x3), "r"(x8) : "memory");
    return x0;
}

static i64 mi_ioctl(i64 fd, u32 cmd, void *arg) {
    struct mi_wrap w;
    w.size = (u16)((cmd >> 16) & 0x3fffU);
    w.pad1 = 0;
    w.pad2 = 0;
    w.ptr = (u64)arg;
    return sc3(SYS_ioctl, fd, (i64)cmd, (i64)&w);
}

static i64 open_cec_and_get_handle(u32 *out_handle) {
    i64 fd = sc4(SYS_openat, AT_FDCWD, (i64)"/dev/mik!cec", O_RDWR, 0);
    if (fd < 0) {
        return fd;
    }
    u32 handle = 0;
    i64 r = mi_ioctl(fd, IOCTL_MI_CEC_GET_HANDLE, &handle);
    if (r < 0) {
        sc3(SYS_close, fd, 0, 0);
        return r;
    }
    *out_handle = handle;
    return fd;
}

/*
 * JNI: dev.vidda.cecfix.MikCecNative.nativePoll(int dstLa)
 * Returns non-negative MI_CEC TX status on success (0x02/0x80 = ACK, 0x04 = NACK),
 * or negative errno on failure.
 */
__attribute__((visibility("default")))
jint Java_dev_vidda_cecfix_MikCecNative_nativePoll(void *env, void *cls, jint dstLa) {
    (void)env;
    (void)cls;
    u32 handle = 0;
    i64 fd = open_cec_and_get_handle(&handle);
    if (fd < 0) {
        return (jint)fd;
    }
    struct mi_cec_poll p;
    p.handle = handle;
    p.dst_la = (u32)(dstLa & 0x0f);
    p.status = 0;
    i64 r = mi_ioctl(fd, IOCTL_MI_CEC_SEND_TX_POLLING, &p);
    sc3(SYS_close, fd, 0, 0);
    if (r < 0) {
        return (jint)r;
    }
    return (jint)p.status;
}

/*
 * JNI: dev.vidda.cecfix.MikCecNative.nativeSendMsg(int dstLa, int opcode, int opLen, int op0, int op1, int op2)
 * Sends a raw HDMI-CEC frame from Initiator LA 0 (TV) to dstLa.
 * Returns non-negative MI_CEC TX status on success (0x80 = ACK), or negative errno on failure.
 */
__attribute__((visibility("default")))
jint Java_dev_vidda_cecfix_MikCecNative_nativeSendMsg(
        void *env, void *cls,
        jint dstLa, jint opcode, jint opLen, jint op0, jint op1, jint op2) {
    (void)env;
    (void)cls;
    if (opLen < 0 || opLen > 3) {
        return -22; /* -EINVAL */
    }
    u32 handle = 0;
    i64 fd = open_cec_and_get_handle(&handle);
    if (fd < 0) {
        return (jint)fd;
    }
    struct mi_cec_tx tx;
    u8 *raw = (u8 *)&tx;
    for (int i = 0; i < (int)sizeof(tx); i++) {
        raw[i] = 0;
    }
    tx.handle = handle;
    tx.src_la = 0;
    tx.dst_la = (u32)(dstLa & 0x0f);
    tx.opcode = (u32)(opcode & 0xff);
    tx.operand_len = (u8)opLen;
    if (opLen >= 1) tx.operands[0] = (u8)(op0 & 0xff);
    if (opLen >= 2) tx.operands[1] = (u8)(op1 & 0xff);
    if (opLen >= 3) tx.operands[2] = (u8)(op2 & 0xff);

    i64 r = mi_ioctl(fd, IOCTL_MI_CEC_SEND_TX_MSG, &tx);
    sc3(SYS_close, fd, 0, 0);
    if (r < 0) {
        return (jint)r;
    }
    return (jint)tx.status;
}
