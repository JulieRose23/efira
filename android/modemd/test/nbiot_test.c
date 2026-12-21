/*
 * nbiot_test.c: unit tests for Qualcomm NB-IoT (0xB240..0xB250) and Cat-M1 (0xB173 v17..v20, 0xB168 v1) decoders.
 * Runs on the host (in android/modemd):
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I test/host -o /tmp/nbiot_test test/nbiot_test.c -lm && /tmp/nbiot_test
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
#include <time.h>
static long long test_ms = 1000000;
static int test_clock(int id, struct timespec *t) { (void)id; t->tv_sec = test_ms / 1000; t->tv_nsec = test_ms % 1000 * 1000000; return 0; }
#define clock_gettime(id, t) test_clock(id, t)
#define main helper_main
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static void put16(uint8_t *p, uint16_t v) { p[0] = (uint8_t)v; p[1] = (uint8_t)(v >> 8); }
static void put32(uint8_t *p, uint32_t v) { put16(p, (uint16_t)v); put16(p + 2, (uint16_t)(v >> 16)); }
static void set_bits(uint8_t *p, int off, int w, uint32_t v) {
    for (int i = 0; i < w; i++) {
        int b = off + i;
        if ((v >> i) & 1u) p[b / 8] |= (uint8_t)(1u << (b & 7));
        else p[b / 8] &= (uint8_t)~(1u << (b & 7));
    }
}

static void feed_bin(int sub, uint16_t code, const uint8_t *body, int n) {
    uint8_t *f = malloc((size_t)n + 12);
    put16(f, (uint16_t)(n + 12));
    put16(f + 2, code);
    memset(f + 4, 0, 8);
    if (n > 0) memcpy(f + 12, body, (size_t)n);
    pthread_mutex_lock(&lock);
    decode_locked(sub, 1, f, n + 12);
    pthread_mutex_unlock(&lock);
    free(f);
}

static int failed;
static void expect(const char *what, const char *haystack, const char *needle) {
    if (!strstr(haystack, needle)) {
        fprintf(stderr, "FAIL %s: expected '%s' in:\n%s\n", what, needle, haystack);
        failed = 1;
    }
}
static void forbid(const char *what, const char *haystack, const char *needle) {
    if (strstr(haystack, needle)) {
        fprintf(stderr, "FAIL %s: did not expect '%s' in:\n%s\n", what, needle, haystack);
        failed = 1;
    }
}
static void check_eq(const char *what, long got, long want) {
    if (got != want) {
        fprintf(stderr, "FAIL %s: got %ld want %ld\n", what, got, want);
        failed = 1;
    }
}

/* Builds a 1-record, 1-TB B173 packet for v17..v20. */
static int make_b173_catm(uint8_t *buf, int ver, int carrier, int pass, int bytes, int mcs, int rbs,
                          int ce_mode, int rep_total, int nb_idx) {
    int size = ver == 17 ? 32 : ver == 20 ? 44 : 36;
    int tb_first = ver == 17 ? 6 : 8;
    memset(buf, 0, (size_t)(4 + size));
    buf[0] = (uint8_t)ver;
    buf[1] = 1; /* 1 record */
    uint8_t *rec = buf + 4;
    if (ver == 17) {
        rec[3] = 1; /* layers */
        rec[4] = 1; /* blocks */
        rec[5] = (uint8_t)(carrier & 7);
    } else {
        rec[5] = 1; /* layers */
        rec[6] = 1; /* blocks */
        rec[7] = (uint8_t)(carrier & 7);
    }
    uint8_t *tb = rec + tb_first;
    set_bits(tb, 7, 1, (uint32_t)(pass ? 1 : 0));
    set_bits(tb, 8, 4, 1); /* C-RNTI */
    set_bits(tb, 12, 1, 0); /* CW 0 */
    set_bits(tb, 16, 14, (uint32_t)bytes);
    tb[4] = (uint8_t)mcs;
    tb[5] = (uint8_t)rbs;
    set_bits(tb, 48, 1, (uint32_t)(ce_mode & 1));
    set_bits(tb, 64, 12, (uint32_t)rep_total);
    tb[10] = (uint8_t)nb_idx;
    return 4 + size;
}

