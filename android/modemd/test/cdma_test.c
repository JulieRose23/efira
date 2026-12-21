/*
 * cdma_test.c: unit tests for the CDMA2000 1xRTT and 1xEV-DO decoders in efira-diagd.c and their log codes.
 * Runs on the host (in android/modemd):
 *   cc -Wall -Wextra -Werror -Wno-unused-function -fsanitize=address,undefined -I test/host -o /tmp/cdma_test test/cdma_test.c -lm && /tmp/cdma_test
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

int main(void) {
    /* 0. CODES[] strictly ascending */
    for (int i = 1; i < NCODES; i++) {
        if (CODES[i - 1] >= CODES[i]) {
            fprintf(stderr, "FAIL CODES order at %d: 0x%04X >= 0x%04X\n", i, CODES[i - 1], CODES[i]);
            failed = 1;
        }
    }
    /* Every CDMA / 1xEV code is asked for, no code of equipment 0xD is, and the CDMA codes do not
     * lengthen equipment 1's mask (its length is the highest item + 1, set by codes above 0x11FF). */
    static const uint16_t CDMA_CODES[] = {
        0x1004, 0x1005, 0x1006, 0x1007, 0x1008, 0x100E, 0x102C, 0x1068, 0x1069, 0x1076,
        0x1077, 0x1078, 0x1079, 0x107C, 0x107E, 0x108B, 0x1093, 0x1183, 0x119B, 0x119D,
    };
    for (size_t k = 0; k < sizeof CDMA_CODES / sizeof CDMA_CODES[0]; k++) {
        int found = 0;
        for (int i = 0; i < NCODES; i++) found |= CODES[i] == CDMA_CODES[k];
        if (!found) { fprintf(stderr, "FAIL CDMA code 0x%04X not in CODES\n", CDMA_CODES[k]); failed = 1; }
    }
    int top_all = -1, top_rest = -1;
    for (int i = 0; i < NCODES; i++) {
        if ((CODES[i] >> 12) == 0xD) { fprintf(stderr, "FAIL equipment D code 0x%04X in CODES\n", CODES[i]); failed = 1; }
        if ((CODES[i] >> 12) != 1) continue;
        int item = CODES[i] & 0xFFF;
        if (item > top_all) top_all = item;
        if (CODES[i] >= 0x1200 && item > top_rest) top_rest = item;
    }
    check_eq("equipment 1 mask without the CDMA codes", top_rest, top_all);

    static char out[65536];
    write_stats(out, sizeof out, 1);
    forbid("init no cdma", out, "\"cdma\"");
    forbid("init no evdo", out, "\"evdo\"");

    /* ── 1. CDMA2000 1xRTT on SIM 1 ── */
    test_ms += 1000;
    uint32_t seq0 = l3_seq;

    /* 0x1093 Active Set: band 0 (BC0), channel 283, 1 pilot PN 168 */
    uint8_t p1093[5 + 15] = { 0 };
    p1093[1] = 0;
    put16(p1093 + 2, 283);
    p1093[4] = 1;
    put16(p1093 + 5, 168);
    feed_bin(1, 0x1093, p1093, sizeof p1093);

    /* 0x119B Srch TNG: 4 subpackets (ID 1 state=6 Traffic/RC=3, ID 2 RF BC0 ch283 rx0=-78 rx1=-82 tx=-12,
     * ID 3 active set ref_pn=168 energy=128 -> -6.02 dB, ID 14 FER 1000/20 -> 2.00%) */
    uint8_t p119b[4 + 8 + 16 + 28 + 16] = { 0 };
    p119b[0] = 1; p119b[1] = 4;
    int pos = 4;
    /* sp 1 (8B) */
    p119b[pos] = 1; p119b[pos + 1] = 1; put16(p119b + pos + 2, 8);
    p119b[pos + 4] = 6; /* Traffic */
    p119b[pos + 6] = 3; /* RC3 */
    pos += 8;
    /* sp 2 v1 (16B) */
    p119b[pos] = 2; p119b[pos + 1] = 1; put16(p119b + pos + 2, 16);
    p119b[pos + 4] = 0; put16(p119b + pos + 6, 283);
    p119b[pos + 10] = (uint8_t)(int8_t)-78;
    p119b[pos + 11] = (uint8_t)(int8_t)-82;
    p119b[pos + 14] = (uint8_t)(int8_t)-12;
    pos += 16;
    /* sp 3 (28B: 12B hdr + 1 sector with 1 peak = 16B) */
    p119b[pos] = 3; p119b[pos + 1] = 1; put16(p119b + pos + 2, 28);
    p119b[pos + 8] = 1; p119b[pos + 9] = 1; put16(p119b + pos + 10, 168);
    put16(p119b + pos + 12, 168); put16(p119b + pos + 26, 128);
    pos += 28;
    /* sp 14 baseline (16B): rx=500, err=5 */
    p119b[pos] = 14; p119b[pos + 1] = 1; put16(p119b + pos + 2, 16);
    put32(p119b + pos + 8, 500); put32(p119b + pos + 12, 5);
    feed_bin(1, 0x119B, p119b, sizeof p119b);

    /* Second sp 14 update: rx=1500, err=25 -> delta 1000 / 20 = 2.00% */
    uint8_t p119d[4 + 16] = { 0 };
    p119d[0] = 1; p119d[1] = 1;
    p119d[4] = 14; p119d[5] = 1; put16(p119d + 6, 16);
    put32(p119d + 12, 1500); put32(p119d + 16, 25);
    feed_bin(1, 0x119D, p119d, sizeof p119d);

    /* CDMA 1x OTA signalling forwarded to l3 ring */
    uint8_t ota1x[6] = { 0x01, 0x02, 0x03, 0x04, 0x05, 0x06 };
    feed_bin(1, 0x1007, ota1x, sizeof ota1x);
    check_eq("1x OTA l3_seq", (long)(l3_seq - seq0), 1);

    write_stats(out, sizeof out, 1);
    expect("cdma block", out, "\"cdma\":{");
    expect("cdma band", out, "\"band\":0");
    expect("cdma ch", out, "\"ch\":283");
    expect("cdma pn", out, "\"pn\":168");
    expect("cdma state", out, "\"state\":\"Traffic\"");
    expect("cdma rc", out, "\"rc\":3");
    expect("cdma rssi", out, "\"rssi\":-78.00");
    expect("cdma rssi_rx", out, "\"rssi_rx\":[-78.00,-82.00]");
    expect("cdma ecio", out, "\"ecio\":-6.02");
    expect("cdma tx", out, "\"tx\":-12.00");
    expect("cdma fer", out, "\"fer\":2.00");
    expect("cdma pilot", out, "\"pilots\":[[168,-6.02,0,0,283]]");

    /* ── 2. 1xEV-DO on SIM 1 ── */
    test_ms += 1000;
    seq0 = l3_seq;

    /* 0x107E State: Connected (5), Open (4), hybrid=1 */
    uint8_t p107e[9] = { 5, 4, 0, 0, 0, 0, 0, 0, 1 };
    feed_bin(1, 0x107E, p107e, sizeof p107e);

    /* 0x1069 Power (13B): PA on (0x20), tx_open=-20.0, tx_closed=+1.5, tx_pilot=-10.5, tx_total=-6.25, rx0=-75.5, rx1=-79.25 */
    uint8_t p1069[13] = { 0 };
    p1069[0] = 0x20;
    put16(p1069 + 1, (uint16_t)(int16_t)(-20 * 256));
    put16(p1069 + 3, (uint16_t)(int16_t)(384));     /* +1.5 dB */
    put16(p1069 + 5, (uint16_t)(int16_t)(-2688));   /* -10.5 dBm */
    put16(p1069 + 7, (uint16_t)(int16_t)(-1600));   /* -6.25 dBm */
    put16(p1069 + 9, (uint16_t)(int16_t)(-19328));  /* -75.5 dBm */
    put16(p1069 + 11, (uint16_t)(int16_t)(-20288)); /* -79.25 dBm */
    feed_bin(1, 0x1069, p1069, sizeof p1069);

    /* 0x108B Pilot Sets v2: BC1 ch=425, 1 active (PN=240, eng=256 -> -3.01 dB), 1 cand (PN=120, eng=64 -> -9.03 dB), 1 nbr (PN=360, eng=32 -> -12.04 dB) */
    uint8_t p108b[11 + 30] = { 0 };
    p108b[1] = 1; /* active */
    set_bits(p108b, 24, 11, 425);
    set_bits(p108b, 35, 5, 1); /* BC1 */
    p108b[6] = 1; /* cand */
    p108b[8] = 1; /* nbr */
    /* active */
    put16(p108b + 11, 240); put16(p108b + 13, 256);
    /* cand */
    put16(p108b + 21, 120); put16(p108b + 23, 64);
    set_bits(p108b + 21, 32, 11, 425); set_bits(p108b + 21, 43, 5, 1);
    /* nbr */
    put16(p108b + 31, 360); put16(p108b + 33, 32);
    set_bits(p108b + 31, 32, 11, 450); set_bits(p108b + 31, 43, 5, 1);
    feed_bin(1, 0x108B, p108b, sizeof p108b);

    /* 0x1068 Air Link Summary (44B): ASP 0, PER 1.25% (125), DRC 14 (3072.0 kbps), SINR +6.5 dB (3328), PN 240 */
    uint8_t p1068[44] = { 0 };
    p1068[0] = 0x20;
    put16(p1068 + 1, 125);
    p1068[7] = 14;
    put16(p1068 + 16, (uint16_t)(int16_t)(6 * 512 + 256));
    put16(p1068 + 28, 240);
    feed_bin(1, 0x1068, p1068, sizeof p1068);

    /* EV-DO OTA signalling forwarded to l3 ring */
    feed_bin(1, 0x1076, ota1x, sizeof ota1x);
    check_eq("evdo OTA l3_seq", (long)(l3_seq - seq0), 1);

    write_stats(out, sizeof out, 1);
    expect("evdo block", out, "\"evdo\":{");
    expect("evdo band", out, "\"band\":1");
    expect("evdo ch", out, "\"ch\":425");
    expect("evdo pn", out, "\"pn\":240");
    expect("evdo state", out, "\"state\":\"Connected\"");
    expect("evdo session", out, "\"session\":\"Open\"");
    expect("evdo hybrid", out, "\"hybrid\":true");
    expect("evdo rssi", out, "\"rssi\":-75.50");
    expect("evdo ecio", out, "\"ecio\":-3.01");
    expect("evdo sinr", out, "\"sinr\":6.50");
    expect("evdo tx", out, "\"tx\":-6.25");
    expect("evdo tx_pilot", out, "\"tx_pilot\":-10.50");
    expect("evdo drc", out, "\"drc\":14,\"dl_kbps\":3072.0");
    expect("evdo per", out, "\"per\":1.25");
    expect("evdo cand pilot", out, "[120,-9.03,1,1,425]");
    expect("evdo nbr pilot", out, "[360,-12.04,2,1,450]");

    /* ── 3. SIM 2 sees none of SIM 1's CDMA or 1xEV ── */
    write_stats(out, sizeof out, 2);
    forbid("sim2 no cdma", out, "\"cdma\"");
    forbid("sim2 no evdo", out, "\"evdo\"");

    /* ── 4. Expiration after HOLD_MS ── */
    test_ms += 6000;
    write_stats(out, sizeof out, 1);
    forbid("expired cdma", out, "\"cdma\"");
    forbid("expired evdo", out, "\"evdo\"");

    /* ── 5. Truncated / fuzz safety across all new codes ── */
    static const uint16_t NEW_CODES[] = {
        0x100E, 0x102C, 0x1068, 0x1069, 0x107E, 0x108B, 0x1093, 0x1183, 0x119B, 0x119D,
    };
    uint8_t fuzz[16];
    memset(fuzz, 0xFF, sizeof fuzz);
    for (size_t i = 0; i < sizeof NEW_CODES / sizeof NEW_CODES[0]; i++) {
        for (int len = 0; len <= 16; len++) {
            feed_bin(1, NEW_CODES[i], fuzz, len);
        }
    }

    if (failed) return 1;
    printf("cdma_test: ALL PASSED\n");
    return 0;
}
