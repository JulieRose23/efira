/* Commands to the modem itself, as DIAG packets: through the DCI client, or on phones without one through the
 * helper's memory-device session (diag_md.h) or straight over QRTR (diag_qrtr.h). Operating mode, LTE channel lock,
 * restart, log license, and the send-and-wait that the file system commands (diag_efs.h) use too. Part of
 * efira-diagd.c. */
#ifndef DIAG_MODEM_H
#define DIAG_MODEM_H

/* ── A command packet and its answer ─────────────────────────────────────────────────────────────────────────
 * A failed command answers {"ok":false,"error":...,"errno":N}. */
typedef int (*dci_send_t)(int, unsigned char *, int, unsigned char *, int, void (*)(unsigned char *, int, void *), void *);
static dci_send_t dci_send;
static pthread_mutex_t efs_mx = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t efs_cv = PTHREAD_COND_INITIALIZER;
static unsigned char efs_buf[8192];      /* libdiag fills it before the callback */
static unsigned char efs_rsp[8192];
static int efs_got;
static uintptr_t efs_sent, efs_awaited;    /* last command's number; the awaited one's (0: none) */
static int efs_said = DCI_NO_ERROR;      /* libdiag's answer to sending the last command over DCI (1007: the driver
                                          * had no peripheral registered for it, efira-diagd.c modem_probe) */

static void on_efs_rsp(unsigned char *p, int len, void *data) {
    pthread_mutex_lock(&efs_mx);
    /* A late answer to a command already given up must not count as the next one's. */
    if (efs_awaited && efs_awaited == (uintptr_t)data && efs_got < 0) {
        if (len > (int)sizeof efs_rsp) len = (int)sizeof efs_rsp;
        if (len > 0) memcpy(efs_rsp, p, (size_t)len);
        efs_got = len < 0 ? 0 : len;
        pthread_cond_signal(&efs_cv);
    }
    pthread_mutex_unlock(&efs_mx);
}

/* Sends one command packet; the answer goes into efs_rsp. Returns its length, -1 when none came. Without a DCI client
 * it goes through the memory-device session (diag_md.h) or straight over QRTR. */
static int efs_cmd(const unsigned char *req, int n) {
    if (qrtr.on) return qrtr_cmd(req, n, efs_rsp, (int)sizeof efs_rsp);
    if (md_only) {
        /* While the session is not ours (another app holds it, or it is not up yet), go straight over QRTR. A
         * command the session left unanswered is not sent twice. */
        int got = md_cmd(req, n, efs_rsp, (int)sizeof efs_rsp);
        return got >= 0 || md_session_on() ? got : qrtr_cmd(req, n, efs_rsp, (int)sizeof efs_rsp);
    }
    if (!dci_send) return -1;
    int c = commanded()->client;
    pthread_mutex_lock(&efs_mx);
    if (++efs_sent == 0) ++efs_sent;
    uintptr_t mine = efs_awaited = efs_sent;
    efs_got = -1;
    pthread_mutex_unlock(&efs_mx);
    int sent = dci_send(c, (unsigned char *)req, n, efs_buf, (int)sizeof efs_buf, on_efs_rsp, (void *)mine);
    efs_said = sent;
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    until.tv_sec += 2;
    pthread_mutex_lock(&efs_mx);
    while (sent == DCI_NO_ERROR && efs_got < 0) if (pthread_cond_timedwait(&efs_cv, &efs_mx, &until) != 0) break;
    int got = sent == DCI_NO_ERROR ? efs_got : -1;
    efs_awaited = 0;
    pthread_mutex_unlock(&efs_mx);
    return got;
}

static int32_t efs_i32(int at) { int32_t v; memcpy(&v, efs_rsp + at, 4); return v; }

/* Sequence number for EFS2 commands that carry one (PUT, GET, SYNC, SYNC_STATUS): the modem caches the last reply for
 * a repeated packet with the same sequence number, so polling with a fixed one returns a stale status. */
static uint16_t efs_seq;
static uint16_t efs_next_seq(void) {
    if (!efs_seq) efs_seq = (uint16_t)getpid();
    if (!++efs_seq) ++efs_seq;
    return efs_seq;
}

