/*
 * nr_v3_layouts_test.c: real-frame tests for B8DD 3.6 (X65: 588-byte serving SNR for SSB and TRS
 * on both PCC and SCC) and B825 0.7 (X55: 0.7 = 0.8 layout, plus filtering out uninitialized
 * serving-cell garbage left when an EN-DC SCG is released with drb=0 and cells=1); and B825 0.7, 2.0, 3.3 and 3.10:
 * a cell listed alone without an uplink, in idle or connected state, names the cell, not its carrier.
 * Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/nr_v3_layouts_test test/nr_v3_layouts_test.c -lm && /tmp/nr_v3_layouts_test
 */
#include <math.h>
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
#ifndef HELPER_SOURCE
#define HELPER_SOURCE "../efira-diagd.c"
#endif
#include HELPER_SOURCE
#undef main

static int failed;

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

static void check_near(const char *what, double got, double wanted, double tol) {
    int ok = isfinite(got) && fabs(got - wanted) <= tol;
    printf("%s %s: %.2f (wanted %.2f +/- %.2f)\n", ok ? "ok  " : "FAIL", what, got, wanted, tol);
    failed |= !ok;
}

static void check_str(const char *what, const char *haystack, const char *needle, int want) {
    int has = strstr(haystack, needle) != NULL;
    int ok = has == want;
    printf("%s %s: %s\n", ok ? "ok  " : "FAIL", what, has ? "present" : "absent");
    failed |= !ok;
}

/* Real B8DD 3.6 (X65): 588 bytes, cc=0, trs=0 (SSB), PCI 5, ARFCN 501390, SNR raw [602, 168, 168, 109]
 * -> [-2.31, -7.85, -7.85, -9.73] dB, best = -2.31 dB. */
static const char *B8DD_V36_PCC_SSB =
    "060003001041011a0000000000703c9f0000000000000000ad571d00ed940a00f02a0f00e93d0100aab10700f7a70100"
    "ce6103007c6d0400bd32540037986b004dd43700ebd139000e0f0a01110700005a0200001e01000025c9ffffa8000000"
    "92000000bec9ffffa80000004b000000a0c5ffff6d000000330000005ac9ffff8ea60700008000008bf4fed6801b0000"
    "0a0cd703080c13f5add8591a00000a0cd703080ca7f31ad6801b00000a0cd703080cbaf3afd8001c00000709d703080c"
    "2606000000000000000000006417e4285afaaef1c2f5c8ffc6fdb00282f8fcfad4fac2fc4c1b4c16aaf3d6ed6903f6fe"
    "d8f8a1047f04aafe4c0b4809000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000002a11c6e60aea47fda9075207d2f73705690b5419b8f95f05520a9df4e6f0d90d60ff6bfe"
    "befc5606a70258089ef80af9000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000d8f07a12d801a0f4a9ff7a011cfcc5fccbfbf1087cfba6f7e8faaf0e89fe56f11f02aefb"
    "f3fcf3f195f72f0cee064f06000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000591484fa86ff9e0566fe8602de053ffc9400a80ec2fb30fbdc02cdef59f9000c6afb4b00"
    "72f6fb02540162030c065eed000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000";

/* Real B8DD 3.6 (X65): 588 bytes, cc=0, trs=1 (TRS/CSI-SINR), PCI 5, ARFCN 501390,
 * SNR raw [212, 790, 298, 409] -> [-6.84, -1.13, -5.36, -3.99] dB, best = -1.13 dB. */
static const char *B8DD_V36_PCC_TRS =
    "06000300386001010000000000000000000000000000000066ac0600eb07010047961300bb420300602f0300966b0000"
    "7dc9060068d90000da3d27004a902d00f9380e00fff0170087921a0101000000d4000000d30000000000000016030000"
    "15030000000000002a01000029010000000000009901000098010000000000008ea6070088000000e8f2d5d9b318dd00"
    "0000000000003bf357dbf3176e00000000000000b2f0d1d8801bdefc000000000000d4f1b4d6001c9dff000000000000"
    "7c000000000000000000000080fd80f478df3006f81eb02a60fca000b000b8fcc0f0c0e10bf8f3f8d6e2b5093b221529"
    "cdfe52038d06fefd88f023dc83fc37f8ecdc970add1ef124e2ffb701c6066cfc30f071dc5afd20f9b2df3611a122bf22"
    "5cf517ff200324f655edc8da880290a31037e01f4010a03d00da080ef0207003000ac81536fe51a4003c7620f611613a"
    "2cdfc214d51d6001610bad0e33045fa8c232001ce7134d3741de1b14d0159b09e90e4517dbffc8a4203d551fb210393f"
    "30df4e166e21cb022c108f0a3410c8ffd8173cff50d850e83c0838f83401e8053807240afc0aeefe2d132bfff1dc69e8"
    "3f0acbf34b039b06ea065b0a4f0b90ff7518dffdaddd73ea5f09cff742ffb9046402a90b4d0b78fa98168ffd19da1dea"
    "3c0d53f7e9fe260b5f07540a10f7680a60f954c8a41a140978fe181120f97cf7c010902b92f9210992f6f9c4ce185804"
    "0ffe6e0fbdefbff87215a42df3f7910cccf580c88f144707a3fb3b1053f624fd7a18e42ab0f4c50c08f6cbc5b119f505"
    "45025c0b0bfd2af9d412c62d";

