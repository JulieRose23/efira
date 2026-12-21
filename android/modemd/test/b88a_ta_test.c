/*
 * b88a_ta_test.c: NR timing advance from B88A (NR5G MAC RACH Attempt), b88a() in diag_nr.h: version 3.12 (X70) keeps TA
 * at bit 1088 (no Msg2 grant
 * field before T-RNTI/TA, unlike 3.14 at bit 1120). Without the Msg2 bit set, or on a truncated log, no TA is taken.
 * Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/b88a_ta_test test/b88a_ta_test.c -lm && /tmp/b88a_ta_test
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
#ifndef HELPER_SOURCE
#define HELPER_SOURCE "../efira-diagd.c"
#endif
#include HELPER_SOURCE
#undef main

static int failed;

static void feed(unsigned code, int sim, const uint8_t *body, int n) {
    uint8_t *p = malloc((size_t)n + LOG_HEADER);
    memcpy(p + LOG_HEADER, body, (size_t)n);
    p[0] = (uint8_t)(n + LOG_HEADER); p[1] = (uint8_t)((n + LOG_HEADER) >> 8);
    p[2] = (uint8_t)code; p[3] = (uint8_t)(code >> 8);
    memset(p + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(sim, 1, p, n + LOG_HEADER);
    pthread_mutex_unlock(&lock);
    free(p);
}

static int unhex(const char *hex, uint8_t *out) {
    int n = 0;
    for (const char *s = hex; *s; ) {
        while (*s == ' ') s++;
        if (!*s) break;
        unsigned v = 0;
        sscanf(s, "%2x", &v);
        out[n++] = (uint8_t)v;
        s += 2;
    }
    return n;
}

/* Real B88A 3.12 logs from an X70, handover accesses with Msg1+Msg2 (mask 0x03, Msg3/Msg4 empty):
 * first on FDD (15 kHz, T-RNTI 0x4F50, TA 11), second on n78 TDD (30 kHz, T-RNTI 0x6A20, TA 21). */
static const char *V312_TA11 =
    "0c000300000000010100010200ff000000050003000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000411e000100001200c1011800"
    "6501770063007f007f0000004122000042220000000000000000000000000000"
    "421200000000504f0b0001000000000000000000180000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000";

static const char *V312_TA21 =
    "0c000300000000010100010000ff000000050003000101000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000d51d000100000900a5002c00"
    "ee0077006300720072000000d5210001d60d0001000000000000000000000000"
    "d60100010000206a1500010000000000000000002c0000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000";

/* Real B88A 3.5 logs from an X65: 124 bytes, Msg2 bit at 129:1, TA at 544:16 (byte 68). */
static const char *V35_NO_MSG2 =
    "050003000000000101000000ff00090200000100000100000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000000000000000000000";

static const char *V35_TA13 =
    "050003000000000101000000ff0000020f00010000010000a31e000100000900"
    "77000f007700770063007600a3220001a40e00010000000000000000a4020101"
    "00002a520d000101000000000000000000000000a40a0101c0004a0400000001"
    "000000000000000000000000a41a0001a40a0101a522010166560000";

static const char *V35_TA33 =
    "050003000000000101000000ff0008020700010000010000371c000100000900"
    "8d010e00000077006300820037200001380c0001000000000000000038000101"
    "0000b4552100010100000000000000000000000038080101c0004a0400000001"
    "00000000000000000000000000000000000000000000000000000000";

/* Real B88A 2.11 logs from an SM6375: 128 bytes, Msg2 bit at 185:1 (byte 23 bit 1),
 * T-RNTI at byte 70 (matches Msg4 at byte 124), TA at 576:16 (byte 72). */
static const char *V211_NO_MSG2 =
    "0b0002000000000000000000000000010100020000010101000001001a1d0001"
    "00001200ab0200000000770063007d001a2100001b2100000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000";

static const char *V211_TA2 =
    "0b000200000000000000000000000001010001000000010f000101002c120001"
    "00001100ef020b0000004c00390064002c1600012d1600010000000000000000"
    "2c1e00010000f9cc020001010000000000000000000000002c2601018005e703"
    "00000001022b0a600fc60000000000002d1a00012c260101330e0101f9cc0000";

static const char *V211_TA7 =
    "0b000200000000000000000000000001010003000000000300010100c7110001"
    "000011000e000600c8014c0039005900c7150001c81500010000000000000000"
    "c71d00010000733d070001010000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000";

static const char *V211_TA_OOB =
    "0b000200000000000000000000000001030003000002010300010100f5270001"
    "00001100650026005c002e007f008600f6030001f70300010000000000000000"
    "f60f0001050018c6cc7d02010000000000000000250000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000";

static char out[65536];

