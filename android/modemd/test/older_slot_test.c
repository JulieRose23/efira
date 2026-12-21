/*
 * older_slot_test.c: the Shannon helper's reading of NR slot records from the older interface (v33; older_widen(),
 * sched_record() in efira-sdmd.c). Records from an Exynos 2200 (ICD 7.00) in SA on vodafone.de, n3 plus an
 * n78 SCell: records 5, 6 and 3 are four bytes shorter than the newer interface's, the word at 4 is the carrier mark
 * (0 PCell, 5 SCell), and 1 has no head. Also record 1 of interface 7.03 (Exynos 5300, 60 bytes). Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/older_slot_test android/modemd/test/older_slot_test.c && /tmp/older_slot_test
 * Given a file of stream frames ([u64 ms][u32 length][frame] each), it replays the file
 * through the helper's packet() and prints each carrier's assignments, RBs and Mbit/s per second; a second file name
 * receives the helper's items after each second, for the app's decoder.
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

/* Record 1 as an Exynos 5300 sent it. */
#define INTERFACE_703 "01000000405a0000000000001300140006000300010000000e000000ff00ff001800ff000f00ff001a00ff001a000000010000000000000001000000"

static int failures = 0;
#define CHECK(cond, ...) do { if (!(cond)) { failures++; printf("FAIL %s:%d: ", __FILE__, __LINE__); printf(__VA_ARGS__); printf("\n"); } } while (0)

static int unhex(const char *s, uint8_t *out) {
    int n = 0;
    for (; s[0] && s[1]; s += 2) { unsigned v; sscanf(s, "%2x", &v); out[n++] = (uint8_t)v; }
    return n;
}

static void feed(const char *hex) {
    uint8_t b[64];
    int n = unhex(hex, b);
    uint32_t id = rd32(b);
    if (id == 1) nr_power_record(0, b, n); else sched_record(0, id, b, n);
}

static uint32_t word(const Item *it, int at);
static const Item *kept(int radio, int group, int number) {
    for (int i = 0; i < item_count; i++) if (items[i].key == ((radio << 16) | (group << 8) | number)) return &items[i];
    return NULL;
}
static const Item *item(int number) { return kept(0, 0x83, number); }

/* A common packet (0xF1 / 0xF2) as the modem sends it. */
static void common(int radio, int command, const char *body) {
    uint8_t p[1024] = {0x7f};
    int n = unhex(body, p + 15);
    p[8] = 0xa1;
    p[9] = (uint8_t)((radio << 5) | 0x01);
    p[10] = (uint8_t)command;
    p[15 + n] = 0x7e;
    packet(p, 16 + n);
}

/* Runs the clock to the end of the second and returns the CSI-RS SINR's count and sum for [chains]. */
static void csi(int64_t *second, int chains, int *count, int *sum) {
    *second += 1000;
    sched_turn(*second);
    *count = (int)word(item(9), 4 + 8 * (chains - 1));
    *sum = (int)word(item(9), 8 + 8 * (chains - 1));
}

static uint32_t word(const Item *it, int at) {
    uint8_t w[4] = {0};
    for (int i = 0; it && i < 4; i++) if (at + i < it->len) w[i] = it->data[at + i];
    return rd32(w);
}

/* Where the words of PHY carrier [phy] begin in item 12; past the item's end (read as zeros) if it is not listed. */
static int place(const Item *it, uint32_t phy) {
    for (uint32_t n = 0; n < word(it, 4); n++) if (word(it, 8 + 4 * CC_DOWN * (int)n) == phy) return 8 + 4 * CC_DOWN * (int)n + 4;
    return 100000;
}

/* Writes the helper's items as a "state" answer would: "T ms", then "I radio group command age hex" per item. Ages
 * count in stream time, a second at a time (the helper itself stamps items by the clock). */
static void dump_items(FILE *out, int64_t ms, int64_t window_began) {
    static int64_t changed[MAX_ITEMS];
    fprintf(out, "T %lld\n", (long long)ms);
    for (int i = 0; i < item_count; i++) {
        const Item *it = &items[i];
        if (it->at >= window_began || !changed[i]) changed[i] = ms;
        fprintf(out, "I %d %d %d %lld ", it->key >> 16, (it->key >> 8) & 0xff, it->key & 0xff, (long long)(ms - changed[i]));
        for (int k = 0; k < it->len; k++) fprintf(out, "%02x", it->data[k]);
        fprintf(out, "\n");
    }
}

