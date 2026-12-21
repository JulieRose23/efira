/*
 * nr_mode_test.c: "nr_mode" of "stats": how NR serves by B825's connectivity mode, and "left" once the serving LTE cell is
 * measured after everything NR sent. Logs from an X65 (B825 3.3, B97F 2.9) on n78 and an X52 (B193). Runs on the computer
 * (in android/modemd):
 *   cc -w -I test/host -o /tmp/nr_mode_test test/nr_mode_test.c -lm && /tmp/nr_mode_test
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

/* B193 v1, serving cell subpacket v48: PCell B3 1700/113. */
static const char *B193 = "0101000019309c00" "a4060000010003000001ffff" "7110"
    "00009001000068690100b4b4800c9089150066b546006d0400000555450000202e00626556007ae94517740100007ae99517a8b20d0000000000a8020000f5ff0500000000002c002c00000000000000f0da4cb47b022eca1c00e1b50200000000001803030053160000e99f020000000000000000007a010000df1c00007d0d00000000000000000000";

/* B825: connected, one cell, PCI 820 on n78; its connectivity mode in the middle (2 SA, 1 NSA, made from it), its global
 * identity zeroed */
#define CONFIG(mode) "0300030000000000000000000201" mode "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" \
    "00000001000100004e000101003403e8a4090000000000a0a409004e00010311010200"
/* B97F: carrier 0 serves on PCI 820 */
#define SERVING(pci) "090002000000b12f01140000310b000000000000a0a409000001" pci "0002000060d7ffff40d0ffffffffffffffff0000ffffffff" pci \
    "f6010400000064daffffd2faffff02000000000000000000000078472d0d298dd904d3d9ffff69daffff64daffffd2faffff0000000000000000" \
    "0300000000000000000000008849e311d9a6d9042dd9ffff71d9ffff6cd9ffffd6faffff00000000000000000000000000000000000000007853" \
    "2c022951d90466d4ffff5dd3ffff63d4ffffe5faffff0000000000000000050000000000000000000000f8061850dce2d90423d2ffffa7cfffff" \
    "75d2ffffdbfaffff0000000000000000"

static void check(const char *what, const char *wanted) {
    static char out[65536];
    char said[16] = "none";
    write_stats(out, sizeof out, 1);
    char *at = strstr(out, "\"nr_mode\":\"");
    if (at) sscanf(at + 11, "%15[^\"]", said);
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
    usleep(5000);   /* the next log comes later, by a clock of milliseconds */
}

int main(void) {
    feed(0xB193, 1, B193);
    check("LTE, no configuration yet", "none");
    feed(0xB825, 1, CONFIG("02"));
    check("an SA configuration after it", "SA");
    feed(0xB97F, 1, SERVING("3403"));
    check("NR measured", "SA");
    feed(0xB193, 1, B193);
    check("LTE measured again", "left");
    feed(0xB97F, 1, SERVING("3403"));
    check("and NR", "SA");
    feed(0xB825, 1, CONFIG("01"));
    feed(0xB193, 1, B193);
    check("an NSA configuration", "NSA");
    puts(failed ? "FAILED" : "nr_mode_test: ok");
    return failed;
}