static void check(const char *what, const char *wanted) {
    char said[32] = "none";
    write_stats(out, sizeof out, 1);
    const char *at = strstr(out, "\"nr_ta\":");
    if (at) sscanf(at + 8, "%31[-0-9]", said);
    int ok = !strcmp(said, wanted);
    printf("%s %s: nr_ta %s%s%s\n", ok ? "ok  " : "FAIL", what, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

int main(void) {
    /* Minimal B825 3.4 (one cell on n3, PCI 582, ARFCN 372490) and B823 3.2 (PCell) so nr_ta has a serving cell. */
    uint8_t cfg[95] = { 4, 0, 3, 0 };
    cfg[12] = 2;             /* RRC state: CONNECTED */
    cfg[69] = 1;             /* 1 serving cell at offset 72 */
    cfg[72] = 0;             /* cc 0 */
    cfg[73] = 582 & 0xFF; cfg[74] = 582 >> 8;
    cfg[75] = 372490 & 0xFF; cfg[76] = (372490 >> 8) & 0xFF; cfg[77] = (372490 >> 16) & 0xFF;
    cfg[83] = 372490 & 0xFF; cfg[84] = (372490 >> 8) & 0xFF; cfg[85] = (372490 >> 16) & 0xFF;
    cfg[87] = 3;             /* band n3 */
    cfg[90] = 3;             /* 20 MHz */
    feed(0xB825, 1, cfg, (int)sizeof cfg);

    uint8_t pcell[49] = { 2, 0, 3, 0 };
    pcell[7] = 582 & 0xFF; pcell[8] = 582 >> 8;
    pcell[17] = 372490 & 0xFF; pcell[18] = (372490 >> 8) & 0xFF; pcell[19] = (372490 >> 16) & 0xFF;
    pcell[47] = 3;
    feed(0xB823, 1, pcell, (int)sizeof pcell);

    uint8_t p[256];
    int n = unhex(V312_TA11, p);

    /* Without the Msg2 bit (byte 19 bit 1): not taken. */
    p[19] &= (uint8_t)~2;
    feed(0xB88A, 1, p, n);
    check("B88A 3.12 without Msg2", "none");

    /* Truncated below 196 bytes: not taken. */
    p[19] |= 2;
    feed(0xB88A, 1, p, n - 1);
    check("B88A 3.12 truncated", "none");

    /* Full real packet: TA 11. */
    feed(0xB88A, 1, p, n);
    check("B88A 3.12 FDD TA 11", "11");

    /* Second real packet (n78 TDD): TA 21. */
    n = unhex(V312_TA21, p);
    feed(0xB88A, 1, p, n);
    check("B88A 3.12 TDD TA 21", "21");

    /* Real B88A 3.5 (X65): Msg2 absent, truncated, then TA 13 and TA 33. */
    memset(&sims[0].nr_ta, 0, sizeof sims[0].nr_ta);
    n = unhex(V35_NO_MSG2, p);
    feed(0xB88A, 1, p, n);
    check("B88A 3.5 without Msg2", "none");

    n = unhex(V35_TA13, p);
    feed(0xB88A, 1, p, n - 1);
    check("B88A 3.5 truncated", "none");

    feed(0xB88A, 1, p, n);
    check("B88A 3.5 TA 13", "13");

    n = unhex(V35_TA33, p);
    feed(0xB88A, 1, p, n);
    check("B88A 3.5 TA 33", "33");

    /* Real B88A 2.11 (SM6375): Msg2 absent, truncated, TA 2, TA 7, and out-of-range TA 32204 ignored. */
    memset(&sims[0].nr_ta, 0, sizeof sims[0].nr_ta);
    n = unhex(V211_NO_MSG2, p);
    feed(0xB88A, 1, p, n);
    check("B88A 2.11 without Msg2", "none");

    n = unhex(V211_TA2, p);
    feed(0xB88A, 1, p, n - 1);
    check("B88A 2.11 truncated", "none");

    feed(0xB88A, 1, p, n);
    check("B88A 2.11 TA 2", "2");

    n = unhex(V211_TA7, p);
    feed(0xB88A, 1, p, n);
    check("B88A 2.11 TA 7", "7");

    n = unhex(V211_TA_OOB, p);
    feed(0xB88A, 1, p, n);
    check("B88A 2.11 TA 32204 ignored", "7");

    /* Versions not yet seen in a log (diag_layouts.txt): the message mask's byte and the TA's place. Each made-up log
     * has Msg2 and a TA of its own; one byte short, none is taken. */
    static const struct { uint16_t major, minor; int length, mask, ta, value; } made_up[] = {
        { 1, 1, 104, 23, 64, 41 }, { 2, 6, 108, 23, 64, 42 }, { 3, 0, 100, 15, 56, 43 },
        { 3, 7, 164, 16, 108, 44 }, { 3, 16, 204, 19, 148, 45 },
    };
    for (size_t i = 0; i < sizeof made_up / sizeof made_up[0]; i++) {
        char what[48], wanted[16];
        memset(&sims[0].nr_ta, 0, sizeof sims[0].nr_ta);
        memset(p, 0, sizeof p);
        p[0] = (uint8_t)made_up[i].minor; p[2] = (uint8_t)made_up[i].major;
        p[made_up[i].mask] = 3;
        p[made_up[i].ta] = (uint8_t)made_up[i].value;
        snprintf(what, sizeof what, "B88A %d.%d truncated", made_up[i].major, made_up[i].minor);
        feed(0xB88A, 1, p, made_up[i].length - 1);
        check(what, "none");
        snprintf(what, sizeof what, "B88A %d.%d TA %d", made_up[i].major, made_up[i].minor, made_up[i].value);
        snprintf(wanted, sizeof wanted, "%d", made_up[i].value);
        feed(0xB88A, 1, p, made_up[i].length);
        check(what, wanted);
    }

    puts(failed ? "FAILED" : "b88a_ta_test: ok");
    return failed;
}
