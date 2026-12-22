/*
 * rtp_test.c: a call's RTP from 0x1568 (IMS RTP SN and Payload) into "rtp_down", "rtp_up" and "speech" (diag_ims.h).
 * Logs are built from the diag_ims.h layouts (v1, v11; no real packet seen yet), with modem time in their headers.
 * Runs on the computer (in android/modemd):
 *   cc -w -I test/host -o /tmp/rtp_test test/rtp_test.c -lm && /tmp/rtp_test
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

/* Modem timestamp of [us] µs: 1.25 ms units from bit 16 up, 1/32 chips below. */
static uint64_t stamp_of(uint64_t us) { return (us / 1250) << 16 | (us % 1250) * 49152 / 1250; }

/* Feeds a whole log for SIM [sub]: [u16 length][u16 code][u64 time], then [body]. */
static void feed(int sub, uint64_t us, const uint8_t *body, int n) {
    uint8_t log[128];
    put16(log, 0, (uint32_t)(LOG_HEADER + n));
    put16(log, 2, RTP_LOG);
    uint64_t t = stamp_of(us);
    for (int i = 0; i < 8; i++) log[4 + i] = (uint8_t)(t >> 8 * i);
    memcpy(log + LOG_HEADER, body, (size_t)n);
    decode_locked(sub, 1, log, LOG_HEADER + n);
}

/* Feeds a v11 packet (v2–v22 layout): direction 0 received / 1 sent, RAT NR5G in the upper 5 bits, a [payload] of so
 * many bytes after the RTP header (12), of which 8 follow. */
static void packet_v11(int sub, uint64_t us, int sent, uint32_t ssrc, uint16_t seq, uint32_t ts, int codec, int media, int payload) {
    uint8_t p[RTP_HEAD + 8] = { 11, (uint8_t)(sent | 3 << 3) };
    put16(p, 2, seq);
    put32(p, 4, ssrc);
    put32(p, 8, ts);
    p[12] = (uint8_t)codec;
    p[13] = (uint8_t)media;
    put16(p, 14, (uint32_t)payload + 12);
    put16(p, 16, (uint32_t)payload);
    memset(p + RTP_HEAD, 0x5A, 8);
    feed(sub, us, p, sizeof p);
}

/* Feeds a v20 audio packet: v11's head with the packet's [size] and the [logged] payload's, then the audio part (marker,
 * CMR, F, EVS FT mode, frame type, quality) and 7 payload bytes. */
static void packet_v20(int sub, uint64_t us, int sent, uint32_t ssrc, uint16_t seq, uint32_t ts, int codec, int io, int ft, int size, int logged) {
    uint8_t p[RTP_HEAD + 11 + 7] = { 20, (uint8_t)(sent | 3 << 3) };
    put16(p, 2, seq);
    put32(p, 4, ssrc);
    put32(p, 8, ts);
    p[12] = (uint8_t)codec;
    put16(p, 14, (uint32_t)size);
    put16(p, 16, (uint32_t)logged);
    uint8_t *a = p + RTP_HEAD;
    a[0] = 0; a[1] = 0xFF; a[2] = 0;
    if (codec == 7) { a[3] = (uint8_t)io; a[4] = (uint8_t)ft; a[5] = 1; } else { a[3] = (uint8_t)ft; a[4] = 1; }
    memset(p + RTP_HEAD + 11, 0x5A, 7);
    feed(sub, us, p, sizeof p);
}

/* Feeds an event report for SIM [sub] as the kernel hands it to DCI: [u16 id, length 3 in the top bits][8-byte
 * time][u8 length][payload]. */
static void event(int sub, int id, const uint8_t *payload, int n) {
    uint8_t e[12 + 2 + 8 + 1 + 32];
    put32(e, 0, 0x198); put32(e, 4, (uint32_t)sub); put32(e, 8, (uint32_t)-2);
    int at = 14;
    put16(e, at, (uint32_t)(id | 3 << 13));
    memset(e + at + 2, 0, 8);
    e[at + 10] = (uint8_t)n;
    memcpy(e + at + 11, payload, (size_t)n);
    put16(e, 12, (uint32_t)(11 + n));
    event_from(0, e, at + 11 + n);
}

