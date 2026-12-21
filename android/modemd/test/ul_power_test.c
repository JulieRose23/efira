/*
 * ul_power_test.c: NR uplink powers: B884's SRS next to its PUSCH and PUCCH, and the last PUCCH and SRS held for a
 * few seconds on the same cell (b884() in diag_nr.h, put_nr_carrier() in diag_stats.h). Packets are built from B884's
 * layout; B8D2 1.0 and 1.1 are real logs. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/ul_power_test test/ul_power_test.c -lm && /tmp/ul_power_test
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
/* The helper runs on the test's clock. */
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

enum { PRACH = 1, SRS = 3, PUSCH = 4, PUCCH = 5 };
struct block { int channel; double power, most; };

/* Feeds a B884 3.5: one record, one carrier (0), these [blocks], and [extra] bytes past its stated end. */
static void b884_log(const struct block *blocks, int count, int extra) {
    uint8_t p[512] = { 5, 0, 3, 0, 0, 0, 0, 1 };              /* version 3.5, one record */
    int n = 8;
    p[n + 4] = 1;                                             /* carriers */
    n += 12;
    p[n] = (uint8_t)count;                                    /* blocks */
    n += 4;
    for (int i = 0; i < count; i++, n += 16) {
        uint64_t power = (uint64_t)(int64_t)lround(blocks[i].power * 10) & 0xFFF, most = (uint64_t)lround(blocks[i].most * 10) & 0xFFF;
        uint64_t word = (uint64_t)blocks[i].channel << 4 | power << 8 | most << 44;
        for (int b = 0; b < 8; b++) p[n + b] = (uint8_t)(word >> 8 * b);
    }
    sim_select(0);
    S->last_log = now_ms();
    b884(p, n + extra);
}

/* Feeds a B8D2 given in hex. */
static void b8d2_hex(const char *hex) {
    uint8_t p[256];
    int n = 0;
    for (unsigned byte; n < (int)sizeof p && sscanf(hex + 2 * n, "%2x", &byte) == 1; n++) p[n] = (uint8_t)byte;
    sim_select(0);
    S->last_log = now_ms();
    b8d2(p, n);
}

/* B8D2 from a Snapdragon 888 (X60) on n28 with no uplink data: version 1.0 and a 64-bit timer in front (its upper word
 * 1 here), each log a PUCCH (3.75, 3.75, 4.00 dBm) and an SRS (6.00 dBm) on carrier 0, pathloss 118-119 dB, MTPL 23 dBm.
 * The last, half an hour later (upper word 10), under upload: PUCCH 3.50, SRS 6.50 twice, PUSCH 4.50 dBm. */
static const char *const B8D2_X60[] = {
    "000001000640be5d01000000fc1800005a1010000492386a100f6007ffd77e53fe044000fc1800005a1010000493386a18186007f9570ca6fe044000",
    "000001007bff1b5e01000000fc1800005a10100004943a6a100f6007ffd77e53fe044000fc1800005a10100004953a6a18186007f9570ca6fe044000",
    "00000100d2bf795e01000000fc1800005a10100004963c6a10107007ffd77e53fe044000fc1800005a10100004973c6a18187007f9570ca6fe044000",
    "00000100807c049f0a000000fc1800005a10100004070460100ea007fad77e53fe044000fc1800005a10100004080460181aa007f8570ca6fe044000fc1800005a101000040904680812a007f81560aafe044000fc1800005a101000041a0460181aa007f8570ca6fe044000",
};

/* B8D2 1.1 from a Snapdragon 780G (X53) on n78 in SA: payload version 5 in the high four bits, variant 1 in the low
 * four (0x51). A PUSCH at 2.50 dBm, then SRS at 4.50 and 4.75 dBm, all on carrier 0. */
static const char B8D2_X53[] =
    "01000100e897879f1d050000fc1800005a10100051000d49080ac006f311205bfe044000fc1800005a10100051000d511812c006f35310b2fe044000fc1800005a10100051200d511813d006f35310b2fe044000";

/* B8D2 1.1 with variant 0 (0x50, 15 kHz FDD) from a Snapdragon 888 (X60) on n28: PUSCH 4.75, PUCCH -1.75,
 * SRS 5.25 dBm on carrier 0. */
static const char B8D2_X60_V11[] =
    "010001000a7bbfc88e000000fc1800005a10100050600d660813d0050a11606afe044000fc1800005a10100050800d6010f9ef0500007f53fe044000fc1800005a10100050800d601815e0050a570ca6fe044000";

/* B8D2 1.1 PRACH (channel 4, 1 dB, unclamped) from a Snapdragon 780G (X53) on n3:
 * first: two attempts ramping 17 -> 21 dBm under MTPL 24; second: SRS 17.75 dBm and PRACH asking 58 dBm, capped at 24. */
static const char B8D2_X53_PRACH_LO[] =
    "01000100a28d11e28f000000fc1800005a101000503039622011000175605300fe044000fc1800005a101000505039622015000275605300fe044000";
static const char B8D2_X53_PRACH_CAP[] =
    "01000100dfc728de8f000000fc1800005a10100050d0236a1847e009065814a6fe044000fc3000005a10100050002462203a00019e6053a65b18400050002462040000000000000051c17f0c15000000fe046000";

/* Makes carrier 0 this cell. */
static void cell(int pci, uint32_t arfcn) { S->nr[0].seen = (struct seen){ { arfcn, pci }, now_ms() }; S->last_log = now_ms(); }

static char out[65536];
static int failed;

