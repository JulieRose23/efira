/*
 * lte_dl_test.c: Shannon helper per-second LTE downlink sums (0x02:0x12 -> 0x83 5 and 0x83 7) on real PHY records.
 * Covers unscheduled carrier snapshots with non-zero block counts, 16-bit NACK counts, physical 2 blocks/ms bound
 * against stale SCell counters, long-gap records, and the per-second 0x12 record tally word at offset 612.
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I android/modemd/test/host -o /tmp/lte_dl_test android/modemd/test/lte_dl_test.c && /tmp/lte_dl_test
 */
#include <sys/socket.h>
#ifndef SOCK_CLOEXEC
#define SOCK_CLOEXEC 0
#endif
#ifndef SO_PEERCRED
#define SO_PEERCRED 0
struct ucred { int pid, uid, gid; };
#define accept4(a, b, c, d) accept(a, b, c)
#endif
#define main helper_main
#include "../efira-sdmd.c"
#undef main

static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

#define TALLY_OFF (4 + 4 * (8 * LTE_DOWN_WORDS + 8))

static const Item *find_item(int radio, int number) {
    for (int i = 0; i < item_count; i++) {
        if (items[i].key == ((radio << 16) | (0x83 << 8) | number)) return &items[i];
    }
    return NULL;
}

static uint32_t item_u32(const Item *it, int off) {
    uint8_t w[4] = {0};
    for (int i = 0; i < 4; i++) if (off + i < it->len) w[i] = it->data[off + i];
    return rd32(w);
}

static uint32_t dl_word(const Item *it, int c, int k) {
    return item_u32(it, 4 + 4 * (c * LTE_DOWN_WORDS + k));
}

static uint32_t dl_covered(const Item *it, int c) {
    return item_u32(it, 4 + 4 * (8 * LTE_DOWN_WORDS + c));
}

static uint32_t mod_word(const Item *it, int c, int k) {
    return item_u32(it, 4 + 4 * (c * 5 + k));
}

static uint32_t ticks_for_ms(uint32_t ms) {
    return (uint32_t)(((uint64_t)ms * 32768u + 999u) / 1000u);
}

static int from_hex(const char *hex, uint8_t *out, int cap) {
    int n = 0;
    while (*hex && hex[1] && n < cap) {
        unsigned v = 0;
        for (int k = 0; k < 2; k++) {
            char c = hex[k];
            v = (v << 4) | (unsigned)(c >= '0' && c <= '9' ? c - '0' : (c >= 'a' && c <= 'f' ? c - 'a' + 10 : c - 'A' + 10));
        }
        out[n++] = (uint8_t)v;
        hex += 2;
    }
    return n;
}

static void reset_state(int major, int minor) {
    memset(lte_mods, 0, sizeof lte_mods);
    item_count = 0;
    sched_started = 0;
    icd_major = major;
    icd_minor = minor;
    packet_tick = 100000;
}