/* Feeds a v1 packet: direction, SSRC, sequence number, timestamp, payload type, payload bytes. */
static void packet_v1(int sub, uint64_t us, int sent, uint32_t ssrc, uint16_t seq, uint32_t ts, int pt, int payload) {
    uint8_t p[RTP_HEAD_V1] = { 1, (uint8_t)sent };
    put32(p, 2, ssrc);
    put16(p, 6, seq);
    put32(p, 8, ts);
    p[12] = (uint8_t)pt;
    put16(p, 13, (uint32_t)payload + 12);
    put16(p, 15, (uint32_t)payload);
    feed(sub, us, p, sizeof p);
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

/* A second of a new v20 stream on SIM 2, every packet with the same frame type and sizes: [wanted] is the payload's. */
static void sized(const char *what, int sent, int codec, int ft, int size, int logged, int wanted) {
    static uint32_t ssrc = 0x5000;
    static uint64_t from = 90000000000ull;
    char said[160];
    ssrc++; from += 1000000;
    for (int i = 0; i < 50; i++) packet_v20(2, from + (uint64_t)i * 20000, sent, ssrc, (uint16_t)i, 320u * (uint32_t)i, codec, 0, ft, size, logged);
    stats(2);
    snprintf(said, sizeof said, "[1000,50,%d,0,%d,-1,0.00,16000,50,0,null,null,%u]", 50 * wanted, wanted, ssrc);
    check(what, sent ? "rtp_up" : "rtp_down", said);
}

/* RFC 3550 jitter over transit differences in µs: the expected value for the stream below. */
static double jitter_of(const double *d, int n) {
    double j = 0;
    for (int i = 0; i < n; i++) j += (d[i] - j) / 16.0;
    return j;
}

int main(void) {
    const uint32_t down = 0x12345678, up = 0x9ABCDEF0;
    stats(2);
    /* A second of AMR-WB each way on SIM 2: frames 20 ms apart, received ones alternately 2.5 ms early and late.
     * Downlink packet 10 is lost, 20 is duplicated, 30 arrives after 31. Then a telephone event and a video packet,
     * neither counted as speech. */
    const uint64_t t0 = 5000000000ull;
    double d[64];
    int nd = 0;
    double last_off = 0;
    int have_last = 0;
    for (int i = 0; i < 50; i++) {
        double off = i % 2 ? 2500 : -2500;
        uint64_t at = t0 + (uint64_t)i * 20000 + (uint64_t)(int64_t)off;
        packet_v11(2, t0 + (uint64_t)i * 20000 + 700, 1, up, (uint16_t)(7 + i), 999 + 320u * (uint32_t)i, 1, 0, 33);
        if (i == 10) continue;
        if (i == 30) continue;
        packet_v11(2, at, 0, down, (uint16_t)(1000 + i), 160000 + 320u * (uint32_t)i, 1, 0, 61);
        if (have_last) { double v = off - last_off; d[nd++] = v < 0 ? -v : v; }
        last_off = off; have_last = 1;
        if (i == 20) packet_v11(2, at + 1000, 0, down, (uint16_t)(1000 + i), 160000 + 320u * (uint32_t)i, 1, 0, 61);
        if (i == 31) {
            /* 30 after 31: counted, but not used for jitter. */
            packet_v11(2, at + 3000, 0, down, (uint16_t)(1000 + 30), 160000 + 320u * 30, 1, 0, 61);
        }
    }
    packet_v11(2, t0 + 1000000, 0, down, 2000, 1, 9, 0, 4);
    packet_v11(2, t0 + 1000000, 0, 0x777, 1, 1, 2, 1, 900);
    stats(2);
    char wanted[160];
    /* 48 in order plus 2 repeats; packet 10 lost (30 only came late). */
    snprintf(wanted, sizeof wanted, "[1000,50,3050,1,61,-1,%.2f,16000,50,1,null,null,%u]", jitter_of(d, nd) / 1000.0, down);
    check("a second of AMR-WB", "rtp_down", wanted);
    snprintf(wanted, sizeof wanted, "[1000,50,1650,0,33,-1,0.00,16000,50,0,null,null,%u]", up);
    check("a second of AMR-WB", "rtp_up", wanted);
    check("a second of AMR-WB", "speech", "[\"AMR-WB\",\"AMR-WB\"]");
    check("a second of AMR-WB", "rtp_logs", "[100,0,0]");
    /* Nothing on the other SIM. */
    stats(1);
    check("the other SIM", "rtp_down", "none");
    /* The debug archive keeps only the header, not the speech. */
    int k = code_index(RTP_LOG);
    struct raw_log *kept = &raw_ring[k][(raw_count[k] - 1) % RAW_KEEP];
    printf("%s kept of the last RTP log: %d bytes of %d\n", kept->kept == RTP_KEPT ? "ok  " : "FAIL", kept->kept, kept->len);
    failed |= kept->kept != RTP_KEPT;

    /* Call ends: four more windows without packets keep the totals, then nothing. The first spans 2 s because
     * SIM 1 was asked in between. */
    for (int i = 0; i < 4; i++) {
        stats(2);
        snprintf(wanted, sizeof wanted, "[%d,0,0,0,61,-1,%.2f,16000,50,1,null,null,%u]", i ? 1000 : 2000, jitter_of(d, nd) / 1000.0, down);
        check("after the call", "rtp_down", wanted);
    }
    stats(2);
    check("long after the call", "rtp_down", "none");
    check("long after the call", "speech", "none");

    /* A new stream (another SSRC) restarts the counts. */
    for (int i = 0; i < 5; i++) packet_v11(2, t0 + 3000000 + (uint64_t)i * 20000, 0, 0xCAFE, (uint16_t)(65533 + i), 320u * (uint32_t)i, 7, 0, 40);
    stats(2);
    check("EVS across the sequence's wrap", "rtp_down", "[1000,5,200,0,40,-1,0.00,16000,5,0,null,null,51966]");
    check("EVS across the sequence's wrap", "speech", "[\"EVS\",null]");

    /* v1 on SIM 1: payload type instead of codec; clock rate from the 20 ms steps (160 per frame: 8 kHz). */
    stats(1);
    for (int i = 0; i < 10; i++) packet_v1(1, t0 + (uint64_t)i * 20000, 0, 0xABC, (uint16_t)i, 160u * (uint32_t)i, 102, 32);
    stats(1);
    check("v1", "rtp_down", "[1000,10,320,0,32,102,0.00,8000,10,0,null,null,2748]");
    check("v1", "speech", "none");

    /* EVS on SIM 2, v20: frame types give the rate, the EVS_PARAMS event the bandwidth (SWB). Before the event the
     * name has no bandwidth; silence (SID, no data) keeps the speech rate; AMR-WB IO frames are named as such. */
    const uint64_t t1 = t0 + 20000000;
    for (int i = 0; i < 5; i++) packet_v20(2, t1 + (uint64_t)i * 20000, 0, 0xE5, (uint16_t)i, 320u * (uint32_t)i, 7, 0, 4, 45, 33);
    packet_v20(2, t1, 1, 0xE6, 1, 0, 7, 0, 12, 18, 6);
    stats(2);
    check("EVS before its event", "speech", "[\"EVS 13.2\",\"EVS\"]");
    const uint8_t params[11] = { 1, 0, 0, 0, 2, 2, 1, 6, 0, 0, 0 };
    event(2, 2883, params, sizeof params);
    for (int i = 5; i < 10; i++) packet_v20(2, t1 + (uint64_t)i * 20000, 0, 0xE5, (uint16_t)i, 320u * (uint32_t)i, 7, 0, i < 8 ? 6 : 12, i < 8 ? 73 : 18, i < 8 ? 61 : 6);
    packet_v20(2, t1 + 20000, 1, 0xE6, 2, 320, 7, 1, 2, 44, 32);
    stats(2);
    check("EVS-SWB", "speech", "[\"EVS-SWB 24.4\",\"EVS IO 12.65\"]");
    /* Nothing on SIM 1. */
    stats(1);
    check("EVS-SWB, the other SIM", "speech", "none");
    /* Call ends: the bandwidth goes with the streams; the next call's comes from the codec setup event (EVS WB
     * mode 30: WB). */
    for (int i = 0; i < 5; i++) stats(2);
    check("after the EVS call", "speech", "none");
    const uint8_t init[4] = { 0, 0, 4, 30 };
    event(2, 2141, init, sizeof init);
    for (int i = 0; i < 3; i++) packet_v20(2, t1 + 9000000 + (uint64_t)i * 20000, 0, 0xE7, (uint16_t)i, 320u * (uint32_t)i, 7, 0, 3, 36, 24);
    for (int i = 0; i < 3; i++) packet_v20(2, t1 + 9000000 + (uint64_t)i * 20000, 1, 0xE8, (uint16_t)i, 320u * (uint32_t)i, 1, 0, 2, 45, 33);
    stats(2);
    check("the next call", "speech", "[\"EVS-WB 9.6\",\"AMR-WB 12.65\"]");
    kept = &raw_ring[k][(raw_count[k] - 1) % RAW_KEEP];
    printf("%s kept of a v20 log: %d bytes of %d\n", kept->kept == RTP_KEPT ? "ok  " : "FAIL", kept->kept, kept->len);
    failed |= kept->kept != RTP_KEPT;

    /* An unknown version is skipped and reported. */
    uint8_t odd[RTP_HEAD] = { 23 };
    feed(1, t0, odd, sizeof odd);
    stats(1);
    check("v23", "rtp_logs", "[133,1,23]");

    /* The payload's size: the packet's without the RTP header. */
    stats(2);
    sized("AMR-WB 23.85", 0, 1, 8, 73, 61, 61);
    sized("AMR-WB SID", 1, 1, 9, 19, 7, 7);
    sized("EVS 96", 0, 7, 10, 252, 240, 240);
    sized("a payload cut in the log", 0, 1, 8, 73, 20, 61);
    sized("one size in both fields", 0, 1, 8, 61, 61, 61);
    sized("less than a header", 0, 1, 9, 5, 0, 0);
    /* EVS 128: a received packet's size is only its low byte (332 as 76). Header-full adds a byte or two. */
    sized("EVS 128 sent", 1, 7, 11, 332, 320, 320);
    sized("EVS 128 received", 0, 7, 11, 76, 64, 320);
    sized("EVS 128 received, header-full", 0, 7, 11, 78, 66, 322);
    sized("EVS 128 received, its payload's size whole", 0, 7, 11, 76, 320, 320);
    sized("EVS SID received", 0, 7, 12, 18, 6, 6);
    sized("EVS 24.4 received", 0, 7, 6, 73, 61, 61);
    return failed;
}