static void check(const char *what, const char *key, const char *wanted) {
    char find[32], said[32] = "none";
    snprintf(find, sizeof find, "\"%s\":", key);
    const char *at = strstr(out, find);
    if (at) sscanf(at + strlen(find), "%31[-0-9.]", said);
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s %s%s%s\n", ok ? "ok  " : "FAIL", what, key, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

static void stats(void) { test_ms += 500; write_stats(out, sizeof out, 1); }

int main(void) {
    /* Each channel separately; transmit power is capped at the phone's maximum. */
    cell(517, 431070);
    b884_log((struct block[]){ { PUSCH, 20.4, 23 }, { SRS, 17.0, 23 }, { SRS, 18.0, 23 }, { PUCCH, -0.1, 23 }, { PRACH, 5, 23 }, { PUSCH, 30, 23 } }, 6, 0);
    stats();
    check("a window with all of them", "ul_pwr", "21.70");
    check("a window with all of them", "ul_pucch", "-0.10");
    check("a window with all of them", "ul_srs", "17.50");
    /* Only PUSCH: the others are held; PUSCH power does not outlive its window. */
    test_ms += 2500;
    cell(517, 431070);
    b884_log((struct block[]){ { PUSCH, 21.0, 23 } }, 1, 0);
    stats();
    check("a busy uplink", "ul_pwr", "21.00");
    check("a busy uplink", "ul_pucch", "-0.10");
    check("a busy uplink", "ul_srs", "17.50");
    stats();
    check("nothing sent", "ul_pwr", "none");
    check("nothing sent", "ul_srs", "17.50");
    /* Not for another cell, and not forever. */
    cell(711, 154570);
    stats();
    check("another cell", "ul_pucch", "none");
    check("another cell", "ul_srs", "none");
    b884_log((struct block[]){ { SRS, -12.3, 23 } }, 1, 0);
    stats();
    check("its own", "ul_srs", "-12.30");
    test_ms += HOLD_MS;
    cell(711, 154570);
    stats();
    check("too old", "ul_srs", "none");
    /* A log that does not end with its last block yields nothing. */
    b884_log((struct block[]){ { SRS, 10, 23 }, { PUSCH, 10, 23 } }, 2, 4);
    stats();
    check("a broken log", "ul_srs", "none");
    check("a broken log", "ul_pwr", "none");
    /* B8D2 with the X60's header, when no B884 comes. */
    test_ms += HOLD_MS;
    cell(253, 154570);
    for (int i = 0; i < 3; i++) b8d2_hex(B8D2_X60[i]);
    stats();
    check("X60 B8D2", "ul_pucch", "3.83");
    check("X60 B8D2", "ul_srs", "6.00");
    check("X60 B8D2", "ul_pwr", "none");
    /* The timer's upper word is no version: 10 reads as 1 does. */
    test_ms += HOLD_MS;
    cell(253, 154570);
    b8d2_hex(B8D2_X60[3]);
    stats();
    check("X60 B8D2 later", "ul_pwr", "4.50");
    check("X60 B8D2 later", "ul_pucch", "3.50");
    check("X60 B8D2 later", "ul_srs", "6.50");
    /* The same log cut short, or with another version in front, gives nothing. */
    test_ms += HOLD_MS;
    cell(253, 154570);
    {
        char cut[256], other[256];
        snprintf(cut, sizeof cut, "%.*s", (int)strlen(B8D2_X60[0]) - 8, B8D2_X60[0]);
        snprintf(other, sizeof other, "000002%s", B8D2_X60[0] + 6);
        b8d2_hex(cut);
        b8d2_hex(other);
    }
    stats();
    check("X60 B8D2 cut short or version 2.0", "ul_pucch", "none");
    check("X60 B8D2 cut short or version 2.0", "ul_srs", "none");
    /* 1.1, payload version 5 in the high four bits, variant 1 (TDD n78). */
    test_ms += HOLD_MS;
    cell(610, 645024);
    b8d2_hex(B8D2_X53);
    stats();
    check("X53 B8D2 1.1 variant 1", "ul_pwr", "2.50");
    check("X53 B8D2 1.1 variant 1", "ul_srs", "4.62");
    /* 1.1, payload version 5 with variant 0 (FDD n28): PUSCH, PUCCH and SRS. */
    test_ms += HOLD_MS;
    cell(241, 152690);
    b8d2_hex(B8D2_X60_V11);
    stats();
    check("X60 B8D2 1.1 variant 0", "ul_pwr", "4.75");
    check("X60 B8D2 1.1 variant 0", "ul_pucch", "-1.75");
    check("X60 B8D2 1.1 variant 0", "ul_srs", "5.25");
    /* 1.1 PRACH (channel 4, 1 dB): ramping 17 -> 21 dBm under MTPL 24, then 58 dBm capped at MTPL 24. */
    test_ms += HOLD_MS;
    cell(275, 364884);
    b8d2_hex(B8D2_X53_PRACH_LO);
    stats();
    check("X53 B8D2 1.1 PRACH under MTPL", "nr_prach", "21.0");
    b8d2_hex(B8D2_X53_PRACH_CAP);
    stats();
    check("X53 B8D2 1.1 PRACH capped at MTPL", "nr_prach", "24.0");
    check("X53 B8D2 1.1 SRS beside PRACH", "ul_srs", "17.75");
    /* A 1.1 payload with another high-nibble version (6 instead of 5) is skipped. */
    test_ms += HOLD_MS;
    cell(610, 645024);
    {
        char other[sizeof B8D2_X53];
        memcpy(other, B8D2_X53, sizeof other);
        for (char *v = other; (v = strstr(v, "5a10100051")); v += 10) v[8] = '6';
        b8d2_hex(other);
    }
    stats();
    check("X53 B8D2 1.1, payload version 6", "ul_pwr", "none");
    check("X53 B8D2 1.1, payload version 6", "ul_srs", "none");
    return failed;
}
