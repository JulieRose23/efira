/*
 * b193_timing_test.c: LTE serving cell frame timing from B193 subpacket 0x19 (b193_timing() in diag_lte.h). Real v50
 * records from a Snapdragon 780G (B20 EARFCN 6200, PCI 54): at subframe 6 Cell Timing SFN equals Current SFN;
 * at subframe 9 Cell Timing SFN rolls to Current SFN + 1 (including wrap 1023 -> 0) and must still be accepted. A
 * record whose SFNs differ by more than one frame is skipped. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/b193_timing_test test/b193_timing_test.c -lm && /tmp/b193_timing_test
 */
#include <sys/socket.h>
/* Bionic-only names; <android/dlext.h> and <sys/prctl.h> come from test/host. */
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#include <time.h>
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#ifndef HELPER_SOURCE
#define HELPER_SOURCE "../efira-diagd.c"
#endif
#include HELPER_SOURCE
#undef main
#undef clock_gettime

static int failed;

static int unhex(const char *hex, uint8_t *out) {
    int n = 0;
    for (unsigned v; sscanf(hex + 2 * n, "%2x", &v) == 1; n++) out[n] = (uint8_t)v;
    return n;
}

static void feed_b193(const uint8_t *body, int n) {
    uint8_t p[512];
    memcpy(p + LOG_HEADER, body, (size_t)n);
    p[0] = (uint8_t)(n + LOG_HEADER); p[1] = (uint8_t)((n + LOG_HEADER) >> 8);
    p[2] = 0x93; p[3] = 0xB1;
    memset(p + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(1, 1, p, n + LOG_HEADER);
    pthread_mutex_unlock(&lock);
}

/* Real B193 0x19 v50 (EARFCN 6200, PCI 54): Current SFN 188, subframe 6, Cell Timing SFN 188, timing [99956, 99956]. */
static const char B193_EQ[] =
    "0101803c1932b0003818000001000000030000000001ffff36100000bc180000"
    "e80c03007486e105bcc81600b7e55800900500006009960000203300b2955e00"
    "1f7d1410010100001f7d141223eb18000000000023030000effff1ff00000000"
    "1800160000000000000000002d19010045c400000000000000000000cd7a0100"
    "0000000030010000c10000000000000000000000d07801000000000021000000"
    "1f010000d8000000ddfeffff0000000000000000";

/* Real B193 0x19 v50 (EARFCN 6200, PCI 54): Current SFN 235, subframe 9, Cell Timing SFN 236, timing [99929, 99929]. */
static const char B193_PLUS1[] =
    "010100001932b0003818000001000000030000000001ffff36100000eb240000"
    "b20c030059866107ecb01700baa558009a0500006009960000c03600ec355c00"
    "ebaca30ffa000000fae8b30f91fb18000000000091030000ecfff0ff00000000"
    "1300190000000000000000000767010077d100000000000000000000d7800100"
    "00000000e7000000d60000000000000000000000c482010000000000dbffffff"
    "fa00000067ffffff52ffffff0000000000000000";

/* Real B193 0x19 v50 (EARFCN 6200, PCI 54): Current SFN 1023, subframe 9, Cell Timing SFN 0, timing [99918, 99918]. */
static const char B193_WRAP[] =
    "010100001932b0003818000001000000030000000001ffff36100000ff270000"
    "9c0c03004e86010000cc1c00723770003d0700006009960000304b0033277700"
    "124994100901000012499411b14c240000000000b1040000d6ffd9ff00000000"
    "1300160000000000000000006b1e1f00796c140000000000000000005e990200"
    "00000000dc2f000038260000000000000000000070cf0200000000003a000000"
    "12010000bd100000c70f00000000000000000000";

static char out[65536];

static void check(const char *what, const char *wanted) {
    char said[64] = "none";
    test_ms += 500;
    write_stats(out, sizeof out, 1);
    const char *at = strstr(out, "\"ft\":");
    unsigned a, b;
    if (at && sscanf(at + 5, "[%u,%u]", &a, &b) == 2) snprintf(said, sizeof said, "[%u,%u]", a, b);
    int ok = !strcmp(said, wanted);
    printf("%s %s: ft %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    uint8_t b[256];

    /* Subframe 9 rollover (taken = sfn + 1): accepted even without any prior timing. */
    int n = unhex(B193_PLUS1, b);
    feed_b193(b, n);
    check("B193 v50 subframe 9 (taken = sfn + 1)", "[99929,99929]");

    /* Wraparound 1023 -> 0: accepted. */
    test_ms += HOLD_MS;
    n = unhex(B193_WRAP, b);
    feed_b193(b, n);
    check("B193 v50 wrap 1023 -> 0", "[99918,99918]");

    /* Same SFN (subframe 6): still accepted. */
    test_ms += HOLD_MS;
    n = unhex(B193_EQ, b);
    feed_b193(b, n);
    check("B193 v50 same SFN", "[99956,99956]");

    /* Bogus SFN gap (+5 frames): skipped. */
    test_ms += HOLD_MS;
    n = unhex(B193_EQ, b);
    b[28] = (uint8_t)(b[28] + 5);           /* Current SFN 188 -> 193, Cell Timing SFN stays 188 */
    feed_b193(b, n);
    check("B193 v50 SFN mismatch (+5)", "none");

    puts(failed ? "FAILED" : "b193_timing_test: ok");
    return failed;
}
