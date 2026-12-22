/*
 * b067_up_test.c: LTE's uplink by B067 where a raw log's B139 has only a part of it, b067() and lte_up_settle() in
 * diag_lte.h: each version of its subpacket, a whole B139 left as it is, a block that comes just after the window's end,
 * B067 logged under the SIM that does not send, logs not to be read, and the phone's live reading, which B067 does not
 * touch. The records are made up. Runs on the computer, in android/modemd:
 *   cc -w -fsanitize=address,undefined -I test/host -o /tmp/b067_up_test test/b067_up_test.c -lm && /tmp/b067_up_test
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
/* The helper's clock is the test's. */
static long at_ms = 1000000;
static int test_clock(struct timespec *t) {
    t->tv_sec = at_ms / 1000;
    t->tv_nsec = at_ms % 1000 * 1000000;
    return 0;
}
#define clock_gettime(id, t) test_clock(t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static void feed(uint16_t code, int sim_number, const uint8_t *payload, int n) {
    uint8_t f[2048] = { 0 };
    f[0] = (uint8_t)(n + 12);
    f[1] = (uint8_t)((n + 12) >> 8);
    f[2] = (uint8_t)code;
    f[3] = (uint8_t)(code >> 8);
    memcpy(f + 12, payload, (size_t)n);
    pthread_mutex_lock(&lock);
    decode_locked(sim_number, 1, f, n + 12);
    pthread_mutex_unlock(&lock);
}

static void put32(uint8_t *p, uint32_t v) {
    for (int b = 0; b < 4; b++) p[b] = (uint8_t)(v >> 8 * b);
}

/* B067: [1][1][u16], a subpacket [0x0B][version][u16 size, its head included][SIM][ms], counters, the bytes granted and
 * used at their places. The other bytes hold what would be told if a place were wrong. */
static int b067_of(uint8_t *p, int version, uint32_t granted, uint32_t used) {
    static const struct { int version, size, granted; } KINDS[] = { { 2, 20, 14 }, { 3, 52, 18 }, { 4, 84, 18 }, { 5, 96, 22 } };
    int size = 40, place = 18;
    for (size_t i = 0; i < sizeof KINDS / sizeof KINDS[0]; i++)
        if (KINDS[i].version == version) size = KINDS[i].size, place = KINDS[i].granted;
    memset(p, 0x5A, (size_t)(4 + size));
    p[0] = 1; p[1] = 1;
    p[4] = 0x0B; p[5] = (uint8_t)version; p[6] = (uint8_t)size; p[7] = 0; p[8] = 1; p[9] = 100;
    put32(p + place, granted);
    put32(p + place + 4, used);
    return 4 + size;
}

static void grants(int sim_number, int version, uint32_t granted, uint32_t used) {
    uint8_t p[128];
    feed(0xB067, sim_number, p, b067_of(p, version, granted, used));
}

/* B139 version 161 with one block: 10 RBs, 64QAM, on [carrier]. */
static void block(int sim_number, int carrier, int bytes) {
    uint8_t p[108] = { 161 };
    uint8_t *rec = p + 8;
    p[2] = 1 << 1;                                       /* one record */
    put32(rec + 4, 10u << 15 | (uint32_t)carrier << 22); /* RBs at bit 47, the carrier at 54 */
    rec[8] = (uint8_t)bytes;
    rec[9] = (uint8_t)(bytes >> 8);
    rec[36] = 3 << 2;                                    /* the modulation at bit 290 */
    feed(0xB139, sim_number, p, sizeof p);
}

/* B16D version 51 with one new PUSCH block of MCS 2. */
static void report(int sim_number) {
    static const char *HEX = "333c020151b74900c103010000004000120040102d81000000c0b045a0fa0c0e181818004a0900003f00000055150000";
    uint8_t p[64];
    int n = (int)strlen(HEX) / 2;
    for (int i = 0; i < n; i++) sscanf(HEX + 2 * i, "%2hhx", &p[i]);
    feed(0xB16D, sim_number, p, n);
}

static int failed;
static char told[2][65536];

/* The end of a second: both SIMs' answers, as the raw log's reader asks for them. */
static void second(void) {
    pthread_mutex_lock(&lock);
    lte_up_settle();
    pthread_mutex_unlock(&lock);
    for (int i = 0; i < 2; i++) write_stats(told[i], sizeof told[i], i + 1);
}