/* The request's "path", unescaped; 0 when absent. */
static int efs_path(const char *in, char *out, size_t cap) {
    const char *p = strstr(in, "\"path\":");
    if (!p) return 0;
    p += 7;
    while (*p == ' ') p++;
    if (*p++ != '"') return 0;
    size_t n = 0;
    while (*p && *p != '"' && n + 1 < cap) {
        if (*p == '\\' && p[1]) p++;
        out[n++] = *p++;
    }
    out[n] = 0;
    return *p == '"' && n > 0 && out[0] == '/';
}

static int efs_fail(int fd, const char *what, int err) {
    char msg[160];
    int n = snprintf(msg, sizeof msg, "{\"ok\":false,\"error\":\"%s\",\"errno\":%d}\n", what, err);
    return write_all(fd, msg, (size_t)n);
}

/* ── Log license: only whether the modem holds one ─────
 * Some newer modems encrypt part of their logs until they hold a license. Subsystem 0x87, command 0x0177: a feature
 * number (0x0C1C), 32 zero bytes, room for the license number (0x20); the answer: status (0: licensed), the number,
 * its length. Nothing is written, and the number is not passed on.
 *   {"cmd":"diag_license"}  -> {"ok":true,"status":N}   (a modem without the command does not answer: ok is false) */
static int write_diag_license(int fd, const char *in) {
    (void)in;
    uint8_t request[44] = { 0x80, 0x87, 0x77, 0x01, 0x1C, 0x0C, [40] = 0x20 };
    int n = efs_cmd(request, sizeof request);
    if (n < 48 || memcmp(efs_rsp, request, 4) != 0) return efs_fail(fd, "the modem did not answer", 0);
    char msg[64];
    int len = snprintf(msg, sizeof msg, "{\"ok\":true,\"status\":%d}\n", efs_i32(4));
    memset(efs_rsp + 8, 0, 40);
    return write_all(fd, msg, (size_t)len);
}

/* ── Applying NV items on the fly (traced on an X52) ──────────────────────────────────────────────────────
 * Modem to low power (DIAG 0x29 mode 5), a 1 s pause, live switches over QMI NAS (the QMI helper's nas_switch), items
 * written, then EFS sync and two DIAG subsystem 0x55 commands (cmd 0x0A with 6 and 4, undocumented), modem online
 * again (mode 4). The switches take effect at once (LTE CA off/on seen under load); items alone are read at modem
 * start.
 *   {"cmd":"modem_mode","mode":"lpm"|"online"} -> {"ok":true}
 * (the sync and the two commands are "efs_commit", in diag_efs.h) */
static int write_modem_mode(int fd, const char *in) {
    int mode = strstr(in, "\"lpm\"") ? 5 : strstr(in, "\"online\"") ? 4 : -1;
    if (mode < 0) return efs_fail(fd, "unknown mode", 0);
    unsigned char q[3] = { 0x29, (unsigned char)mode, 0 };
    int n = efs_cmd(q, 3);
    if (n < 3 || efs_rsp[0] != 0x29 || efs_rsp[1] != mode) return efs_fail(fd, "mode refused", n);
    return write_all(fd, "{\"ok\":true}\n", 12);
}

/* ── LTE lock to whole channels (no PCI) ─────────────────────────────────────────────────────────────────
 * DIAG subsystem 0x55 (LTE), command 0x07 with two EARFCNs (2650 = none; both 2650 release the lock), each u16 on
 * older firmware or u32 on newer (told apart by LTE version command 0x18). Answer byte 4 is 1 when the modem accepted
 * it. QMI has no such lock: its cell lock always names a PCI.
 *   {"cmd":"lte_lock","probe":1}                         -> {"ok":true,"v0":"<hex>","v2":"<hex>"}  (0x18 answers)
 *   {"cmd":"lte_lock","earfcn1":1300,"earfcn2":2650,"wide":1} -> {"ok":true|false,"rsp":"<hex>"} */
static void hex_into(char *out, size_t cap, const unsigned char *b, int n) {
    size_t k = 0;
    for (int i = 0; i < n && k + 3 < cap; i++) k += (size_t)snprintf(out + k, cap - k, "%02x", b[i]);
    out[k] = 0;
}

