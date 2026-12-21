/*
 * b197_width_test.c: the serving cell's width from B197, the MIB it decoded (b197() in diag_lte.h), where no B184 is
 * logged; one without a decoded MIB is not taken. Logs of an X24 on B3 1850, PCI 116, 20 MHz. Runs on
 * the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/b197_width_test test/b197_width_test.c -lm && /tmp/b197_width_test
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
#define main helper_main
#include "../efira-diagd.c"
#undef main

static int failed;

/* Feeds one log as libdiag hands it over: [u16 length][u16 code][u64 time], then [hex] as the payload. */
static void feed(unsigned code, int sim, const char *hex) {
    int n = (int)strlen(hex) / 2;
    uint8_t *p = malloc((size_t)n + LOG_HEADER);
    for (int i = 0; i < n; i++) { unsigned v = 0; sscanf(hex + 2 * i, "%2x", &v); p[LOG_HEADER + i] = (uint8_t)v; }
    p[0] = (uint8_t)(n + LOG_HEADER); p[1] = (uint8_t)((n + LOG_HEADER) >> 8);
    p[2] = (uint8_t)code; p[3] = (uint8_t)(code >> 8);
    memset(p + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(sim, 1, p, n + LOG_HEADER);
    pthread_mutex_unlock(&lock);
    free(p);
}

/* B193 v1, subpacket 0x19: the serving cell 1850 / 116. */
static const char *B193 =
    "0101000019309c003a07000001000f000203000174100000031f0000725d0700b9ae1b1803831a009cb65f000bb6680080666c00cdd64400"
    "cd566c007beda5166af5f5177ffd251ae4831a00ce7320000e040000e1ffeaffe3ffdfff1f00210021001e000000c05a0cc32f0cc7711b07"
    "f4e90300f4e90300367d1100705e0500f4e90300f4e90300000000007f01000083240000621f00008824000032250000";

/* B197 2: 100 resource blocks on 1850 / 116, the MIB decoded; and the same with that bit cleared. */
static const char *B197 =
    "026404003a0700007442000000000000f30d0000c49e1d9a01000000000004a800000000";
static const char *B197_NO_MIB =
    "026404003a0700007440000000000000f30d0000c49e1d9a01000000000004a800000000";

static char out[65536];

/* The LTE carrier on 1850 in a new "stats": its "bw", or "none". */
static void check(const char *what, const char *wanted) {
    char said[32] = "none";
    write_stats(out, sizeof out, 1);
    const char *at = strstr(out, "\"earfcn\":1850,"), *end = at ? strchr(at, '}') : NULL, *bw = at ? strstr(at, "\"bw\":") : NULL;
    if (!at) snprintf(said, sizeof said, "no carrier");
    else if (bw && bw < end) sscanf(bw + 5, "%31[-0-9.]", said);
    int ok = !strcmp(said, wanted);
    printf("%s %s: bw %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    feed(0xB193, 1, B193);
    check("measured only", "none");
    feed(0xB197, 1, B197_NO_MIB);
    feed(0xB193, 1, B193);
    check("MIB not decoded", "none");
    feed(0xB197, 1, B197);
    feed(0xB193, 1, B193);
    check("MIB decoded", "20.0");
    /* Kept for the cell through windows without a B197. */
    feed(0xB193, 1, B193);
    check("a window later", "20.0");
    puts(failed ? "FAILED" : "b197_width_test: ok");
    return failed;
}