/* Real B8DD 3.6 (X65): 588 bytes, cc=1 (SCC), trs=0 (SSB), PCI 5, ARFCN 521310,
 * SNR raw [110, 1842, 501, 748] -> [-9.69, +2.55, -3.10, -1.36] dB, best = +2.55 dB. */
static const char *B8DD_V36_SCC_SSB =
    "060003004040011a01000000000100000000000000000000f9f005008489f9ff2edd57002cf404000db83600653bfeff"
    "34371100e7cafcffb9155a00c9e78800a26fa6001e7629004fb80001110700006e00000012000000e8c6ffff32070000"
    "5207000062d0fffff5010000f4010000b4cbffffec0200000902000068c8ffff5ef40700328a0000b0f43bd940180000"
    "07092e01060999f531da3318000007092e01060906f61ed7b31b000007092e01060901f3e7d3e61b000007092e01080c"
    "a5040000000000000000000074e6f40e240cf004280112fe570190fcac06ee033e018e09dbed76fada03bfff41fe34fa"
    "12051001170000004ef600fa000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000cbc83711461f17f5b5f9e0fdb0f6ccfb40062ef2480016f6baba981a752163f195f6b4fe"
    "f0fb58f8660968f930ff5808000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000eec9b0e5b31d360950f2a6f886f855f980070af763fc0afa01d89cea0d174c060dff5efd"
    "2afb4ef928052602a2041eff000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000a81bfa03b6eed6f7e203d802ae006cfe62fbcc02b8fffbff451b6d08e3f418f60a07c504"
    "4efede03b8fa0dff8a017afe000000000000000000000000000000000000000000000000000000000000000000000000"
    "000000000000000000000000";

/* Real B825 0.7 (X55): valid n1@10 NSA cell (PCI 1, DL 429980, UL 391980, band 1,
 * bw 10 MHz, max_layers 4, state 7 = CONNECTED, mode 1 = NSA). */
static const char *B825_V07_VALID =
    "07000000070101000100000000000000000000000000000000000000000400000003030007001400d0ad0104600a4000"
    "10003c00300016b1f0a3010101010001010001009c8f06002cfb05000100010101040103020203000000020300000000"
    "0000000000";

/* Real B825 0.7 (same X55) at EN-DC SCG release (len 83, drb=0, cells=1): uninitialized cell bytes
 * (PCI 0, DL 44496 < 82000; and second packet PCI 24, DL 4283553696, band 38128). Must clear nr_cfg cleanly. */
static const char *B825_V07_RELEASE_LO =
    "070000000701010000000000000000000000000000000000000000000000000000030300070014001003383c90032000"
    "f0040002d0ad0000500a01010001000101000000d0ad0000600af8001000f400f00401";

static const char *B825_V07_RELEASE_HI =
    "07000000070101000000000000000000000000000000000000000000000000000003030007001400d0890d00a06152ff"
    "1000000050cb2a00004301010001000101001800a0d751ff10000000f0940d00700401";

/* B825 0.7 (X55), real records, bytes 9-57 zeroed (not read). The same n41 cell connected (state 16; PCI 395, DL =
 * UL 522078, code 6 = 40 MHz: its SIB1's 106 RB at 30 kHz), then listed alone in idle (state 3) without an uplink:
 * DL 520314, UL 0, code 3 = 20 MHz, max layers 4. */
static const char *B825_V07_CONN_0806 =
    "070000001001020100000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000001010129000101008b015ef707005ef707002900010606000021020102000000010200000000"
    "0000000000";

static const char *B825_V07_IDLE_0806 =
    "070000000301020000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000001010029000101008b017af0070000000000290001030f0400";

/* B825 0.7 NSA in state 3 (idle numbering) with the secondary group configured: the n1 cell above with its uplink
 * (real, bytes 9-57 zeroed); then the same with a DL-only SCell beside it (cc 1, PCI 2, n78 DL 640000, UL 0, code
 * 6 = 40 MHz). */
