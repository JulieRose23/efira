/*
 * sdm_compat_test.c: tests the Shannon helper (efira-sdmd.c) v55 compatibility extensions:
 * - LTE DL 0x12 aggregation on ICD < 5.15 (5.14, 5.13, 5.05, 5.01)
 * - LTE UL 0x13 aggregation on ICD < 5.13 (5.05, 5.01)
 * - NR PHY SSB SINR (0xF1 8) in packed 7-bit (7.02/7.03) and 8-bit (9.00) layouts -> 0x83:14; 0xF1 9 (PDSCH SINR) not summed
 * - NR PHY CSI Report (0xF1 29) fallback rank/CQI -> 0x83:6
 * - ICD 7.03 LTE L2 PDCP (0x02:0x4C) [upMs, 0, downMs] header in voice_record()
 *
 * Build & run on host:
 *   cc -Wall -Wextra -Wno-unused-function -Werror -fsanitize=address,undefined -I android/modemd/test/host \
 *     -o /tmp/sdm_compat_test android/modemd/test/sdm_compat_test.c && /tmp/sdm_compat_test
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

static int unhex(const char *s, uint8_t *out) {
    int n = 0;
    for (; s[0] && s[1]; s += 2) { unsigned v; sscanf(s, "%2x", &v); out[n++] = (uint8_t)v; }
    return n;
}

static const Item *kept(int radio, int group, int cmd) {
    for (int i = 0; i < item_count; i++) if (items[i].key == ((radio << 16) | (group << 8) | cmd)) return &items[i];
    return NULL;
}

static uint32_t word(const Item *it, int at) {
    uint8_t w[4] = {0};
    for (int i = 0; it && i < 4; i++) if (at + i < it->len) w[i] = it->data[at + i];
    return rd32(w);
}

static void feed_common(int radio, int cmd, const char *hex) {
    uint8_t p[1024] = {0x7f};
    int n = unhex(hex, p + 15);
    p[8] = 0xa1;
    p[9] = (uint8_t)((radio << 5) | 0x01);
    p[10] = (uint8_t)cmd;
    p[15 + n] = 0x7e;
    packet(p, 16 + n);
}

static void reset_state(void) {
    item_count = 0;
    memset(lte_mods, 0, sizeof lte_mods);
    memset(lte_up, 0, sizeof lte_up);
    memset(nr_power, 0, sizeof nr_power);
    memset(nr_phy_sinr, 0, sizeof nr_phy_sinr);
    memset(sched, 0, sizeof sched);
    memset(rtp, 0, sizeof rtp);
    sched_started = 0;
    icd_major = 0;
    icd_minor = 0;
}

static void test_lte_dl_older_icds(void) {
    /* ICD 5.14: PCell 37B (rbs@8, mcs@9, order@11) + 1 SCell 35B (rbs@6, mcs@7, order@9). */
    reset_state();
    icd_major = 5; icd_minor = 14;
    sched_turn(1000);
    uint8_t b[37 + 4 + 35] = {0};
    b[8] = 50; b[9] = 18; b[10] = 20; b[11] = 6; b[12] = 6; /* PCell: 50 RBs, MCS 18/20, 64QAM x2 */
    wr32(b + 37, 1);
    b[41 + 6] = 25; b[41 + 7] = 12; b[41 + 9] = 4;           /* SCell: 25 RBs, MCS 12, 16QAM */
    lte_dl_record(1, b, sizeof b);
    lte_dl_record(1, b, sizeof b);
    sched_turn(2001);
    const Item *it = kept(1, 0x83, 7);
    const Item *mods = kept(1, 0x83, 5);
    CHECK(it != NULL && mods != NULL, "5.14 LTE DL items emitted");
    if (it) {
        CHECK(word(it, 4 + 0 * 4) == 2 && word(it, 4 + 1 * 4) == 100, "5.14 PCell records/RBs: %u/%u", word(it, 4), word(it, 8));
        CHECK(word(it, 4 + 4 * 4) == 36 && word(it, 4 + 5 * 4) == 2, "5.14 PCell CW0 MCS");
        CHECK(word(it, 4 + 6 * 4) == 40 && word(it, 4 + 7 * 4) == 2, "5.14 PCell CW1 MCS");
        int sc = 4 + 4 * 18;
        CHECK(word(it, sc + 0) == 2 && word(it, sc + 4) == 50, "5.14 SCell records/RBs: %u/%u", word(it, sc), word(it, sc + 4));
        CHECK(word(it, sc + 16) == 24 && word(it, sc + 20) == 2, "5.14 SCell CW0 MCS");
    }
    if (mods) {
        CHECK(word(mods, 4 + 2 * 4) == 4, "5.14 PCell 64QAM mods=%u", word(mods, 4 + 2 * 4));
        CHECK(word(mods, 4 + (5 + 1) * 4) == 2, "5.14 SCell 16QAM mods=%u", word(mods, 4 + 6 * 4));
    }

    /* ICD 5.05: 31B blocks (rbs@4, order@5, no MCS). */
    reset_state();
    icd_major = 5; icd_minor = 5;
    sched_turn(1000);
    uint8_t b505[31] = {0};
    b505[4] = 40; b505[5] = 6; b505[6] = 0;
    lte_dl_record(1, b505, sizeof b505);
    sched_turn(2001);
    it = kept(1, 0x83, 7);
    CHECK(it != NULL && word(it, 4) == 1 && word(it, 8) == 40 && word(it, 4 + 5 * 4) == 0 && word(it, 4 + 10 * 4) == 1,
          "5.05 LTE DL: recs=%u rbs=%u mcs_cnt=%u qam64=%u", word(it, 4), word(it, 8), word(it, 24), word(it, 44));

    /* ICD 5.01: 31B blocks (rbs@4 only, no MCS, no order). */
    reset_state();
    icd_major = 5; icd_minor = 1;
    sched_turn(1000);
    uint8_t b501[31] = {0};
    b501[4] = 30;
    lte_dl_record(1, b501, sizeof b501);
    sched_turn(2001);
    it = kept(1, 0x83, 7);
    CHECK(it != NULL && word(it, 4) == 1 && word(it, 8) == 30, "5.01 LTE DL: recs=%u rbs=%u", word(it, 4), word(it, 8));
}

