/*
 * clock_test.c: the modem clock the Shannon helper reads for the app ("clock" of the "l3" answer): from the packet that
 * arrived least after its tick, anew after a modem restart, never from a torn LTE RRC packet. Time is the test's own.
 * Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/clock_test android/modemd/test/clock_test.c && /tmp/clock_test
 */
#include <sys/socket.h>
#include <time.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
static long long test_ms;
static int test_gettime(int which, struct timespec *t) { t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(which, t) test_gettime(0, t)
#define main helper_main
#include "../efira-sdmd.c"
#undef main

static int failures = 0;

#define START 1800000000000LL
#define HOUR 3600000LL

/* A packet [uptime] ms after the modem that started at [boot] began to count, arriving at [at]. */
static void frame(int group, int command, long long boot, long long uptime, long long at, const uint8_t *payload, int n) {
    uint8_t f[256];
    uint32_t tick = (uint32_t)(uptime * 32768 / 1000);
    int total = 16 + n, len1 = total - 2, len2 = len1 - 3;
    f[0] = 0x7f; f[1] = len1 & 0xff; f[2] = len1 >> 8; f[3] = 0; f[4] = len2 & 0xff; f[5] = len2 >> 8;
    f[6] = 0x34; f[7] = 0x12;
    f[8] = 0xa1; f[9] = (uint8_t)(1 << 5 | group); f[10] = (uint8_t)command;
    f[11] = tick & 0xff; f[12] = (tick >> 8) & 0xff; f[13] = (tick >> 16) & 0xff; f[14] = tick >> 24;
    memcpy(f + 15, payload, n);
    f[15 + n] = 0x7e;
    test_ms = at;
    packet(f, total);
}

static void live(long long boot, long long at) { frame(0x02, 0x10, boot, at - boot, at, (const uint8_t *)"\1\2", 2); }
static void kept(long long boot, long long was, long long at) { frame(0x02, 0x10, boot, was - boot, at, (const uint8_t *)"\1\2", 2); }

/* The clock says the modem started at [boot], within a tick's rounding. */
static void check(long long boot, const char *what) {
    long long told = clock_at - (long long)clock_tick * 1000 / 32768;
    if (told < boot - 1 || told > boot + 1) { failures++; printf("FAIL %s: off by %lld ms\n", what, told - boot); }
}

int main(void) {
    long long boot = START - 3 * HOUR;
    kept(boot, START - HOUR, START);
    kept(boot, START - 22000, START);
    live(boot, START + 5);
    check(boot, "the live answer among kept packets");
    kept(boot, START - 600000, START + 6);
    kept(boot, START - 20000, START + 9000);
    check(boot, "a kept packet later");
    for (long long at = START + 20000; at <= START + 60000; at += 500) live(boot, at);
    check(boot, "refreshed");
    if (clock_at < START + 50000) { failures++; printf("FAIL the clock is not refreshed\n"); }

    /* Restarts: 4 s of silence, the first packets 4.3 s after the count begins; then a boot loop. */
    long long last = START + 60000;
    for (int i = 0; i < 4; i++) {
        boot = last + 4000;
        live(boot, boot + 4300);
        check(boot, "after a restart");
        last = boot + 13000;
        for (long long at = boot + 4400; at <= last; at += 100) live(boot, at);
        check(boot, "after a restart, running");
    }
    /* Restarted, silent for a minute, then what it kept meanwhile and the live answer. */
    boot = last + 4000;
    kept(boot, boot + 5000, boot + 60000);
    kept(boot, boot + 40000, boot + 60000);
    live(boot, boot + 60002);
    check(boot, "kept packets of the new count");

    /* Torn LTE RRC packets: an hour ahead, and 0; a whole one is read. */
    uint8_t zeros[28] = {0};
    live(boot, boot + 70000);
    frame(0x02, 0x52, boot, 70000 + HOUR, boot + 70100, zeros, sizeof zeros);
    check(boot, "a torn packet ahead");
    frame(0x02, 0x52, boot, 0, boot + 70200, zeros, sizeof zeros);
    check(boot, "a torn packet of time 0");
    static const uint8_t whole[6] = {0, 0, 2, 0, 1, 2};
    frame(0x02, 0x52, boot, 90000, boot + 90000, whole, sizeof whole);
    check(boot, "a whole packet");
    if (clock_at != boot + 90000) { failures++; printf("FAIL a whole LTE RRC packet does not refresh the clock\n"); }

    /* The count wraps at 2^32 ticks: no restart. */
    long long wrap = boot + (1LL << 32) * 1000 / 32768;
    for (long long at = boot + 100000; at < wrap + 60000; at += 9000) live(boot, at);
    long long told = clock_at - (long long)clock_tick * 1000 / 32768;
    if (told < wrap - 2 || told > wrap + 2) { failures++; printf("FAIL across the wrap: off by %lld ms\n", told - wrap); }

    printf(failures ? "%d failed\n" : "clock_test: ok\n", failures);
    return failures != 0;
}
