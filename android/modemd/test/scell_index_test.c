/*
 * scell_index_test.c: an SCell's measurements go to the modem's carrier, not to its RRC SCell index (scell_of() in
 * efira-diagd.c). Packets from an SM8250 (X55) on Vodafone UA: PCell B3 1700/113, SCell B8 3676/309 under RRC index 2
 * and carrier 1. Runs on the computer:
 *   cc -w -I android/modemd/test/host -o /tmp/scell_index_test android/modemd/test/scell_index_test.c -lm && /tmp/scell_index_test
 * Each case runs in its own child process, so the helper's state starts empty.
 */
#include <sys/socket.h>
#include <sys/wait.h>
/* Bionic-only names (for the unused socket server); <android/dlext.h> and <sys/prctl.h> come from test/host. */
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

/* B179 v4: the B8 under RRC index 2, the B3 PCell under 0. */
static const char *B179_B8 = "04000000020000005c0e00003501790fb105b1056601660100000000";
static const char *B179_B3 = "0400000000000000a40600007100a10f660566057901790100000000";
/* B193 v1, serving cell subpacket v48: the B8 under index 2 (cell word 0x1535: PCI 309, index 2, serving), the B3
 * under 0 (0x1071); the same before the swap (B8 PCell 0x1135, B3 SCell 0x1271); a synthetic second SCell, EARFCN 100
 * PCI 311 under index 1 (0x1337). */
#define B193_HEAD "0101000019309c00"
#define B193_B8_CELL "000000008f01000068690100b4b4780c8fd915007ad55a00b00500006009960000d03200ad055b002bad94133901000039e53416ab9a160000000000d3020000fafff6ff000000002a002d0000000000000020ed9e725d000b9abb008e590300000000006c9d0000d9240100a47f0300000000000000000039010000f2150000ab1800000000000000000000"
#define B193_B3_CELL "00009001000068690100b4b4800c9089150066b546006d0400000555450000202e00626556007ae94517740100007ae99517a8b20d0000000000a8020000f5ff0500000000002c002c00000000000000f0da4cb47b022eca1c00e1b50200000000001803030053160000e99f020000000000000000007a010000df1c00007d0d00000000000000000000"
static const char *B193_B8 = B193_HEAD "5c0e0000010003000001ffff" "3515" B193_B8_CELL;
static const char *B193_B3 = B193_HEAD "a4060000010003000001ffff" "7110" B193_B3_CELL;
static const char *B193_B8_PCELL = B193_HEAD "5c0e0000010003000001ffff" "3511" B193_B8_CELL;
static const char *B193_B3_SCELL1 = B193_HEAD "a4060000010003000001ffff" "7112" B193_B3_CELL;
static const char *B193_OTHER_SCELL1 = B193_HEAD "64000000010003000001ffff" "3713" B193_B8_CELL;
/* CSF: B14D v162 for carrier 1 / RRC index 2 and for the PCell; B14E v163 for carrier 1 / index 2. */
static const char *B14D_B8 = "a2a758080d0e0100040000008b09000000000000";
static const char *B14D_B3 = "a2d71800091af020040000008e09030000000000";
static const char *B14E_B8 = "a3054f08049c070201f4ffffff00000000000000000000000000004000000000000000008027290000000000";
/* B173 v48, one record of two TBs: the phone's own (carrier 0), and the same on carrier 1. */
static const char *B173_PCELL = "30010203360a0902020002000001000053b00000a7041e090401000013000000850219090601000000000000";
static const char *B173_SCELL = "30010203360a0902020102000001000053b00000a7041e090401000013000000850219090601000000000000";
/* B184 v48 (synthetic): PCell 1700/113 band 3, one SCell 3676/309 band 8, activated, modem id 1. */
static const char *B184 = "3000010000000000a406000071000305000000005c0e00003501080202000001";
/* The same with the SCell under id 2 (ll_id, the last byte of its entry), unlike the carrier its data and levels
 * come under. 20 MHz (code 5), to tell its width from the PCell's. */
static const char *B184_ID2 = "3000010000000000a406000071000305000000005c0e00003501080502000002";