/* Replays the stream through packet(), a line per second; with [items_path], dumps the items after each second. */
static int replay(const char *path, const char *items_path) {
    FILE *f = fopen(path, "rb");
    if (!f) { perror(path); return 1; }
    FILE *held = items_path ? fopen(items_path, "w") : NULL;
    int64_t window_began = mono_ms();
    static uint8_t frame[70000];
    int64_t first = 0, turned = 0;
    uint64_t grants[NR_CCS] = {0};
    for (;;) {
        uint8_t head[12];
        if (fread(head, 1, 12, f) != 12) break;
        int64_t ms = 0;
        for (int i = 7; i >= 0; i--) ms = (ms << 8) | head[i];
        uint32_t n = rd32(head + 8);
        if (n > sizeof frame || fread(frame, 1, n, f) != n) break;
        if (!first) { first = turned = ms; sched_turn(ms); }
        if (ms - turned >= 1000) {
            sched_turn(ms);
            turned = ms;
            const Item *cc = item(12);
            printf("%4d s", (int)((ms - first) / 1000));
            for (int k = 0; cc && k < NR_CCS; k++) {
                int at = place(cc, (uint32_t)k);
                uint32_t n5 = word(cc, at), rbs = word(cc, at + 4), blocks = word(cc, at + 32), bad = word(cc, at + 40), kbit = word(cc, at + 44);
                grants[k] += n5;
                if (n5 || blocks) printf("  cc%d: %4u grants %5.1f RB %4u blocks %3u bad %6.1f Mbit/s", k, n5, n5 ? (double)rbs / n5 : 0.0, blocks, bad, kbit / 1000.0);
            }
            const Item *up = item(2);
            if (up && word(up, 4)) printf("  up: %u grants", word(up, 4));
            printf("\n");
            if (held) { dump_items(held, ms - first, window_began); window_began = mono_ms(); }
        }
        packet(frame, (int)n);
    }
    fclose(f);
    if (held) fclose(held);
    printf("assignments by carrier:");
    for (int k = 0; k < NR_CCS; k++) printf(" %llu", (unsigned long long)grants[k]);
    printf("\n");
    return 0;
}

