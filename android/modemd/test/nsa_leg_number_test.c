/*
 * nsa_leg_number_test.c: an NR leg the configuration numbers from 8 (after LTE's carriers) while the L1 logs call it
 * carrier 0 (an X53, the Snapdragon 780G, in NSA on n78: B825 2.0, B97F 2.8, B8A7 3.2). Its measurement and its CSI
 * report must land on one carrier (nr_cfg_carrier() in diag_model.h). Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/nsa_leg_number_test test/nsa_leg_number_test.c -lm && /tmp/nsa_leg_number_test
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

/* B825 2.0: connected in NSA, one cell, CC Id 8: PCI 632 on n78, SSB channel 645024. */
static const char *B825 =
    "0000020002010100010000000000000000000000000000000000000000100000000107000000000000000000000000000000000000000000"
    "00000101014e00010108780288d7090088d70900a0d709004e000109090401050202030002040203000204020040060000";

/* B97F 2.8: the layer on 645024, serving PCI 632. */
static const char *B97F =
    "080002000004a03601140000af050000f5ffffffa0d7090003017802000000009fd3ffff85cfffffffffffffffff0000ffffffff62029e02"
    "01000000a9d5ffffc3faffff010000000000000000000000725920049019d600bed5ffffedd4ffffa9d5ffffc3faffff50d4ffffabfaffff"
    "7802d4020400000092d5ffff5ef9ffff000000000000000000000000a6d8f134fbffd500a2d5ffff2fcdffff92d5ffff5ef9ffff71d4ffff"
    "bef9ffff010000000000000000000000561b5539a4198b0053d1ffff00b2ffff0fd1ffffc8f5ffffe3d0fffffef6ffff0300000000000000"
    "00000000ee1eec3cab55d600dbd0ffff67caffff04d1ffff16f9ffffd5cfffff5bf9ffff020000000000000000000000f695883cf43b8b00"
    "00b2ffff00b2ffff09b2ffff84eafffff5cbffffd7f5ffff6a029e0201000000bfcaffff20f7ffff03000000000000000000000096092972"
    "07568b0000b2fffffecaffffbfcaffff20f7fffff8caffffbbf6ffff";

/* B8A7 3.2: a CSI report for carrier 0. */
static const char *B8A7 =
    "030002000000000000000000000001010801d702010000000000000000c0172c00000000700d000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000030708000";

static char out[65536];

/* The first NR carrier with this PCI in the last "stats": its [key], or "none". */
static void check(const char *what, int pci, const char *key, const char *wanted) {
    char find[32], said[32] = "none";
    snprintf(find, sizeof find, "\"pci\":%d,", pci);
    const char *at = strstr(out, "\"nr\":[");
    at = at ? strstr(at, find) : NULL;
    const char *end = at ? strchr(at, '}') : NULL;
    snprintf(find, sizeof find, "\"%s\":", key);
    const char *value = at ? strstr(at, find) : NULL;
    if (value && value < end) sscanf(value + strlen(find), "%31[-0-9.]", said);
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s %s%s%s\n", ok ? "ok  " : "FAIL", what, key, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    feed(0xB825, 1, B825);
    feed(0xB97F, 1, B97F);
    feed(0xB8A7, 1, B8A7);
    write_stats(out, sizeof out, 1);
    check("the leg's CSI report", 632, "cqi", "11");
    check("the leg's CSI report", 632, "ri", "3");
    puts(failed ? "FAILED" : "nsa_leg_number_test: ok");
    return failed;
}