/* B184 v50 from an SM8250 (SDX55): PCell 3025/74 B7 15 MHz, SCells 499/68 B1 and 1500/5 B3,
 * 20 MHz each, both activated, ids 1 and 2. An SCell entry is 88 bytes: 12 of identity, 4 of padding, then three
 * counter blocks with 64-bit fields (the list starts at 328). */
static const char *B184_V50_SONY =
    "320002005f010000d10b00004a00074bf11f0000a2fd0000e40e0b00000000006c385806000000009f7a0000000000006df39d0200000000"
    "0000000000000000a96b000000000000125d5d040000000000000000000000009a8b0000a2fd000026b5e401000000006c38580600000000"
    "3e85080000000000410e00000000000068320300000000000000000000000000db0a000000000000d8cf3700000000000000000000000000"
    "8207000000000000a61d4500000000000000000000000000c31500000000000030e3240000000000000000000000000065d2000000000000"
    "a00000000000000056fc0100000000000000000000000000db0a000000000000d8cf37000000000000000000000000008207000000000000"
    "a61d450000000000000000000000000022080000000000001ead2300000000000000000000000000c80a000000000000f301000044000164"
    "02000101000000005571000000000000fd919302000000000000000000000000c908000000000000d1bc3100000000000000000000000000"
    "c908000000000000d1bc3100000000000000000000000000dc050000050003640200020200000000f37400000000000040188e0200000000"
    "00000000000000009409000000000000e57f29000000000000000000000000009409000000000000e57f2900000000000000000000000000";

/* B184 v50 from an SM8850 (X85) on Telekom.de: PCell 1300/453 B3 20 MHz, SCells 10020/485 B32 20 MHz,
 * 1444/497 B3 10 MHz and 3749/29 B8 10 MHz, configured, ids 1-3. Its SCell entries are 84 bytes, without the SDX55's
 * padding: 328 + 3 x 84. */
static const char *B184_V50_X85 =
    "320003040d01000014050000c50103640c000000000000009a02000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000000000000000000000000000000c000000000000009a020000000000000000000000000000"
    "8400000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000008400000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000024270000e5012064"
    "0100010100000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000a4050000f101033201010202000000000000000000000000000000000000000000000000"
    "000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000a50e00001d000832"
    "0100030300000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000"
    "0000000000000000000000000000000000000000";

/* B139 v162 from the same phone, a moment of uplink CA on the 1444 SCell (RRC gave only it an uplink): two PUSCH
 * records of 25 RBs, 85 bytes, "UL Carrier Index" 1 and "DL Carrier Index" 2. B16D and B16E name that carrier 2. */
static const char *B139_V162_X85 =
    "a2c505006e0c00006a0c01000e878c0055006400000000000000000000000000000000000000000000000000641800000000000000002400"
    "0000000000000000000000000000000000000000000000000000000000000000000000000000000000000000e5cdcc4ca8aa50056d0c0100"
    "20908c0055006400000000000000000000000000000000000000000000000000641800000000000000002400000000000000000000000000"
    "0000000000000000000000000000000000000000000000000000000000000000e5cdcc4c51aa5005";

/* Real MSM8998 logs: B179 v4 (PCell B7 2850/139 + SCell B1 101/180 under RRC index 2), B126 v122 (carrier
 * 1 at bit 406:4, PCI 180 on two distinct subframes), and B173 v32 (carrier 0 + carrier 1). */