int main(void) {
    /* Real 43-byte PCell block (ICD 6.22): RB 0xFF, stale order0 2 (QPSK), ACK 25, NACK 0, RB counter 505. */
    static const char *REAL_UNSCHED =
        "00000000f9010000ffffff0200000019000000000000000000000000000000000000000000000000000000";
    /* Real 47-byte record (ICD 9.00, 0 SCells): RB 4, MCS 5/30, orders 2/4, ACK 75, NACK 321 (0x0141), BLER 8100. */
    static const char *REAL_WIDE_NACK =
        "a41f00008c3e000004051e020400004b00410100000000000000000000000000000000000000000000340000000000";
    /* Real 133-byte record (ICD 9.00, 2 SCells, 200 ms gap): PCell 422/45, SCell 1 stale 2571/666 (3237 > 2000), SCell 2 265/66. */
    static const char *REAL_STALE_SCELL =
        "84030000df4f0000401e1e06060000a6012d00000000000000000000000000000000000000000000000200"
        "02000000"
        "84030000e8d4020064090d020400000b0a9a02000000000000000000000000000000000000000000003200"
        "6c070000c0360000640e140406000009014200000000000000000000000000000000000000000000000a00";
    /* Real 133-byte record (ICD 7.03, 2 SCells, 4709 ms gap): PCell 1703/215, SCell 1 2816/277 (3093 <= 2*4709, rbc 139806), SCell 2 0/0. */
    static const char *REAL_LONG_GAP =
        "e8030000e75f010058000002020000a706d700000000000000000000000000000000000000000000000000"
        "02000000"
        "200300001e220200640a0804020000000b1501000000000000000000000000000000000000000000000000"
        "c409000000000000ffffffffff000000000000000000000000000000000000000000000000000000000000";
    /* Real 47-byte zero-block record (ICD 7.03, 0 SCells): RB 0xFF, ACK 0, NACK 0. */
    static const char *REAL_ZERO =
        "0000000000000000ffffff020200000000000000000000000000000000000000000000000000000000000000000000";

    uint8_t buf[256];
    const Item *it7, *it5;

    /* 1. Real RB=0xFF record with stale order0=2 counts ACK/NACK only, not snapshot RBs/MCS/orders/mods. */
    reset_state(6, 22);
    sched_turn(1000);
    int n = from_hex(REAL_UNSCHED, buf, sizeof buf);
    lte_dl_record(1, buf, n);
    packet_tick += ticks_for_ms(200);
    lte_dl_record(1, buf, n);
    sched_turn(2000);
    it7 = find_item(1, 7);
    it5 = find_item(1, 5);
    CHECK(it7 != NULL, "case 1: missing item 7");
    if (it7) {
        CHECK(dl_word(it7, 0, 0) == 0 && dl_word(it7, 0, 1) == 0, "case 1: scheduled snapshot counted %u/%u", dl_word(it7, 0, 0), dl_word(it7, 0, 1));
        CHECK(dl_word(it7, 0, 2) == 50 && dl_word(it7, 0, 3) == 0, "case 1: ack/nack %u/%u != 50/0", dl_word(it7, 0, 2), dl_word(it7, 0, 3));
        for (int k = 4; k < LTE_DOWN_WORDS; k++) CHECK(dl_word(it7, 0, k) == 0, "case 1: stale word %d = %u", k, dl_word(it7, 0, k));
        CHECK(dl_covered(it7, 0) == 0, "case 1: first-round covered %u != 0", dl_covered(it7, 0));
        CHECK(item_u32(it7, TALLY_OFF) == (1u | (2u << 1)), "case 1: tally %u != 5", item_u32(it7, TALLY_OFF));
    }
    CHECK(it5 != NULL, "case 1: missing item 5");
    if (it5) {
        for (int k = 0; k < 5; k++) CHECK(mod_word(it5, 0, k) == 0, "case 1: stale mod %d = %u", k, mod_word(it5, 0, k));
    }
    item_count = 0;
    packet_tick += ticks_for_ms(200);
    lte_dl_record(1, buf, n);
    sched_turn(3000);
    it7 = find_item(1, 7);
    CHECK(it7 != NULL && dl_word(it7, 0, 2) == 25 && dl_covered(it7, 0) >= 200, "case 1b: covered %u < 200", it7 ? dl_covered(it7, 0) : 0);

    /* 2. Real 16-bit NACK (ACK 75, NACK 321 = 0x0141, not truncated to 65). */
    reset_state(9, 0);
    sched_turn(1000);
    n = from_hex(REAL_WIDE_NACK, buf, sizeof buf);
    lte_dl_record(1, buf, n);
    sched_turn(2000);
    it7 = find_item(1, 7);
    CHECK(it7 != NULL, "case 2: missing item 7");
    if (it7) {
        CHECK(dl_word(it7, 0, 2) == 75 && dl_word(it7, 0, 3) == 321, "case 2: ack/nack %u/%u != 75/321", dl_word(it7, 0, 2), dl_word(it7, 0, 3));
    }

    /* 3. Physical 2 blocks/ms bound: real stale SCell (3237 blocks in 200 ms) dropped; real PCell/SCell 2 kept;
     *    real 4709 ms long-gap SCell (3093 blocks, rbc 139806) kept. */
    reset_state(9, 0);
    sched_turn(1000);
    n = from_hex(REAL_STALE_SCELL, buf, sizeof buf);
    lte_dl_record(1, buf, n);
    sched_turn(2000);
    it7 = find_item(1, 7);
    CHECK(it7 != NULL, "case 3a: missing item 7");
    if (it7) {
        CHECK(dl_word(it7, 0, 2) == 422 && dl_word(it7, 0, 3) == 45, "case 3a: PCell %u/%u != 422/45", dl_word(it7, 0, 2), dl_word(it7, 0, 3));
        CHECK(dl_word(it7, 1, 2) == 0 && dl_word(it7, 1, 3) == 0, "case 3a: stale SCell 1 counted %u/%u", dl_word(it7, 1, 2), dl_word(it7, 1, 3));
        CHECK(dl_word(it7, 2, 2) == 265 && dl_word(it7, 2, 3) == 66, "case 3a: SCell 2 %u/%u != 265/66", dl_word(it7, 2, 2), dl_word(it7, 2, 3));
    }
    reset_state(7, 3);
    sched_turn(1000);
    int nz = from_hex(REAL_ZERO, buf, sizeof buf);
    lte_dl_record(1, buf, nz);
    packet_tick += ticks_for_ms(4709);
    n = from_hex(REAL_LONG_GAP, buf, sizeof buf);
    lte_dl_record(1, buf, n);
    sched_turn(2000);
    it7 = find_item(1, 7);
    CHECK(it7 != NULL, "case 3b: missing item 7");
    if (it7) {
        CHECK(dl_word(it7, 0, 2) == 1703 && dl_word(it7, 0, 3) == 215, "case 3b: PCell %u/%u != 1703/215", dl_word(it7, 0, 2), dl_word(it7, 0, 3));
        CHECK(dl_word(it7, 1, 2) == 2816 && dl_word(it7, 1, 3) == 277, "case 3b: long-gap SCell 1 dropped %u/%u", dl_word(it7, 1, 2), dl_word(it7, 1, 3));
    }

    /* 4. Real zero-block record sets tally to 3 (1 record); quiet next second sets tally to 1 (0 records);
     *    truncated packet ignored; ACK=0xFFFF counts record without blocks. */
    reset_state(7, 3);
    sched_turn(1000);
    nz = from_hex(REAL_ZERO, buf, sizeof buf);
    lte_dl_record(1, buf, nz);
    sched_turn(2000);
    it7 = find_item(1, 7);
    CHECK(it7 != NULL && item_u32(it7, TALLY_OFF) == (1u | (1u << 1)), "case 4a: tally %u != 3", it7 ? item_u32(it7, TALLY_OFF) : 0);
    item_count = 0;
    sched_turn(3000);
    it7 = find_item(1, 7);
    CHECK(it7 != NULL && item_u32(it7, TALLY_OFF) == 1u, "case 4b: tally %u != 1", it7 ? item_u32(it7, TALLY_OFF) : 0);
    item_count = 0;
    lte_dl_record(1, buf, 10);
    sched_turn(4000);
    it7 = find_item(1, 7);
    CHECK(it7 != NULL && item_u32(it7, TALLY_OFF) == 1u, "case 4c: truncated tally %u != 1", it7 ? item_u32(it7, TALLY_OFF) : 0);
    item_count = 0;
    buf[15] = 0xff; buf[16] = 0xff; buf[17] = 0xff; buf[18] = 0xff;
    lte_dl_record(1, buf, nz);
    sched_turn(5000);
    it7 = find_item(1, 7);
    CHECK(it7 != NULL && item_u32(it7, TALLY_OFF) == (1u | (1u << 1)), "case 4d: 0xFFFF tally %u != 3", it7 ? item_u32(it7, TALLY_OFF) : 0);

    printf(failures ? "%d failed\n" : "lte_dl_test: all passed\n", failures);
    return failures != 0;
}