int main(int argc, char **argv) {
    if (argc > 1) return replay(argv[1], argc > 2 ? argv[2] : NULL);

    int64_t second = 1000;
    sched_turn(second);   /* the first call only starts the window */
    /* PCell (n3, 20 MHz): 106, 82 and 106 RB at MCS 17, 16 and 16, 64QAM; its blocks decoded, on two layers. */
    feed("05000000000000004181961991ff1f003100041080000000ab011800");
    feed("05000000000000004181961991fc0f0010000610800000004b011800");
    feed("05000000000000004181961991ff1f001000071080000000ab011800");
    feed("060000000000000083c0000048800100ff0f0000000000000000000000000000000000001000000002000000eb000000");
    feed("0600000000000000c4c0000058c00100ff3f0000000000000000000000000000000000001100000002000000eb000000");
    /* SCell (n78, 80 MHz), mark 5: 217, 169 and 217 RB at MCS 19, 19 and 18, 64QAM; two blocks decoded. */
    feed("05000000050000004181961991ff1f0033000a1fc801000067031800");
    feed("05000000050000004181961991ff030233000c10c0010000a7021800");
    feed("05000000050000004181961991ff1f0032000e10d001000067031800");
    feed("060000000500000048c1400088900300ffffff0f0000000000000000000000000000000012000000020000005e000000");
    feed("060000000500000089c1200068d00200ffff3f000000000000000000000000000000000013000000020000005e000000");
    /* Three uplink grants: MCS 25, 17 and 12. */
    feed("030000000000000041819619a07200041900010000000004");
    feed("030000000000000041819619a0ef000c1131010080010004");
    feed("030000000000000041819619a06d07040c02010000000004");
    /* Debug statistics: one with PUSCH 20 dBm and PUCCH 1 dBm, one with no power (0xFF). */
    feed("0100000004fb0501010000000c000000ff00ff001400ff000100ff00ff00ff00170000000f0000001200000002000000");
    feed("0100000003ff0001010000000b000000ff00ff00ff00ff00ff00ff00ff00ff00ff000000110000000000000002000000");
    second += 1000;
    sched_turn(second);

    const Item *down = item(1), *cc = item(12), *up = item(2), *power = item(6);
    CHECK(down && cc && up && power, "items missing");
    if (!down || !cc || !up || !power) return 1;
    /* Totals: six assignments, 899 RB, no failed block, three of the assignments on the PCell. */
    CHECK(word(down, 4) == 6, "assignments %u", word(down, 4));
    CHECK(word(down, 8) == 106 + 82 + 106 + 217 + 169 + 217, "RB sum %u", word(down, 8));
    CHECK(word(down, 12) == 17 + 16 + 16 + 19 + 19 + 18, "MCS sum %u", word(down, 12));
    CHECK(word(down, 24) == 6 && word(down, 28) == 0, "64QAM %u 256QAM %u", word(down, 24), word(down, 28));
    CHECK(word(down, 36) == 4 && word(down, 44) == 0, "blocks %u failed %u", word(down, 36), word(down, 44));
    CHECK(word(down, 40) == 8, "layers summed %u", word(down, 40));
    CHECK(word(down, 52) == 3, "the primary cell's assignments %u", word(down, 52));
    /* By carrier: the PCell's number 0, the mark 5 the SCell's. */
    int P = place(cc, 0), S = place(cc, 5);
    CHECK(word(cc, 4) == 2, "%u carriers", word(cc, 4));
    CHECK(word(cc, P) == 3 && word(cc, P + 4) == 106 + 82 + 106, "primary %u assignments, %u RB", word(cc, P), word(cc, P + 4));
    CHECK(word(cc, S) == 3 && word(cc, S + 4) == 217 + 169 + 217, "SCell %u assignments, %u RB", word(cc, S), word(cc, S + 4));
    CHECK(word(cc, P + 32) == 2 && word(cc, S + 32) == 2, "blocks %u and %u", word(cc, P + 32), word(cc, S + 32));
    /* 98376 + 114776 and 233608 + 184424 bits, in whole kbit per block. */
    CHECK(word(cc, P + 44) == 98 + 114, "primary kbit %u", word(cc, P + 44));
    CHECK(word(cc, S + 44) == 233 + 184, "SCell kbit %u", word(cc, S + 44));
    CHECK(word(up, 4) == 3 && word(up, 8) == 3 && word(up, 12) == 25 + 17 + 12, "grants %u, of them new %u, MCS sum %u", word(up, 4), word(up, 8), word(up, 12));
    /* Power: PUSCH 20 once, PUCCH 1 once, no SRS. */
    CHECK(word(power, 4) == 1 && word(power, 8) == 20 && word(power, 12) == 20, "PUSCH %u / %u / %u", word(power, 4), word(power, 8), word(power, 12));
    CHECK(word(power, 16) == 1 && word(power, 20) == 1, "PUCCH %u / %u", word(power, 16), word(power, 20));
    CHECK(word(power, 28) == 0, "SRS %u", word(power, 28));

    /* The newer interface's 32-byte assignment still reads right: carrier 2 (byte 4). */
    feed("050000000200000000000000598195161100100000000610c000000023000800");
    second += 1000;
    sched_turn(second);
    cc = item(12);
    P = place(cc, 0);
    S = place(cc, 2);
    CHECK(word(cc, S) == 1 && word(cc, S + 4) == 8 && word(cc, P) == 0, "a Pixel's assignment: SCell %u, %u RB; primary %u", word(cc, S), word(cc, S + 4), word(cc, P));

    /* Interface 7.03's record 1: SINR 19, 20, 6 and 3 dB on the receivers, rank 2, CQI 14 — not rank 7 from the
     * third receiver's 6 dB. PUSCH, PUCCH and SRS at 24, 15 and 26 dBm. */
    feed(INTERFACE_703);
    second += 1000;
    sched_turn(second);
    cc = item(12);
    power = item(6);
    P = place(cc, 0);
    CHECK(word(cc, P + 48) == 2 && word(cc, 4) == 1, "7.03: rank %u, %u carriers", word(cc, P + 48), word(cc, 4));
    CHECK(word(power, 40) == 2 && word(power, 44) == 2 && word(power, 48) == 14, "7.03: rank %u, layout %u, CQI %u", word(power, 40), word(power, 44), word(power, 48));
    /* Each carrier's CQI follows its rank. */
    CHECK(word(cc, P + 52) == 14, "7.03: CQI by carrier %u", word(cc, P + 52));
    CHECK(word(power, 4) == 1 && word(power, 8) == 24, "7.03: PUSCH %u / %u", word(power, 4), word(power, 8));
    CHECK(word(power, 16) == 1 && word(power, 20) == 15, "7.03: PUCCH %u / %u", word(power, 16), word(power, 20));
    CHECK(word(power, 28) == 1 && word(power, 32) == 26, "7.03: SRS %u / %u", word(power, 28), word(power, 32));
    /* A record of an unknown length gives nothing. */
    feed(INTERFACE_703 "00000000");
    second += 1000;
    sched_turn(second);
    CHECK(word(item(12), 4) == 0 && word(item(6), 4) == 0 && word(item(6), 48) == 0, "an unknown length was read");

    /* Interface 9.00's, 56 bytes: rank 4, CQI 9 and 23 dBm on each channel. Item 6's CQI word stays 0 there: the app
     * takes the primary cell's from 0xF2 28, else the carrier's in item 12. */
    feed("01000000b0eb010000000000080a080a0300000009000000170000001700000017000000170000001a000000010000000000000002000000");
    second += 1000;
    sched_turn(second);
    CHECK(word(item(12), place(item(12), 0) + 48) == 4 && word(item(6), 40) == 4, "9.00: rank %u", word(item(6), 40));
    CHECK(word(item(6), 8) == 23 && word(item(6), 20) == 23 && word(item(6), 32) == 23 && word(item(6), 48) == 0, "9.00: powers or CQI");
    CHECK(word(item(12), place(item(12), 0) + 52) == 9 && word(item(12), 4) == 1, "9.00: CQI by carrier %u", word(item(12), place(item(12), 0) + 52));
    /* The second carrier's (byte 4 = 2): rank 1, CQI 15. A CQI of 0 is none reported, and keeps the one before. */
    feed("0100000002eb010000000000080a080a000000000f000000000000000000000000000000000000001a000000010000000000000002000000");
    feed("0100000002eb010000000000080a080a0000000000000000000000000000000000000000000000001a000000010000000000000002000000");
    second += 1000;
    sched_turn(second);
    S = place(item(12), 2);
    CHECK(word(item(12), 4) == 1 && word(item(12), S + 52) == 15 && word(item(12), S + 48) == 1, "9.00: the SCell's CQI %u, rank %u", word(item(12), S + 52),
          word(item(12), S + 48));

    /* CSI-RS SINR (0xF1 10). 7.03 packs four 7-bit SINRs and the index into a word: −6, −14, −4 and −2 dB, then three
     * unused references. 7.00's elements begin four bytes earlier: 3, −2, −1 and −1 dB, and 7 and 7 dB. 9.00's: −6, −5,
     * −5 and −10 dB. */
    int n, sum;
    common(0, 0xf1, "0a00000010e40000000000007a39df0f000000100000002000000030");
    csi(&second, 4, &n, &sum);
    CHECK(n == 1 && sum == -2 && word(item(9), 4) == 0 && word(item(9), 36) == 1, "7.03: CSI-SINR %d / %d, one chain %u", n, sum, word(item(9), 4));
    common(0, 0xf1, "0a0000000000000003feffff00000000000000000100000000000000020000000000000003000000");
    csi(&second, 4, &n, &sum);
    CHECK(n == 1 && sum == 3 && word(item(9), 4) == 0, "7.00: CSI-SINR %d / %d, one chain %u", n, sum, word(item(9), 4));
    common(0, 0xf1, "0a000000000000000707000000000000000000000100000000000000020000000000000003000000");
    csi(&second, 2, &n, &sum);
    CHECK(n == 1 && sum == 7, "7.00: two chains %d / %d", n, sum);
    common(0, 0xf1, "0a0000000000000000000000fafbfbf60100000000000000000000000000000000000000000000000000000000");
    csi(&second, 4, &n, &sum);
    CHECK(n == 0, "a 45-byte record was read");
    common(0, 0xf1, "0a0000000000000000000000fafbfbf601000000000000000000000000000000000000000000000000000000");
    csi(&second, 4, &n, &sum);
    CHECK(n == 1 && sum == -5, "9.00: CSI-SINR %d / %d", n, sum);

    /* 0xF2's numbers by interface: 7.03's RRC state is 66, its 28, 42, 52 and 62 are other records. */
    int64_t last = next_number;
    common(1, 0xf2, "420000000401");
    common(0, 0xf2, "1c0000000000000000000000040000000100000088ff0000010000000000fc000000");
    common(0, 0xf2, "2a00000000000000000000004400380000000000000000000000000000000000");
    common(1, 0xf2, "34000000010074d5f2d69ad816d72c0158022c0158020a000000");
    common(0, 0xf2, "3e0000008f880d00a1a6020000");
    CHECK(word(kept(1, 0x82, 66), 4) == 0x104, "7.03: RRC state %x", word(kept(1, 0x82, 66), 4));
    CHECK(!kept(0, 0x82, 28) && !kept(0, 0x82, 42) && !kept(1, 0x82, 52), "7.03: another record was kept");
    CHECK(next_number == last, "7.03: another record went to the ring");
    /* The C-RNTI: 75 on 7.03, 55 on 7.00, 62 on 9.00. */
    common(1, 0xf2, "4b000000016bb3");
    common(1, 0xf2, "3700000001c451");
    common(1, 0xf2, "3e00000001f780");
    CHECK(next_number == last + 3, "%d C-RNTIs kept", (int)(next_number - last));
    common(1, 0xf2, "340000000401");
    CHECK(word(kept(1, 0x82, 52), 4) == 0x104, "9.00: RRC state %x", word(kept(1, 0x82, 52), 4));
    /* Some 9.00 firmware: 584 bytes under 28 instead of the 37 of the statistics, the RRC state 50 and the C-RNTI 60,
     * which is a band's record elsewhere (before the first 28, and after one of 37). */
    last = next_number;
    common(1, 0xf2, "3c0000004e0001");
    common(1, 0xf2, "320000000401");
    CHECK(next_number == last && !kept(1, 0x82, 50), "a band's record was taken for a C-RNTI, or 50 for the RRC state");
    char first[2 * 584 + 1];
    memset(first, '0', sizeof first - 1);
    first[sizeof first - 1] = 0;
    memcpy(first, "1c", 2);
    common(0, 0xf2, first);
    CHECK(!kept(0, 0x82, 28), "584 bytes were taken for the downlink statistics");
    common(1, 0xf2, "3c000000012f36");
    common(1, 0xf2, "320000000401");
    CHECK(next_number == last + 1 && word(kept(1, 0x82, 50), 4) == 0x104, "mid-2025: no C-RNTI or RRC state");
    common(0, 0xf2, "1c00000000010000000000000000000000000000000000000000000000000000000c000100");
    CHECK(kept(0, 0x82, 28), "the 37-byte statistics were not kept");
    common(1, 0xf2, "3c0000004e0001");
    CHECK(next_number == last + 1, "a band's record was taken for a C-RNTI");
    /* 7.03's SCells' configurations, 0xF2 183: 588 bytes; another length is another record. */
    char table[2 * 588 + 1];
    memset(table, '0', sizeof table - 1);
    table[sizeof table - 1] = 0;
    memcpy(table, "b700000001", 10);
    table[2 * 584] = 0;
    common(1, 0xf2, table);
    CHECK(!kept(1, 0x82, 183), "a 584-byte 183 was kept");
    table[2 * 584] = '0';
    common(1, 0xf2, table);
    CHECK(kept(1, 0x82, 183) && word(kept(1, 0x82, 183), 4) == 1, "7.03: the SCells' configurations were not kept");

    /* Interface 6.22 (Exynos 5123): 40-byte F1 6 (no layers word), 52-byte F1 1 (zero-extended i16 powers,
     * rank and CQI at 12 and 16; idle record with CQI 0 must not emit rank 1), 24-byte packed F1 10, and 0xF2
     * 126 (872 B serving list), 141 (44 B primary config), 123 (5 B RRC state). */
    feed("05000000204401005141ef121104000000000f100000000023000800");
    feed("06000000502801000fc1000210e400004200000000000000000000000000000000000000bc010000");
    feed("06000000c0e10000cf00000000880000000000000000000000000000000000000000000013010000");
    /* Idle 52-byte F1 1 (SINR -30, CQI 0, rank 0) alone in a second: must leave rank 0. */
    feed("01000000e2ffe2ffe2ffe2ff00000000000000000000000000000000000000000000000000000000000000000000000000000000");
    second += 1000;
    sched_turn(second);
    down = item(1); cc = item(12); power = item(6);
    P = place(cc, 0);
    CHECK(word(down, 36) == 2 && word(down, 40) == 0 && word(down, 44) == 1 && word(down, 48) == 58,
          "6.22 F1 6: blocks %u layers %u failed %u kbit %u", word(down, 36), word(down, 40), word(down, 44), word(down, 48));
    CHECK(word(cc, P + 32) == 2 && word(cc, P + 36) == 0 && word(cc, P + 40) == 1 && word(cc, P + 44) == 58,
          "6.22 cc0 F1 6: blocks %u layers %u failed %u kbit %u", word(cc, P + 32), word(cc, P + 36), word(cc, P + 40), word(cc, P + 44));
    CHECK(word(power, 40) == 0 && word(power, 44) == 3 && word(power, 48) == 0,
          "6.22 idle F1 1: rank %u layout %u cqi %u", word(power, 40), word(power, 44), word(power, 48));
    /* Active 52-byte F1 1: rank 4 (3), CQI 12, PUSCH 18 dBm, PUCCH -1 dBm (0x0000FFFF), SRS 21 dBm. */
    feed("010000000c0012000c000b00030000000c0000000600000012000000ffff00001500000017000000030000001800000004000000");
    second += 1000;
    sched_turn(second);
    cc = item(12); power = item(6);
    P = place(cc, 0);
    CHECK(word(power, 40) == 4 && word(power, 44) == 3 && word(power, 48) == 12,
          "6.22 active F1 1: rank %u layout %u cqi %u", word(power, 40), word(power, 44), word(power, 48));
    CHECK(word(power, 4) == 1 && (int32_t)word(power, 8) == 18 && word(power, 16) == 1 && (int32_t)word(power, 20) == -1 &&
          word(power, 28) == 1 && (int32_t)word(power, 32) == 21,
          "6.22 powers: PUSCH %u/%d PUCCH %u/%d SRS %u/%d",
          word(power, 4), (int32_t)word(power, 8), word(power, 16), (int32_t)word(power, 20), word(power, 28), (int32_t)word(power, 32));
    CHECK(word(cc, P + 48) == 4 && word(cc, P + 52) == 12, "6.22 cc0 rank %u cqi %u", word(cc, P + 48), word(cc, P + 52));
    /* 24-byte packed CSI-RS SINR (0xF1 10): two chains (+4, +6 -> best 6) and (-1, +2 -> best 2). */
    common(0, 0xf1, "0a0000000000000004030000000000100000002000000030");
    common(0, 0xf1, "0a000000000000007f010000000000100000002000000030");
    csi(&second, 2, &n, &sum);
    CHECK(n == 2 && sum == 8 && word(item(9), 36) == 1, "6.22 CSI-SINR %d / %d", n, sum);
    /* 6.22 0xF2 metrics: 126 (872 B), 141 (44 B), 123 (5 B); wrong lengths skipped. */
    char list622[2 * 872 + 1];
    memset(list622, '0', sizeof list622 - 1);
    list622[sizeof list622 - 1] = 0;
    memcpy(list622, "7e00000001000000540200004c7606000100", 36);
    list622[2 * 100] = 0;
    common(0, 0xf2, list622);
    CHECK(!kept(0, 0x82, 126), "6.22: short 126 was kept");
    list622[2 * 100] = '0';
    common(0, 0xf2, list622);
    CHECK(kept(0, 0x82, 126) && word(kept(0, 0x82, 126), 8) == 596, "6.22: 872-byte 126 was not kept");
    common(0, 0xf2, "8d0000000f0000000f000000010000000f00000003000000dce105004c7606000000000000000000");
    CHECK(!kept(0, 0x82, 141), "6.22: 40-byte 141 was kept");
    common(0, 0xf2, "8d0000000f0000000f000000010000000f00000003000000dce105004c760600000000000000000000000000");
    CHECK(kept(0, 0x82, 141) && word(kept(0, 0x82, 141), 4) == 15, "6.22: 44-byte 141 was not kept");
    common(0, 0xf2, "7b0000000401");
    CHECK(!kept(0, 0x82, 123), "6.22: 6-byte 123 was kept");
    common(0, 0xf2, "7b00000004");
    CHECK(kept(0, 0x82, 123) && word(kept(0, 0x82, 123), 4) == 4, "6.22: 5-byte 123 was not kept");

    /* LTE 0x12 (lte_dl_record): uninitialized buffer memory past sc_cnt = 0 ("SKYWORKS_SKY53738_11_MSEL0") must not
     * be counted as SCell 0 (which otherwise yields 14182 fake blocks and 75 RBs). */
    uint8_t lte12[90] = {0};
    unhex("b00400001a0000000303000200000007000100000000000000000000000000000000000000000000000000", lte12);
    /* sc_cnt = 0 at 43..46, garbage ASCII at 47..89. */
    unhex("0002534b59574f524b535f534b5935333733385f31315f4d53454c30000000000000000000000000000000", lte12 + 47);
    lte_dl_record(1, lte12, sizeof lte12);
    second += 1000;
    sched_turn(second);
    const Item *lte7 = kept(1, 0x83, 7);
    CHECK(lte7 && word(lte7, 4) == 1 && word(lte7, 12) == 7 && word(lte7, 16) == 1,
          "LTE 0x12 PCell: recs %u ok %u bad %u", word(lte7, 4), word(lte7, 12), word(lte7, 16));
    CHECK(word(lte7, 4 + 4 * LTE_DOWN_WORDS) == 0 && word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 2)) == 0,
          "LTE 0x12 past sc_cnt=0 counted SCell0: recs %u ok %u",
          word(lte7, 4 + 4 * LTE_DOWN_WORDS), word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 2)));
    /* With sc_cnt = 1 at 43..46 and a real SCell 0 block, SCell 0 is counted. */
    lte12[43] = 1;
    unhex("4006000078030000581d00020000000f000300000000000000000000000000000000000000000000000000", lte12 + 47);
    lte_dl_record(1, lte12, sizeof lte12);
    second += 1000;
    sched_turn(second);
    lte7 = kept(1, 0x83, 7);
    CHECK(word(lte7, 4 + 4 * LTE_DOWN_WORDS) == 1 && word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 1)) == 88 &&
          word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 2)) == 15 && word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 3)) == 3,
          "LTE 0x12 sc_cnt=1 SCell0: recs %u rbs %u ok %u bad %u",
          word(lte7, 4 + 4 * LTE_DOWN_WORDS), word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 1)),
          word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 2)), word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 3)));

    /* v52: 0xF1 5 active DL BWP per PHY carrier appended after the carrier records of item 0x83 12. */
    uint8_t dci5[32] = {0};
    wr32(dci5, 5);
    dci5[4] = 0; wr32(dci5 + 16, 1u << 4); dci5[20] = 12; dci5[28] = 40 << 2; dci5[30] = 6 << 2;
    sched_record(0, 5, dci5, sizeof dci5);
    dci5[4] = 2; wr32(dci5 + 16, 2u << 4);
    sched_record(0, 5, dci5, sizeof dci5);
    dci5[4] = 4; wr32(dci5 + 16, 0u << 4);
    sched_record(0, 5, dci5, sizeof dci5);
    second += 1000;
    sched_turn(second);
    const Item *cc12 = item(12);
    CHECK(cc12 && word(cc12, 4) == 3, "v52 item 12 listed=%u", cc12 ? word(cc12, 4) : 0);
    CHECK(cc12 && word(cc12, 8 + 60 * 3 + 0) == 2 && word(cc12, 8 + 60 * 3 + 4) == 3 && word(cc12, 8 + 60 * 3 + 8) == 1,
          "v52 item 12 BWP tail: %u %u %u", word(cc12, 8 + 60 * 3 + 0), word(cc12, 8 + 60 * 3 + 4), word(cc12, 8 + 60 * 3 + 8));

    /* v52: 0xF1 10 per-antenna CSI-RS SINR appended at offset 40..71 of item 0x83 9 (44B interface 9.00 & 28B 7.03). */
    uint8_t csi44[44] = {0};
    wr32(csi44, 10);
    csi44[12] = (uint8_t)14; csi44[13] = (uint8_t)15; csi44[14] = (uint8_t)14; csi44[15] = (uint8_t)16;
    csi_sinr_record(0, csi44, sizeof csi44);
    uint8_t csi28[28] = {0};
    wr32(csi28, 10);
    /* Packed 7-bit signed SINRs: RX0=-6 (0x7a), RX1=-3 (0x7d), RX2=-8 (0x78), RX3=-2 (0x7e). */
    wr32(csi28 + 12, 0x7au | (0x7du << 7) | (0x78u << 14) | (0x7eu << 21));
    csi_sinr_record(0, csi28, sizeof csi28);
    second += 1000;
    sched_turn(second);
    const Item *csi9 = item(9);
    CHECK(csi9 && word(csi9, 28) == 2 && (int32_t)word(csi9, 32) == 14 && word(csi9, 36) == 1,
          "v52 item 9 best: cnt=%u sum=%d flag=%u", csi9 ? word(csi9, 28) : 0, csi9 ? (int32_t)word(csi9, 32) : 0, csi9 ? word(csi9, 36) : 0);
    CHECK(csi9 && word(csi9, 40) == 2 && (int32_t)word(csi9, 44) == 8 &&
          word(csi9, 48) == 2 && (int32_t)word(csi9, 52) == 12 &&
          word(csi9, 56) == 2 && (int32_t)word(csi9, 60) == 6 &&
          word(csi9, 64) == 2 && (int32_t)word(csi9, 68) == 14,
          "v52 item 9 per-RX: (%u,%d) (%u,%d) (%u,%d) (%u,%d)",
          word(csi9, 40), (int32_t)word(csi9, 44), word(csi9, 48), (int32_t)word(csi9, 52),
          word(csi9, 56), (int32_t)word(csi9, 60), word(csi9, 64), (int32_t)word(csi9, 68));

    /* v52: 0xF2 47 length guard (5B/6B kept, 8B rejected), plus 588B 0xF2 56 (7.03) and 0xF2 176 (7.02). */
    item_count = 0;
    common(0, 0xf2, "2f00000001000000");
    CHECK(!kept(0, 0x82, 47), "v52: 8-byte 0xF2 47 was kept");
    common(0, 0xf2, "2f00000004");
    CHECK(kept(0, 0x82, 47) && word(kept(0, 0x82, 47), 4) == 4, "v52: 5-byte 0xF2 47 was not kept");
    char sc588[2 * 588 + 1];
    memset(sc588, '0', sizeof sc588 - 1);
    sc588[sizeof sc588 - 1] = 0;
    memcpy(sc588, "b000000001000000", 16);
    common(0, 0xf2, sc588);
    CHECK(kept(0, 0x82, 176) && word(kept(0, 0x82, 176), 4) == 1, "v52: 588-byte 0xF2 176 was not kept");
    memcpy(sc588, "3800000001000000", 16);
    common(0, 0xf2, sc588);
    CHECK(kept(0, 0x82, 56) && word(kept(0, 0x82, 56), 4) == 1, "v52: 588-byte 0xF2 56 was not kept");

    /* v52: 0xF1 11 UL Layer ignored on ICD 6.07..6.19 (DMRS start symbol occupied bits 21..31), kept from 6.20. */
    uint8_t pusch11[36] = {0};
    wr32(pusch11, 11);
    wr32(pusch11 + 8, (1u << 1) | (6u << 9) | (25u << 23));
    wr32(pusch11 + 12, 3u << 25);
    wr32(pusch11 + 28, 4000);
    wr32(pusch11 + 32, 120);
    icd_major = 6; icd_minor = 19;
    sched_record(0, 11, pusch11, sizeof pusch11);
    second += 1000;
    sched_turn(second);
    CHECK(item(2) && word(item(2), 112) == 0, "v52: ICD 6.19 read bogus UL layers=%u", item(2) ? word(item(2), 112) : 99);
    icd_major = 6; icd_minor = 20;
    sched_record(0, 11, pusch11, sizeof pusch11);
    second += 1000;
    sched_turn(second);
    CHECK(item(2) && word(item(2), 112) == 3, "v52: ICD 6.20 missed UL layers=%u", item(2) ? word(item(2), 112) : 0);

    /* v53: compact 24-byte 0xF1 11 (interface <= 6.06, no UCI block): NumRB 8 bits at 22..29, ModOrder 9..13,
     * TB size at +16, TxPower at +20, UL layers always 0. */
    uint8_t pusch24[24] = {0};
    wr32(pusch24, 11);
    wr32(pusch24 + 8, (1u << 1) | (6u << 9) | (75u << 22)); /* fresh=1, 64QAM (order=6), rbs=75 */
    wr32(pusch24 + 12, (2u << 25)); /* non-zero upper bits must not become UL layers */
    wr32(pusch24 + 16, 12000); /* 12000 bits -> 12 kbit */
    wr32(pusch24 + 20, 185);   /* 18.5 dBm */
    icd_major = 6; icd_minor = 6;
    sched_record(0, 11, pusch24, sizeof pusch24);
    second += 1000;
    sched_turn(second);
    CHECK(item(2) && word(item(2), 20) == 1 && word(item(2), 24) == 75 && word(item(2), 28) == 1 &&
          (int32_t)word(item(2), 40) == 185 && word(item(2), 108) == 12 && word(item(2), 112) == 0,
          "v53: 24B 0xF1 11 sent=%u rbs=%u pwrs=%u pwr=%d kbit=%u layers=%u",
          item(2) ? word(item(2), 20) : 0, item(2) ? word(item(2), 24) : 0, item(2) ? word(item(2), 28) : 0,
          item(2) ? (int32_t)word(item(2), 40) : 0, item(2) ? word(item(2), 108) : 0, item(2) ? word(item(2), 112) : 99);

    /* v52: older LTE 0x12 (41B block on ICD 5.15..5.32) and 0x13 (53B on 5.14..5.32, 51B with u16 counter on 5.13). */
    icd_major = 5; icd_minor = 20;
    uint8_t old12[41 + 4 + 41] = {0};
    old12[8] = 25; old12[9] = 14; old12[11] = 6; old12[15] = 10; old12[17] = 2;
    wr32(old12 + 41, 1);
    old12[45 + 8] = 50; old12[45 + 9] = 20; old12[45 + 11] = 8; old12[45 + 15] = 18; old12[45 + 17] = 1;
    lte_dl_record(1, old12, sizeof old12);
    uint8_t old13[53 + 4 + 53] = {0};
    wr32(old13 + 0, 500); wr32(old13 + 4, 10); old13[8] = 20; old13[9] = 12; old13[10] = 4; old13[11] = 0x58; old13[12] = 0x02;
    wr32(old13 + 53, 1);
    wr32(old13 + 57, 200); wr32(old13 + 61, 5); old13[65] = 15; old13[66] = 18; old13[67] = 6; old13[68] = 0x20; old13[69] = 0x03;
    lte_ul_record(1, old13, sizeof old13);
    second += 1000;
    sched_turn(second);
    lte7 = kept(1, 0x83, 7);
    const Item *lte11 = kept(1, 0x83, 11);
    CHECK(lte7 && word(lte7, 4) == 1 && word(lte7, 8) == 25 &&
          word(lte7, 4 + 4 * LTE_DOWN_WORDS) == 1 && word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 1)) == 50,
          "v52 ICD 5.20 0x12: pcell=%u/%u scell=%u/%u",
          word(lte7, 4), word(lte7, 8), word(lte7, 4 + 4 * LTE_DOWN_WORDS), word(lte7, 4 + 4 * (LTE_DOWN_WORDS + 1)));
    CHECK(lte11 && word(lte11, 4) == 1 && word(lte11, 8) == 20 &&
          word(lte11, 4 + 4 * LTE_UP_WORDS) == 1 && word(lte11, 4 + 4 * (LTE_UP_WORDS + 1)) == 15,
          "v52 ICD 5.20 0x13: pcell=%u/%u scell=%u/%u",
          word(lte11, 4), word(lte11, 8), word(lte11, 4 + 4 * LTE_UP_WORDS), word(lte11, 4 + 4 * (LTE_UP_WORDS + 1)));

    icd_major = 5; icd_minor = 13;
    uint8_t ul513[51 + 4 + 51] = {0};
    wr32(ul513, 300); ul513[4] = 8; ul513[6] = 30; ul513[7] = 10; ul513[8] = 4; ul513[9] = 0x84; ul513[10] = 0x03;
    wr32(ul513 + 51, 1);
    wr32(ul513 + 55, 100); ul513[59] = 4; ul513[61] = 12; ul513[62] = 15; ul513[63] = 6; ul513[64] = 0xe8; ul513[65] = 0x03;
    lte_ul_record(1, ul513, sizeof ul513);
    second += 1000;
    sched_turn(second);
    lte11 = kept(1, 0x83, 11);
    CHECK(lte11 && word(lte11, 4) == 1 && word(lte11, 8) == 30 &&
          word(lte11, 4 + 4 * LTE_UP_WORDS) == 1 && word(lte11, 4 + 4 * (LTE_UP_WORDS + 1)) == 12,
          "v52 ICD 5.13 0x13: pcell=%u/%u scell=%u/%u",
          word(lte11, 4), word(lte11, 8), word(lte11, 4 + 4 * LTE_UP_WORDS), word(lte11, 4 + 4 * (LTE_UP_WORDS + 1)));
    icd_major = 0; icd_minor = 0;

    printf(failures ? "%d FAILED\n" : "older_slot_test: ok\n", failures);
    return failures ? 1 : 0;
}