static const char *OP5_B179_PCELL = "0400000000000000220b00008b00ce21bc06bc065c015c01020000008c00a505a5056d006d0000008a0096059605350035000000";
static const char *OP5_B179_SCELL2 = "040000000200000065000000b400992212071207410141010300000041005d065d06970097000000b50068066806800080000000d9011b061b06d100d1000000";
static const char *OP5_B126_CC1_A = "7ab4126cfa477011f8ffffffff1f03000000000000000000f8ffffffff1f03000000000000000000c0000004885ca816885c4800050000000000000000000000";
static const char *OP5_B126_CC1_B = "7ab4206cfa477011ffffffffffff03000000000000000000ffffffffffff03000000000000000000c00000047063a81670634800050000000000000000000000";
static const char *OP5_B173_CC1 = "20080000803b32020201c000610d18320600c010710c173206000000803b60020200c700f90b0e600400c710f90b0e6004000000813b32020201c700d90d193206008710610d183206000000813b600202008600f90b0e6004008610f90b0e6004000000823b32020201c600d90d193206008610610d183206000000823b64020200c500710c0e6404008510710c0e6404000000833b320202018500d90d19320600c510610d183206000000833b64020200c400710c0e640400c410710c0e6404000000";
/* Real swap from the same log: RRC index 1 is B7 2850/294 (carrier 2, 100 RBs) and RRC index 2 is B1 101/436
 * (carrier 1, 50 RBs); plus a real MSM8998 duplicate-subframe DSP race (carrier 1 stamped with PCI 336 twice in SFN 286.1). */
static const char *OP5_SW_B179_0 = "0400000000000000090700008501a7198b058b050e010e0105000000f10150055005c000c00000006c014e054e05b900b9000000830140054005ce00ce0000006f001c051c056b006b0000005f010a050a05690069000000";
static const char *OP5_SW_B179_1 = "0400000001000000220b00002601f019310531052c012c01010000002701c204c204d900d9000000";
static const char *OP5_SW_B179_2 = "040000000200000065000000b40183190e050e051301130107000000d401240524052f012f0100004400ee04ee04070107010000b301aa04aa04b900b9000000ec008204820486008600000043007d047d04910091000000d501630463048400840000008d017d047d046f006f000000";
static const char *OP5_SW_B126_C1_A = "7ab48950a8d07041ffffffffffff03000000000000000000ffffffffffff03000000000000000000800000043822a41600004400050000000000000000000000";
static const char *OP5_SW_B126_C1_B = "7ab48b50a8d07041f0ffffffffffffffffffffff0f000000f0ffffffffffffff0000000000000000800000048856a41600004400050000000000000000000000";
static const char *OP5_SW_B126_C2_A = "7a268950a8d07041ffffffffffffffffffffffff0f000000ffffffffffffffffffffffff0f00000080000004884da41600008400010000000000000000000000";
static const char *OP5_SW_B126_C2_B = "7a268b50a8d0704100ffffffffffffffffffffff0000000000ffffffffffffffffffffff0000000080000004a044a41600008400010000000000000000000000";
static const char *OP5_B126_RACE = "7a50c323b8697041ffffe3ffffff03000000000000000000ffffe3ffffff0300000000000000000080000004a047a81600004800050000000000000000000000";
/* B179 v4 placing PCI 336 (0x0150) at RRC index 3 to verify a single-subframe duplicate race does not steal carrier 1. */
static const char *OP5_B179_RRC3_336 = "04000000030000009c180000500183190e050e051301130100000000";

static void feed(uint16_t code, const char *hex) {
    uint8_t f[2048];
    int n = (int)strlen(hex) / 2;
    for (int i = 0; i < n; i++) sscanf(hex + 2 * i, "%2hhx", &f[12 + i]);
    f[0] = (uint8_t)(n + 12); f[1] = (uint8_t)((n + 12) >> 8);
    f[2] = (uint8_t)code; f[3] = (uint8_t)(code >> 8);
    memset(f + 4, 0, 8);
    pthread_mutex_lock(&lock);
    decode_locked(2, 1, f, n + 12);   /* SIM 2, as on the SM8250 */
    pthread_mutex_unlock(&lock);
}

static char out[65536];
static void stats(void) { write_stats(out, sizeof out, 2); }

/* The LTE carrier entry of [slot] in the last stats, NULL when there is none. */
static const char *carrier(int slot) {
    static char one[4096];
    char key[24];
    snprintf(key, sizeof key, "{\"slot\":%d,", slot);
    const char *at = strstr(out, key);
    if (!at) return NULL;
    const char *end = strstr(at + 1, "{\"slot\":");
    const char *close = strstr(at, "}]");
    if (!end || (close && close < end)) end = close;
    size_t len = end ? (size_t)(end - at) : strlen(at);
    if (len >= sizeof one) len = sizeof one - 1;
    memcpy(one, at, len);
    one[len] = 0;
    return one;
}