int main(void) {
    static char out[65536];
    write_stats(out, sizeof out, 1);
    forbid("initial no nbiot", out, "\"nbiot\"");

    /* ── 1. Full NB-IoT session (0xB240..0xB250) on SIM 1 over 1000 ms ── */
    test_ms += 1000;
    uint32_t seq_before = l3_seq;

    /* 0xB24B v1: Op Mode 2 (Guard-Band), Meas BW 3 (10 MHz), PCI 215, EARFCN 3740, RSRP -104, Srxlev 22 */
    uint8_t b24b[12] = { 0 };
    b24b[0] = 1;
    set_bits(b24b, 8, 3, 2);
    set_bits(b24b, 11, 3, 3);
    set_bits(b24b, 14, 9, 215);
    put32(b24b + 4, 3740);
    set_bits(b24b, 64, 11, (uint32_t)(-104 & 0x7FF));
    set_bits(b24b, 75, 7, 22);
    feed_bin(1, 0xB24B, b24b, sizeof b24b);

    /* 0xB250 v2: PBCH PASS, EARFCN 3740, PCI 215, Op 2, BW 3, AB=1, TX Ant=2 */
    uint8_t b250[24] = { 0 };
    b250[0] = 2;
    put32(b250 + 8, 3740);
    put16(b250 + 12, 215);
    set_bits(b250, 112, 1, 1);
    set_bits(b250, 113, 3, 2);
    set_bits(b250, 116, 3, 3);
    set_bits(b250, 119, 1, 1);
    b250[15] = 2;
    feed_bin(1, 0xB250, b250, sizeof b250);

    /* 0xB250 v1 with Decode Result = FAIL must be ignored (must not overwrite PCI). */
    uint8_t b250_fail[24] = { 0 };
    b250_fail[0] = 1;
    put32(b250_fail + 8, 9999);
    put16(b250_fail + 12, 99);
    feed_bin(1, 0xB250, b250_fail, sizeof b250_fail);

    /* 0xB24D v6 (dual RX): PCI 215, EARFCN 3740, valid_rx=3, RX0=(-88,-102,-12,+8.5dB), RX1=(-84,-98,-10,+12.25dB) */
    uint8_t b24d_v6[60] = { 0 };
    b24d_v6[0] = 6;
    set_bits(b24d_v6, 8, 9, 215);
    b24d_v6[3] = 3;
    put32(b24d_v6 + 4, 3740);
    put32(b24d_v6 + 12, (uint32_t)-88);
    put32(b24d_v6 + 16, (uint32_t)-84);
    put32(b24d_v6 + 20, (uint32_t)-102);
    put32(b24d_v6 + 24, (uint32_t)-98);
    put32(b24d_v6 + 28, (uint32_t)-12);
    put32(b24d_v6 + 32, (uint32_t)-10);
    put32(b24d_v6 + 36, 25); /* Srxlev */
    put32(b24d_v6 + 40, (uint32_t)-96); /* Rank */
    put32(b24d_v6 + 52, (uint32_t)(int32_t)(8.5 * 128));
    put32(b24d_v6 + 56, (uint32_t)(int32_t)(12.25 * 128));
    feed_bin(1, 0xB24D, b24d_v6, sizeof b24d_v6);

    /* 0xB24E v3: 1 neighbour (EARFCN 3740, PCI 300, RSSI -90, RSRP -110, RSRQ -14) */
    uint8_t b24e_v3[4 + 28] = { 0 };
    b24e_v3[0] = 3;
    b24e_v3[1] = 1;
    set_bits(b24e_v3 + 4, 0, 9, 300);
    put32(b24e_v3 + 8, 3740);
    put32(b24e_v3 + 20, (uint32_t)-90);
    put32(b24e_v3 + 24, (uint32_t)-110);
    put32(b24e_v3 + 28, (uint32_t)-14);
    feed_bin(1, 0xB24E, b24e_v3, sizeof b24e_v3);

    /* 0xB24C v7: 1 layer EARFCN 3740, 1 cell PCI 300, rank -105, tresel 2 */
    uint8_t b24c_v7[4 + 8 + 8] = { 0 };
    b24c_v7[0] = 7;
    b24c_v7[1] = 1;
    put32(b24c_v7 + 4, 3740);
    put16(b24c_v7 + 8, 1);
    put16(b24c_v7 + 12, 300);
    put16(b24c_v7 + 14, (uint16_t)(int16_t)-105);
    put16(b24c_v7 + 16, 2);
    feed_bin(1, 0xB24C, b24c_v7, sizeof b24c_v7);

    /* 0xB244 v7: 2 records (1 N0 UL grant rep_idx=3 -> 8 reps, dci_rep=2; 1 N1 DL grant rep_idx=4 -> 16 reps, dci_rep=1) */
    uint8_t b244_v7[4 + 2 * 12] = { 0 };
    b244_v7[0] = 7;
    b244_v7[2] = 2; /* nr */
    b244_v7[3] = 0; /* carrier */
    /* Record 0: +4B timing prefix -> b at +8 */
    uint8_t *d0 = b244_v7 + 8;
    set_bits(d0, 27, 1, 1); /* UL grant */
    set_bits(d0, 49, 4, 3); /* rep_idx 3 -> 8 */
    set_bits(d0, 57, 2, 2); /* dci_rep 2 */
    /* Record 1: +4B timing prefix -> b at +20 */
    uint8_t *d1 = b244_v7 + 20;
    set_bits(d1, 28, 1, 1); /* DL grant */
    set_bits(d1, 49, 4, 4); /* rep_idx 4 -> 16 */
    set_bits(d1, 57, 2, 1); /* dci_rep 1 */
    feed_bin(1, 0xB244, b244_v7, sizeof b244_v7);

    /* 0xB246 v3: 3 records:
     *   rec0: C-RNTI (1), CRC PASS (1), TB=1000 bits, MCS=8, NDI=1, HARQ=0 -> new pass
     *   rec1: C-RNTI (1), CRC FAIL (0), TB=1000 bits, MCS=6, NDI=0, HARQ=0 -> new fail
     *   rec2: SI-RNTI (0), CRC PASS (1), TB=5000 bits -> must be ignored! */
    uint8_t b246_v3[4 + 3 * 8] = { 0 };
    b246_v3[0] = 3;
    b246_v3[3] = 3;
    uint8_t *p0 = b246_v3 + 4;
    set_bits(p0, 14, 3, 1); set_bits(p0, 17, 1, 1); set_bits(p0, 18, 14, 1000);
    set_bits(p0, 42, 4, 8); set_bits(p0, 50, 1, 1); set_bits(p0, 51, 1, 0);
    uint8_t *p1 = b246_v3 + 12;
    set_bits(p1, 14, 3, 1); set_bits(p1, 17, 1, 0); set_bits(p1, 18, 14, 1000);
    set_bits(p1, 42, 4, 6); set_bits(p1, 50, 1, 0); set_bits(p1, 51, 1, 0);
    uint8_t *p2 = b246_v3 + 20;
    set_bits(p2, 14, 3, 0); set_bits(p2, 17, 1, 1); set_bits(p2, 18, 14, 5000);
    feed_bin(1, 0xB246, b246_v3, sizeof b246_v3);

    /* 0xB245 v6: SCS=15 kHz, 3 records (stride 20B):
     *   rec0: Format 1, ITBS=10, NumRU=4 (-> 680 bits), rep=4, tones=6, NEW (1), TX=18.5 dBm (185), UL EARFCN 21740
     *   rec1: Format 1, ITBS=10, NumRU=4 (-> 680 bits), rep=4, tones=6, RETX (0), TX=20.5 dBm (205), UL EARFCN 21740
     *   rec2: Format 2, ACK (1), TX=19.5 dBm (195) */
    uint8_t b245_v6[4 + 3 * 20] = { 0 };
    b245_v6[0] = 6;
    b245_v6[2] = 0x80; /* SCS 15 kHz */
    b245_v6[3] = 3;
    uint8_t *u0 = b245_v6 + 4;
    set_bits(u0, 24, 1, 0); set_bits(u0, 26, 4, 10); set_bits(u0, 32, 8, 4);
    set_bits(u0, 40, 4, 4); set_bits(u0, 45, 4, 6); set_bits(u0, 64, 1, 1);
    set_bits(u0, 77, 19, 21740);
    put16(u0 + 12, 185);
    uint8_t *u1 = b245_v6 + 24;
    set_bits(u1, 24, 1, 0); set_bits(u1, 26, 4, 10); set_bits(u1, 32, 8, 4);
    set_bits(u1, 40, 4, 4); set_bits(u1, 45, 4, 6); set_bits(u1, 64, 1, 0);
    set_bits(u1, 77, 19, 21740);
    put16(u1 + 12, 205);
    uint8_t *u2 = b245_v6 + 44;
    set_bits(u2, 24, 1, 1); set_bits(u2, 65, 1, 1);
    put16(u2 + 12, 195);
    feed_bin(1, 0xB245, b245_v6, sizeof b245_v6);

    /* 0xB240 v3 (MSG1): UL EARFCN 21740, CP Long (1), ECL=1, rep raw=7 (-> 8), RA-RNTI=12, tx=15.0 (150), actual=16.5 (165) */
    uint8_t b240[24] = { 0 };
    b240[0] = 3;
    set_bits(b240, 32, 18, 21740);
    set_bits(b240, 55, 1, 1);
    set_bits(b240, 56, 3, 1);
    set_bits(b240, 84, 7, 7);
    put16(b240 + 12, 12);
    put16(b240 + 20, 150);
    put16(b240 + 22, 165);
    feed_bin(1, 0xB240, b240, sizeof b240);

    /* 0xB241 v1 (MSG2): TA included = 1, TA = 37 */
    uint8_t b241[12] = { 0 };
    b241[0] = 1;
    set_bits(b241, 54, 1, 1);
    put16(b241 + 8, 37);
    feed_bin(1, 0xB241, b241, sizeof b241);

    /* 0xB242 v2 (MSG3): SCS=1 (15 kHz), tones=3, delay=2, mcs=4 */
    uint8_t b242[10] = { 0 };
    b242[0] = 2;
    set_bits(b242, 32, 1, 1);
    set_bits(b242, 39, 4, 3);
    set_bits(b242, 49, 2, 2);
    set_bits(b242, 54, 3, 4);
    feed_bin(1, 0xB242, b242, sizeof b242);

    /* 0xB243 v2 (MSG4): PASS (1 at bit 56) */
    uint8_t b243[12] = { 0 };
    b243[0] = 2;
    set_bits(b243, 56, 1, 1);
    feed_bin(1, 0xB243, b243, sizeof b243);

    /* Verify all four NB-IoT RACH packets (0xB240..0xB243) were forwarded to the L3 ring. */
    check_eq("l3 ring forwarded B240..B243", (long)(l3_seq - seq_before), 4);

    write_stats(out, sizeof out, 1);
    expect("nbiot present", out, "\"nbiot\":{");
    expect("earfcn", out, "\"earfcn\":3740");
    expect("ul_earfcn", out, "\"ul_earfcn\":21740");
    expect("pci", out, "\"pci\":215");
    expect("op", out, "\"op\":\"Guard-Band\"");
    expect("bw", out, "\"bw\":10.0");
    expect("tx ant", out, "\"tx\":2");
    expect("scs", out, "\"scs\":15.00");
    expect("ab", out, "\"ab\":true");
    expect("srxlev", out, "\"srxlev\":25");
    expect("rank", out, "\"rank\":-96");
    expect("ta", out, "\"ta\":37");
    /* Mean of -104 (B24B) and -98 (B24D best RX) = -101.00 */
    expect("rsrp mean", out, "\"rsrp\":-101.00");
    expect("rsrq", out, "\"rsrq\":-10.00");
    expect("rssi", out, "\"rssi\":-84.00");
    expect("snr best", out, "\"snr\":12.25");
    expect("rsrp_rx", out, "\"rsrp_rx\":[-102.00,-98.00]");
    expect("snr_rx", out, "\"snr_rx\":[8.50,12.25]");
    expect("neighbour cell", out, "\"cells\":[[3740,300,-110.00,-14.00,-90.00,-105]]");
    /* DL: 2 TBs, 1000 passed bits / 1000ms = 1.00 kbps, 2000 sched = 2.00 kbps, BLER 50%, iBLER 50%, MCS 7.00 */
    expect("dl block", out, "\"dl\":{\"tb\":2,\"kbps\":1.00,\"kbps_sched\":2.00,\"bler\":50.00,\"ibler\":50.00,\"mcs\":7.00}");
    /* UL: 2 TBs, 680 mac bits = 0.68 kbps, 1360 phy bits = 1.36 kbps, BLER 50%, MCS 10, RU 4, rep 4, tones 6, tx 19.50, phr 3.50, ack 100 */
    expect("ul block", out, "\"ul\":{\"tb\":2,\"kbps\":0.68,\"kbps_phy\":1.36,\"bler\":50.00,\"mcs\":10.00,\"ru\":4.00,\"rep\":4.00,\"tones\":6,\"tx\":19.50,\"phr\":3.50,\"ack\":100.00,\"nack\":0.00}");
    expect("dci block", out, "\"dci\":{\"n0\":1,\"n1\":1,\"dci_rep_n0\":2.00,\"dci_rep_n1\":1.00,\"dl_rep\":16.00,\"ul_rep\":8.00}");
    expect("rach block", out, "\"rach\":{\"ecl\":1,\"cp\":\"Long\",\"rep\":8,\"ra_rnti\":12,\"tx\":15.0,\"actual_tx\":16.5,\"msg3_mcs\":4,\"msg3_delay\":2,\"msg3_tones\":3,\"ok\":true}");

    /* ── 2. Dual-RX with invalid RX1 must NOT emit RX1 SNR=0.00 ── */
    test_ms += 1000;
    uint8_t b24d_1rx[60] = { 0 };
    b24d_1rx[0] = 6;
    set_bits(b24d_1rx, 8, 9, 215);
    b24d_1rx[3] = 1; /* only RX0 valid */
    put32(b24d_1rx + 4, 3740);
    put32(b24d_1rx + 12, (uint32_t)-95);
    put32(b24d_1rx + 16, (uint32_t)-1000);
    put32(b24d_1rx + 20, (uint32_t)-112);
    put32(b24d_1rx + 24, (uint32_t)-1000);
    put32(b24d_1rx + 28, (uint32_t)-13);
    put32(b24d_1rx + 32, (uint32_t)-1000);
    put32(b24d_1rx + 52, (uint32_t)(int32_t)(-5.5 * 128));
    put32(b24d_1rx + 56, 0); /* dummy zero on inactive RX1 */
    feed_bin(1, 0xB24D, b24d_1rx, sizeof b24d_1rx);
    write_stats(out, sizeof out, 1);
    expect("1rx snr negative", out, "\"snr\":-5.50");
    /* Notice RX1 held from 1s ago is still fresh; test cell change clears holds cleanly! */

    /* ── 3. Cell change clears held measurements and TA ── */
    test_ms += 1000;
    uint8_t b24d_v5[40] = { 0 };
    b24d_v5[0] = 5;
    set_bits(b24d_v5, 8, 9, 401); /* new PCI! */
    put32(b24d_v5 + 4, 3740);
    put32(b24d_v5 + 12, (uint32_t)-92);
    put32(b24d_v5 + 16, (uint32_t)-108);
    put32(b24d_v5 + 20, (uint32_t)-11);
    put32(b24d_v5 + 24, 18);
    put32(b24d_v5 + 28, (uint32_t)-105);
    put32(b24d_v5 + 36, (uint32_t)(int32_t)(3.25 * 128));
    feed_bin(1, 0xB24D, b24d_v5, sizeof b24d_v5);
    write_stats(out, sizeof out, 1);
    expect("new pci", out, "\"pci\":401");
    expect("new snr", out, "\"snr\":3.25");
    forbid("ta cleared on cell change", out, "\"ta\":");
    forbid("rx holds cleared on cell change", out, "\"rsrp_rx\":");

    /* ── 4. Legacy versions: B24D v1/v4, B24E v1/v2/v4, B24C v1/v2/v6, B244 v1, B245 v1/v4, B240 v1, B243 v1 ── */
    test_ms += 1000;
    uint8_t b24d_v1[24] = { 0 };
    b24d_v1[0] = 1; set_bits(b24d_v1, 8, 9, 401);
    put32(b24d_v1 + 4, (uint32_t)-91); put32(b24d_v1 + 8, (uint32_t)-107); put32(b24d_v1 + 12, (uint32_t)-10);
    feed_bin(1, 0xB24D, b24d_v1, sizeof b24d_v1);

    /* B24E v1: bit-shifted 28-bit header, 1 cell PCI 123, RSSI -89, RSRP -109, RSRQ -12 */
    uint8_t b24e_v1[20] = { 0 };
    b24e_v1[0] = 1; b24e_v1[1] = 1;
    set_bits(b24e_v1, 28, 9, 123);
    set_bits(b24e_v1, 28 + 64, 8, (uint8_t)(int8_t)-89);
    set_bits(b24e_v1, 28 + 96, 16, (uint16_t)(int16_t)-109);
    set_bits(b24e_v1, 28 + 112, 16, (uint16_t)(int16_t)-12);
    feed_bin(1, 0xB24E, b24e_v1, sizeof b24e_v1);

    /* B24E v2: 2 cells, stride 24B */
    uint8_t b24e_v2[4 + 2 * 24] = { 0 };
    b24e_v2[0] = 2; b24e_v2[1] = 2;
    set_bits(b24e_v2 + 4, 0, 9, 124); b24e_v2[12] = (uint8_t)-93; put16(b24e_v2 + 16, (uint16_t)-113); put16(b24e_v2 + 18, (uint16_t)-15);
    set_bits(b24e_v2 + 28, 0, 9, 125); b24e_v2[36] = (uint8_t)-94; put16(b24e_v2 + 40, (uint16_t)-114); put16(b24e_v2 + 42, (uint16_t)-16);
    feed_bin(1, 0xB24E, b24e_v2, sizeof b24e_v2);

    /* B24C v1: 1 layer freq 3740, 1 cell PCI 124, rank -111 */
    uint8_t b24c_v1[4 + 4 + 4] = { 0 };
    b24c_v1[0] = 1; b24c_v1[1] = 1; put16(b24c_v1 + 4, 1); put16(b24c_v1 + 6, 3740);
    set_bits(b24c_v1 + 8, 0, 9, 124); set_bits(b24c_v1 + 8, 9, 8, (uint8_t)(int8_t)-111);
    feed_bin(1, 0xB24C, b24c_v1, sizeof b24c_v1);

    /* B245 v1: 12B stride, SCS=0 (3.75 kHz), ITBS=3, NumRU=2 (-> 104 bits), rep=2, tones=1, TX=14 dBm, NEW */
    uint8_t b245_v1[4 + 12] = { 0 };
    b245_v1[0] = 1; b245_v1[3] = 1;
    uint8_t *v1r = b245_v1 + 4;
    set_bits(v1r, 14, 1, 0); set_bits(v1r, 16, 4, 3); set_bits(v1r, 20, 8, 2);
    set_bits(v1r, 28, 4, 2); set_bits(v1r, 33, 4, 1); set_bits(v1r, 44, 8, 14);
    set_bits(v1r, 52, 1, 1);
    feed_bin(1, 0xB245, b245_v1, sizeof b245_v1);

    /* B244 v1: DCI rep at bit 53, DL grant rep_idx=5 (-> 32) */
    uint8_t b244_v1[4 + 8] = { 0 };
    b244_v1[0] = 1; b244_v1[3] = 1;
    set_bits(b244_v1 + 4, 28, 1, 1); set_bits(b244_v1 + 4, 49, 4, 5); set_bits(b244_v1 + 4, 53, 2, 3);
    feed_bin(1, 0xB244, b244_v1, sizeof b244_v1);

    /* B240 v1 (s8 power) + B243 v1 (FAIL) */
    uint8_t b240_v1[24] = { 0 };
    b240_v1[0] = 1; set_bits(b240_v1, 56, 3, 2); set_bits(b240_v1, 76, 8, 20);
    set_bits(b240_v1, 84, 7, 15); b240_v1[20] = 21;
    feed_bin(1, 0xB240, b240_v1, sizeof b240_v1);
    uint8_t b243_v1[8] = { 0 };
    b243_v1[0] = 1; set_bits(b243_v1, 46, 1, 0);
    feed_bin(1, 0xB243, b243_v1, sizeof b243_v1);

    write_stats(out, sizeof out, 1);
    expect("b24e v1 cell", out, "[3740,123,-109.00,-12.00,-89.00,null]");
    expect("b24e v2 + b24c v1 rank", out, "[3740,124,-113.00,-15.00,-93.00,-111]");
    expect("b24e v2 cell 2", out, "[3740,125,-114.00,-16.00,-94.00,null]");
    expect("b245 v1 scs 3.75", out, "\"scs\":3.75");
    expect("b245 v1 tx", out, "\"tx\":14.00,\"phr\":9.00");
    expect("b244 v1 dci", out, "\"dci_rep_n1\":3.00,\"dl_rep\":32.00");
    expect("b240 v1 + b243 v1", out, "\"ecl\":2,\"cp\":\"Short\",\"rep\":16,\"ra_rnti\":0,\"tx\":20.0,\"actual_tx\":21.0");
    expect("b243 v1 fail", out, "\"ok\":false");

    /* ── 5. Hold expiry after NBIOT_HOLD_MS (10 s) ── */
    test_ms += NBIOT_HOLD_MS + 1000;
    write_stats(out, sizeof out, 1);
    forbid("nbiot expired after hold", out, "\"nbiot\"");

    /* ── 6. Cat-M1 / eMTC: B173 v17..v20 + B168 v1 ── */
    test_ms += 1000;
    /* Regular LTE on B173 v20 (rep_total == 0) must NOT emit ce_mode/dl_rep/nb_idx, and must derive 16QAM from MCS 12. */
    uint8_t b173_buf[64];
    int len = make_b173_catm(b173_buf, 20, 0, 1, 125, 12, 6, 1, 0, 3);
    feed_bin(1, 0xB173, b173_buf, len);
    write_stats(out, sizeof out, 1);
    expect("b173 v20 regular LTE mbps", out, "\"mbps\":0.001");
    expect("b173 v20 mod from mcs", out, "\"mod\":\"16QAM\"");
    forbid("b173 v20 regular LTE no ce_mode", out, "\"ce_mode\"");
    forbid("b173 v20 regular LTE no dl_rep", out, "\"dl_rep\"");

    /* Cat-M1 on B173 v17..v20 with rep_total > 0 -> emits ce_mode, dl_rep, nb_idx. */
    int vers[4] = { 17, 18, 19, 20 };
    for (int i = 0; i < 4; i++) {
        test_ms += 1000;
        int ce = i & 1;
        int reps = 4 * (i + 1);
        int nb_i = 2 + i;
        len = make_b173_catm(b173_buf, vers[i], 0, 1, 64, 5, 6, ce, reps, nb_i);
        feed_bin(1, 0xB173, b173_buf, len);
        write_stats(out, sizeof out, 1);
        char want_ce[32], want_rep[32], want_nb[32];
        snprintf(want_ce, sizeof want_ce, "\"ce_mode\":\"%s\"", ce ? "B" : "A");
        snprintf(want_rep, sizeof want_rep, "\"dl_rep\":%d.00", reps);
        snprintf(want_nb, sizeof want_nb, "\"nb_idx\":%d", nb_i);
        expect("b173 catm ce_mode", out, want_ce);
        expect("b173 catm dl_rep", out, want_rep);
        expect("b173 catm nb_idx", out, want_nb);
        expect("b173 catm qpsk", out, "\"mod\":\"QPSK\"");
    }

    /* B168 v1: TA included at bit 64 (byte 8 bit 0), TA at bit 48 (bytes 6..7). */
    test_ms += 1000;
    /* Mark LTE PCell live so lte_ta ties to it. */
    S->lte[0].seen = (struct seen){ .cell = { 1850, 100 }, .at = now_ms() };
    uint8_t b168_off[12] = { 0 };
    b168_off[0] = 1;
    put16(b168_off + 6, 42);
    b168_off[8] = 0; /* TA not included */
    feed_bin(1, 0xB168, b168_off, sizeof b168_off);
    write_stats(out, sizeof out, 1);
    forbid("b168 v1 ta_included=0", out, "\"lte_ta\"");

    test_ms += 1000;
    uint8_t b168_on[12] = { 0 };
    b168_on[0] = 1;
    put16(b168_on + 6, 42);
    b168_on[8] = 1; /* TA included */
    feed_bin(1, 0xB168, b168_on, sizeof b168_on);
    write_stats(out, sizeof out, 1);
    expect("b168 v1 ta=42", out, "\"lte_ta\":42");

    /* ── 7. Truncated-packet fuzz across all NB-IoT codes & versions (ASan/UBSan safety) ── */
    static const uint16_t NB_CODES[] = {
        0xB240, 0xB241, 0xB242, 0xB243, 0xB244, 0xB245, 0xB246, 0xB24B, 0xB24C, 0xB24D, 0xB24E, 0xB250
    };
    uint8_t fuzz[24];
    for (int c = 0; c < (int)(sizeof NB_CODES / sizeof NB_CODES[0]); c++) {
        for (int v = 0; v <= 8; v++) {
            for (int n = 0; n <= 23; n++) {
                memset(fuzz, 0xFF, sizeof fuzz);
                fuzz[0] = (uint8_t)v;
                feed_bin(2, NB_CODES[c], fuzz, n);
            }
        }
    }
    write_stats(out, sizeof out, 2);

    if (failed) return 1;
    printf("nbiot_test: all passed\n");
    return 0;
}