static const char *B825_V07_NSA_STATE3 =
    "070000000301010001000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000010101010001010001009c8f06002cfb05000100010101040103020203000000020300000000"
    "0000000000";

static const char *B825_V07_NSA_STATE3_TWO =
    "070000000301010001000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000010201010001010001009c8f06002cfb05000100010101040101020000c40900000000004e00"
    "0106010401030202030000000203000000000000000000";

/* B825 in idle, real records, bytes outside state, mode, counts and lists zeroed. 3.3: the camped cell alone without
 * an uplink (PCI 5, n71, DL 126486, SSB 126510, UL 0, code 1 = 10 MHz, 15 kHz). 3.10: one cell with its uplink (PCI
 * 127, n28, DL 156600, UL 145600, code 1 = 10 MHz). 2.0: alone without an uplink (PCI 591, n41, DL 506868, SSB
 * 506670, code 3 = 20 MHz). */
static const char *B825_V33_IDLE_LAX =
    "030003000000000000000000040102000000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000001000100004700010100050016ee0100000000002eee0100470001011100"
    "0200";

static const char *B825_V310_IDLE_UL_VF =
    "0a0003000000000000000000040102000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000001000100001c000101007f00b8630200c03802005e6302001c00010101"
    "00040200000000ff00";

static const char *B825_V20_IDLE_09221408 =
    "000002000401020000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000001010029000101004f02f4bb0700000000002ebb0700290001030f0000";

/* B825 2.0 connected (state 2), real record: a cell listed alone without an uplink (PCI 892, n41, DL 506868, SSB
 * 506670, UL 0, code 3 = 20 MHz) between the cell's configured entries (DL 510000, code 8). */
static const char *B825_V20_CONN_ALONE_09221408 =
    "000002000201020201010000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000001010329000101007c03f4bb0700000000002ebb0700290001030f0000010202020000000202"
    "000000000000000000010201020000000102000000000000000000020201020000000102000000000000000000";

/* B825 3.3 connected, real record, bytes outside state, mode, counts and lists zeroed: PCell n41 509202 with its
 * uplink, and a DL-only SCell (PCI 624, DL 523146, SSB 521310, UL 0, code 7 = 40 MHz). */
static const char *B825_V33_CONN_SCELL_LAX =
    "030003000000000000000000020101000000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000001000200012900030107700212c5070012c507008ea607002900010e0e01"
    "04010870028afb0700000000005ef407002900010711010400030102030002040203020002040000c80000";

static double field_of(const char *json, const char *carrier_tag, const char *key) {
    const char *c = strstr(json, carrier_tag);
    if (!c) return NAN;
    const char *end = strchr(c, '}'), *at = strstr(c, key);
    return at && at < end ? strtod(at + strlen(key), NULL) : NAN;
}

/* A field of the carrier whose object holds carrier_tag: its value, or NAN for absent. */
static void check_field(const char *what, const char *json, const char *carrier_tag, const char *key, double want) {
    double got = field_of(json, carrier_tag, key);
    int ok = strstr(json, carrier_tag) && (isnan(want) ? isnan(got) : got == want);
    if (isnan(want)) printf("%s %s: %s\n", ok ? "ok  " : "FAIL", what, isnan(got) ? "absent" : "present");
    else printf("%s %s: %.0f (wanted %.0f)\n", ok ? "ok  " : "FAIL", what, got, want);
    failed |= !ok;
}

static void feed_b825(const char *hex) {
    static uint8_t b[1024];
    int n = unhex(hex, b);
    feed(0xB825, 1, b, n);
}