static int failed;
static void check(const char *what, int ok) {
    if (!ok) { printf("FAIL %s\n  %s\n", what, out); failed = 1; }
}
static int has(int slot, const char *text) { const char *c = carrier(slot); return c && strstr(c, text); }

/* Idle: CSF reports pair the B8's RRC index 2 with carrier 1, so it is SCell 1 with its own levels. */
static void idle_paired(void) {
    feed(0xB179, B179_B8);
    feed(0xB179, B179_B3);
    feed(0xB14D, B14D_B8);
    feed(0xB14D, B14D_B3);
    feed(0xB193, B193_B8);
    feed(0xB193, B193_B3);
    stats();
    check("PCell", has(0, "\"earfcn\":1700,\"pci\":113"));
    check("B8 is carrier 1", has(1, "\"earfcn\":3676,\"pci\":309"));
    check("B8 has its RSRP", has(1, "\"rsrp\":"));
    check("no SCell 2", !carrier(2));
}

/* A CSF report before B179 names the cell: paired once B179 comes. */
static void csf_first(void) {
    feed(0xB14E, B14E_B8);
    feed(0xB179, B179_B8);
    feed(0xB193, B193_B8);
    feed(0xB193, B193_B3);
    stats();
    check("B8 is carrier 1", has(1, "\"earfcn\":3676,\"pci\":309"));
    check("no SCell 2", !carrier(2));
}

/* Under load, the carrier's data and the cell's levels form one entry. */
static void loaded(void) {
    feed(0xB179, B179_B8);
    feed(0xB14D, B14D_B8);
    feed(0xB193, B193_B8);
    feed(0xB193, B193_B3);
    feed(0xB173, B173_PCELL);
    feed(0xB173, B173_SCELL);
    stats();
    check("B8 is carrier 1", has(1, "\"earfcn\":3676,\"pci\":309"));
    check("B8 has its RSRP", has(1, "\"rsrp\":"));
    check("B8 has its SINR", has(1, "\"sinr\":"));
    check("B8 has its data", has(1, "\"tb\":2,"));
    check("no SCell 2", !carrier(2));
}

/* Without CSF reports, a current B184 gives the carrier. */
static void by_b184(void) {
    feed(0xB193, B193_B3);
    feed(0xB184, B184);
    feed(0xB193, B193_B8);
    feed(0xB173, B173_SCELL);
    stats();
    check("B8 is carrier 1", has(1, "\"earfcn\":3676,\"pci\":309"));
    check("band from B184", has(1, "\"band\":8"));
    check("B8 has its RSRP", has(1, "\"rsrp\":"));
    check("no SCell 2", !carrier(2));
}

/* B184 lists the B8 under id 2 while CSF reports pair it with carrier 1, where its data are. Carrier 1 still gets
 * the band, bandwidth and state from the list, the entry does not reappear as SCell 2, and the B179 filtered levels
 * count since the cell is listed. */
static void listed_otherwise(void) {
    feed(0xB193, B193_B3);
    feed(0xB184, B184_ID2);
    feed(0xB179, B179_B8);
    feed(0xB14D, B14D_B8);
    feed(0xB193, B193_B3);
    feed(0xB193, B193_B8);
    feed(0xB173, B173_PCELL);
    feed(0xB173, B173_SCELL);
    stats();
    check("B8 is carrier 1", has(1, "\"earfcn\":3676,\"pci\":309,\"state\":2"));
    check("band from B184", has(1, "\"band\":8"));
    check("bandwidth from B184", has(1, "\"bw\":20.0"));
    check("B8 has its data", has(1, "\"tb\":2,"));
    check("no SCell 2", !carrier(2));
    check("PCell keeps its own", has(0, "\"band\":3,\"bw\":20.0"));
}

/* Nothing pairs the index: the measurement stays under it. */
static void unpaired(void) {
    feed(0xB193, B193_B3);
    feed(0xB193, B193_B8);
    stats();
    check("B8 under its RRC index", has(2, "\"earfcn\":3676,\"pci\":309"));
}

