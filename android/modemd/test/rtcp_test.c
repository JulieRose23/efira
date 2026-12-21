/*
 * rtcp_test.c: a call's round trip from 0x156A (IMS RTCP Packet) into "rtt", and the RoHC header rate from 0x1361 /
 * 0x1362 (RoHC Compressor / Decompressor) into "rohc" (diag_ims.h). Uses the six RTCP packets of an SM8975 VoLTE
 * call (X105, v18; the CNAME in their SDES, the phone's address, replaced by x's) and logs built from the
 * diag_ims.h layouts. Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/rtcp_test test/rtcp_test.c -lm && /tmp/rtcp_test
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
#include "../efira-diagd.c"
#undef main
#undef clock_gettime

static void put16(uint8_t *p, int at, uint32_t v) { p[at] = (uint8_t)v; p[at + 1] = (uint8_t)(v >> 8); }
static void put32(uint8_t *p, int at, uint32_t v) { for (int i = 0; i < 4; i++) p[at + i] = (uint8_t)(v >> 8 * i); }

/* Feeds a whole log for SIM [sub]: [u16 length][u16 code][u64 time], then [body]. */
static void feed(int sub, uint16_t code, uint64_t us, const uint8_t *body, int n) {
    uint8_t log[256];
    put16(log, 0, (uint32_t)(LOG_HEADER + n));
    put16(log, 2, code);
    uint64_t t = (us / 1250) << 16;
    for (int i = 0; i < 8; i++) log[4 + i] = (uint8_t)(t >> 8 * i);
    memcpy(log + LOG_HEADER, body, (size_t)n);
    decode_locked(sub, 1, log, LOG_HEADER + n);
}

static int unhex(const char *hex, uint8_t *out) {
    int n = 0;
    for (; hex[0] && hex[1]; hex += 2) { unsigned v; sscanf(hex, "%2x", &v); out[n++] = (uint8_t)v; }
    return n;
}

/* Feeds a second of received AMR-WB on SIM [sub] (v11, as in rtp_test): rtt is reported only with live streams. */
static uint16_t seq;
static void speech(int sub, uint64_t t0) {
    for (int i = 0; i < 50; i++) {
        uint8_t p[RTP_HEAD] = { 11, 3 << 3 };
        put16(p, 2, seq++);
        put32(p, 4, 0x12345678);
        put32(p, 8, 320u * seq);
        p[12] = 1;
        put16(p, 14, 61);
        feed(sub, RTP_LOG, t0 + (uint64_t)i * 20000, p, sizeof p);
    }
}

/* Feeds a RoHC log: nineteen u32, compressed header size at 32, original size at 36. */
static void rohc(int sub, int up, uint32_t small, uint32_t whole) {
    uint8_t p[76] = { 0 };
    put32(p, 12, 1);                 /* profile 1: RTP/UDP/IP */
    put32(p, 32, small);
    put32(p, 36, whole);
    feed(sub, up ? ROHC_UP_LOG : ROHC_DOWN_LOG, 0, p, sizeof p);
}

static char out[65536];
static int failed;

/* The JSON value of [key] as written: an array to its ']', else up to the next ',' or '}'. */
static void check(const char *what, const char *key, const char *wanted) {
    char find[32], said[256] = "none";
    snprintf(find, sizeof find, "\"%s\":", key);
    const char *at = strstr(out, find);
    if (at) {
        at += strlen(find);
        size_t n = *at == '[' ? strcspn(at, "]") + 1 : strcspn(at, ",}");
        if (n >= sizeof said) n = sizeof said - 1;
        memcpy(said, at, n);
        said[n] = 0;
    }
    int ok = !strcmp(said, wanted);
    printf("%s %s: %s %s%s%s\n", ok ? "ok  " : "FAIL", what, key, said, ok ? "" : ", wanted ", ok ? "" : wanted);
    failed |= !ok;
}

static void stats(int sub) { test_ms += 1000; write_stats(out, sizeof out, sub); }