int main(void) {
    static uint8_t buf[1024];
    static char out[65536];

    /* 1. B8DD 3.6: configure PCC (PCI 5, ARFCN 501390) and SCC (PCI 5, ARFCN 521310) via minimal B825 3.3. */
    uint8_t cfg[71 + 2 * 23] = { 3, 0, 3, 0 };
    cfg[12] = 2;             /* CONNECTED */
    cfg[14] = 2;             /* SA */
    cfg[68] = 2;             /* 2 serving cells at offset 71 */
    /* cc 0: pci 5, dl 501390, ssb 501390, band 41, bw 100 MHz (code 14) */
    uint8_t *c0 = cfg + 71;
    c0[0] = 0; c0[1] = 5;
    c0[3] = 501390 & 0xFF; c0[4] = (501390 >> 8) & 0xFF; c0[5] = (501390 >> 16) & 0xFF;
    c0[11] = c0[3]; c0[12] = c0[4]; c0[13] = c0[5];
    c0[15] = 41; c0[18] = 14;
    /* cc 1: pci 5, dl 521310, ssb 521310, band 41, bw 60 MHz (code 10) */
    uint8_t *c1 = cfg + 71 + 23;
    c1[0] = 1; c1[1] = 5;
    c1[3] = 521310 & 0xFF; c1[4] = (521310 >> 8) & 0xFF; c1[5] = (521310 >> 16) & 0xFF;
    c1[11] = c1[3]; c1[12] = c1[4]; c1[13] = c1[5];
    c1[15] = 41; c1[18] = 10;
    feed(0xB825, 1, cfg, (int)sizeof cfg);

    /* Wrong length (587) must be ignored. */
    int n = unhex(B8DD_V36_PCC_SSB, buf);
    feed(0xB8DD, 1, buf, n - 1);
    write_stats(out, sizeof out, 1);
    check_str("B8DD 3.6 truncated ignored", out, "\"sinr\":", 0);

    /* Full 588-byte packets: PCC SSB, PCC TRS, SCC SSB. */
    feed(0xB8DD, 1, buf, n);
    n = unhex(B8DD_V36_PCC_TRS, buf);
    feed(0xB8DD, 1, buf, n);
    n = unhex(B8DD_V36_SCC_SSB, buf);
    feed(0xB8DD, 1, buf, n);
    write_stats(out, sizeof out, 1);
    check_near("B8DD 3.6 PCC SS-SINR", field_of(out, "\"arfcn\":501390,", "\"sinr\":"), -2.31, 0.05);
    check_near("B8DD 3.6 PCC CSI-SINR", field_of(out, "\"arfcn\":501390,", "\"csinr\":"), -1.13, 0.05);
    check_near("B8DD 3.6 SCC SS-SINR", field_of(out, "\"arfcn\":521310,", "\"sinr\":"), 2.55, 0.05);

    /* 2. B825 0.7: valid n1@10 cell, then SCG release with uninitialized garbage cell bytes. */
    memset(&sims[0], 0, sizeof sims[0]);
    n = unhex(B825_V07_VALID, buf);
    feed(0xB825, 1, buf, n);
    write_stats(out, sizeof out, 1);
    check_str("B825 0.7 valid cell n1@10", out, "\"pci\":1,\"arfcn\":429980,\"dl_arfcn\":429980,\"band\":1,\"ul_arfcn\":391980,\"bw\":10,\"max_layers\":4", 1);
    check_str("B825 0.7 CONNECTED + NSA", out, "\"nr_rrc\":\"CONNECTED\",\"nr_mode\":\"NSA\"", 1);

    n = unhex(B825_V07_RELEASE_LO, buf);
    feed(0xB825, 1, buf, n);
    write_stats(out, sizeof out, 1);
    check_str("B825 0.7 release (dl=44496 garbage) clears nr", out, "\"nr\":[]", 1);

    n = unhex(B825_V07_VALID, buf);
    feed(0xB825, 1, buf, n);
    n = unhex(B825_V07_RELEASE_HI, buf);
    feed(0xB825, 1, buf, n);
    write_stats(out, sizeof out, 1);
    check_str("B825 0.7 release (dl=4283553696 garbage) clears nr", out, "\"nr\":[]", 1);

    /* 3. A cell listed alone without an uplink names the cell, not its carrier: no width, DL channel or layers of it,
     * in idle and in connected state. With an uplink, or beside other cells, a cell is configuration.
     * The reader takes the uplink from the word after the DL channel: every layout must have room for it there. */
    int ul_after_dl = 1;
    for (size_t r = 0; r < sizeof B825_ROWS / sizeof B825_ROWS[0]; r++)
        if (f_width(B825_ROWS[r][B825_DL_ARFCN]) != 32 || !f_within(f_moved(B825_ROWS[r][B825_DL_ARFCN], 32), B825_ROWS[r][B825_SIZE])) ul_after_dl = 0;
    printf("%s B825 layouts: the uplink word after the DL channel, inside the entry\n", ul_after_dl ? "ok  " : "FAIL");
    failed |= !ul_after_dl;
    memset(&sims[0], 0, sizeof sims[0]);
    feed_b825(B825_V07_CONN_0806);
    write_stats(out, sizeof out, 1);
    check_field("B825 0.7 connected n41: bw", out, "\"pci\":395,", "\"bw\":", 40);
    check_field("B825 0.7 connected n41: dl_arfcn", out, "\"pci\":395,", "\"dl_arfcn\":", 522078);
    feed_b825(B825_V07_IDLE_0806);
    write_stats(out, sizeof out, 1);
    check_str("B825 0.7 idle entry: IDLE", out, "\"nr_rrc\":\"IDLE\"", 1);
    check_field("B825 0.7 idle entry: band", out, "\"pci\":395,", "\"band\":", 41);
    check_field("B825 0.7 idle entry: no bw", out, "\"pci\":395,", "\"bw\":", NAN);
    check_field("B825 0.7 idle entry: no dl_arfcn", out, "\"pci\":395,", "\"dl_arfcn\":", NAN);
    check_field("B825 0.7 idle entry: no max_layers", out, "\"pci\":395,", "\"max_layers\":", NAN);

    memset(&sims[0], 0, sizeof sims[0]);
    feed_b825(B825_V07_NSA_STATE3);
    write_stats(out, sizeof out, 1);
    check_str("B825 0.7 NSA state 3, cell with uplink kept",
              out, "\"pci\":1,\"arfcn\":429980,\"dl_arfcn\":429980,\"band\":1,\"ul_arfcn\":391980,\"bw\":10,\"max_layers\":4", 1);
    feed_b825(B825_V07_NSA_STATE3_TWO);
    write_stats(out, sizeof out, 1);
    check_field("B825 0.7 NSA state 3, two cells: PCell bw", out, "\"pci\":1,", "\"bw\":", 10);
    check_field("B825 0.7 NSA state 3, two cells: DL-only SCell bw", out, "\"pci\":2,", "\"bw\":", 40);
    check_field("B825 0.7 NSA state 3, two cells: DL-only SCell dl_arfcn", out, "\"pci\":2,", "\"dl_arfcn\":", 640000);

    memset(&sims[0], 0, sizeof sims[0]);
    feed_b825(B825_V33_IDLE_LAX);
    write_stats(out, sizeof out, 1);
    check_field("B825 3.3 idle entry: carrier by its SSB", out, "\"pci\":5,", "\"arfcn\":", 126510);
    check_field("B825 3.3 idle entry: band", out, "\"pci\":5,", "\"band\":", 71);
    check_field("B825 3.3 idle entry: scs", out, "\"pci\":5,", "\"scs\":", 15);
    check_field("B825 3.3 idle entry: no bw", out, "\"pci\":5,", "\"bw\":", NAN);
    check_field("B825 3.3 idle entry: no dl_arfcn", out, "\"pci\":5,", "\"dl_arfcn\":", NAN);
    check_field("B825 3.3 idle entry: no max_layers", out, "\"pci\":5,", "\"max_layers\":", NAN);

    memset(&sims[0], 0, sizeof sims[0]);
    feed_b825(B825_V310_IDLE_UL_VF);
    write_stats(out, sizeof out, 1);
    check_field("B825 3.10 idle cell with uplink: bw", out, "\"pci\":127,", "\"bw\":", 10);
    check_field("B825 3.10 idle cell with uplink: dl_arfcn", out, "\"pci\":127,", "\"dl_arfcn\":", 156600);

    memset(&sims[0], 0, sizeof sims[0]);
    feed_b825(B825_V20_IDLE_09221408);
    write_stats(out, sizeof out, 1);
    check_field("B825 2.0 idle entry: band", out, "\"pci\":591,", "\"band\":", 41);
    check_field("B825 2.0 idle entry: no bw", out, "\"pci\":591,", "\"bw\":", NAN);

    memset(&sims[0], 0, sizeof sims[0]);
    feed_b825(B825_V20_CONN_ALONE_09221408);
    write_stats(out, sizeof out, 1);
    check_str("B825 2.0 connected alone: CONNECTED", out, "\"nr_rrc\":\"CONNECTED\"", 1);
    check_field("B825 2.0 connected alone: band", out, "\"pci\":892,", "\"band\":", 41);
    check_field("B825 2.0 connected alone: no bw", out, "\"pci\":892,", "\"bw\":", NAN);
    check_field("B825 2.0 connected alone: no dl_arfcn", out, "\"pci\":892,", "\"dl_arfcn\":", NAN);
    check_field("B825 2.0 connected alone: no max_layers", out, "\"pci\":892,", "\"max_layers\":", NAN);

    memset(&sims[0], 0, sizeof sims[0]);
    feed_b825(B825_V33_CONN_SCELL_LAX);
    write_stats(out, sizeof out, 1);
    check_field("B825 3.3 connected DL-only SCell: bw", out, "\"arfcn\":521310,", "\"bw\":", 40);
    check_field("B825 3.3 connected DL-only SCell: dl_arfcn", out, "\"arfcn\":521310,", "\"dl_arfcn\":", 523146);

    puts(failed ? "FAILED" : "nr_v3_layouts_test: ok");
    return failed;
}