/* The swap: B8 PCell with B3 as SCell 1, then B3 PCell with B8 under index 2. Carrier 1 must not keep the old B3;
 * once paired, it is the B8. */
static void swap(void) {
    feed(0xB193, B193_B8_PCELL);
    feed(0xB193, B193_B3_SCELL1);
    stats();
    check("before: B3 is SCell 1", has(1, "\"earfcn\":1700,\"pci\":113"));
    feed(0xB193, B193_B3);
    feed(0xB193, B193_B8);
    feed(0xB173, B173_SCELL);
    stats();
    check("after: PCell is the B3", has(0, "\"earfcn\":1700,\"pci\":113"));
    check("after: carrier 1 is not the B3", !has(1, "\"earfcn\":1700"));
    feed(0xB179, B179_B8);
    feed(0xB14D, B14D_B8);
    feed(0xB193, B193_B3);
    feed(0xB193, B193_B8);
    feed(0xB173, B173_SCELL);
    stats();
    check("paired: B8 is carrier 1", has(1, "\"earfcn\":3676,\"pci\":309"));
    check("paired: B8 has its RSRP", has(1, "\"rsrp\":"));
    check("paired: no SCell 2", !carrier(2));
}

/* Two SCells: the B8 paired to carrier 1; an unpaired cell under RRC index 1 goes to the free carrier. */
static void two_scells(void) {
    feed(0xB179, B179_B8);
    feed(0xB14D, B14D_B8);
    feed(0xB193, B193_B3);
    feed(0xB193, B193_B8);
    feed(0xB193, B193_OTHER_SCELL1);
    stats();
    check("B8 is carrier 1", has(1, "\"earfcn\":3676,\"pci\":309"));
    check("the other is carrier 2", has(2, "\"earfcn\":100,\"pci\":311"));
}

/* The SDX55's list: the second SCell entry is 88 bytes after the first (read at 84, the third carrier had neither
 * band nor bandwidth). */
static void sony_v50(void) {
    feed(0xB184, B184_V50_SONY);
    stats();
    check("PCell", has(0, "\"earfcn\":3025,\"pci\":74") && has(0, "\"band\":7,\"bw\":15.0"));
    check("first SCell", has(1, "\"earfcn\":499,\"pci\":68,\"state\":2") && has(1, "\"band\":1,\"bw\":20.0"));
    check("second SCell", has(2, "\"earfcn\":1500,\"pci\":5,\"state\":2") && has(2, "\"band\":3,\"bw\":20.0"));
    check("no SCell 3", !carrier(3));
}

/* The X85's list: entries 84 bytes apart (read at 88, the whole log was dropped). */
static void x85_v50(void) {
    feed(0xB184, B184_V50_X85);
    stats();
    check("PCell", has(0, "\"earfcn\":1300,\"pci\":453") && has(0, "\"band\":3,\"bw\":20.0"));
    check("first SCell", has(1, "\"earfcn\":10020,\"pci\":485,\"state\":1") && has(1, "\"band\":32,\"bw\":20.0"));
    check("second SCell", has(2, "\"earfcn\":1444,\"pci\":497,\"state\":1") && has(2, "\"band\":3,\"bw\":10.0"));
    check("third SCell", has(3, "\"earfcn\":3749,\"pci\":29,\"state\":1") && has(3, "\"band\":8,\"bw\":10.0"));
}

/* Its PUSCH on the uplink SCell goes to carrier 2, the one the other logs name, not 1 (B32, downlink only). */
static void x85_pusch_carrier(void) {
    feed(0xB184, B184_V50_X85);
    feed(0xB139, B139_V162_X85);
    stats();
    check("uplink SCell", has(2, "\"ul_rbs\":25"));
    check("not the first SCell", !has(1, "\"ul_rbs\"") && !has(1, "\"ul_mbps\""));
}