/* A SIM's uplink in the last answers: "Mbit/s MAC RBs MCS part", the rate as the carriers' sum, - for what is not told. */
static void check(const char *what, int sim_number, const char *wanted) {
    const char *s = told[sim_number - 1], *layers = strstr(s, "\"layers\":{\"lte\":["), *part = strstr(s, "\"lte_ul_part\":true");
    char said[128], mac[16] = "-", rbs[16] = "-", mcs[16] = "-";
    double sum = 0;
    int any = 0;
    for (const char *p = s; (p = strstr(p, "\"ul_mbps\":")); p++, any = 1) sum += atof(p + 10);
    if (layers) sscanf(strchr(layers, ','), ",%15[0-9.]", mac);
    if (strstr(s, "\"ul_rbs\":")) sscanf(strstr(s, "\"ul_rbs\":") + 9, "%15[0-9.]", rbs);
    if (strstr(s, "\"ul_mcs\":")) sscanf(strstr(s, "\"ul_mcs\":") + 9, "%15[0-9.]", mcs);
    int n = any ? snprintf(said, sizeof said, "%.3f", sum) : snprintf(said, sizeof said, "-");
    snprintf(said + n, sizeof said - (size_t)n, " %s %s %s %s", mac, rbs, mcs, part ? "part" : "-");
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    char what[64];
    /* The phone's live reading, B067 coming with the raw stream: the blocks alone, whatever they miss. */
    second();
    at_ms += 100;
    block(1, 0, 125);
    grants(1, 4, 100000, 50000);
    at_ms += 900;
    second();
    check("live reading", 1, "0.001 0.001 10.00 - -");

    modem_up.on = 1;
    at_ms += 5000;
    second();
    /* A second of ten records, 100 000 bytes granted and 25 000 used, one block of 1000 bytes: 0.8 and 0.2 Mbit/s. */
    for (int version = 2; version <= 5; version++) {
        for (int i = 0; i < 10; i++) {
            if (i == 3) block(1, 0, 1000), report(1);
            at_ms += 95;
            grants(1, version, 10000, 2500);
            at_ms += 5;
        }
        second();
        snprintf(what, sizeof what, "few blocks, version %d", version);
        check(what, 1, "0.800 0.200 - - part");
        check("the other SIM", 2, "- - - - -");
    }
    /* No B139 at all; blocks on the PCell and an SCell: the whole on the PCell, once. */
    for (int i = 0; i < 10; i++) at_ms += 100, grants(1, 4, 10000, 2500);
    second();
    check("no block", 1, "0.800 0.200 - - part");
    for (int i = 0; i < 10; i++) {
        if (i == 3) block(1, 0, 1000), block(1, 2, 1000);
        at_ms += 100;
        grants(1, 4, 10000, 2500);
    }
    second();
    check("few blocks on two carriers", 1, "0.800 0.200 - - part");

    /* A whole B139, a tenth of it retransmissions: its own figures, B067's bytes nowhere. */
    for (int i = 0; i < 10; i++) {
        block(1, 0, 11000);
        if (!i) report(1);
        at_ms += 100;
        grants(1, 4, 10000, 2500);
    }
    second();
    check("whole B139", 1, "0.880 0.880 10.00 2.00 -");
    /* Half of the bytes and more: a sample large enough to stay. */
    for (int i = 0; i < 10; i++) {
        if (i < 5) block(1, 0, 10000);
        at_ms += 100;
        grants(1, 4, 10000, 2500);
    }
    second();
    check("half of B139", 1, "0.400 0.400 10.00 - -");

    /* Blocks of a whole B139 around a window's end: B067 has them 5 ms before it, B139 10 ms after. */
    at_ms += 995;
    grants(1, 4, 10000, 2500);
    at_ms += 5;
    second();
    check("blocks still to come", 1, "- - - - -");
    at_ms += 5;
    block(1, 0, 10000);
    at_ms += 90;
    grants(1, 4, 0, 0);
    at_ms += 905;
    second();
    check("the blocks when they came", 1, "0.080 0.080 10.00 - -");

    /* Both SIMs in one count, logged under SIM 2 while SIM 1 sends: whole, it leaves SIM 2 as it is; thinned out, it is
     * SIM 1's. SIM 2 has it once SIM 1 is silent. */
    for (int i = 0; i < 10; i++) {
        block(1, 0, 11000);
        at_ms += 100;
        grants(2, 4, 10000, 2500);
    }
    second();
    check("whole, logged under SIM 2", 1, "0.880 0.880 10.00 - -");
    check("whole, logged under SIM 2", 2, "- - - - -");
    for (int i = 0; i < 10; i++) {
        if (i % 5 == 0) block(1, 0, 500);
        at_ms += 100;
        grants(2, 4, 10000, 2500);
    }
    second();
    check("few blocks, logged under SIM 2", 1, "0.800 0.200 - - part");
    check("few blocks, logged under SIM 2", 2, "- - - - -");
    at_ms += 1000;
    second();
    for (int i = 0; i < 10; i++) at_ms += 100, grants(2, 4, 10000, 2500);
    second();
    check("SIM 2 alone", 1, "- - - - -");
    check("SIM 2 alone", 2, "0.800 0.200 - - part");

    /* Not read: an unknown version, more used than granted, a subpacket past the log's end, another subpacket. */
    uint8_t p[128];
    at_ms += 1000;
    second();
    at_ms += 500;
    block(1, 0, 125);
    grants(1, 6, 10000, 2500);
    grants(1, 4, 2500, 10000);
    feed(0xB067, 1, p, b067_of(p, 4, 10000, 2500) - 1);
    b067_of(p, 4, 10000, 2500);
    p[4] = 0x0C;
    feed(0xB067, 1, p, 88);
    feed(0xB067, 1, p, 3);
    at_ms += 500;
    second();
    check("logs not to be read", 1, "0.001 0.001 10.00 - -");
    puts(failed ? "FAILED" : "b067_up_test: ok");
    return failed;
}
