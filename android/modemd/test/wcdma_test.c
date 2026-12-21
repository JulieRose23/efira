/*
 * wcdma_test.c: unit tests for Qualcomm 3G WCDMA / HSPA+ / DC-HSDPA / HSUPA / RLC decoders (diag_wcdma.h).
 * Runs on the host (in android/modemd):
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I test/host -o /tmp/wcdma_test test/wcdma_test.c -lm && /tmp/wcdma_test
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

int main(void) {
    static char out[65536];
    /* Start the SIM 1 window at test_ms. */
    write_stats(out, sizeof out, 1);

    /* 1. Empty 0x4116 (num_trch == 0) must not activate "wcdma". */
    uint8_t bler0[3] = { 0, 100, 0 };
    feed_bin(1, 0x4116, bler0, sizeof bler0);
    write_stats(out, sizeof out, 1);
    forbid("empty 0x4116", out, "\"wcdma\"");

    /* 2. Full WCDMA / DC-HSDPA / HSUPA / RLC AM session on SIM 1 over 1000 ms. */
    test_ms += 1000;

    /* 0x4125 RRC State = CELL_DCH (3) */
    uint8_t rrc[1] = { 3 };
    feed_bin(1, 0x4125, rrc, 1);

    /* 0x4127 Cell ID: UL 9737, DL 10687, CID 1048577, PSC 34, MCC 424, MNC 03, LAC 4098, RAC 3 */
    uint8_t cid[32] = { 0 };
    put32(cid + 0, 9737);
    put32(cid + 4, 10687);
    put32(cid + 8, 1048577);
    put16(cid + 16, (uint16_t)(34 << 4));
    cid[18] = 4; cid[19] = 2; cid[20] = 4;
    cid[21] = 0; cid[22] = 3; cid[23] = 0x0F;
    put32(cid + 24, 4098);
    put32(cid + 28, 3);
    feed_bin(1, 0x4127, cid, sizeof cid);

    /* 0x410D PRACH: max_tx=24 dBm, offset=2 dB, max_pre=20 */
    uint8_t prach[12] = { 0 };
    put16(prach + 0, 24);
    prach[10] = 2;
    prach[11] = 20;
    feed_bin(1, 0x410D, prach, sizeof prach);

    /* 0x4160 RACH: len=20 ms, preambles=2, AICH=1 (Positive ACK), tx=-14 dBm */
    uint8_t rach[17] = { 0 };
    rach[0] = 20; rach[1] = 2; rach[2] = 1; rach[16] = (uint8_t)(int8_t)-14;
    feed_bin(1, 0x4160, rach, sizeof rach);

    /* 0x4116 TrCH BLER: 1 TrCH, 200 CRCs, 5 errors -> 2.50 % */
    uint8_t bler[12] = { 0 };
    bler[0] = 1;
    put32(bler + 4, 200);
    put32(bler + 8, 5);
    feed_bin(1, 0x4116, bler, sizeof bler);

    /* 0x4176 v3 AGC: 1 sample, C0Ch0=-310 (-85.8 dBm), C0Ch1=-402 (-95.0 dBm), C1Ch0=-283 (-83.1 dBm), TX=428 (+24.0 dBm) */
    uint8_t agc[10 + 66] = { 0 };
    agc[0] = 3; agc[1] = 1; agc[4] = 1; agc[5] = 3; agc[8] = 1;
    agc[10 + 0] = 0x13; /* C0Ch0 | C1Ch0 | C0Ch1 */
    agc[10 + 4] = 0x40; /* TX On */
    put16(agc + 10 + 6, (uint16_t)(int16_t)-310);
    put16(agc + 10 + 8, (uint16_t)(int16_t)-283);
    put16(agc + 10 + 14, (uint16_t)(int16_t)-402);
    put16(agc + 10 + 22, (uint16_t)(int16_t)428);
    feed_bin(1, 0x4176, agc, sizeof agc);

    /* 0x4023 v8 Power Control: 1 sample, slot_fmt=8, pilot=1, wt_pilot=2, wt_ntio=4976, wt_tamp=78810228 -> ~11.89 dB;
     * FPC 3/15 up (20.0%), RTCP 9/15 up (60.0%) */
    uint8_t pc[15 + 34] = { 0 };
    pc[0] = 8; pc[1] = 1;
    put16(pc + 9, 1);
    put16(pc + 11, 2);
    pc[14] = (uint8_t)(8 << 1);
    put16(pc + 15 + 0, 4976);
    put32(pc + 15 + 2, 78810228u);
    put16(pc + 15 + 8, 0x0007);   /* 3 up bits */
    put16(pc + 15 + 12, 0x01FF);  /* 9 up bits */
    put16(pc + 15 + 16, 0x7FFF);  /* all 15 valid */
    feed_bin(1, 0x4023, pc, sizeof pc);

    /* 0x41AC v1 Active Set: primary 10687 PSC 34 (ref), secondary 10662 PSC 34 */
    uint8_t aset[7 + 24] = { 0 };
    aset[0] = 1; aset[1] = 1; put16(aset + 2, 10687); aset[4] = 1; put16(aset + 5, 10662);
    aset[7 + 0] = 1; put16(aset + 7 + 1, 34);
    aset[7 + 12 + 0] = 0; put16(aset + 7 + 12 + 1, 34);
    feed_bin(1, 0x41AC, aset, sizeof aset);

    /* 0x4179 v7 PN Search (tbl=1, 2 tasks: C0 PSC 34 ASET RXD=0, C1 PSC 34 ASET RXD=3) */
    uint8_t pn[18 + 22 + 60 + 108] = { 0 };
    pn[0] = 7; pn[1] = 1; pn[2] = 15;
    put16(pn + 3, (uint16_t)(int16_t)-310);  /* C0Ch0 -85.8 dBm */
    put16(pn + 5, (uint16_t)(int16_t)-402);  /* C0Ch1 */
    put16(pn + 7, (uint16_t)(int16_t)-283);  /* C1Ch0 -83.1 dBm */
    put16(pn + 9, (uint16_t)(int16_t)-390);  /* C1Ch1 */
    put16(pn + 12, 10687);
    put16(pn + 14, 10662);
    pn[16] = 2;
    /* Task 0: coh=31, noncoh=0, rxd=0, car=0, psc=34, set=0 */
    pn[18 + 0] = 31; pn[18 + 1] = 0; pn[18 + 2] = 0;
    put16(pn + 18 + 6, (uint16_t)(34 << 4)); pn[18 + 10] = 0;
    /* Task 1: coh=31, noncoh=0, rxd=3, car=1, psc=34, set=0 */
    pn[29 + 0] = 31; pn[29 + 1] = 0; pn[29 + 2] = (uint8_t)(3 | (1 << 5));
    put16(pn + 29 + 6, (uint16_t)(34 << 4)); pn[29 + 10] = 0;
    /* Finished task 0 (@40, 60B): tot_e=2000 -> ~ -6.6 dB Ec/Io, RSCP ~ -92.4 dBm */
    put32(pn + 40, 2000);
    /* Finished task 1 (@100, 108B): tot_e=2500 -> ~ -5.7 dB Ec/Io, RSCP ~ -88.8 dBm */
    put32(pn + 100, 2500);
    feed_bin(1, 0x4179, pn, sizeof pn);

    /* 0x4005 v2 Reselection: 1 monitored neighbour (10687, PSC 227, RSCP -110 dBm, Ec/Io -20.0 dB) */
    uint8_t resel[7 + 16] = { 0 };
    resel[0] = (uint8_t)((2 << 6) | 1);
    put16(resel + 7, 10687); put16(resel + 9, 227);
    resel[7 + 4] = (uint8_t)(int8_t)(-110 + 21);
    resel[7 + 7] = (uint8_t)(int8_t)(-40);
    feed_bin(1, 0x4005, resel, sizeof resel);

    /* 0x4222 v15 DC-HSDPA: 1 sample, 2 carriers (6 + 2*41 = 88B), Cat 24, 64QAM.
     * C0: pass, TBS=20000 bits, 64QAM (2), 15 codes, CQI=24.0 (384)
     * C1: fail, TBS=10000 bits, 16QAM (1), 10 codes, CQI=22.0 (352) */
    uint8_t hs[6 + 82] = { 0 };
    hs[0] = 15; hs[1] = 1; hs[3] = (uint8_t)(1 << 6); /* nc - 1 = 1 -> 2 carriers */
    hs[4] = (uint8_t)(1 << 4); /* C0 64QAM */
    hs[5] = (uint8_t)(24 << 3); /* Cat 24 */
    /* C0 @6 */
    hs[6 + 2] = (uint8_t)((1 << 5) | (1 << 6)); /* SCCH valid + DSCH pass */
    hs[6 + 4] = (uint8_t)(15 << 4);             /* 15 codes */
    hs[6 + 5] = 2;                              /* 64QAM, HARQ 0 */
    hs[6 + 6] = 1;                              /* NDI 1 */
    put16(hs + 6 + 8, 20000);
    put16(hs + 6 + 37, (uint16_t)(384 << 1));   /* Final CQI 24.0 */
    /* C1 @47 */
    hs[47 + 2] = (uint8_t)(1 << 5);             /* SCCH valid + DSCH fail */
    hs[47 + 4] = (uint8_t)(10 << 4);            /* 10 codes */
    hs[47 + 5] = 1;                             /* 16QAM, HARQ 0 */
    hs[47 + 6] = 1;                             /* NDI 1 */
    put16(hs + 47 + 8, 10000);
    put16(hs + 47 + 37, (uint16_t)(352 << 1));  /* Final CQI 22.0 */
    feed_bin(1, 0x4222, hs, sizeof hs);

    /* 0x421C v3 UL HS-DPCCH: 2 samples (1 ACK, 1 DTX) */
    uint8_t dpcch[5 + 36] = { 0 };
    dpcch[0] = 3; dpcch[1] = 2;
    dpcch[5 + 4] = 2;  /* ACK */
    dpcch[23 + 4] = 1; /* DTX */
    feed_bin(1, 0x421C, dpcch, sizeof dpcch);

    /* 0x4345 v1 EUL Link Stats: 2ms TTI, 100 frames, new=80, retx=10, dtx=10, raw=5000 (320k bits), sched=4000 (256k bits) */
    uint8_t eul[65] = { 0 };
    eul[0] = 1; eul[3] = 0; /* 2ms TTI */ eul[4] = 100;
    put16(eul + 13, 2000); /* sum SG -> 20.0 */
    eul[15] = 80; eul[16] = 10; eul[17] = 10;
    put16(eul + 21, 3600); /* sum ETFCI -> 40.0 */
    put16(eul + 23, 5000); /* raw */
    put16(eul + 25, 4000); /* sched */
    put16(eul + 35, (uint16_t)(int16_t)-500); /* sum DPCCH -> -5.0 dBm */
    eul[57] = 75; /* happy -> 75.0% */
    feed_bin(1, 0x4345, eul, sizeof eul);

    /* 0x4342 v1 EUL E-DPCH: 1 frame, Edch On, SfCode 0 (2xSF2+2xSF4 16QAM) */
    uint8_t dpch[6 + 4] = { 0 };
    dpch[0] = 1; dpch[3] = 1;
    dpch[6 + 3] = 1; /* on=1, sf=0 (16QAM) */
    feed_bin(1, 0x4342, dpch, sizeof dpch);

    /* 0x414A RLC DL AM (two snapshots 500ms apart -> 100,000 bytes / 0.5s = 1.600 Mbps) */
    uint8_t rlc_dl[1 + 23] = { 0 };
    rlc_dl[0] = 1; rlc_dl[1] = 19; rlc_dl[3] = 5; /* DTCH */
    put32(rlc_dl + 4, 10000); put16(rlc_dl + 14, 100); put16(rlc_dl + 12, 0);
    feed_bin(1, 0x414A, rlc_dl, sizeof rlc_dl);
    test_ms += 500;
    put32(rlc_dl + 4, 110000); put16(rlc_dl + 14, 300); put16(rlc_dl + 12, 2);
    feed_bin(1, 0x414A, rlc_dl, sizeof rlc_dl);

    write_stats(out, sizeof out, 1);
    expect("tx power", out, "\"tx\":24.0");
    expect("sir", out, "\"sir\":11.89");
    expect("bler", out, "\"bler\":2.50");
    expect("tpc_dl", out, "\"tpc_dl\":20.0");
    expect("tpc_ul", out, "\"tpc_ul\":60.0");
    expect("rrc", out, "\"rrc\":\"CELL_DCH\"");
    expect("rssi", out, "\"rssi\":-85.8");
    expect("rssi_rx", out, "\"rssi_rx\":[-85.8,-95.0]");
    expect("rssi_c1", out, "\"rssi_c1\":-83.1");
    expect("rach", out, "\"rach_max\":20,\"rach_offset\":2,\"rach_max_tx\":24,\"rach_tx\":-14,\"rach_preambles\":2,\"rach_len\":20,\"rach_aich\":1");
    expect("cell", out, "\"cell\":{\"dl\":10687,\"psc\":34,\"ul\":9737,\"cid\":1048577,\"lac\":4098,\"rac\":3,\"mcc\":\"424\",\"mnc\":\"03\"}");
    expect("cells primary+dc+nb", out, "\"cells\":[[10687,34,");
    expect("cells dc secondary", out, "[10662,34,");
    expect("cells neighbour", out, "[10687,227,-110.0,-20.0,2]");
    expect("hsdpa dc+cat+64qam", out, "\"cat\":24,\"qam64\":true,\"dc\":true");
    expect("hsdpa bler", out, "\"bler\":50.00,\"ibler\":50.00");
    expect("hsdpa dpcch ack/dtx", out, "\"ack\":50.0,\"nack\":0.0,\"dtx\":50.0");
    expect("hsupa", out, "\"tti\":2,\"retx\":11.11,\"dtx\":10.0,\"etfci\":40.0,\"sg\":20.0,\"happy\":75.0,\"dpcch\":-5.0,\"sf\":\"2xSF2+2xSF4\",\"mod\":\"16QAM\"");
    expect("rlc_dl", out, "\"rlc_dl\":1.600");

    /* 3. Truncated / fuzz safety: every WCDMA code with 0..8 bytes must not crash under ASan/UBSan. */
    static const uint16_t wcodes[] = {
        0x4005, 0x4023, 0x410D, 0x4116, 0x4125, 0x4127, 0x4138, 0x414A,
        0x4160, 0x4176, 0x4179, 0x41AC, 0x421C, 0x4222, 0x4342, 0x4344, 0x4345
    };
    uint8_t junk[8] = { 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF };
    for (size_t i = 0; i < sizeof wcodes / sizeof wcodes[0]; i++)
        for (int len = 0; len <= 8; len++)
            feed_bin(2, wcodes[i], junk, len);
    write_stats(out, sizeof out, 2);

    /* 4. Active Set downgrade via 0x4179 without 0x41AC: moving PSC 34 from ASET (0) to Monitored (2) takes effect immediately. */
    test_ms += WCDMA_HOLD_MS + 1000;
    write_stats(out, sizeof out, 1);
    forbid("expired wcdma", out, "\"wcdma\"");

    /* Feed 0x4179 v8: PSC 34 as ASET (0), then 50ms later as Monitored (2) alongside PSC 99 as ASET (0). */
    uint8_t pn8[14 + 11 + 52] = { 0 };
    pn8[0] = 8; pn8[1] = 1; pn8[2] = 1;
    put16(pn8 + 3, (uint16_t)(int16_t)-310);
    put16(pn8 + 8, 10687);
    pn8[12] = 1;
    pn8[14 + 0] = 31; pn8[14 + 1] = 0; pn8[14 + 2] = 0;
    put16(pn8 + 14 + 6, (uint16_t)(34 << 4)); pn8[14 + 10] = 0;
    put32(pn8 + 25, 2000);
    feed_bin(1, 0x4179, pn8, sizeof pn8);
    test_ms += 50;
    pn8[14 + 10] = 2; /* Intra Freq Monitored Set */
    feed_bin(1, 0x4179, pn8, sizeof pn8);
    put16(pn8 + 14 + 6, (uint16_t)(99 << 4)); pn8[14 + 10] = 0; /* New ASET PSC 99 */
    feed_bin(1, 0x4179, pn8, sizeof pn8);
    write_stats(out, sizeof out, 1);
    expect("new aset psc 99", out, "[10687,99,");
    expect("downgraded psc 34", out, ",2]]");
    forbid("stale aset psc 34", out, "[10687,34,-92.4,-6.6,0]");

    if (failed) return 1;
    puts("wcdma_test: OK");
    return 0;
}