static void test_lte_ul_older_icds(void) {
    /* ICD 5.05: 48B blocks (bler@0, rbs@4, order@5, power@6). */
    reset_state();
    icd_major = 5; icd_minor = 5;
    sched_turn(1000);
    uint8_t b[48] = {0};
    wr32(b, 500); /* 5.00 % BLER */
    b[4] = 12; b[5] = 4; /* 12 RBs, 16QAM */
    int16_t pwr = 1200;  /* 12.00 dBm */
    b[6] = (uint8_t)(pwr & 0xff); b[7] = (uint8_t)((uint16_t)pwr >> 8);
    lte_ul_record(1, b, sizeof b);
    sched_turn(2001);
    const Item *it = kept(1, 0x83, 11);
    CHECK(it != NULL, "5.05 LTE UL emitted");
    if (it) {
        CHECK(word(it, 4) == 1 && word(it, 8) == 12, "5.05 UL recs/RBs: %u/%u", word(it, 4), word(it, 8));
        CHECK(word(it, 4 + 4 * 4) == 500 && word(it, 4 + 5 * 4) == 1, "5.05 UL BLER");
        CHECK(word(it, 4 + 7 * 4) == 1, "5.05 UL 16QAM mod");
        CHECK((int32_t)word(it, 4 + 10 * 4) == 1200 && word(it, 4 + 11 * 4) == 1, "5.05 UL power");
    }

    /* ICD 5.01: 48B blocks (rbs@4, power@6, no order). */
    reset_state();
    icd_major = 5; icd_minor = 1;
    sched_turn(1000);
    uint8_t b1[48] = {0};
    b1[4] = 8; b1[5] = 99; /* unknown order byte ignored on <= 5.02 */
    b1[6] = (uint8_t)(800 & 0xff); b1[7] = (uint8_t)(800 >> 8);
    lte_ul_record(1, b1, sizeof b1);
    sched_turn(2001);
    it = kept(1, 0x83, 11);
    CHECK(it != NULL && word(it, 4) == 1 && word(it, 8) == 8 && (int32_t)word(it, 4 + 10 * 4) == 800,
          "5.01 UL recs=%u rbs=%u pwr=%d", word(it, 4), word(it, 8), (int32_t)word(it, 44));
}