/* The X105's six (v18): the network's sender reports without blocks (41.860, 10.775); the phone's receiver reports
 * on them (41.892 without a block, 10.797 with one: LSR = middle of 10.775's NTP time, DLSR 22 ms); the phone's sender
 * report with a block (15.767); the network's (15.775), whose block has no LSR yet. None gives a round trip. */
static const char *const MOTO[] = {
    "121800000000000600335b3eb1fc1abdeead9f1a0f6c4e4f62010000003d0000000000010001ca07335b3eb1147878787878787878787878787878787878787878005d02060000000000",
    "121901010000c90800619f38b10000010001ca0c619f38b1267878787878787878787878787878787878787878787878787878787878787878787878787878006002080000000000",
    "120800000000000600c16b44b1181bbdee0b8616f95d436562010000003d0000000000010001ca07c16b44b115787878787878787878787878787878787878787878003434a90102000000",
    "120901010001c92000ab86f4ecc16b44b10000000095af00000000000016f9181ba105000000000000010001ca0cab86f4ec2678787878787878787878787878787878787878787878787878787878787878787878787878780055dcab0104000000",
    "120900010001c81c00ab86f4ec34b700004f8d974e7034010028000000de040000c16b44b10000000066b000000900000016f9181bf3fd040000000000010001ca0cab86f4ec2678787878787878787878787878787878787878787878787878787878787878787878787878780000009c0304000000",
    "120800010001c80c00c16b44b11d1bbdee0b8616f9dd7b6662d400000068300000ab86f4ec000000002600000038000000000000000000000000000000010001ca07c16b44b1157878787878787878787878787878787878787878780000009d0301000000",
};