static int write_lte_lock(int fd, const char *in) {
    char msg[1024], a[400], b[400];
    if (strstr(in, "\"probe\"")) {
        unsigned char q[6] = { 0x4B, 0x55, 0x18, 0, 0, 0 };
        int n = efs_cmd(q, 6);
        hex_into(a, sizeof a, efs_rsp, n > 180 ? 180 : n);
        q[5] = 2;
        n = efs_cmd(q, 6);
        hex_into(b, sizeof b, efs_rsp, n > 180 ? 180 : n);
        int m = snprintf(msg, sizeof msg, "{\"ok\":true,\"v0\":\"%s\",\"v2\":\"%s\"}\n", a, b);
        return write_all(fd, msg, (size_t)m);
    }
    const char *e1 = strstr(in, "\"earfcn1\":"), *e2 = strstr(in, "\"earfcn2\":");
    if (!e1 || !e2) return efs_fail(fd, "missing earfcn1/earfcn2", 0);
    unsigned long f1 = strtoul(e1 + 10, NULL, 10), f2 = strtoul(e2 + 10, NULL, 10);
    int wide = strstr(in, "\"wide\":1") != NULL || strstr(in, "\"wide\":true") != NULL;
    if (f1 > 262143 || f2 > 262143 || (!wide && (f1 > 65535 || f2 > 65535))) return efs_fail(fd, "bad earfcn", 0);
    unsigned char q[12] = { 0x4B, 0x55, 0x07, 0 };
    int len;
    if (wide) {
        uint32_t v1 = (uint32_t)f1, v2 = (uint32_t)f2;
        memcpy(q + 4, &v1, 4); memcpy(q + 8, &v2, 4); len = 12;
    } else {
        uint16_t v1 = (uint16_t)f1, v2 = (uint16_t)f2;
        memcpy(q + 4, &v1, 2); memcpy(q + 6, &v2, 2); len = 8;
    }
    int n = efs_cmd(q, len);
    hex_into(a, sizeof a, efs_rsp, n > 64 ? 64 : n);
    int ok = n >= 5 && efs_rsp[0] == 0x4B && efs_rsp[1] == 0x55 && efs_rsp[4] == 1;
    int m = snprintf(msg, sizeof msg, "{\"ok\":%s,\"rsp\":\"%s\"%s}\n", ok ? "true" : "false", a, ok ? "" : ",\"error\":\"refused\"");
    return write_all(fd, msg, (size_t)m);
}

/* ── Restarting the modem alone (MPSS) ───────────────────────────────────────────────────────────────────
 * EFS synced, modem offline (DIAG 0x29 mode 0), then DIAG subsystem 0x25 (debug) command 3 with 00 01: a deliberate
 * error. The modem crashes a second later and the kernel restarts it (subsystem restart with restart level RELATED; on
 * SYSTEM the whole phone would reboot). The answers are returned raw; afterwards the modem, and this helper's DCI
 * client, are gone for a while.
 *   {"cmd":"modem_restart"} -> {"ok":true,"offline":"<hex>","crash":"<hex>"} */
static int write_modem_restart(int fd) {
    char a[64], b[64], msg[256];
    uint16_t seq = efs_next_seq();
    unsigned char sync[8] = { 0x4B, 0x13, 0x30, 0, (unsigned char)seq, (unsigned char)(seq >> 8), '/', 0 };
    efs_cmd(sync, 8);
    unsigned char offline[3] = { 0x29, 0, 0 };
    int n = efs_cmd(offline, 3);
    hex_into(a, sizeof a, efs_rsp, n > 16 ? 16 : n);
    unsigned char crash[6] = { 0x4B, 0x25, 0x03, 0x00, 0x00, 0x01 };
    n = efs_cmd(crash, 6);
    hex_into(b, sizeof b, efs_rsp, n > 16 ? 16 : n);
    int m = snprintf(msg, sizeof msg, "{\"ok\":true,\"offline\":\"%s\",\"crash\":\"%s\"}\n", a, b);
    return write_all(fd, msg, (size_t)m);
}

#endif