/* Single-record B126 v122 (MSM8998): carrier index at bit 406 puts rank/antennas on slot 1 (not PCell) and, after
 * two distinct subframes matching B179's PCI, pairs RRC index 2 (101/180) with carrier 1 where B173 carries its data. */
static int demapper_version = 122;   /* 121 and 141-143 keep the fields read at the same bits */
static void feed_demapper(const char *hex) {
    char log[256];
    snprintf(log, sizeof log, "%02x%s", demapper_version, hex + 2);
    feed(0xB126, log);
}
static void b126_v122_pairs(void) {
    feed(0xB179, OP5_B179_PCELL);
    feed(0xB179, OP5_B179_SCELL2);
    feed_demapper(OP5_B126_CC1_A);
    feed_demapper(OP5_B126_CC1_B);
    feed(0xB179, OP5_B179_SCELL2);
    feed(0xB173, OP5_B173_CC1);
    stats();
    check("PCell has no SCell demaps", has(0, "\"earfcn\":2850,\"pci\":139") && !has(0, "\"rank\":"));
    check("SCell paired to carrier 1", has(1, "\"earfcn\":101,\"pci\":180"));
    check("SCell has rank and antennas", has(1, "\"rank\":2,") && has(1, "\"tx\":2,\"rx\":2"));
    check("SCell has its B173 data", has(1, "\"tb\":8,"));
    check("no duplicate slot 2", !carrier(2));
}

/* Swapped SCells paired by B126 v122, and immunity to a same-subframe DSP buffer race. */
static void b126_v122_swap_and_race(void) {
    feed(0xB179, OP5_SW_B179_0);
    feed(0xB179, OP5_SW_B179_1);
    feed(0xB179, OP5_SW_B179_2);
    feed(0xB126, OP5_SW_B126_C1_A);
    feed(0xB126, OP5_SW_B126_C1_B);
    feed(0xB126, OP5_SW_B126_C2_A);
    feed(0xB126, OP5_SW_B126_C2_B);
    /* Duplicate-subframe race on carrier 1 with PCI 336 (present under RRC index 3) must not re-pair carrier 1. */
    feed(0xB179, OP5_B179_RRC3_336);
    feed(0xB126, OP5_B126_RACE);
    feed(0xB126, OP5_B126_RACE);
    feed(0xB179, OP5_SW_B179_1);
    feed(0xB179, OP5_SW_B179_2);
    stats();
    check("carrier 1 is B1 101/436", has(1, "\"earfcn\":101,\"pci\":436"));
    check("carrier 2 is B7 2850/294", has(2, "\"earfcn\":2850,\"pci\":294"));
}

static void run(const char *name, void (*test)(void)) {
    fflush(stdout);
    pid_t pid = fork();
    if (pid == 0) { failed = 0; test(); fflush(stdout); _exit(failed); }
    int status = 0;
    waitpid(pid, &status, 0);
    int ok = WIFEXITED(status) && WEXITSTATUS(status) == 0;
    printf("%s %s\n", ok ? "ok  " : "FAIL", name);
    if (!ok) failed = 1;
}

int main(void) {
    run("idle, paired by CSF", idle_paired);
    run("CSF before B179", csf_first);
    run("under load", loaded);
    run("paired by B184", by_b184);
    run("B184 numbers the SCell otherwise", listed_otherwise);
    run("nothing pairs", unpaired);
    run("the swap", swap);
    run("two SCells", two_scells);
    run("the Sony's B184 v50", sony_v50);
    run("the X85's B184 v50", x85_v50);
    run("the X85's PUSCH on its uplink SCell", x85_pusch_carrier);
    run("B126 v122 carrier index and SCell pairing", b126_v122_pairs);
    static const int siblings[] = { 121, 141, 142, 143 };
    for (unsigned i = 0; i < sizeof siblings / sizeof *siblings; i++) {
        char name[48];
        snprintf(name, sizeof name, "B126 v%d carrier index and SCell pairing", siblings[i]);
        demapper_version = siblings[i];
        run(name, b126_v122_pairs);
    }
    demapper_version = 122;
    run("B126 v122 SCell swap and DSP race debounce", b126_v122_swap_and_race);
    return failed;
}