int main(void) {
    const uint64_t t0 = 5000000000ull;
    uint8_t p[160];
    stats(2);

    /* The X105's call: packets read, no round trip. */
    speech(2, t0);
    for (size_t i = 0; i < sizeof MOTO / sizeof MOTO[0]; i++) { int n = unhex(MOTO[i], p); feed(2, RTCP_LOG, t0, p, n); }
    stats(2);
    check("the X105's call", "rtcp_logs", "[6,0,0]");
    check("the X105's call", "rtt", "none");
    /* The debug archive keeps the last packet up to the end of its block, without the SDES and its CNAME. */
    int k = code_index(RTCP_LOG);
    struct raw_log *kept = &raw_ring[k][(raw_count[k] - 1) % RAW_KEEP];
    int x = 0;
    for (int i = 0; i < kept->kept; i++) x |= kept->data[i] == 'x';
    printf("%s kept of the X105's last RTCP: %d bytes of %d%s\n", kept->kept == 33 + RTCP_BLOCK && !x ? "ok  " : "FAIL", kept->kept, kept->len, x ? ", with the CNAME" : "");
    failed |= kept->kept != 33 + RTCP_BLOCK || x;
    /* A receiver report without a block: only its header and SSRC are kept. */
    kept = &raw_ring[k][(raw_count[k] - 5) % RAW_KEEP];
    printf("%s kept of the X105's second: %d bytes\n", kept->kept == 13 ? "ok  " : "FAIL", kept->kept);
    failed |= kept->kept != 13;

    /* The network's next report on the phone's stream, as the X105 would log it, with an 84 ms round trip. */
    speech(2, t0 + 1000000);
    int n = unhex(MOTO[3], p);
    p[1] = 0x08;                     /* received, LTE */
    put16(p, 37, 84);
    feed(2, RTCP_LOG, t0 + 1000000, p, n);
    stats(2);
    check("v18, a round trip", "rtt", "84");
    /* A sender report without a block keeps the last rtt. */
    speech(2, t0 + 2000000);
    n = unhex(MOTO[2], p);
    feed(2, RTCP_LOG, t0 + 2000000, p, n);
    stats(2);
    check("v18, kept", "rtt", "84");

    /* v10: 30 bytes per block; of two, the second has the round trip. */
    memset(p, 0, sizeof p);
    p[0] = 10; p[2] = 1; p[3] = 1; p[5] = 2; p[6] = 201;
    put16(p, 7, 13);
    put32(p, 9, 0xAB86F4EC);
    put16(p, 13 + 30 + 24, 120);
    speech(2, t0 + 3000000);
    feed(2, RTCP_LOG, t0 + 3000000, p, 13 + 2 * 30);
    stats(2);
    check("v10, the second block", "rtt", "120");
    /* v2 is read but has no round trip; v20 is not known. */
    uint8_t old[42] = { 2, 0, 1, 0 };
    feed(2, RTCP_LOG, t0, old, sizeof old);
    uint8_t odd[60] = { 20 };
    feed(2, RTCP_LOG, t0, odd, sizeof odd);
    speech(2, t0 + 4000000);
    stats(2);
    check("v2, v20", "rtcp_logs", "[10,1,20]");
    check("v2, v20", "rtt", "120");
    /* Nothing on SIM 1. */
    stats(1);
    check("the other SIM", "rtt", "none");
    /* Call over: rtt goes with the streams; the next call has none until a report gives one. */
    for (int i = 0; i < 6; i++) stats(2);
    check("after the call", "rtt", "none");
    speech(2, t0 + 20000000);
    stats(2);
    check("the next call", "rtt", "none");

    /* RoHC on SIM 1, 50 packets each way in a second. Up: 3 bytes of 60 (IPv6/UDP/RTP); down: 4 of 60 and 2 of 40. */
    for (int i = 0; i < 50; i++) rohc(1, 1, 3, 60);
    for (int i = 0; i < 25; i++) { rohc(1, 0, 4, 60); rohc(1, 0, 2, 40); }
    /* Impossible sizes, ignored. */
    rohc(1, 0, 70, 60);
    rohc(1, 1, 0, 0);
    stats(1);
    check("RoHC", "rohc", "[6.0,5.0]");
    check("RoHC", "rohc_logs", "[100,2]");
    /* Nothing on SIM 2. */
    stats(2);
    check("RoHC, the other SIM", "rohc", "none");
    /* Uplink only for a while: the downlink rate is held three windows, then dropped. */
    for (int w = 0; w < 4; w++) {
        for (int i = 0; i < 50; i++) rohc(1, 1, 6, 60);
        stats(1);
        check(w < 3 ? "RoHC down quiet" : "RoHC down gone", "rohc", w < 3 ? "[6.0,10.0]" : "[null,10.0]");
    }
    for (int w = 0; w < 4; w++) stats(1);
    check("RoHC gone", "rohc", "none");

    /* Real 0x156A v4 (SD865/X55 VoLTE/ViLTE call logged without 0x1568 RTP): direction 0, RAT 1 (LTE), Rdtrip Time 90 ms;
     * the SDES CNAME IP is replaced by x's. Without 0x1568, rtt and rtp_rat must still report while RTCP flows, stay
     * alive across a 5 s RTCP interval, and clear once RTCP stops. */
    static const char *const RTCP_ONLY =
        "040800010001c80c006efd5ceb531f0300b29defc770260200aa000000782c0000"
        "2176dd6e00000000a6000000180000006ca78123dd2400005a000001ca056efd"
        "5ceb000d78787878787878787878787878";
    n = unhex(RTCP_ONLY, p);
    feed(1, RTCP_LOG, t0 + 30000000, p, n);
    stats(1);
    check("v4 RTCP without RTP, rtt", "rtt", "90");
    check("v4 RTCP without RTP, rat", "rtp_rat", "1");
    /* Five quiet windows keep the RTT across a 5 s RFC 3550 interval; the sixth clears it. */
    for (int w = 0; w < 5; w++) {
        stats(1);
        check("v4 RTCP quiet hold", "rtt", "90");
    }
    stats(1);
    check("v4 RTCP gone", "rtt", "none");
    check("v4 RTCP rat gone", "rtp_rat", "none");
    return failed;
}