static void test_nr_phy_sinr_and_csi(void) {
    reset_state();
    sched_turn(1000);
    /* Real ICD 7.03 0xF1 8 (16B packed 7-bit): sinr=[29, 21, -30, -30], best=29 */
    feed_common(0, 0xf1, "08000000e0780000000000009d8a581c");
    /* Real ICD 9.00 0xF1 8 (20B 8-bit): sinr=[22, 24, -30, -30], best=24 */
    feed_common(0, 0xf1, "0800000000000000000000001618e2e204000000");
    /* Real ICD 7.02 and 9.00 0xF1 9 (PDSCH SINR): not CSI-SINR, so neither counted nor written. */
    feed_common(0, 0xf1, "090000000000000000000000fe812000");
    feed_common(0, 0xf1, "0900000000000000000000001e1a191b00000000");
    /* Real ICD 9.00 0xF1 29 (CSI Report): w=0x010030f1 -> RI=2 (bits 0..1 = 1), CQI=15 (bits 4..7 = 15) */
    feed_common(0, 0xf1, "1d000000f1300001");
    sched_turn(2001);

    const Item *sinr = kept(0, 0x83, 14);
    CHECK(sinr != NULL, "0x83:14 NR PHY SINR emitted");
    if (sinr) {
        CHECK(word(sinr, 4) == 2 && (int32_t)word(sinr, 8) == 29 + 24, "SSB best cnt=%u sum=%d", word(sinr, 4), (int32_t)word(sinr, 8));
        CHECK(word(sinr, 12) == 2 && (int32_t)word(sinr, 16) == 29 + 22, "SSB RX0 cnt=%u sum=%d", word(sinr, 12), (int32_t)word(sinr, 16));
        CHECK(word(sinr, 20) == 2 && (int32_t)word(sinr, 24) == 21 + 24, "SSB RX1 cnt=%u sum=%d", word(sinr, 20), (int32_t)word(sinr, 24));
        CHECK(word(sinr, 28) == 0 && word(sinr, 36) == 0, "SSB RX2/3 skipped (-30 floor)");
        CHECK(sinr->len <= 44, "item 14 ends after span + SSB best + 4 per-RX pairs (trailing zeros dropped): %d bytes", sinr->len);
    }

    const Item *pwr = kept(0, 0x83, 6);
    CHECK(pwr != NULL, "0x83:6 emitted from 0xF1 29 fallback");
    if (pwr) {
        CHECK(word(pwr, 40) == 2, "CSI fallback RI=%u", word(pwr, 40));
        CHECK(word(pwr, 44) == 4, "CSI fallback layout=%u", word(pwr, 44));
        CHECK(word(pwr, 48) == 15, "CSI fallback CQI=%u", word(pwr, 48));
    }
}

static void test_voice_pdcp_703(void) {
    reset_state();
    /* Feed 20 UL RTP marks of 40B each within the last 960 ms window, then ICD 7.03 0x02:0x4C with voice UM bearer (mode=1). */
    packet_tick = 100000;
    for (int i = 0; i < 20; i++) {
        rtp[1].marks[i].tick = packet_tick - (uint32_t)(i * 655); /* 20 ms apart */
        rtp[1].marks[i].size = 40;
    }
    rtp[1].marked = 20;
    uint8_t pdcp[52] = {0};
    wr32(pdcp + 0, 960); wr32(pdcp + 4, 0); wr32(pdcp + 8, 960);
    /* UL DRB 1 (mode=1 UM): 20 PDUs, 680 bytes (20 * 34 B -> 6B compressed header per packet vs 12B RTP header) */
    pdcp[12] = 1; pdcp[13] = 1; wr32(pdcp + 16, 20); wr32(pdcp + 20, 680);
    /* DL DRB 1 (mode=1 UM): 0 PDUs */
    pdcp[32] = 1; pdcp[33] = 1;
    voice_record(pdcp, sizeof pdcp);
    CHECK(rtp[1].voice_pdus == 20 && rtp[1].voice_bytes == 680 && rtp[1].voice_rtp == 800,
          "7.03 voice_record: pdus=%u bytes=%u rtp=%u", rtp[1].voice_pdus, rtp[1].voice_bytes, rtp[1].voice_rtp);
}

/* The first character device of a list is the DM port: a missing path and a plain file are passed over. */
static void test_dm_port(void) {
    const char *const second[] = { "/dev/no_such_dm0", __FILE__, "/dev/null", "/dev/zero" };
    const char *const none[] = { "/dev/no_such_dm0", "/" };
    const char *found = first_port(second, 4);
    CHECK(found && !strcmp(found, "/dev/null"), "dm port: %s", found ? found : "none");
    CHECK(first_port(none, 2) == NULL, "dm port found among none");
    CHECK(DM_PORTS_N == 2 && !strcmp(DM_PORTS[0], "/dev/umts_dm0") && !strcmp(DM_PORTS[1], "/dev/nr_dm0"), "dm port order");
}

int main(void) {
    test_dm_port();
    test_lte_dl_older_icds();
    test_lte_ul_older_icds();
    test_nr_phy_sinr_and_csi();
    test_voice_pdcp_703();
    printf(failures ? "%d failed\n" : "sdm_compat_test: all passed\n", failures);
    return failures != 0;
}
