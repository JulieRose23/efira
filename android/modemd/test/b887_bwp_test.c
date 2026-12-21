/*
 * b887_bwp_test.c: the active downlink BWP the helper takes from B887 (the layouts' "bwp"): the last block's, kept
 * through a block that marks a switch (code 7) and through seconds without blocks, dropped once the carrier is
 * measured as another cell. Logs from an X85 (B887 3.14, B97F 3.1) on vodafone.de n78, which has two BWPs of one
 * width. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/b887_bwp_test test/b887_bwp_test.c -lm && /tmp/b887_bwp_test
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

/* The "bwp" of the carrier measured as [pci] in SIM 1's "stats"; -1: the carrier has none, -2: no such carrier. */
static int shown(int pci) {
    static char out[65536];
    char name[32];
    write_stats(out, sizeof out, 1);
    snprintf(name, sizeof name, "\"pci\":%d,", pci);
    char *carrier = strstr(out, name);
    if (!carrier) return -2;
    char *end = strchr(carrier, '}'), *bwp = strstr(carrier, "\"bwp\":");
    return bwp && bwp < end ? atoi(bwp + 6) : -1;
}

static void check(const char *what, int got, int wanted) {
    printf("%s %s: %d", got == wanted ? "ok  " : "FAIL", what, got);
    if (got != wanted) printf(", wanted %d", wanted);
    printf("\n");
    failed |= got != wanted;
}

/* B97F: carrier 0 serves on PCI 625 (n78), on PCI 668 (n28) */
static const char ON_625[] =
    "01000300008080320114000050ffffff0000000040980900000171020000000038c2ffff38c3ffff0000000000000000ffffffffffff00"
    "00ffffffff710250020100000076c7ffffb1faffff00060000000001000000000000000000be88eed545f53c0b40c1ffff31c7fffff5f7"
    "ffffa6faffff000000000000000000000000000000000000000000000000000000000000000076c7ffffb1faffff0000000000000000";
static const char ON_668[] =
    "010003000080d11e0114000035fffffffcffffff5e63020000019c020002000003ceffffc7d1ffff0000000000000000ffffffffffff00"
    "00ffffffff9c02da03010000002dd3ffffd3faffff400a00000200010000000000000000007ac7aef5dbb57d125ecfffffd0d2ffffc9fa"
    "ffffd2faffff00000000000000000000000000000000000000000000000000000000000000002dd3ffffd3faffff0000000000000000";

int main(void) {
    feed(0xB97F, 1, ON_625);
    check("no block yet", shown(625), -1);
    feed(0xB887, 1, "0e0003000000000105014a020100000041c982427102612600428014300000010700c200000000000000af00065e010cf00a6000");
    check("RRC Setup: the initial part", shown(625), 0);
    feed(0xB887, 1, "0e000300000000010f014b020100000061c987827102612660018000101000010300c202090000000d02af0006a80152f00a6000");
    check("a block on BWP 1", shown(625), 1);
    feed(0xB887, 1, "0e000300000000010f01d8020100000001db87827102612660008000020000210300c224010000048d006a0129d40252a0169002");
    check("a block on BWP 2", shown(625), 2);
    check("no blocks since", shown(625), 2);
    feed(0xB887, 1, "0e000300000000010d01af0201000000e1d5860271026126c0038028027880210200ca2e0000000480006a0129d40252a0169002");
    check("a block at a switch", shown(625), 2);
    feed(0xB887, 1, "0e00030000000001050144020100000081c8c28071026126800e8000200048000300c200000000000000af00065e010cf00a6000");
    check("a broadcast block on the initial part", shown(625), 2);
    feed(0xB97F, 1, ON_668);
    check("another cell", shown(668), -1);
    feed(0xB97F, 1, ON_625);
    check("back on the first", shown(625), -1);
    printf(failed ? "FAILED\n" : "all passed\n");
    return failed;
}
