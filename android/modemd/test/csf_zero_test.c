/*
 * csf_zero_test.c: a window's CQI when some of its reports say 0, "out of range" (csf_report() in diag_lte.h,
 * put_lte_csf() in diag_stats.h): such reports stay out of the mean and show only when the window has no other. The
 * B14D is a Snapdragon modem's (version 162, a wideband report with the precoding matrix, CQI 11, one codeword), with
 * the CQI nibbles replaced; the B193 is an SM8250's (scell_index_test.c). Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/csf_zero_test test/csf_zero_test.c -lm && /tmp/csf_zero_test
 */
#include <sys/socket.h>
/* Bionic-only names (for the unused socket server); <android/dlext.h> and <sys/prctl.h> come from test/host. */
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#define main helper_main
#include "../efira-diagd.c"
#undef main

/* B193 v1, serving cell subpacket v48: PCell B3 1700/113. */
static const char *B193 = "0101000019309c00" "a4060000010003000001ffff" "7110"
    "00009001000068690100b4b4800c9089150066b546006d0400000555450000202e00626556007ae94517740100007ae99517a8b20d0000000000a8020000f5ff0500000000002c002c00000000000000f0da4cb47b022eca1c00e1b50200000000001803030053160000e99f020000000000000000007a010000df1c00007d0d00000000000000000000";

static void feed(uint16_t code, const char *hex) {
    uint8_t f[2048];
    int n = (int)strlen(hex) / 2;
    for (int i = 0; i < n; i++) sscanf(hex + 2 * i, "%2hhx", &f[12 + i]);
    f[0] = (uint8_t)(n + 12); f[1] = (uint8_t)((n + 12) >> 8);
    f[2] = (uint8_t)code; f[3] = (uint8_t)(code >> 8);
    memset(f + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(1, 1, f, n + 12);
    pthread_mutex_unlock(&lock);
}

/* A PCell report: the first codeword's CQI at bits 52-55, the second's at 56-59 (0: none), the matrix above it. */
static void report(int first, int second) {
    char hex[41];
    snprintf(hex, sizeof hex, "a25738000912%x0%x%x04000000860b030000000000", first, 3, second);
    feed(0xB14D, hex);
}

static char out[65536];
static int failed;

/* Checks a codeword's CQI in the PCell entry of a new "stats" answer: its text, or "none". */
static void check(const char *what, const char *wanted0, const char *wanted1) {
    feed(0xB193, B193);
    write_stats(out, sizeof out, 1);
    const char *at = strstr(out, "{\"slot\":0,"), *end = at ? strstr(at + 1, "{\"slot\":") : NULL;
    const char *wanted[2] = { wanted0, wanted1 };
    for (int cw = 0; cw < 2; cw++) {
        char key[16], said[16] = "none";
        snprintf(key, sizeof key, "\"cqi%d\":", cw);
        const char *v = at ? strstr(at, key) : NULL;
        if (v && (!end || v < end)) sscanf(v + strlen(key), "%15[0-9.]", said);
        int ok = !strcmp(said, wanted[cw]);
        printf("%s %s: cqi%d %s%s%s\n", ok ? "ok  " : "FAIL", what, cw, said, ok ? "" : ", wanted ", ok ? "" : wanted[cw]);
        failed |= !ok;
    }
}

int main(void) {
    report(11, 0); report(12, 0); report(13, 0);
    check("three reports", "12.0", "none");

    report(0, 0); report(0, 0); report(12, 0); report(12, 0);
    check("zeros before real reports", "12.0", "none");

    report(10, 0); report(11, 0); report(0, 0);
    check("a zero after real reports", "10.5", "none");

    report(0, 0); report(0, 0);
    check("only zeros", "0.0", "none");

    report(12, 9); report(0, 0); report(14, 11);
    check("two codewords and a zero", "13.0", "10.0");

    check("no report: the last one held", "14", "11");

    report(0, 0);
    check("a zero alone", "0.0", "none");
    check("no report: the zero held", "0", "none");

    /* Real B14E v142 Mode 3-0 (no PMI, single CW0) at rank 2 from an SD855: CW1 bits are 0 and must not report cqi1=0.
     * */
    feed(0xB14E, "8ea03f0013b404040073a9aabbaa99980000000000000000000000000000000000000000fa130000");
    check("B14E v142 mode 3-0 rank 2", "9.0", "none");

    /* Real B14E v163 Mode 3-1 (two codewords) at rank 2 from an X55: both codewords report. */
    feed(0xB14E, "a3d4200014244e0300e4adb9cdba66668099b99a9975680000000000000000000000000068105b0000000000");
    check("B14E v163 mode 3-1 rank 2", "12.0", "9.0");

    puts(failed ? "FAILED" : "all ok");
    return failed;
}
